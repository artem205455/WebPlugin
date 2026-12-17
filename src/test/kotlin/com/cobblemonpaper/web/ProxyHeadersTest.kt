package com.cobblemonpaper.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyHeadersTest {
    @Test
    fun parsesHostHeadersWithPortsAndIpv6() {
        assertEquals("panel.example.com" to null, ProxyHeaders.parseHostHeader("Panel.Example.com"))
        assertEquals("panel.example.com" to 8080, ProxyHeaders.parseHostHeader("panel.example.com:8080"))
        assertEquals("::1" to 8080, ProxyHeaders.parseHostHeader("[::1]:8080"))
        assertEquals("::1" to null, ProxyHeaders.parseHostHeader("[::1]"))
        assertNull(ProxyHeaders.parseHostHeader("panel.example.com:99999"))
        assertNull(ProxyHeaders.parseHostHeader("bad host"))
        assertNull(ProxyHeaders.parseHostHeader(""))
    }

    @Test
    fun splitsForwardedListsKeepingQuotes() {
        val parts = ProxyHeaders.splitHeaderList("for=1.2.3.4, for=\"[2001:db8::1]:443\";proto=https, for=5.6.7.8")
        assertEquals(3, parts.size)
        assertTrue(parts[1].contains("2001:db8::1"))
        assertEquals("for=5.6.7.8", parts[2].trim())
    }

    @Test
    fun validatesIpLiteralsAndHosts() {
        assertTrue(ProxyHeaders.isIpLiteral("127.0.0.1"))
        assertTrue(ProxyHeaders.isIpLiteral("::1"))
        assertTrue(ProxyHeaders.isIpLiteral("2001:db8::1"))
        assertFalse(ProxyHeaders.isIpLiteral("panel.example.com"))
        assertFalse(ProxyHeaders.isIpLiteral("999.1.1.1"))
        assertTrue(ProxyHeaders.hostBelongsTo("Panel.Example.com.", listOf("panel.example.com")))
        assertFalse(ProxyHeaders.hostBelongsTo("evil.example.com", listOf("panel.example.com")))
    }

    @Test
    fun defaultPortsFollowScheme() {
        assertEquals(80, ProxyHeaders.defaultPort("http"))
        assertEquals(443, ProxyHeaders.defaultPort("https"))
    }
}
