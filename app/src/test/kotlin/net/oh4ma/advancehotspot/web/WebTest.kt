package net.oh4ma.advancehotspot.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress

class WebTest {
    private fun parse(raw: String) = readRequest(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))

    @Test
    fun parsesRequestWithBodyHeadersAndCookies() {
        val body = """{"ssid":"測試"}"""
        val request = parse(
            "POST /api/hotspot/config?x=1 HTTP/1.1\r\n" +
                "Host: 10.77.0.1:8080\r\n" +
                "Content-Type: application/json\r\n" +
                "Cookie: other=1; ah_session=abc123\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\n\r\n" + body,
        )!!
        assertEquals("POST", request.method)
        assertEquals("/api/hotspot/config", request.path)
        assertEquals("application/json", request.header("CONTENT-TYPE"))
        assertEquals("abc123", request.cookie("ah_session"))
        assertNull(request.cookie("missing"))
        assertEquals(body, request.bodyText)
    }

    @Test
    fun returnsNullWhenConnectionClosesBeforeAnyData() {
        assertNull(parse(""))
    }

    @Test
    fun rejectsMalformedAndOversizedRequests() {
        assertEquals(400, assertThrows(HttpParseException::class.java) { parse("GARBAGE\r\n\r\n") }.status)
        assertEquals(400, assertThrows(HttpParseException::class.java) { parse("GET / HTTP/1.1\r\nHost") }.status)
        assertEquals(
            413,
            assertThrows(HttpParseException::class.java) {
                parse("POST / HTTP/1.1\r\nContent-Length: ${MAX_BODY_BYTES + 1}\r\n\r\n")
            }.status,
        )
        assertEquals(
            501,
            assertThrows(HttpParseException::class.java) {
                parse("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n")
            }.status,
        )
        val hugeHeader = "GET / HTTP/1.1\r\nX: ${"a".repeat(MAX_HEADER_BYTES)}\r\n\r\n"
        assertEquals(431, assertThrows(HttpParseException::class.java) { parse(hugeHeader) }.status)
    }

    @Test
    fun writesResponseWithLengthAndConnectionClose() {
        val output = ByteArrayOutputStream()
        writeResponse(output, HttpResponse(200, "text/plain", "好".toByteArray(), listOf("X-Test" to "1")))
        val text = output.toString(Charsets.UTF_8)
        assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(text.contains("Content-Length: 3\r\n"))
        assertTrue(text.contains("Connection: close\r\n"))
        assertTrue(text.contains("X-Test: 1\r\n"))
        assertTrue(text.endsWith("\r\n\r\n好"))
    }

    @Test
    fun sessionsExpireAfterIdleTimeAndSlideOnUse() {
        var now = 0L
        val sessions = WebSessions(clock = { now }, ttlMs = 1000)
        val token = sessions.create()
        assertNotEquals(sessions.create(), token)
        now = 900
        assertTrue(sessions.validate(token))
        // 使用後期限延長，從 900 起算
        now = 1800
        assertTrue(sessions.validate(token))
        now = 2800
        assertFalse(sessions.validate(token))
        assertFalse(sessions.validate(null))
        assertFalse(sessions.validate("unknown"))
    }

    @Test
    fun removedSessionIsRejected() {
        val sessions = WebSessions(clock = { 0L })
        val token = sessions.create()
        sessions.remove(token)
        assertFalse(sessions.validate(token))
    }

    @Test
    fun throttleLocksAfterRepeatedFailuresPerAddress() {
        var now = 0L
        val throttle = LoginThrottle(clock = { now }, maxFailures = 3, lockMs = 1000)
        repeat(2) { throttle.recordFailure("10.0.0.2") }
        assertEquals(0, throttle.remainingLockMs("10.0.0.2"))
        throttle.recordFailure("10.0.0.2")
        assertEquals(1000, throttle.remainingLockMs("10.0.0.2"))
        assertEquals(0, throttle.remainingLockMs("10.0.0.3"))
        now = 1000
        assertEquals(0, throttle.remainingLockMs("10.0.0.2"))
        // 成功登入後重新計算失敗次數
        repeat(2) { throttle.recordFailure("10.0.0.2") }
        throttle.recordSuccess("10.0.0.2")
        throttle.recordFailure("10.0.0.2")
        assertEquals(0, throttle.remainingLockMs("10.0.0.2"))
    }

    @Test
    fun passwordHashVerifiesOnlyTheOriginalPassword() {
        val stored = PasswordHash.create("correct horse")
        assertTrue(PasswordHash.verify(stored, "correct horse"))
        assertFalse(PasswordHash.verify(stored, "correct horsE"))
        assertNotEquals(stored, PasswordHash.create("correct horse"))
        assertFalse(PasswordHash.verify("garbage", "correct horse"))
        assertFalse(PasswordHash.verify("1:!!:!!", "correct horse"))
    }

    @Test
    fun normalizesMacAddresses() {
        assertEquals("aa:bb:cc:dd:ee:0f", normalizeMac(" AA:BB:CC:DD:EE:0F "))
        assertNull(normalizeMac("aa:bb:cc:dd:ee"))
        assertNull(normalizeMac("aa:bb:cc:dd:ee:0f; rm -rf /"))
        assertNull(normalizeMac("aa-bb-cc-dd-ee-0f"))
    }

    @Test
    fun proxyHeaderRoundTripsAndLeavesTheRequestInTheStream() {
        val header = proxyHeader(
            InetSocketAddress(InetAddress.getByName("10.67.67.20"), 51000),
            InetSocketAddress(InetAddress.getByName("10.67.67.1"), 8080),
        )
        assertEquals("PROXY TCP4 10.67.67.20 10.67.67.1 51000 8080\r\n", header)
        val input = ByteArrayInputStream((header + "GET / HTTP/1.1\r\n\r\n").toByteArray())
        val info = readProxyHeader(input)!!
        assertEquals("10.67.67.20", info.remote.hostAddress)
        assertEquals("10.67.67.1", info.local.hostAddress)
        assertEquals("/", readRequest(input)!!.path)
    }

    @Test
    fun proxyLineRejectsMalformedInputAndHostnames() {
        assertNull(parseProxyLine("PROXY TCP4 10.0.0.2 10.0.0.1 1 2 3"))
        assertNull(parseProxyLine("PROXY UDP4 10.0.0.2 10.0.0.1 1 2"))
        assertNull(parseProxyLine("PROXY TCP4 example.com 10.0.0.1 1 2"))
        assertNull(parseProxyLine("PROXY TCP4 10.0.0.2 10.0.0.1 1 70000"))
        assertNull(parseProxyLine("GET / HTTP/1.1"))
        assertEquals(InetAddress.getByName("fe80::1"), parseProxyLine("PROXY TCP6 fe80::1 fe80::2 1 2")!!.remote)
        assertNull(readProxyHeader(ByteArrayInputStream("x".repeat(500).toByteArray())))
    }
}
