package yt.ren.slate.kit

import gg.sona.kit.BlendState
import gg.sona.kit.ColorAttachmentDesc
import gg.sona.kit.GraphicsPipelineDesc
import gg.sona.kit.Kit
import gg.sona.kit.LoadOp
import gg.sona.kit.PipelineHandle
import gg.sona.kit.RasterizerState
import gg.sona.kit.RenderDevice
import gg.sona.kit.RenderPassDesc
import gg.sona.kit.ResourceState
import gg.sona.kit.ShaderHandle
import gg.sona.kit.ShaderStage
import gg.sona.kit.TextureFormat
import gg.sona.kit.loadShader
import gg.sona.kit.renderPass
import gg.sona.kit.vertexLayout
import gg.sona.kit.frame.AnchorId
import gg.sona.kit.frame.FrameContext
import gg.sona.kit.frame.FrameHook
import gg.sona.kit.frame.payloadAs
import yt.ren.slate.render.DrawBackend
import yt.ren.slate.render.DrawList
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.sqrt

class KitDrawBackend : DrawBackend, FrameHook {
    private class Payload(
        val clip: FloatArray,
        val colors: IntArray,
        val modes: IntArray,
        val widths: FloatArray,
        val firsts: IntArray,
        val counts: IntArray,
    )

    private class VertexWriter {
        private var data = ByteBuffer.allocate(VERTEX_BYTES * 1024).order(ByteOrder.LITTLE_ENDIAN)
        var count = 0
            private set

        fun add(x: Float, y: Float, z: Float, w: Float, color: Int) {
            if (data.remaining() < VERTEX_BYTES) {
                val grown = ByteBuffer.allocate(data.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN)
                data.flip()
                grown.put(data)
                data = grown
            }
            data.putFloat(x).putFloat(y).putFloat(z).putFloat(w).putInt(color)
            ++count
        }

        fun bytes(): ByteArray = data.array().copyOf(count * VERTEX_BYTES)
    }

    private val modelview = matrixBuffer()
    private val projection = matrixBuffer()
    private val pipelines = HashMap<TextureFormat, PipelineHandle>()
    private var shaders: Pair<ShaderHandle, ShaderHandle>? = null

    init {
        Kit.hooks.register(ANCHOR, this)
    }

    override fun readMatrices(modelview: FloatBuffer, projection: FloatBuffer) {
        Kit.matrices?.readMatrices(modelview, projection)
    }

