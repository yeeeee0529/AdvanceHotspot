package net.oh4ma.advancehotspot.web

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.oh4ma.advancehotspot.helper.HelperMain
import net.oh4ma.advancehotspot.hotspot.HotspotController
import net.oh4ma.advancehotspot.privilege.PrivilegeSettings
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 在 [net.oh4ma.advancehotspot.routing.RoutingService] 內執行網頁設定伺服器：依 [WebSettings] 開關，
 * 設定（連接埠、密碼）一變就重新啟動，讓舊的登入失效。
 *
 * root 模式下伺服器只聽本機，由 helper 以 shell 身分在熱點上監聽再轉接進來（見
 * [net.oh4ma.advancehotspot.helper.WebRelay]），因為涵蓋本 app 的 VPN 會讓系統丟掉熱點裝置的連線。
 * Shizuku 模式沒有長時間執行的 shell 可用，伺服器直接監聽。
 *
 * @param downstreamIface 目前的熱點介面；熱點尚未就緒時為 null，此時拒絕所有連線。
 */
class WebHost(
    private val context: Context,
    private val controller: HotspotController,
    private val downstreamIface: () -> String?,
) {
    private var server: WebServer? = null
    private var watchJob: Job? = null
    private var relayJob: Job? = null

    @Volatile
    private var relayProcess: Process? = null

    /** 熱點操作要在伺服器關閉後繼續完成（例如關閉熱點會連帶停止服務），因此不綁在服務的 scope 上。 */
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun start(scope: CoroutineScope) {
        watchJob = scope.launch {
            WebSettings.config.collect { config ->
                stopServer()
                if (config.enabled) startServer(scope, config.port)
            }
        }
    }

    fun stop() {
        watchJob?.cancel()
        stopServer()
    }

    private fun startServer(scope: CoroutineScope, port: Int) {
        val api = WebApi(context, controller, actionScope)
        val proxied = PrivilegeSettings.rootFeaturesAvailable
        val candidate = WebServer(port, proxied, ::isOnHotspot, api::handle)
        try {
            candidate.start(scope)
        } catch (exception: IOException) {
            WebSettings.serverState.value = WebServerState.Failed(exception.message ?: exception.toString())
            return
        }
        server = candidate
        if (proxied) {
            relayJob = scope.launch(Dispatchers.IO) { runRelay(port, candidate.localPort) }
        } else {
            WebSettings.serverState.value = WebServerState.Running(port)
        }
    }

    /**
     * 以 `su` 執行轉接；它意外結束時回報錯誤並重新啟動。
     *
     * 不用 libsu 的 job：helper 會讀 stdin 等待 EOF，會把 libsu 判斷指令結束的標記一起讀走，
     * helper 結束後 job 也不會返回。直接管理行程則可以等它結束，也能關閉 stdin 讓它停下。
     */
    private suspend fun runRelay(publicPort: Int, internalPort: Int) {
        val context = currentCoroutineContext()
        while (context.isActive) {
            var error: String? = null
            val process = runCatching {
                ProcessBuilder("su", "-c", controller.relayCommand(publicPort, internalPort))
                    .redirectErrorStream(true)
                    .start()
            }.getOrElse {
                WebSettings.serverState.value = WebServerState.Failed(it.message ?: it.toString())
                return
            }
            relayProcess = process
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    when {
                        line == HelperMain.EVENT_PREFIX + "ready" ->
                            WebSettings.serverState.value = WebServerState.Running(publicPort)
                        line.startsWith(HelperMain.RESPONSE_PREFIX) -> error = runCatching {
                            JSONObject(line.removePrefix(HelperMain.RESPONSE_PREFIX)).optString("error")
                        }.getOrNull()
                    }
                }
            }
            process.waitFor()
            relayProcess = null
            if (!context.isActive) return
            WebSettings.serverState.value = WebServerState.Failed(error?.ifEmpty { null } ?: "Web relay stopped")
            delay(RELAY_RESTART_DELAY_MS)
        }
    }

    private fun stopServer() {
        relayJob?.cancel()
        relayJob = null
        // 關閉 stdin 會讓 helper 讀到 EOF 而結束，連接埠隨之釋放
        relayProcess?.let { process ->
            runCatching { process.outputStream.close() }
            process.destroy()
        }
        relayProcess = null
        server?.stop()
        server = null
        WebSettings.serverState.value = WebServerState.Stopped
    }

    /** 只接受連到熱點介面上任一位址的連線，手機的 Wi-Fi、行動網路與 VPN 一律拒絕。 */
    private fun isOnHotspot(local: InetAddress): Boolean {
        val iface = downstreamIface() ?: return false
        return NetworkInterface.getByInetAddress(local)?.name == iface
    }

    private companion object {
        const val RELAY_RESTART_DELAY_MS = 3_000L
    }
}
