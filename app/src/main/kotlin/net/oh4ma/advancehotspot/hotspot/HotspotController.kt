package net.oh4ma.advancehotspot.hotspot

import android.os.IBinder
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.oh4ma.advancehotspot.helper.HelperMain
import net.oh4ma.advancehotspot.helper.IClientWatcher
import net.oh4ma.advancehotspot.privilege.PrivilegeMode
import net.oh4ma.advancehotspot.privilege.PrivilegeSettings
import net.oh4ma.advancehotspot.privilege.ShizukuClient
import net.oh4ma.advancehotspot.privilege.ShizukuException
import net.oh4ma.advancehotspot.root.RootShell
import net.oh4ma.advancehotspot.routing.Downstream
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HotspotException(message: String) : Exception(message)

/**
 * 熱點控制的 app 端入口，解析 helper 的 JSON 回應。
 *
 * root 模式經由 root shell 降權為 shell 身分執行 [HelperMain]；Shizuku 模式呼叫常駐在 Shizuku 端的
 * [net.oh4ma.advancehotspot.helper.HelperUserService]，兩者共用同一套指令與回應格式。
 *
 * @param apkPath 本 app 的 APK 路徑，作為 `app_process` 的 classpath。
 */
class HotspotController(private val apkPath: String) {

    suspend fun status(): HotspotStatus = parseStatus(invoke("status"))

    /** 寫入設定並回傳系統實際儲存的結果。 */
    suspend fun applyConfig(config: HotspotConfig): HotspotConfig {
        return parseConfig(invoke("set-config", encode(config.toJson())).getJSONObject("config"))
    }

    suspend fun clients(): ClientSnapshot = parseClientSnapshot(invoke("clients"))

    /** 啟動 helper 監看模式的完整指令；會持續執行直到 shell 關閉。 */
    fun watchCommand(): String = helperCommand("watch")

    /** 啟動網頁設定轉接的完整指令（只用於 root 模式）；會持續執行直到 shell 關閉。 */
    fun relayCommand(publicPort: Int, internalPort: Int): String = helperCommand("relay", "$publicPort", "$internalPort")

    /** 解析監看模式輸出的一行；不是事件行時回傳 null。 */
    fun parseWatchEvent(line: String): ClientSnapshot? {
        if (!line.startsWith(HelperMain.EVENT_PREFIX)) return null
        return runCatching { parseClientSnapshot(JSONObject(line.removePrefix(HelperMain.EVENT_PREFIX))) }.getOrNull()
    }

    private fun parseClientSnapshot(json: JSONObject): ClientSnapshot {
        val clients = json.getJSONArray("clients")
        return ClientSnapshot(
            clients = List(clients.length()) { index ->
                val client = clients.getJSONObject(index)
                ConnectedClient(
                    mac = client.getString("mac"),
                    ip = client.getString("ip").ifEmpty { null },
                    hostname = client.getString("hostname").ifEmpty { null },
                )
            },
            blockedMacs = json.getJSONArray("blocked").toStringList(),
            downstream = json.optJSONObject("downstream")?.let {
                Downstream(it.getString("iface"), it.getString("address"), it.getInt("prefixLength"))
            },
        )
    }

    /** 以新的清單取代封鎖名單，回傳系統實際儲存的結果。 */
    suspend fun setBlocked(macs: Collection<String>): List<String> {
        val payload = JSONObject().put("blocked", JSONArray(macs))
        return invoke("set-blocked", encode(payload)).getJSONArray("blocked").toStringList()
    }

    suspend fun start() {
        invoke("start")
    }

    suspend fun stop() {
        invoke("stop")
    }

    /** 輪詢直到熱點進入指定狀態；逾時則回傳最後一次讀到的狀態。 */
    suspend fun awaitApState(target: Int): HotspotStatus {
        var latest = status()
        repeat(STATE_POLL_ATTEMPTS) {
            if (latest.apState == target) return latest
            delay(STATE_POLL_INTERVAL_MS)
            latest = status()
        }
        return latest
    }

