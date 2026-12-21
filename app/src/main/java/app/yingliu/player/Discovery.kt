package app.yingliu.player

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LanDevice(val name: String, val address: String)

data class LanState(
    val devices: List<LanDevice> = emptyList(),
    val searching: Boolean = true,
    val error: String? = null,
)

internal fun lanDevice(name: String, port: Int, addresses: List<InetAddress>): LanDevice? {
    if (port !in 1..65535) return null
    val host =
        addresses
            .filterNot {
                it.isAnyLocalAddress ||
                    it.isLoopbackAddress ||
                    it.isMulticastAddress ||
                    (it is Inet6Address && it.isLinkLocalAddress && it.scopeId == 0)
            }
            .minByOrNull {
                when {
                    it is Inet4Address -> 0
                    !it.isLinkLocalAddress -> 1
                    else -> 2
                }
            }
            ?.hostAddress ?: return null
    val label =
        name
            .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
            .trim()
    return LanDevice(label.ifBlank { host }, smbEndpoint(host, port))
}

// Aliases for one endpoint can arrive in a different order on each scan.
internal fun Collection<LanDevice>.uniqueDevices() =
    sortedWith(compareBy<LanDevice> { it.name.lowercase() }.thenBy { it.address }).distinctBy {
        it.address
    }

private const val SMB_SERVICE = "_smb._tcp."
private const val DISCOVERY_MS = 10_000L

private data class Announcement(val info: NsdServiceInfo, val found: Boolean) {
    // The same service can appear on multiple networks, then disappear on just one.
    val key = info.serviceName to if (Build.VERSION.SDK_INT >= 33) info.network else null
}

private fun NsdManager.announcements() = callbackFlow {
    val listener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit

            override fun onDiscoveryStopped(type: String) {
                close()
            }

            override fun onStartDiscoveryFailed(type: String, code: Int) {
                close(IllegalStateException("NSD start failed: $code"))
            }

            override fun onStopDiscoveryFailed(type: String, code: Int) {
                close()
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                trySend(Announcement(info, true))
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                trySend(Announcement(info, false))
            }
        }
    discoverServices(SMB_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose { runCatching { stopServiceDiscovery(listener) } }
}

@RequiresApi(34)
private fun NsdManager.updates(info: NsdServiceInfo, executor: Executor) =
    callbackFlow<LanDevice?> {
        val listener =
            object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(current: NsdServiceInfo) {
                    trySend(lanDevice(info.serviceName, current.port, current.hostAddresses))
                }

                override fun onServiceLost() {
                    trySend(null)
                }

                override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                    close(IllegalStateException("NSD resolution failed: $code"))
                }

                override fun onServiceInfoCallbackUnregistered() {
                    close()
                }
            }
        registerServiceInfoCallback(info, executor, listener)
        awaitClose { runCatching { unregisterServiceInfoCallback(listener) } }
    }

// Older Android allows only one outstanding resolution, even across a quick refresh.
@Suppress("DEPRECATION")
private suspend fun NsdManager.resolveLegacy(info: NsdServiceInfo): LanDevice? {
    repeat(5) { attempt ->
        val result = CompletableDeferred<Pair<NsdServiceInfo?, Int>>()
        resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onServiceResolved(current: NsdServiceInfo) {
                    result.complete(current to 0)
                }

                override fun onResolveFailed(current: NsdServiceInfo, code: Int) {
                    result.complete(null to code)
                }
            },
        )
        val (current, error) = result.await()
        if (current != null)
            return lanDevice(info.serviceName, current.port, listOfNotNull(current.host))
        if (error != NsdManager.FAILURE_ALREADY_ACTIVE || attempt == 4)
            throw IllegalStateException("NSD resolution failed: $error")
        delay(250)
    }
    return null
}

internal suspend fun discoverSmb(context: Context, report: (LanState) -> Unit) {
    report(LanState())
    val manager = context.getSystemService(NsdManager::class.java)
    if (manager == null) {
        report(LanState(searching = false, error = "系统不支持局域网发现"))
        return
    }
    val devices = mutableMapOf<Pair<String, Network?>, LanDevice>()
    fun visible() = devices.values.uniqueDevices()
    var failed = false
    // A short multicast lock keeps Wi-Fi mDNS replies available on older Android.
    val lock =
        if (Build.VERSION.SDK_INT < 34)
            runCatching {
                    context.applicationContext
                        .getSystemService(WifiManager::class.java)
                        ?.createMulticastLock("yingliu:smb")
                        ?.apply { acquire() }
                }
                .getOrNull()
        else null
    try {
        withTimeoutOrNull(DISCOVERY_MS) {
            val jobs = mutableMapOf<Pair<String, Network?>, Job>()
            val legacy = Mutex()
            manager.announcements().collect { event ->
                val key = event.key
                val info = event.info
                if (!event.found) {
                    jobs.remove(key)?.cancel()
                    if (devices.remove(key) != null) report(LanState(visible()))
                } else if (key !in jobs) {
                    jobs[key] = launch {
                        fun update(device: LanDevice?) {
                            if (device == null) devices.remove(key) else devices[key] = device
                            report(LanState(visible()))
                        }
                        try {
                            if (Build.VERSION.SDK_INT >= 34) {
                                manager.updates(info, context.mainExecutor).collect { update(it) }
                            } else {
                                legacy.withLock {
                                    val device =
                                        withTimeoutOrNull(3_000) { manager.resolveLegacy(info) }
                                    if (device == null) failed = true
                                    update(device)
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: RuntimeException) {
                            failed = true
                        }
                    }
                }
            }
            jobs.values.forEach { it.cancel() }
        }
        val error = if (failed && devices.isEmpty()) "无法获取设备地址，请重新扫描" else null
        report(LanState(visible(), searching = false, error = error))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        report(LanState(visible(), searching = false, error = "无法扫描，请检查网络或局域网权限"))
    } finally {
        if (lock != null) runCatching { lock.release() }
    }
}
