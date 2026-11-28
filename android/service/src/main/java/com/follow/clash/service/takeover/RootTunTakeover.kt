package com.follow.clash.service.takeover

import android.content.Context
import com.follow.clash.common.AccessControlMode
import com.follow.clash.service.models.VpnOptions
import com.follow.clash.service.models.rootTunProps
import com.follow.clash.service.models.tunMtu
import java.net.Inet6Address
import java.net.InetSocketAddress

internal class RootTunTakeover(private val context: Context) : TrafficTakeover {
    override fun establish(options: VpnOptions, onLost: () -> Unit): TakeoverSession {
        val helper = RootTunHelper.launch(context, onLost)
        val fd = try {
            helper.start(rootTunStartParams(options, context.packageName))
        } catch (error: Exception) {
            helper.close()
            throw error
        }
        return Session(helper, fd, TunAddresses.address(options.ipv6))
    }

    private class Session(
        private val helper: RootTunHelper,
        override val fd: Int,
        override val address: String,
    ) : TakeoverSession {
        // System DNS still goes to the network's own servers, so every port 53 is hijacked.
        override val dns: String = TunAddresses.ANY

        // The helper excludes this app's uid from the routes, so no socket needs marking.
        override fun protect(fd: Int): Boolean = true

        override fun resolveUid(
            protocol: Int,
            source: InetSocketAddress,
            target: InetSocketAddress,
        ): Int {
            val network = when (protocol) {
                IPPROTO_TCP -> "tcp"
                IPPROTO_UDP -> "udp"
                else -> return -1
            }
            return helper.resolveUid(network, source.toAddrPort())
        }

        override fun close() = helper.close()
    }

    private companion object {
        const val IPPROTO_TCP = 6
        const val IPPROTO_UDP = 17
    }
}

internal fun InetSocketAddress.toAddrPort(): String {
    val host = address.hostAddress.orEmpty().substringBefore('%')
    return if (address is Inet6Address) "[$host]:$port" else "$host:$port"
}

/** The start parameters of core/roottun's StartParams; the keys are a cross-language contract. */
internal fun rootTunStartParams(options: VpnOptions, ownPackage: String): Map<String, Any?> {
    val accessControl = options.accessControlProps.takeIf { it.enable }
    val props = options.rootTunProps
    return mapOf(
        "mode" to "tun",
        "mtu" to options.tunMtu,
        "inet4Address" to listOf(TunAddresses.IPV4),
        "inet6Address" to if (options.ipv6) listOf(TunAddresses.IPV6) else emptyList(),
        "routeAddress" to options.routeAddress,
        "routeExcludeAddress" to emptyList<String>(),
        "strictRoute" to props.strictRoute,
        "includePackage" to when (accessControl?.mode) {
            // An empty include list means every app to sing-tun; this app alone is excluded anyway.
            AccessControlMode.ACCEPT_SELECTED -> (accessControl.acceptList - ownPackage).ifEmpty { listOf(ownPackage) }
            else -> emptyList()
        },
        "excludePackage" to when (accessControl?.mode) {
            AccessControlMode.REJECT_SELECTED -> accessControl.rejectList - ownPackage
            else -> emptyList()
        },
        "overrideAndroidVpn" to props.overrideAndroidVpn,
    )
}