    /**
     * Shizuku 模式的裝置監看：註冊後持續把狀態交給 [onEvent]，直到 helper 斷線或協程被取消才返回。
     */
    suspend fun watchViaShizuku(onEvent: (ClientSnapshot) -> Unit) {
        val helper = ShizukuClient.service()
        val watcher = object : IClientWatcher.Stub() {
            override fun onEvent(json: String) {
                runCatching { parseClientSnapshot(JSONObject(json)) }.getOrNull()?.let(onEvent)
            }
        }
        suspendCancellableCoroutine { continuation ->
            val death = IBinder.DeathRecipient { if (continuation.isActive) continuation.resume(Unit) }
            val binder = helper.asBinder()
            try {
                binder.linkToDeath(death, 0)
                helper.watch(watcher)
            } catch (exception: Exception) {
                continuation.resumeWithException(exception)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation {
                runCatching { binder.unlinkToDeath(death, 0) }
                runCatching { helper.stopWatching() }
            }
        }
    }

    private suspend fun invoke(vararg args: String): JSONObject {
        val response = when (PrivilegeSettings.mode.value) {
            PrivilegeMode.ROOT -> invokeViaRoot(args)
            PrivilegeMode.SHIZUKU -> try {
                val helper = ShizukuClient.service()
                JSONObject(withContext(Dispatchers.IO) { helper.execute(arrayOf(*args)) })
            } catch (exception: ShizukuException) {
                throw HotspotException(exception.message ?: exception.toString())
            }
        }
        if (!response.optBoolean("ok")) {
            throw HotspotException(response.optString("error", "Unknown helper error"))
        }
        return response
    }

    private suspend fun invokeViaRoot(args: Array<out String>): JSONObject {
        val result = RootShell.run(helperCommand(*args))
        val line = result.stdout.lastOrNull { it.startsWith(HelperMain.RESPONSE_PREFIX) }
            ?: throw HotspotException(
                "Helper produced no response (exit ${result.exitCode}): " +
                    result.stderr.takeLast(3).joinToString(" | "),
            )
        return JSONObject(line.removePrefix(HelperMain.RESPONSE_PREFIX))
    }

    /** 參數只會是固定指令或 URL-safe base64，放進單引號內不需要再跳脫。 */
    private fun helperCommand(vararg args: String): String =
        "su $SHELL_UID -c 'CLASSPATH=$apkPath app_process /system/bin " +
            "${HelperMain::class.java.name} ${args.joinToString(" ")}'"

    private fun parseStatus(json: JSONObject): HotspotStatus = HotspotStatus(
        apState = json.getInt("apState"),
        config = parseConfig(json.getJSONObject("config")),
        capability = json.optJSONObject("capability")?.let(::parseCapability),
        activeFrequencies = json.getJSONArray("activeFrequencies").toIntList(),
        clientCount = json.getInt("clientCount"),
    )

    private fun parseConfig(json: JSONObject): HotspotConfig = HotspotConfig(
        ssid = json.getString("ssid"),
        passphrase = json.getString("passphrase"),
        securityType = json.getInt("securityType"),
        band = json.getInt("band"),
        channel = json.getInt("channel"),
        hidden = json.getBoolean("hidden"),
        maxClients = json.getInt("maxClients"),
        autoShutdown = json.getBoolean("autoShutdown"),
        clientIsolation = json.getBoolean("clientIsolation"),
    )

    private fun parseCapability(json: JSONObject): HotspotCapability {
        val channels = json.getJSONObject("channels")
        return HotspotCapability(
            maxSupportedClients = json.getInt("maxSupportedClients"),
            channels = channels.keys().asSequence()
                .associate { band -> band.toInt() to channels.getJSONArray(band).toIntList() },
        )
    }

    private fun HotspotConfig.toJson(): JSONObject = JSONObject()
        .put("ssid", ssid)
        .put("passphrase", passphrase)
        .put("securityType", securityType)
        .put("band", band)
        .put("channel", channel)
        .put("hidden", hidden)
        .put("maxClients", maxClients)
        .put("autoShutdown", autoShutdown)
        .put("clientIsolation", clientIsolation)

    private fun encode(json: JSONObject): String = Base64.encodeToString(
        json.toString().toByteArray(Charsets.UTF_8),
        Base64.URL_SAFE or Base64.NO_WRAP,
    )

    private fun JSONArray.toIntList(): List<Int> = List(length()) { getInt(it) }

    private fun JSONArray.toStringList(): List<String> = List(length()) { getString(it) }

    private companion object {
        const val SHELL_UID = 2000
        const val STATE_POLL_ATTEMPTS = 15
        const val STATE_POLL_INTERVAL_MS = 700L
    }
}
