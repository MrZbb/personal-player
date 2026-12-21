package app.yingliu.player

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class DiscoveryTest {
    private val ipv4 = InetAddress.getByName("192.168.1.20")
    private val ipv6 = InetAddress.getByName("fd00::20")

    @Test
    fun prefersIpv4AndKeepsServicePortAndName() {
        val device = lanDevice(" 客厅 NAS ", 1445, listOf(ipv6, ipv4))!!
        assertEquals("客厅 NAS", device.name)
        assertEquals("192.168.1.20:1445", device.address)
        val source = sourceFromInput(null, device.name, device.address, "Media/电影", "", "")
        assertEquals(1445, source.port)
        assertEquals("Media", source.share)
        assertEquals("电影", source.root)
        assertEquals(device.address, source.endpoint())
        assertEquals("192.168.1.20", lanDevice("NAS", 445, listOf(ipv4, ipv6))?.address)
    }

    @Test
    fun ipv6IncludingScopedAddressesRoundTripsThroughTheForm() {
        val local = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::a").address, 7)
        for (ip in listOf(ipv6, local)) {
            val device = lanDevice("NAS", 2445, listOf(ip))!!
            val source = sourceFromInput(null, device.name, device.address, "Media", "", "")
            assertEquals(ip.hostAddress, source.host)
            assertEquals(2445, source.port)
            assertEquals(device.address, source.endpoint())
        }
        assertEquals(
            lanDevice("NAS", 445, listOf(ipv6)),
            lanDevice("NAS", 445, listOf(local, ipv6)),
        )
    }

    @Test
    fun invalidOrUnusableAnnouncementsAreSkipped() {
        for (port in listOf(-1, 0, 65536)) assertNull(lanDevice("NAS", port, listOf(ipv4)))
        val unusable =
            listOf("0.0.0.0", "::", "127.0.0.1", "::1", "fe80::1", "224.0.0.251").map {
                InetAddress.getByName(it)
            }
        assertNull(lanDevice("NAS", 445, unusable))
        assertNull(lanDevice("NAS", 445, emptyList()))
        assertEquals("192.168.1.20", lanDevice(" \n\u202e", 445, unusable + ipv4)?.name)
    }

    @Test
    fun aliasesCollapseWithoutLosingOtherPortsOrSameNameServers() {
        val nas = LanDevice("NAS", "192.168.1.20")
        val alias = nas.copy(name = "Storage")
        val other = nas.copy(address = "192.168.1.21")
        val secondPort = nas.copy(address = "192.168.1.20:1445")
        val group = listOf(alias, other, nas, secondPort, nas)
        assertEquals(listOf(nas, secondPort, other), group.uniqueDevices())
        assertEquals(group.uniqueDevices(), group.reversed().uniqueDevices())
        assertEquals(listOf(alias), listOf(alias).uniqueDevices())
    }
}
