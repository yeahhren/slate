package yt.ren.slate.kit

import gg.sona.kit.BlendFactor
import gg.sona.kit.BlendState
import gg.sona.kit.ClearColor
import gg.sona.kit.ClearDepthStencil
import gg.sona.kit.ColorAttachmentDesc
import gg.sona.kit.ColorWriteMask
import gg.sona.kit.CompareOp
import gg.sona.kit.DepthStencilAttachmentDesc
import gg.sona.kit.DepthStencilState
import gg.sona.kit.GraphicsPipelineDesc
import gg.sona.kit.IndexFormat
import gg.sona.kit.Kit
import gg.sona.kit.LoadOp
import gg.sona.kit.PipelineHandle
import gg.sona.kit.RasterizerState
import gg.sona.kit.RenderDevice
import gg.sona.kit.RenderPassDesc
import gg.sona.kit.RenderTargetBlend
import gg.sona.kit.ResourceState
import gg.sona.kit.SamplerDesc
import gg.sona.kit.ShaderBindings
import gg.sona.kit.ShaderHandle
import gg.sona.kit.ShaderStage
import gg.sona.kit.StencilFaceState
import gg.sona.kit.StencilOp
import gg.sona.kit.TextureDesc
import gg.sona.kit.TextureFormat
import gg.sona.kit.TextureHandle
import gg.sona.kit.TextureRegion
import gg.sona.kit.TextureUsage
import gg.sona.kit.alignUniformOffset
import gg.sona.kit.copyPass
import gg.sona.kit.loadShader
import gg.sona.kit.renderPass
import gg.sona.kit.vertexLayout
import gg.sona.kit.frame.AnchorId
import gg.sona.kit.frame.FrameContext
import gg.sona.kit.frame.FrameHook
import gg.sona.kit.frame.payloadAs
import gg.sona.kit.graph.GraphTexture
import yt.ren.slate.ui.backend.RecordingRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class KitVectorRenderer(flags: Int) : RecordingRenderer(flags and FLAG_STENCIL_STROKES.inv()), FrameHook {
    private class Image(val handle: TextureHandle, val desc: TextureDesc) {
        var state = desc.initialState
        var importedFrame = -1L
        var imported = GraphTexture.INVALID
        val renderTarget: Boolean
            get() = TextureUsage.RENDER_TARGET in desc.usage
    }

    private class Upload(val image: Image, val region: TextureRegion, val pixels: ByteArray, val rowPitch: Int)

    private enum class Mode { PLAIN, FILL_STENCIL, FILL_FRINGE, FILL_COVER }

    private class Draw(
        val mode: Mode,
        val uniform: Int,
        val image: Image?,
        val nearest: Boolean,
        val repeat: Boolean,
        val blend: IntArray,
        val firstIndex: Int,
        val indexCount: Int,
    )

    private class Payload(
        val target: Image?,
        val width: Float,
        val height: Float,
        val draws: List<Draw>,
        val vertices: ByteArray,
        val indices: ByteArray,
        val uniforms: FloatArray,
        val uploads: List<Upload>,
        val releases: List<TextureHandle>,
    )

    private class PipelineKey(val format: TextureFormat, val mode: Mode, val blend: List<Int>) {
        override fun equals(other: Any?) =
            other is PipelineKey && other.format == format && other.mode == mode && other.blend == blend

        override fun hashCode() = (format.hashCode() * 31 + mode.hashCode()) * 31 + blend.hashCode()
    }

    var target = 0

    private val uploads = ArrayList<Upload>()
    private val releases = ArrayList<TextureHandle>()
    private val pipelines = HashMap<PipelineKey, PipelineHandle>()
    private var shaders: Pair<ShaderHandle, ShaderHandle>? = null
    private var hookRegistration: AutoCloseable? = null

    override fun create(): Int {
        hookRegistration = Kit.hooks.register(ANCHOR, this)
        return 1
    }

    override fun destroy() {
        releaseAllTextures()
        hookRegistration?.close()
        hookRegistration = null
    }

    override fun uploadTexture(texture: Texture, data: ByteBuffer?) {
        val alpha = texture.type == TEXTURE_ALPHA
        val renderTarget = texture.flags and IMAGE_RENDER_TARGET != 0
        val desc = TextureDesc(
            width = texture.width,
            height = texture.height,
            format = if (alpha) TextureFormat.R8Unorm else TextureFormat.RGBA8Unorm,
            usage = if (renderTarget) TextureUsage.RENDER_TARGET or TextureUsage.SAMPLED
            else TextureUsage.SAMPLED or TextureUsage.COPY_DST,
            initialState = if (renderTarget) ResourceState.ShaderResource else ResourceState.CopyDestination,
            debugName = "slate-ui-texture-${texture.id}",
        )
        val image = Image(Kit.requireDevice().createTexture(desc), desc)
        texture.handle = image.handle.bits
        texture.data = image
        if (data != null) updateTexture(texture, 0, 0, texture.width, texture.height, data)
    }

    override fun updateTexture(texture: Texture, x: Int, y: Int, width: Int, height: Int, data: ByteBuffer) {
        val image = texture.data as Image
        val pixel = if (texture.type == TEXTURE_ALPHA) 1 else 4
        val rowPitch = width * pixel
        val pixels = ByteArray(rowPitch * height)
        val source = data.duplicate()
        for (row in 0 until height) {
            source.position(((y + row) * texture.width + x) * pixel)
            source.get(pixels, row * rowPitch, rowPitch)
        }
        uploads += Upload(image, TextureRegion(x = x, y = y, width = width, height = height), pixels, rowPitch)
    }

    override fun releaseTexture(texture: Texture) {
        (texture.data as? Image)?.let { releases += it.handle }
    }

    override fun flush() {
        if (callCount == 0 && uploads.isEmpty() && releases.isEmpty()) return
        if (!Kit.anchors.isCapturing) {
            reset()
            return
        }
        val indices = IndexWriter()
        val draws = ArrayList<Draw>()
        for (index in 0 until callCount) record(calls[index], indices, draws)
        val vertexBytes = ByteBuffer.allocate(vertexCount * 16).order(ByteOrder.LITTLE_ENDIAN)
        vertexBytes.asFloatBuffer().put(vertices, 0, vertexCount * 4)
        Kit.anchors.submit(
            ANCHOR,
            Payload(
                findTexture(target)?.data as? Image,
                view[0],
                view[1],
                draws,
                vertexBytes.array(),
                indices.bytes(),
                uniforms.copyOf(uniformCount * UNIFORM_STRIDE_FLOATS),
                ArrayList(uploads),
                ArrayList(releases),
            ),
        )
        uploads.clear()
        releases.clear()
        reset()
    }

    private fun record(call: Call, indices: IndexWriter, draws: MutableList<Draw>) {
        val texture = if (call.image != 0) findTexture(call.image) else null
        val image = texture?.data as? Image
        val nearest = texture != null && texture.flags and IMAGE_NEAREST != 0
        val repeat = texture != null && texture.flags and (IMAGE_REPEAT_X or IMAGE_REPEAT_Y) != 0
        val first = call.uniformOffset / UNIFORM_STRIDE
        fun draw(mode: Mode, uniform: Int, withImage: Boolean, write: () -> Unit) {
            val start = indices.count
            write()
            if (indices.count > start) {
                draws += Draw(
                    mode,
                    uniform,
                    if (withImage) image else null,
                    nearest,
                    repeat,
                    call.blend.copyOf(),
                    start,
                    indices.count - start,
                )
            }
        }
        val pathRange = call.pathOffset until call.pathOffset + call.pathCount
        when (call.type) {
            CALL_FILL -> {
                draw(Mode.FILL_STENCIL, first, false) { for (p in pathRange) indices.fan(paths[p * 4], paths[p * 4 + 1]) }
                if (flags and FLAG_ANTIALIAS != 0) {
                    draw(Mode.FILL_FRINGE, first + 1, true) { for (p in pathRange) indices.strip(paths[p * 4 + 2], paths[p * 4 + 3]) }
                }
                draw(Mode.FILL_COVER, first + 1, true) { indices.strip(call.triangleOffset, call.triangleCount) }
            }
            CALL_CONVEX_FILL -> draw(Mode.PLAIN, first, true) {
                for (p in pathRange) {
                    indices.fan(paths[p * 4], paths[p * 4 + 1])
                    indices.strip(paths[p * 4 + 2], paths[p * 4 + 3])
                }
            }
            CALL_STROKE -> draw(Mode.PLAIN, first, true) { for (p in pathRange) indices.strip(paths[p * 4 + 2], paths[p * 4 + 3]) }
            CALL_TRIANGLES -> draw(Mode.PLAIN, first, true) { indices.list(call.triangleOffset, call.triangleCount) }
        }
    }

    override fun contribute(context: FrameContext) {
        val payload = context.payloadAs<Payload>() ?: return
        payload.releases.forEach { context.destroyAfterFrame(it) }
        if (payload.uploads.isNotEmpty()) upload(context, payload.uploads)
        if (payload.draws.isEmpty()) return

        val targetImage = payload.target
        val hostTarget = context.target
        val color = if (targetImage != null) imported(context, targetImage) else hostTarget?.color ?: return
        val desc = targetImage?.desc ?: hostTarget?.desc ?: return
        val stencilDesc = TextureDesc(
            width = desc.width,
            height = desc.height,
            format = STENCIL_FORMAT,
            usage = TextureUsage.DEPTH_STENCIL,
            debugName = "slate-ui-stencil",
        )

        val resources = context.resources
        val white = resources.whiteTexture
        val alignment = context.device.alignUniformOffset(CONSTANT_BYTES)
        val constants = ByteBuffer.allocate((alignment * payload.draws.size).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        for ((index, draw) in payload.draws.withIndex()) {
            val at = (index * alignment).toInt()
            constants.putFloat(at, payload.width)
            constants.putFloat(at + 4, payload.height)
            for (component in 0 until UNIFORM_FLOATS) {
                constants.putFloat(at + 16 + component * 4, payload.uniforms[draw.uniform * UNIFORM_STRIDE_FLOATS + component])
            }
        }
        val constantSlice = context.uploads.allocate(constants.array(), alignment.toInt())
        val vertexSlice = context.uploads.allocate(payload.vertices, 16)
        val indexSlice = context.uploads.allocate(payload.indices, 4)

        val bindings = Array(payload.draws.size) { index ->
            val draw = payload.draws[index]
            val sampler = resources.sampler(samplerDesc(draw.nearest, draw.repeat))
            val texture = draw.image?.handle ?: white
            ShaderBindings(
                uniformBuffer = constantSlice.buffer,
                uniformOffsetBytes = constantSlice.offsetBytes + index * alignment,
                bindingTable = resources.textureTable(texture, sampler),
            )
        }
        val drawPipelines = Array(payload.draws.size) { index ->
            val draw = payload.draws[index]
            pipeline(context.device, desc.format, draw.mode, draw.blend)
        }
        val sampled = payload.draws.mapNotNull { it.image }
            .filter { it !== targetImage && it.renderTarget && it.importedFrame == context.frameIndex && it.imported.isValid }
            .distinct()
            .map { it.imported }

        var stencil = GraphTexture.INVALID
        context.graph.addPass(
            name = "slate/ui",
            setup = { builder ->
                builder.sideEffect()
                sampled.forEach { builder.read(it, ResourceState.ShaderResource) }
                builder.write(color, ResourceState.RenderTarget)
                stencil = builder.createTexture("slate/ui-stencil", stencilDesc)
                builder.write(stencil, ResourceState.DepthWrite)
            },
        ) { pass ->
            val renderPass = RenderPassDesc(
                colorAttachments = listOf(
                    ColorAttachmentDesc(
                        texture = pass.resolve(color),
                        loadOp = if (targetImage != null) LoadOp.Clear else LoadOp.Load,
                        clearColor = ClearColor.TRANSPARENT,
                    ),
                ),
                depthStencilAttachment = DepthStencilAttachmentDesc(
                    texture = pass.resolve(stencil),
                    depthLoadOp = LoadOp.Clear,
                    stencilLoadOp = LoadOp.Clear,
                    clear = ClearDepthStencil.DEFAULT,
                ),
                width = desc.width,
                height = desc.height,
                debugName = "slate-ui",
            )
            pass.commands.renderPass(renderPass) { encoder ->
                encoder.setViewport(0f, 0f, desc.width.toFloat(), desc.height.toFloat())
                encoder.setVertexBuffer(vertexSlice.buffer, VERTEX_BYTES, vertexSlice.offsetBytes)
                encoder.setIndexBuffer(indexSlice.buffer, IndexFormat.Uint32, indexSlice.offsetBytes)
                for ((index, draw) in payload.draws.withIndex()) {
                    encoder.setPipeline(drawPipelines[index])
                    encoder.setBindings(bindings[index])
                    encoder.drawIndexed(draw.indexCount, firstIndex = draw.firstIndex)
                }
            }
        }
    }

    private fun imported(context: FrameContext, image: Image): GraphTexture {
        if (image.importedFrame == context.frameIndex && image.imported.isValid) return image.imported
        val initial = image.state
        image.state = ResourceState.ShaderResource
        val resource = context.graph.importTexture(
            name = "slate/ui-target",
            handle = image.handle,
            desc = image.desc,
            initialState = initial,
            finalState = ResourceState.ShaderResource,
        )
        image.importedFrame = context.frameIndex
        image.imported = resource
        return resource
    }

    private fun upload(context: FrameContext, uploads: List<Upload>) {
        val states = uploads.map { upload ->
            upload.image.state.also { upload.image.state = ResourceState.ShaderResource }
        }
        context.graph.addPass(name = "slate/ui-upload", setup = { it.sideEffect() }) { pass ->
            pass.commands.copyPass("slate-ui-upload") { encoder ->
                for ((index, upload) in uploads.withIndex()) {
                    val texture = upload.image.handle
                    if (states[index] != ResourceState.CopyDestination) {
                        encoder.barrier(texture, states[index], ResourceState.CopyDestination)
                    }
                    encoder.updateTexture(texture, upload.region, upload.pixels, upload.rowPitch)
                    encoder.barrier(texture, ResourceState.CopyDestination, ResourceState.ShaderResource)
                }
            }
        }
    }

    private fun pipeline(device: RenderDevice, format: TextureFormat, mode: Mode, blend: IntArray): PipelineHandle =
        pipelines.getOrPut(PipelineKey(format, mode, blend.toList())) {
            val (vertex, fragment) = shaders ?: compileShaders(device).also { shaders = it }
            val colorBlend = RenderTargetBlend(
                enabled = true,
                srcColor = factor(blend[0]),
                dstColor = factor(blend[1]),
                srcAlpha = factor(blend[2]),
                dstAlpha = factor(blend[3]),
                writeMask = if (mode == Mode.FILL_STENCIL) ColorWriteMask.NONE else ColorWriteMask.ALL,
            )
            device.createGraphicsPipelineAsync(
                GraphicsPipelineDesc(
                    vertexShader = vertex,
                    fragmentShader = fragment,
                    colorFormats = listOf(format),
                    depthFormat = STENCIL_FORMAT,
                    vertexLayout = VERTEX_LAYOUT,
                    rasterizer = RasterizerState.NO_CULL,
                    depthStencil = stencilState(mode),
                    blend = BlendState(listOf(colorBlend)),
                    debugName = "slate-ui-${mode.name.lowercase()}",
                ),
            ).get()
        }

    private fun compileShaders(device: RenderDevice): Pair<ShaderHandle, ShaderHandle> {
        val loader = KitVectorRenderer::class.java.classLoader
        val vertex = device.loadShader(SHADER, ShaderStage.Vertex, "vertexMain", loader)
        val fragment = device.loadShader(SHADER, ShaderStage.Fragment, "pixelMain", loader)
        return vertex to fragment
    }

    private class IndexWriter {
        private var data = IntArray(1024)
        var count = 0
            private set

        private fun add(a: Int, b: Int, c: Int) {
            if (count + 3 > data.size) data = data.copyOf(data.size * 2)
            data[count] = a
            data[count + 1] = b
            data[count + 2] = c
            count += 3
        }

        fun fan(first: Int, size: Int) {
            for (i in 1 until size - 1) add(first, first + i, first + i + 1)
        }

        fun strip(first: Int, size: Int) {
            for (i in 0 until size - 2) {
                if (i and 1 == 0) add(first + i, first + i + 1, first + i + 2)
                else add(first + i + 1, first + i, first + i + 2)
            }
        }

        fun list(first: Int, size: Int) {
            var i = 0
            while (i + 2 < size) {
                add(first + i, first + i + 1, first + i + 2)
                i += 3
            }
        }

        fun bytes(): ByteArray {
            val buffer = ByteBuffer.allocate(maxOf(count, 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asIntBuffer().put(data, 0, count)
            return buffer.array()
        }
    }

    private companion object {
        val ANCHOR = AnchorId("slate:ui")
        const val SHADER = "slate:ui"
        const val VERTEX_BYTES = 16
        const val CONSTANT_BYTES = 16L + UNIFORM_FLOATS * 4L

        val STENCIL_FORMAT = TextureFormat.D24UnormS8Uint

        val VERTEX_LAYOUT = vertexLayout {
            buffer {
                float2(0, "POSITION")
                float2(1, "TEXCOORD")
            }
        }

        val FILL_STENCIL = DepthStencilState(
            depthTest = false,
            depthWrite = false,
            stencilEnabled = true,
            stencilReadMask = 0xFF,
            stencilWriteMask = 0xFF,
            frontFace = StencilFaceState(StencilOp.Keep, StencilOp.Keep, StencilOp.IncrementWrap, CompareOp.Always),
            backFace = StencilFaceState(StencilOp.Keep, StencilOp.Keep, StencilOp.DecrementWrap, CompareOp.Always),
        )
        val FILL_FRINGE = equalZero(StencilOp.Keep, CompareOp.Equal)
        val FILL_COVER = equalZero(StencilOp.Zero, CompareOp.NotEqual)

        fun equalZero(op: StencilOp, compare: CompareOp): DepthStencilState {
            val face = StencilFaceState(op, op, op, compare)
            return DepthStencilState(
                depthTest = false,
                depthWrite = false,
                stencilEnabled = true,
                stencilReadMask = 0xFF,
                stencilWriteMask = 0xFF,
                frontFace = face,
                backFace = face,
            )
        }

        fun stencilState(mode: Mode) = when (mode) {
            Mode.PLAIN -> DepthStencilState.DISABLED
            Mode.FILL_STENCIL -> FILL_STENCIL
            Mode.FILL_FRINGE -> FILL_FRINGE
            Mode.FILL_COVER -> FILL_COVER
        }

        fun factor(value: Int): BlendFactor = when (value) {
            BLEND_ZERO -> BlendFactor.Zero
            BLEND_ONE -> BlendFactor.One
            BLEND_SRC_COLOR -> BlendFactor.SrcColor
            BLEND_ONE_MINUS_SRC_COLOR -> BlendFactor.OneMinusSrcColor
            BLEND_SRC_ALPHA -> BlendFactor.SrcAlpha
            BLEND_ONE_MINUS_SRC_ALPHA -> BlendFactor.OneMinusSrcAlpha
            BLEND_DST_ALPHA -> BlendFactor.DstAlpha
            BLEND_ONE_MINUS_DST_ALPHA -> BlendFactor.OneMinusDstAlpha
            BLEND_DST_COLOR -> BlendFactor.DstColor
            BLEND_ONE_MINUS_DST_COLOR -> BlendFactor.OneMinusDstColor
            else -> BlendFactor.One
        }

        fun samplerDesc(nearest: Boolean, repeat: Boolean): SamplerDesc = when {
            nearest && repeat -> SamplerDesc.NEAREST_REPEAT
            nearest -> SamplerDesc.NEAREST_CLAMP
            repeat -> SamplerDesc.LINEAR_REPEAT
            else -> SamplerDesc.LINEAR_CLAMP
        }
    }
}
