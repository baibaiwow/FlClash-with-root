package com.follow.clash.service.takeover

import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.os.Build
import androidx.core.content.getSystemService
import com.follow.clash.common.AccessControlMode
import com.follow.clash.common.GlobalState
import com.follow.clash.common.R as CommonR
import com.follow.clash.service.models.CIDR
import com.follow.clash.service.models.VpnOptions
import com.follow.clash.service.models.getIpv4RouteAddress
import com.follow.clash.service.models.getIpv6RouteAddress
import com.follow.clash.service.models.toCIDR
import com.follow.clash.service.models.tunMtu
import java.net.InetSocketAddress
import android.net.VpnService as SystemVpnService

internal class VpnServiceTakeover(private val service: SystemVpnService) : TrafficTakeover {
    private val connectivity by lazy {
        service.getSystemService<ConnectivityManager>()
    }

    override fun establish(options: VpnOptions, onLost: () -> Unit): TakeoverSession {
        val fd = with(service.Builder()) {
            addAddressAndRoutes(options)
            addDnsServers(options)
            setMtu(options.tunMtu)
            configureAccessControl(options)
            setSession(service.getString(CommonR.string.app_name))
            setBlocking(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setMetered(false)
            }
            if (options.allowBypass) {
                allowBypass()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && options.systemProxy) {
                GlobalState.log("Enable VPN HTTP proxy")
                setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        LOCAL_HOST,
                        options.port,
                        options.bypassDomain,
                    ),
                )
            }
            establish()?.detachFd()
                ?: error("VPN establishment was rejected by the system")
        }
        return Session(
            fd = fd,
            address = TunAddresses.address(options.ipv6),
            dns = tunDns(options),
        )
    }

    private inner class Session(
        override val fd: Int,
        override val address: String,
        override val dns: String,
    ) : TakeoverSession {
        override fun protect(fd: Int): Boolean = service.protect(fd)

        override fun resolveUid(
            protocol: Int,
            source: InetSocketAddress,
            target: InetSocketAddress,
        ): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return -1
            }
            return connectivity?.getConnectionOwnerUid(protocol, source, target) ?: -1
        }

        // The interface lives as long as the descriptor, which the Core closes on stopTun.
        override fun close() {}
    }

    private fun tunDns(options: VpnOptions): String {
        if (options.dnsHijacking) {
            return TunAddresses.ANY
        }
        return if (options.ipv6) "${TunAddresses.DNS},${TunAddresses.DNS6}" else TunAddresses.DNS
    }

    private fun SystemVpnService.Builder.addAddressAndRoutes(options: VpnOptions) {
        val ipv4Address = TunAddresses.IPV4.toCIDR()
        addAddress(ipv4Address.address, ipv4Address.prefixLength)
        addRoutes(
            routes = options::getIpv4RouteAddress,
            fallbackAddress = TunAddresses.ANY,
            routeAll = options.routeAddress.isEmpty(),
        )

        if (options.ipv6) {
            try {
                val ipv6Address = TunAddresses.IPV6.toCIDR()
                addAddress(ipv6Address.address, ipv6Address.prefixLength)
            } catch (_: Exception) {
                GlobalState.log("IPv6 VPN address is not supported")
            }
            addRoutes(
                routes = options::getIpv6RouteAddress,
                fallbackAddress = TunAddresses.ANY6,
                routeAll = options.routeAddress.isEmpty(),
            )
        }
    }

    // Flutter lists every family it routes, so a family missing from a
    // non-empty list is one whose routes were all excluded.
    private fun SystemVpnService.Builder.addRoutes(
        routes: () -> List<CIDR>,
        fallbackAddress: String,
        routeAll: Boolean,
    ) {
        val routeList = runCatching(routes).getOrNull()
        if (routeAll || routeList == null) {
            addRoute(fallbackAddress, 0)
            return
        }
        try {
            routeList.forEach { route ->
                addRoute(route.address, route.prefixLength)
            }
        } catch (_: Exception) {
            addRoute(fallbackAddress, 0)
        }
    }

    private fun SystemVpnService.Builder.addDnsServers(options: VpnOptions) {
        addDnsServer(TunAddresses.DNS)
        if (options.ipv6) {
            addDnsServer(TunAddresses.DNS6)
        }
    }

    private fun SystemVpnService.Builder.configureAccessControl(options: VpnOptions) {
        val accessControl = options.accessControlProps
        if (!accessControl.enable) return
        when (accessControl.mode) {
            AccessControlMode.ACCEPT_SELECTED -> {
                (accessControl.acceptList + service.packageName).forEach { name ->
                    addApplication(name, ::addAllowedApplication)
                }
            }

            AccessControlMode.REJECT_SELECTED -> {
                (accessControl.rejectList - service.packageName).forEach { name ->
                    addApplication(name, ::addDisallowedApplication)
                }
            }
        }
    }

    // A selected package that was uninstalled since must not veto the whole tunnel.
    private fun addApplication(name: String, add: (String) -> SystemVpnService.Builder) {
        try {
            add(name)
        } catch (_: PackageManager.NameNotFoundException) {
            GlobalState.log("Access control skipped an uninstalled package: $name")
        }
    }

    private companion object {
        const val LOCAL_HOST = "127.0.0.1"
    }
}
