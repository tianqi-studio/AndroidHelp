package com.androidhelp

import com.androidhelp.connection.EndpointException
import com.androidhelp.connection.ServerEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServerEndpointTest {

    @Test
    fun hostPort_completesToWssDefaultPath() {
        val ep = ServerEndpoint.normalize("example.com:8443", allowInsecureWs = false)
        assertEquals("wss://example.com:8443/ws", ep.wsUrl)
        assertEquals("wss", ep.scheme)
        assertEquals("example.com", ep.host)
        assertEquals(8443, ep.port)
        assertEquals("/ws", ep.path)
        assertFalse(ep.isInsecure)
    }

    @Test
    fun hostOnly_completesToWssAndDefaultPortOmitted() {
        val ep = ServerEndpoint.normalize("example.com", allowInsecureWs = false)
        assertEquals("wss://example.com/ws", ep.wsUrl)
        assertEquals(443, ep.port)
    }

    @Test
    fun fullWssUrl_keepsPathAndQuery() {
        val ep = ServerEndpoint.normalize("wss://example.com:9443/custom/ws?token=abc&x=1", allowInsecureWs = false)
        assertEquals("wss://example.com:9443/custom/ws?token=abc&x=1", ep.wsUrl)
        assertEquals("/custom/ws", ep.path)
        assertEquals(9443, ep.port)
    }

    @Test
    fun rootPath_isReplacedWithDefaultPath() {
        val ep = ServerEndpoint.normalize("wss://example.com/", allowInsecureWs = false)
        assertEquals("wss://example.com/ws", ep.wsUrl)
    }

    @Test
    fun wsUrl_isRejectedByDefault() {
        try {
            ServerEndpoint.normalize("ws://192.168.1.10:8765/ws", allowInsecureWs = false)
            fail("默认应拒绝明文 ws://")
        } catch (e: EndpointException) {
            assertTrue(e.message!!.contains("wss", ignoreCase = true))
        }
    }

    @Test
    fun wsUrl_isAllowedWhenSwitchEnabled() {
        val ep = ServerEndpoint.normalize("ws://192.168.1.10:8765/ws", allowInsecureWs = true)
        assertEquals("ws://192.168.1.10:8765/ws", ep.wsUrl)
        assertTrue(ep.isInsecure)
        assertEquals(8765, ep.port)
    }

    @Test
    fun hostPort_withInsecureEnabled_stillDefaultsToWss() {
        val ep = ServerEndpoint.normalize("192.168.1.10:8765", allowInsecureWs = true)
        assertEquals("wss://192.168.1.10:8765/ws", ep.wsUrl)
    }

    @Test
    fun httpScheme_isRejected() {
        try {
            ServerEndpoint.normalize("https://example.com/ws", allowInsecureWs = true)
            fail("https 不应被接受")
        } catch (e: EndpointException) {
            assertTrue(e.message!!.contains("不支持"))
        }
    }

    @Test
    fun emptyOrWhitespace_isRejected() {
        try {
            ServerEndpoint.normalize("   ", allowInsecureWs = true)
            fail("空地址应报错")
        } catch (e: EndpointException) {
            assertTrue(e.message!!.contains("不能为空"))
        }
        try {
            ServerEndpoint.normalize("wss://exa mple.com", allowInsecureWs = true)
            fail("含空白的地址应报错")
        } catch (e: EndpointException) {
            assertTrue(e.message!!.contains("空白"))
        }
    }

    @Test
    fun userInfo_isRejected() {
        try {
            ServerEndpoint.normalize("wss://user:pass@example.com/ws", allowInsecureWs = true)
            fail("带用户名的地址应报错")
        } catch (e: EndpointException) {
            assertTrue(e.message!!.contains("用户名"))
        }
    }

    @Test
    fun ipv6Host_isSupported() {
        val ep = ServerEndpoint.normalize("wss://[::1]:8443/ws", allowInsecureWs = false)
        assertEquals("wss://[::1]:8443/ws", ep.wsUrl)
        assertEquals(8443, ep.port)
    }
}