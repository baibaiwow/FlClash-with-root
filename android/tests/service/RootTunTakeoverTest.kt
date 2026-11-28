package com.follow.clash.service.takeover

import com.follow.clash.common.AccessControlMode
import com.follow.clash.common.TrafficTakeoverMode
import com.follow.clash.service.models.AccessControlProps
import com.follow.clash.service.models.RootTunProps
import com.follow.clash.service.models.RunKind
import com.follow.clash.service.models.VpnOptions
import com.follow.clash.service.models.runKind
import com.google.gson.Gson
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val OWN_PACKAGE = "com.follow.clash"

private fun options(
    ipv6: Boolean = false,
    accessControl: AccessControlProps = AccessControlProps(
        enable = false,
        mode = AccessControlMode.ACCEPT_SELECTED,
        acceptList = emptyList(),
        rejectList = emptyList(),
    ),
    rootTun: RootTunProps? = null,
) = VpnOptions(
    enable = true,
    port = 7890,
    ipv6 = ipv6,
    dnsHijacking = false,
    accessControlProps = accessControl,
    allowBypass = false,
    systemProxy = true,
    bypassDomain = emptyList(),
    stack = "gvisor",
    routeAddress = listOf("0.0.0.0/1", "128.0.0.0/1"),
    takeover = TrafficTakeoverMode.ROOT_TUN,
    rootTun = rootTun,
)

class RunKindTest {
    private val gson = Gson()

    @Test
    fun `options without a takeover from an older Flutter build run as a vpn`() {
        val json = """{"enable":true,"port":7890,"ipv6":false,"dnsHijacking":false,""" +
            """"accessControlProps":{"enable":false,"mode":"acceptSelected","acceptList":[],"rejectList":[]},""" +
            """"allowBypass":false,"systemProxy":true,"bypassDomain":[],"stack":"gvisor","routeAddress":[]}"""

        assertEquals(RunKind.VPN, gson.fromJson(json, VpnOptions::class.java).runKind)
    }

    @Test
    fun `the takeover spelling matches Dart`() {
        val options = gson.fromJson("""{"enable":true,"takeover":"rootTun"}""", VpnOptions::class.java)

        assertEquals(RunKind.ROOT_TUN, options.runKind)
    }

    @Test
    fun `a disabled tun is a proxy run whatever the takeover`() {
        assertEquals(RunKind.PROXY, options().copy(enable = false).runKind)
    }
}

class RootTunStartParamsTest {
    @Test
    fun `defaults route ipv4 strictly and give way to no vpn`() {
        val params = rootTunStartParams(options(), OWN_PACKAGE)

        assertEquals("tun", params["mode"])
        assertEquals(listOf(TunAddresses.IPV4), params["inet4Address"])
        assertEquals(emptyList<String>(), params["inet6Address"])
        assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1"), params["routeAddress"])
        assertEquals(true, params["strictRoute"])
        assertEquals(true, params["overrideAndroidVpn"])
        assertEquals(emptyList<String>(), params["includePackage"])
        assertEquals(emptyList<String>(), params["excludePackage"])
    }

    @Test
    fun `ipv6 adds the ipv6 address`() {
        val params = rootTunStartParams(options(ipv6 = true), OWN_PACKAGE)

        assertEquals(listOf(TunAddresses.IPV6), params["inet6Address"])
    }

    @Test
    fun `an accept list becomes the included packages without this app`() {
        val params = rootTunStartParams(
            options(
                accessControl = AccessControlProps(
                    enable = true,
                    mode = AccessControlMode.ACCEPT_SELECTED,
                    acceptList = listOf("a.b", OWN_PACKAGE),
                    rejectList = listOf("c.d"),
                ),
            ),
            OWN_PACKAGE,
        )

        assertEquals(listOf("a.b"), params["includePackage"])
        assertEquals(emptyList<String>(), params["excludePackage"])
    }

    @Test
    fun `an empty accept list includes only this app, which is excluded, so nothing is taken`() {
        val params = rootTunStartParams(
            options(
                accessControl = AccessControlProps(
                    enable = true,
                    mode = AccessControlMode.ACCEPT_SELECTED,
                    acceptList = emptyList(),
                    rejectList = emptyList(),
                ),
            ),
            OWN_PACKAGE,
        )

        assertEquals(listOf(OWN_PACKAGE), params["includePackage"])
    }

    @Test
    fun `a reject list becomes the excluded packages`() {
        val params = rootTunStartParams(
            options(
                accessControl = AccessControlProps(
                    enable = true,
                    mode = AccessControlMode.REJECT_SELECTED,
                    acceptList = listOf("a.b"),
                    rejectList = listOf("c.d", OWN_PACKAGE),
                ),
                rootTun = RootTunProps(strictRoute = false, overrideAndroidVpn = false),
            ),
            OWN_PACKAGE,
        )

        assertEquals(emptyList<String>(), params["includePackage"])
        assertEquals(listOf("c.d"), params["excludePackage"])
        assertEquals(false, params["strictRoute"])
        assertEquals(false, params["overrideAndroidVpn"])
    }
}

class AddrPortTest {
    @Test
    fun `formats addresses the way Go's netip parses them`() {
        assertEquals("10.0.0.1:80", InetSocketAddress(InetAddress.getByName("10.0.0.1"), 80).toAddrPort())
        val v6 = InetSocketAddress(InetAddress.getByName("fe80::1%1"), 443).toAddrPort()
        assertTrue(v6, v6.startsWith("[fe80:") && v6.endsWith("]:443") && '%' !in v6)
    }
}
