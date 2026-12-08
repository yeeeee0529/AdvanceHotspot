package net.oh4ma.advancehotspot.helper

import net.oh4ma.advancehotspot.web.RELAY_LOOPBACK
import net.oh4ma.advancehotspot.web.proxyHeader
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 網頁設定的 TCP 轉接，在 helper 行程（shell 身分）裡執行。
 *
 * 手機的 VPN 若涵蓋本 app，系統的 eBPF 過濾只讓 app 從 VPN 介面收封包，熱點裝置的連線會被丟掉；
 * shell 身分不在 VPN 的這項限制內，所以由它在 [publicPort] 監聽，把每條連線轉到 app 只聽本機的
 * [internalPort]，並先送一行 PROXY 標頭說明原本的來源與目的位址，讓 app 照常檢查介面與記錄來源。
 */
class WebRelay(private val publicPort: Int, private val internalPort: Int) {
    private val active = AtomicInteger()

    /** @throws IOException 無法綁定連接埠。 */
    fun bind(): ServerSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(publicPort), BACKLOG)
    }

    /** 持續接受連線，直到 [server] 被關閉。 */
    fun serve(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (exception: IOException) {
                break
            }
            if (active.get() >= MAX_CONNECTIONS) {
                runCatching { client.close() }
                continue
            }
            active.incrementAndGet()
            thread(isDaemon = true, name = "relay") {
                try {
                    relay(client)
                } finally {
                    active.decrementAndGet()
                }
            }
        }
    }

    private fun relay(client: Socket) {
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(RELAY_LOOPBACK, internalPort), CONNECT_TIMEOUT_MS)
            val header = proxyHeader(
                client.remoteSocketAddress as InetSocketAddress,
                client.localSocketAddress as InetSocketAddress,
            )
            upstream.getOutputStream().apply {
                write(header.toByteArray(Charsets.US_ASCII))
                flush()
            }
            // 用戶端送完請求可能只關閉寫入方向，此時只把這個方向傳給伺服器，回應仍要送回去；
            // 伺服器回應完關閉連線後再關閉兩端，另一個方向的阻塞讀取也會隨之結束
            val toServer = thread(isDaemon = true, name = "relay-up") {
                pump(client.getInputStream(), upstream.getOutputStream())
                runCatching { upstream.shutdownOutput() }
            }
            pump(upstream.getInputStream(), client.getOutputStream())
            closeBoth(client, upstream)
            toServer.join()
        } catch (exception: IOException) {
            closeBoth(client, upstream)
        }
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_BYTES)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (exception: IOException) {
            // 對方中斷連線
        }
    }

    private fun closeBoth(first: Socket, second: Socket) {
        runCatching { first.close() }
        runCatching { second.close() }
    }

    private companion object {
        const val BACKLOG = 16
        const val MAX_CONNECTIONS = 32
        const val CONNECT_TIMEOUT_MS = 3_000
        const val BUFFER_BYTES = 16 * 1024
    }
}
