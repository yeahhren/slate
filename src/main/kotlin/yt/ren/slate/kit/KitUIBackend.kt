package yt.ren.slate.kit

import yt.ren.slate.render.DrawBackend
import yt.ren.slate.ui.backend.RecordingRenderer
import yt.ren.slate.ui.backend.RenderTarget
import yt.ren.slate.ui.backend.UIBackend
import yt.ren.slate.ui.vector.VectorContext

class KitUIBackend : UIBackend {
    private class Target(val image: Int, val width: Int, val height: Int) : RenderTarget {
        override fun image() = image

        override fun width() = width

        override fun height() = height
    }

    private var renderer: KitVectorRenderer? = null

    override fun name() = "Kit"

    override fun createVector(flags: Int): VectorContext? {
        val created = KitVectorRenderer(flags)
        return VectorContext.create(created)?.also { renderer = created }
    }

    override fun createTarget(vector: VectorContext, width: Int, height: Int): RenderTarget? {
        val image = vector.createRgbaImage(
            width,
            height,
            RecordingRenderer.IMAGE_PREMULTIPLIED or RecordingRenderer.IMAGE_RENDER_TARGET,
            null,
        )
        return if (image == 0) null else Target(image, width, height)
    }

    override fun destroyTarget(target: RenderTarget) {
        renderer?.deleteTexture(target.image())
    }

    override fun beginTarget(target: RenderTarget) {
        renderer?.target = target.image()
    }

    override fun endTarget(target: RenderTarget) {
        renderer?.target = 0
    }

    override fun pushState() = Unit

    override fun popState() = Unit

    override fun createDrawBackend(): DrawBackend = KitDrawBackend()
}
