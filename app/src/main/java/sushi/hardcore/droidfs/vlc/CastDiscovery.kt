package sushi.hardcore.droidfs.vlc

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress

data class CastDevice(val id: String, val name: String, val host: String, val port: Int)

/**
 * Finds cast devices (Chromecast, Android TV) on the local network with Android's
 * own service discovery. Must be used from the main thread, where [onDevicesChanged]
 * is also called.
 */
class CastDiscovery(context: Context) {
    /** Called with the current list each time a device appears, changes or disappears. */
    var onDevicesChanged: ((List<CastDevice>) -> Unit)? = null
    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val devices = LinkedHashMap<String, CastDevice>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val resolveAttempts = HashMap<String, Int>()
    private var resolving = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    // incremented on each start and stop, to ignore the callbacks of a previous search
    private var session = 0

    /**
     * @return false if the search could not be started
     */
    fun start(): Boolean {
        if (discoveryListener != null) {
            return true
        }
        val manager = nsdManager ?: return false
        val startedSession = ++session
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                serviceInfo ?: return
                runInSession(startedSession) {
                    resolveAttempts.remove(serviceInfo.serviceName)
                    resolveQueue.addLast(serviceInfo)
                    resolveNext()
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                serviceInfo ?: return
                runInSession(startedSession) {
                    if (devices.remove(serviceInfo.serviceName) != null) {
                        notifyDevicesChanged()
                    }
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                runInSession(startedSession) {
                    discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: RuntimeException) {
            return false
        }
        discoveryListener = listener
        return true
    }

    fun stop() {
        session++
        discoveryListener?.let {
            try {
                nsdManager?.stopServiceDiscovery(it)
            } catch (e: RuntimeException) {
                // the search was never registered or is already stopped
            }
        }
        discoveryListener = null
        devices.clear()
        resolveQueue.clear()
        resolveAttempts.clear()
        resolving = false
    }

    fun currentDevices(): List<CastDevice> = devices.values.toList()

    private fun runInSession(expectedSession: Int, block: () -> Unit) {
        mainHandler.post {
            if (expectedSession == session) {
                block()
            }
        }
    }

    private fun notifyDevicesChanged() {
        onDevicesChanged?.invoke(currentDevices())
    }

    /**
     * Finding a service only gives its name: its address, port and attributes come from
     * resolving it. Older Android versions can only resolve one service at a time.
     */
    private fun resolveNext() {
        if (resolving) {
            return
        }
        val manager = nsdManager ?: return
        val serviceInfo = resolveQueue.removeFirstOrNull() ?: return
        val resolveSession = session
        resolving = true
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(resolved: NsdServiceInfo?) {
                runInSession(resolveSession) {
                    resolving = false
                    resolved?.let { addDevice(it) }
                    resolveNext()
                }
            }

            override fun onResolveFailed(failed: NsdServiceInfo?, errorCode: Int) {
                runInSession(resolveSession) {
                    resolving = false
                    val attempts = (resolveAttempts[serviceInfo.serviceName] ?: 0) + 1
                    resolveAttempts[serviceInfo.serviceName] = attempts
                    if (attempts < MAX_RESOLVE_ATTEMPTS) {
                        mainHandler.postDelayed({
                            if (resolveSession == session) {
                                resolveQueue.addLast(serviceInfo)
                                resolveNext()
                            }
                        }, RESOLVE_RETRY_DELAY_MS)
                    }
                    resolveNext()
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(serviceInfo, listener)
        } catch (e: RuntimeException) {
            resolving = false
        }
    }

    private fun addDevice(serviceInfo: NsdServiceInfo) {
        val id = serviceInfo.serviceName ?: return
        val host = hostOf(serviceInfo) ?: return
        // "fn" is the name the owner gave to the device
        val friendlyName = serviceInfo.attributes["fn"]
            ?.let { String(it, Charsets.UTF_8) }
            ?.takeIf { it.isNotBlank() }
        val device = CastDevice(id, friendlyName ?: id, host, serviceInfo.port)
        if (devices.put(id, device) != device) {
            notifyDevicesChanged()
        }
    }

    private fun hostOf(serviceInfo: NsdServiceInfo): String? {
        val addresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(serviceInfo.host)
        }
        // LibVLC's cast output is given a bare address, which rules out link-local IPv6
        val address = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
        return address?.hostAddress
    }

    companion object {
        private const val SERVICE_TYPE = "_googlecast._tcp"
        private const val MAX_RESOLVE_ATTEMPTS = 3
        private const val RESOLVE_RETRY_DELAY_MS = 1000L
    }
}