    override fun draw(drawList: DrawList) {
        if (!Kit.anchors.isCapturing) return
        modelview.clear()
        projection.clear()
        readMatrices(modelview, projection)
        val transform = FloatArray(16)
        for (column in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) sum += projection.get(k * 4 + row) * modelview.get(column * 4 + k)
                transform[column * 4 + row] = sum
            }
        }
        val count = drawList.vertexCount()
        val positions = drawList.positions()
        val clip = FloatArray(count * 4)
        for (vertex in 0 until count) {
            val x = positions[vertex * 3]
            val y = positions[vertex * 3 + 1]
            val z = positions[vertex * 3 + 2]
            for (row in 0 until 4) {
                clip[vertex * 4 + row] =
                    transform[row] * x + transform[4 + row] * y + transform[8 + row] * z + transform[12 + row]
            }
        }
        val batches = drawList.batchCount()
        Kit.anchors.submit(
            ANCHOR,
            Payload(
                clip,
                drawList.colors().copyOf(count),
                IntArray(batches) { drawList.batchMode(it) },
                FloatArray(batches) { drawList.batchLineWidth(it) },
                IntArray(batches) { drawList.batchFirst(it) },
                IntArray(batches) { drawList.batchVertices(it) },
            ),
        )
    }

    override fun pushMatrix(matrix: FloatBuffer) {
        Kit.matrices?.pushMatrix(matrix)
    }

    override fun popMatrix() {
        Kit.matrices?.popMatrix()
    }

    override fun contribute(context: FrameContext) {
        val payload = context.payloadAs<Payload>() ?: return
        val target = context.target ?: return
        val desc = target.desc
        val vertices = triangles(payload, desc.width.toFloat(), desc.height.toFloat())
        if (vertices.count == 0) return
        val vertexCount = vertices.count
        val vertexSlice = context.uploads.allocate(vertices.bytes(), 16)
        val pipeline = pipeline(context.device, desc.format)
        context.graph.addPass(
            name = "slate/draw",
            setup = { builder ->
                builder.sideEffect()
                builder.write(target.color, ResourceState.RenderTarget)
            },
        ) { pass ->
            val renderPass = RenderPassDesc(
                colorAttachments = listOf(ColorAttachmentDesc(pass.resolve(target.color), loadOp = LoadOp.Load)),
                width = desc.width,
                height = desc.height,
                debugName = "slate-draw",
            )
            pass.commands.renderPass(renderPass) { encoder ->
                encoder.setViewport(0f, 0f, desc.width.toFloat(), desc.height.toFloat())
                encoder.setVertexBuffer(vertexSlice.buffer, VERTEX_BYTES, vertexSlice.offsetBytes)
                encoder.setPipeline(pipeline)
                encoder.draw(vertexCount)
            }
        }
    }

    private fun triangles(payload: Payload, width: Float, height: Float): VertexWriter {
        val out = VertexWriter()
        val clip = payload.clip
        val colors = payload.colors
        for (batch in payload.modes.indices) {
            val first = payload.firsts[batch]
            val end = first + payload.counts[batch]
            if (payload.modes[batch] == DrawList.LINES) {
                val halfWidth = max(payload.widths[batch], 1f) * 0.5f
                var vertex = first
                while (vertex + 1 < end) {
                    line(out, clip, colors, vertex, vertex + 1, halfWidth, width, height)
                    vertex += 2
                }
            } else {
                var vertex = first
                while (vertex + 2 < end) {
                    for (corner in vertex until vertex + 3) {
                        out.add(
                            clip[corner * 4],
                            clip[corner * 4 + 1],
                            clip[corner * 4 + 2],
                            clip[corner * 4 + 3],
                            colors[corner],
                        )
                    }
                    vertex += 3
                }
            }
        }
        return out
    }

    private fun line(
        out: VertexWriter,
        clip: FloatArray,
        colors: IntArray,
        a: Int,
        b: Int,
        halfWidth: Float,
        width: Float,
        height: Float,
    ) {
        var ax = clip[a * 4]
        var ay = clip[a * 4 + 1]
        var az = clip[a * 4 + 2]
        var aw = clip[a * 4 + 3]
        var bx = clip[b * 4]
        var by = clip[b * 4 + 1]
        var bz = clip[b * 4 + 2]
        var bw = clip[b * 4 + 3]
        val nearA = az + aw
        val nearB = bz + bw
        if (nearA < 0f && nearB < 0f) return
        if (nearA < 0f) {
            val t = nearA / (nearA - nearB)
            ax += (bx - ax) * t
            ay += (by - ay) * t
            az += (bz - az) * t
            aw += (bw - aw) * t
        } else if (nearB < 0f) {
            val t = nearB / (nearB - nearA)
            bx += (ax - bx) * t
            by += (ay - by) * t
            bz += (az - bz) * t
            bw += (aw - bw) * t
        }
        if (aw <= EPSILON || bw <= EPSILON) return
        val dx = (bx / bw - ax / aw) * width * 0.5f
        val dy = (by / bw - ay / aw) * height * 0.5f
        val length = sqrt(dx * dx + dy * dy)
        if (length < EPSILON) return
        val ox = -dy / length * halfWidth / (width * 0.5f)
        val oy = dx / length * halfWidth / (height * 0.5f)
        val colorA = colors[a]
        val colorB = colors[b]
        out.add(ax + ox * aw, ay + oy * aw, az, aw, colorA)
        out.add(ax - ox * aw, ay - oy * aw, az, aw, colorA)
        out.add(bx + ox * bw, by + oy * bw, bz, bw, colorB)
        out.add(ax - ox * aw, ay - oy * aw, az, aw, colorA)
        out.add(bx - ox * bw, by - oy * bw, bz, bw, colorB)
        out.add(bx + ox * bw, by + oy * bw, bz, bw, colorB)
    }

    private fun pipeline(device: RenderDevice, format: TextureFormat): PipelineHandle =
        pipelines.getOrPut(format) {
            val (vertex, fragment) = shaders ?: compileShaders(device).also { shaders = it }
            device.createGraphicsPipelineAsync(
                GraphicsPipelineDesc(
                    vertexShader = vertex,
                    fragmentShader = fragment,
                    colorFormats = listOf(format),
                    vertexLayout = VERTEX_LAYOUT,
                    rasterizer = RasterizerState.NO_CULL,
                    blend = BlendState.ALPHA,
                    debugName = "slate-draw",
                ),
            ).get()
        }

    private fun compileShaders(device: RenderDevice): Pair<ShaderHandle, ShaderHandle> {
        val loader = KitDrawBackend::class.java.classLoader
        val vertex = device.loadShader(SHADER, ShaderStage.Vertex, "vertexMain", loader)
        val fragment = device.loadShader(SHADER, ShaderStage.Fragment, "pixelMain", loader)
        return vertex to fragment
    }

    private companion object {
        val ANCHOR = AnchorId("slate:draw")
        const val SHADER = "slate:draw"
        const val VERTEX_BYTES = 20
        const val EPSILON = 1.0e-5f

        val VERTEX_LAYOUT = vertexLayout {
            buffer {
                float4(0, "POSITION")
                unorm8x4(1, "COLOR")
            }
        }

        fun matrixBuffer(): FloatBuffer =
            ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
