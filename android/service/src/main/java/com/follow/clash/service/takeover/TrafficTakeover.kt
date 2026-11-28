package com.follow.clash.service.takeover

import android.content.pm.PackageManager
import com.follow.clash.common.GlobalState
import com.follow.clash.core.Core
import com.follow.clash.service.models.VpnOptions
import com.follow.clash.service.models.tunOptions
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

internal interface TrafficTakeover {
    fun establish(options: VpnOptions, onLost: () -> Unit): TakeoverSession
}

internal interface TakeoverSession : AutoCloseable {
    /** Handed to the Core, which owns it from then on. */
    val fd: Int
    val address: String
    val dns: String

    fun protect(fd: Int): Boolean

    fun resolveUid(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): Int

    override fun close()
}

internal object TunAddresses {
    // mihomo's TUN default: benchmarking space no LAN uses, below its fake-ip pool.
    const val IPV4 = "198.18.0.1/30"
    const val IPV6 = "fdfe:dcba:9876::1/126"
    const val DNS = "198.18.0.2"
    const val DNS6 = "fdfe:dcba:9876::2"
    const val ANY = "0.0.0.0"
    const val ANY6 = "::"

    fun address(ipv6: Boolean): String = if (ipv6) "$IPV4,$IPV6" else IPV4
}

internal class PackageNames(private val packageManager: PackageManager) {
    private val byUid = ConcurrentHashMap<Int, String>()

    fun resolve(uid: Int): String {
        byUid[uid]?.let { return it }
        val packageName = packageManager
            .getPackagesForUid(uid)
            ?.firstOrNull()
            ?.takeIf { it.isNotEmpty() }
            .orEmpty()
        return byUid.putIfAbsent(uid, packageName) ?: packageName
    }
}

internal class TakeoverRunner(
    private val takeover: TrafficTakeover,
    private val packageNames: PackageNames,
) {
    private val lock = Any()
    private var session: TakeoverSession? = null
    private var tunRunning = false

    fun start(options: VpnOptions, onLost: () -> Unit) {
        stop()
        val next = takeover.establish(options, onLost)
        synchronized(lock) {
            session = next
            tunRunning = true
            try {
                // Routes left pointing at a TUN nothing reads would black-hole every connection.
                check(
                    Core.startTun(
                        fd = next.fd,
                        protect = next::protect,
                        resolveUid = next::resolveUid,
                        resolvePackage = packageNames::resolve,
                        stack = options.stack,
                        address = next.address,
                        dns = next.dns,
                        options = options.tunOptions,
                    ),
                ) { "Core rejected the tun file descriptor" }
            } catch (error: Exception) {
                stopLocked()
                throw error
            }
        }
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        if (tunRunning) {
            Core.stopTun()
            tunRunning = false
        }
        val current = session ?: return
        session = null
        runCatching { current.close() }.onFailure { error ->
            GlobalState.log("Unable to release the traffic takeover: $error")
        }
    }
}
