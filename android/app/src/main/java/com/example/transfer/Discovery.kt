package com.example.transfer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Finds the paired PC on the local network (it announces itself with mDNS) after its IP changed. */
class Discovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /** Returns host and port of the PC whose certificate fingerprint starts with [fpPrefix]. */
    suspend fun find(fpPrefix: String): Pair<String, Int>? = withTimeoutOrNull(6_000) {
        suspendCancellableCoroutine<Pair<String, Int>?> { cont ->
            val finished = AtomicBoolean(false)
            var listener: NsdManager.DiscoveryListener? = null

            fun finish(result: Pair<String, Int>?) {
                if (!finished.compareAndSet(false, true)) return
                runCatching { listener?.let { nsd.stopServiceDiscovery(it) } }
                if (cont.isActive) cont.resume(result)
            }

            val resolver = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val fp = info.attributes["fp"]?.let { String(it) } ?: return
                    val addr = info.host as? Inet4Address ?: return
                    if (fp.equals(fpPrefix, ignoreCase = true)) {
                        addr.hostAddress?.let { finish(it to info.port) }
                    }
                }
            }

            listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    runCatching { nsd.resolveService(info, resolver) }
                }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finish(null)
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }

            runCatching {
                nsd.discoverServices("_transferpc._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure { finish(null) }
            cont.invokeOnCancellation { finish(null) }
        }
    }
}
