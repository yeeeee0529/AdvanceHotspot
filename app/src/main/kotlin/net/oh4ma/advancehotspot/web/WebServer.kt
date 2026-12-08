package net.oh4ma.advancehotspot.web

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 接受連線並把請求交給 [handle]。
 *
 * 每條連線都以它連到的本機位址經過 [allow] 檢查：只接受從熱點介面進來的連線，其他網路一律直接關閉。
 * 綁定單一位址行不通，因為自訂內網啟用時閘道是熱點介面上的另一個位址。
 *
 * @param proxied 為 true 時只聽本機的隨機連接埠（[localPort]），由 root 模式的 helper 轉接；
 *   每條連線開頭是一行 PROXY 標頭，來源與目的位址以它為準。為 false 時直接在 [port] 監聽所有位址。
 */
class WebServer(
    private val port: Int,
    private val proxied: Boolean,
    private val allow: (InetAddress) -> Boolean,
    private val handle: suspend (request: HttpRequest, remoteAddress: String) -> HttpResponse,
) {
    private var serverSocket: ServerSocket? = null
    private val active = AtomicInteger()

    /** @throws IOException 無法綁定連接埠，例如已被占用。 */
    fun start(scope: CoroutineScope) {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(if (proxied) InetSocketAddress(RELAY_LOOPBACK, 0) else InetSocketAddress(port), BACKLOG)
        } catch (exception: IOException) {
            socket.close()
            throw exception
        }
        serverSocket = socket
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                // stop() 關閉 socket 時 accept 會丟出例外，迴圈隨之結束
                val client = try {
                    socket.accept()
                } catch (exception: IOException) {
                    break
                }
                val accepted = if (proxied) client.inetAddress.isLoopbackAddress else isAllowed(client.localAddress)
                if (active.get() >= MAX_CONNECTIONS || !accepted) {
                    runCatching { client.close() }
                    continue
                }
                active.incrementAndGet()
                launch {
                    try {
                        serve(client)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
        }
    }

    /** 實際監聽的連接埠；轉接模式下是系統配給的本機連接埠。 */
    val localPort: Int get() = serverSocket?.localPort ?: -1

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun serve(client: Socket) = client.use { socket ->
        socket.soTimeout = READ_TIMEOUT_MS
        val response = try {
            val input = BufferedInputStream(socket.getInputStream())
            val remote = if (proxied) {
                val info = readProxyHeader(input) ?: return@use
                if (!isAllowed(info.local)) return@use
                info.remote
            } else {
                socket.inetAddress
            }
            val request = readRequest(input) ?: return@use
            handle(request, remote.hostAddress.orEmpty())
        } catch (exception: HttpParseException) {
            HttpResponse.text(exception.status, exception.message.orEmpty())
        } catch (exception: IOException) {
            // 讀取逾時或對方中斷連線
            return@use
        }
        runCatching { writeResponse(socket.getOutputStream(), response) }
    }

    private fun isAllowed(local: InetAddress): Boolean = runCatching { allow(local) }.getOrDefault(false)

    private companion object {
        const val BACKLOG = 16
        const val MAX_CONNECTIONS = 16
        const val READ_TIMEOUT_MS = 10_000
    }
}
