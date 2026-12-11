package sushi.hardcore.droidfs.vlc

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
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
) : RendererDiscoverer.EventListener {
    /** Called with the current list each time a device appears or disappears. */
    var onRenderersChanged: ((List<RendererItem>) -> Unit)? = null
    private val discoverers = ArrayList<RendererDiscoverer>()
    private val renderers = ArrayList<RendererItem>()
    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var systemDiscovery: NsdManager.DiscoveryListener? = null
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
        startSystemDiscovery()
        return true
    }

    fun currentRenderers(): List<RendererItem> = renderers.toList()

    /**
     * LibVLC's own mDNS queries may leave on another interface than Wi-Fi (mobile data
     * for instance), in which case it only learns about cast devices when something else
     * makes them announce themselves, which can take minutes. A system service discovery
     * makes Android query the local network, and LibVLC hears the multicast answers.
     * Its results are not used directly.
     */
    private fun startSystemDiscovery() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
        }
        try {
            manager.discoverServices(CAST_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            systemDiscovery = listener
        } catch (e: RuntimeException) {
            // best effort: LibVLC's discovery keeps running without it
        }
    }

    private fun stopSystemDiscovery() {
        val listener = systemDiscovery ?: return
        systemDiscovery = null
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (e: RuntimeException) {
            // the discovery was never registered or is already stopped
        }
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
        stopSystemDiscovery()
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
        onRenderersChanged?.invoke(renderers.toList())
    }

    companion object {
        private const val CAST_SERVICE_TYPE = "_googlecast._tcp"
    }
}
