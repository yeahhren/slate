package yt.ren.slate.kit

import gg.sona.kit.Kit
import yt.ren.slate.ui.backend.UIBackend
import yt.ren.slate.ui.backend.UIBackendProvider

class KitUIBackendProvider : UIBackendProvider {
    override fun name() = "kit"

    override fun priority() = 100

    override fun available() = Kit.isAvailable

    override fun create(): UIBackend = KitUIBackend()
}
