package sushi.hardcore.droidfs.vlc

import android.content.Context
import android.net.wifi.WifiManager
import org.videolan.libvlc.RendererDiscoverer
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.ILibVLC

/**
 * Finds cast devices (Chromecast, Android TV) on the local network using LibVLC's
 * renderer discoverers. Events are delivered on the main thread.
 */
class VlcRendererDiscovery(
    context: Context,
    private val libVlc: ILibVLC,
    private val onRenderersChanged: (List<RendererItem>) -> Unit,
) : RendererDiscoverer.EventListener {
    private val discoverers = ArrayList<RendererDiscoverer>()
    private val renderers = ArrayList<RendererItem>()
    // Without this lock, most phones drop the multicast mDNS replies of cast devices
    private val multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createMulticastLock("DroidFS:CastDiscovery")
        .apply { setReferenceCounted(false) }

    /**
     * @return false if LibVLC has no usable renderer discovery module
     */
    fun start(): Boolean {
        if (discoverers.isNotEmpty()) {
            return true
        }
        multicastLock.acquire()
        for (description in RendererDiscoverer.list(libVlc) ?: emptyArray()) {
            val discoverer = RendererDiscoverer(libVlc, description.name)
            discoverer.setEventListener(this)
            if (discoverer.start()) {
                discoverers.add(discoverer)
            } else {
                discoverer.setEventListener(null)
                discoverer.release()
            }
        }
        if (discoverers.isEmpty()) {
            multicastLock.release()
            return false
        }
        return true
    }

    /**
     * Stops and releases the discoverers. Renderers already passed to a MediaPlayer
     * stay valid because the player holds its own reference.
     */
    fun stop() {
        for (discoverer in discoverers) {
            // RendererDiscoverer.stop() also releases the discoverer
            discoverer.stop()
        }
        discoverers.clear()
        renderers.clear()
        if (multicastLock.isHeld) {
            multicastLock.release()
        }
    }

    override fun onEvent(event: RendererDiscoverer.Event?) {
        if (event == null) {
            return
        }
        val item = event.item ?: return
        when (event.type) {
            RendererDiscoverer.Event.ItemAdded -> renderers.add(item)
            RendererDiscoverer.Event.ItemDeleted -> renderers.remove(item)
            else -> return
        }
        onRenderersChanged(renderers.toList())
    }
}
