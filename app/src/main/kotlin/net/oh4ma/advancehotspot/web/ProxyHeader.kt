package net.oh4ma.advancehotspot.web

import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * root 轉接與網頁伺服器之間的連線資訊，格式沿用 PROXY protocol v1 的第一行：
 * `PROXY TCP4 <來源位址> <目的位址> <來源埠> <目的埠>\r\n`。
 *
 * 手機的 VPN 若涵蓋本 app，系統只讓 app 從 VPN 介面收封包，熱點裝置連不進來；
 * 因此由 shell 身分的 helper 在熱點上監聽，再轉到 app 只聽本機的伺服器，
 * 並用這一行告訴伺服器原本的用戶端與它連到的位址。
 */
data class ProxyInfo(val remote: InetAddress, val local: InetAddress)

/**
 * 轉接與伺服器之間固定用 IPv4 的 127.0.0.1。
 * app 與 helper 行程的 [InetAddress.getLoopbackAddress] 可能分別是 `::1` 與 `127.0.0.1`，不能各自取用。
 */
val RELAY_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/** IPv6 連結本機位址帶有 `%介面` 的範圍，也一併保留。 */
fun proxyHeader(remote: InetSocketAddress, local: InetSocketAddress): String {
    val family = if (remote.address.address.size == 4) "TCP4" else "TCP6"
    return "PROXY $family ${remote.address.hostAddress} ${local.address.hostAddress} ${remote.port} ${local.port}\r\n"
}

/**
 * 讀取並解析連線開頭的 PROXY 行；格式不符時回傳 null。
 * 只讀到行尾為止，後面的 HTTP 請求留在 [input] 裡。
 */
fun readProxyHeader(input: InputStream): ProxyInfo? {
    val line = StringBuilder()
    while (line.length < MAX_PROXY_LINE) {
        val byte = input.read()
        if (byte == -1) return null
        if (byte == '\n'.code) return parseProxyLine(line.toString().removeSuffix("\r"))
        line.append(byte.toChar())
    }
    return null
}

fun parseProxyLine(line: String): ProxyInfo? {
    val parts = line.split(' ')
    if (parts.size != 6 || parts[0] != "PROXY" || parts[1] !in setOf("TCP4", "TCP6")) return null
    val remote = parseLiteral(parts[2]) ?: return null
    val local = parseLiteral(parts[3]) ?: return null
    if (parts[4].toIntOrNull() !in PORTS || parts[5].toIntOrNull() !in PORTS) return null
    return ProxyInfo(remote, local)
}

/** 只接受位址字面值，避免 [InetAddress.getByName] 去查 DNS。 */
private fun parseLiteral(text: String): InetAddress? {
    if (!IPV4.matches(text) && !IPV6.matches(text)) return null
    return runCatching { InetAddress.getByName(text) }.getOrNull()
}

private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

/** IPv6 一定含有冒號，主機名稱不會，因此不會被當成網域查詢。 */
private val IPV6 = Regex("""[0-9a-fA-F:.]*:[0-9a-fA-F:.]*(%[0-9A-Za-z_.-]+)?""")

/** PROXY v1 的行最長 107 個位元組；IPv6 範圍名稱再多留一點空間。 */
private const val MAX_PROXY_LINE = 160
private val PORTS = 0..65535
