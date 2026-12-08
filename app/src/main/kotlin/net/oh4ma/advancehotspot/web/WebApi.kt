package net.oh4ma.advancehotspot.web

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.oh4ma.advancehotspot.devices.DeviceDirectory
import net.oh4ma.advancehotspot.devices.DeviceItem
import net.oh4ma.advancehotspot.devices.DeviceStore
import net.oh4ma.advancehotspot.hotspot.HotspotActions
import net.oh4ma.advancehotspot.hotspot.HotspotConfig
import net.oh4ma.advancehotspot.hotspot.HotspotController
import net.oh4ma.advancehotspot.hotspot.HotspotStatus
import net.oh4ma.advancehotspot.hotspot.SecurityType
import net.oh4ma.advancehotspot.hotspot.frequencyToChannel
import net.oh4ma.advancehotspot.hotspot.validate
import net.oh4ma.advancehotspot.intranet.IntranetStore
import net.oh4ma.advancehotspot.intranet.isAssignableAddress
import net.oh4ma.advancehotspot.intranet.isValidGateway
import net.oh4ma.advancehotspot.privilege.PrivilegeSettings
import net.oh4ma.advancehotspot.routing.DevicePolicy
import net.oh4ma.advancehotspot.routing.Egress
import net.oh4ma.advancehotspot.routing.EgressResolver
import net.oh4ma.advancehotspot.routing.RoutingRuntime
import net.oh4ma.advancehotspot.routing.RoutingStore
import net.oh4ma.advancehotspot.traffic.TrafficLimit
import net.oh4ma.advancehotspot.traffic.TrafficStore
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 網頁設定的 JSON API 與頁面。
 *
 * 所有變更都經由與 App 畫面相同的 store、[HotspotController] 與 [HotspotActions]，不另外操作 root。
 * 會讓熱點重新啟動或關閉的操作在 [actionScope] 背景執行並立即回應 202，因為送出請求的裝置很可能就在熱點上，
 * 等不到操作完成的回應。
 */
class WebApi(
    private val context: Context,
    private val controller: HotspotController,
    private val actionScope: CoroutineScope,
    clock: () -> Long = System::currentTimeMillis,
) {
    private val deviceStore = DeviceStore(context)
    private val routingStore = RoutingStore(context)
    private val intranetStore = IntranetStore(context)
    private val trafficStore = TrafficStore(context)
    private val resolver = EgressResolver(context)
    private val directory = DeviceDirectory(deviceStore, routingStore, intranetStore, trafficStore)
    private val sessions = WebSessions(clock)
    private val throttle = LoginThrottle(clock)
    private val page: ByteArray by lazy { context.assets.open(PAGE_ASSET).use { it.readBytes() } }
    private val components: ByteArray by lazy { context.assets.open(COMPONENTS_ASSET).use { it.readBytes() } }

    private val hotspotBusy = AtomicBoolean(false)

    @Volatile
    private var lastActionError: String? = null

    suspend fun handle(request: HttpRequest, remoteAddress: String): HttpResponse {
        // 只接受以 IP 位址連線，擋下 DNS rebinding
        if (request.header("host")?.matches(HOST_PATTERN) != true) {
            return HttpResponse.text(403, "Use the IP address to reach this page")
        }
        return try {
            route(request, remoteAddress)
        } catch (exception: BadRequest) {
            error(400, exception.code, exception.message)
        } catch (exception: JSONException) {
            error(400, "bad_json", exception.message)
        } catch (exception: Exception) {
            // helper 或 root 指令失敗
            error(502, "failed", exception.message ?: exception.toString())
        }
    }

    private suspend fun route(request: HttpRequest, remoteAddress: String): HttpResponse {
        val method = request.method
        val path = request.path
        if (method == "GET" && (path == "/" || path == "/index.html")) {
            return HttpResponse(200, "text/html; charset=utf-8", page, PAGE_HEADERS)
        }
        if (method == "GET" && path == "/material.js") {
            // Material Web 元件，由 webui/ 以 Bun 打包；版本隨 APK 更新，可以讓瀏覽器快取一小時
            return HttpResponse(200, "text/javascript; charset=utf-8", components, ASSET_HEADERS)
        }
        if (!path.startsWith("/api/")) return HttpResponse.text(404, "Not found")
        if (method == "POST" && request.header("content-type")?.startsWith("application/json") != true) {
            // 要求 JSON 才能送出變更：跨站的表單無法在沒有預檢的情況下送出這種內容
            return error(415, "content_type", "Content-Type must be application/json")
        }

        when {
            method == "GET" && path == "/api/session" ->
                return json(200, JSONObject().put("authenticated", sessions.validate(request.cookie(COOKIE))))
            // 登入前也需要配色，登入頁才會與 App 一致；顏色不是機密
            method == "GET" && path == "/api/theme" -> return json(200, dynamicThemeJson(context))
            method == "POST" && path == "/api/login" -> return login(request, remoteAddress)
            method == "POST" && path == "/api/logout" -> {
                sessions.remove(request.cookie(COOKIE))
                return json(200, JSONObject(), listOf("Set-Cookie" to "$COOKIE=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"))
            }
        }

        if (!sessions.validate(request.cookie(COOKIE))) return error(401, "unauthorized", "Login required")
        val body = if (method == "POST") JSONObject(request.bodyText.ifEmpty { "{}" }) else JSONObject()

        return when (method to path) {
            "GET" to "/api/state" -> json(200, state(remoteAddress))
            "POST" to "/api/hotspot/enabled" -> setHotspotEnabled(body.getBoolean("enabled"))
            "POST" to "/api/hotspot/config" -> saveHotspotConfig(body)
            "POST" to "/api/devices/nickname" -> {
                val nickname = body.optString("nickname").trim()
                if (nickname.length > MAX_NICKNAME_LENGTH || nickname.any { it.isISOControl() }) {
                    throw BadRequest("nickname", "Invalid nickname")
                }
                deviceStore.setNickname(mac(body), nickname)
                // 本地名稱檔使用暱稱，需要重新產生
                changed(apply = true)
            }
            "POST" to "/api/devices/blocked" -> {
                val mac = mac(body)
                val blocked = controller.clients().blockedMacs
                val updated = if (body.getBoolean("blocked")) blocked + mac else blocked - mac
                controller.setBlocked(updated.distinct())
                changed(apply = false)
            }
            "POST" to "/api/devices/disconnect" -> {
                if (!HotspotActions.kick(controller, mac(body))) throw BadRequest("already_blocked", "Device is blocked")
                changed(apply = false)
            }
            "POST" to "/api/devices/policy" -> {
                requireRoot()
                val egress = egress(body.getString("egress"), allowInherit = true)
                routingStore.setPolicy(mac(body), DevicePolicy(body.getBoolean("internet"), egress))
                changed(apply = true)
            }
            "POST" to "/api/devices/limit" -> {
                requireRoot()
                val limit = TrafficLimit(kbit(body, "upKbit"), kbit(body, "downKbit"))
                trafficStore.setLimit(mac(body), limit)
                changed(apply = true)
            }
            "POST" to "/api/devices/static-ip" -> {
                requireRoot()
                val ip = body.optString("ip").trim()
                if (ip.isNotEmpty() && !isAssignableAddress(intranetStore.gateway, ip)) {
                    throw BadRequest("static_ip", "Address is outside the intranet subnet")
                }
                intranetStore.setStaticLease(mac(body), ip.ifEmpty { null })
                changed(apply = true)
            }
            "POST" to "/api/routing" -> {
                requireRoot()
                if (body.has("defaultEgress")) {
                    routingStore.defaultEgress = egress(body.getString("defaultEgress"), allowInherit = false)
                }
                if (body.has("enabled")) routingStore.enabled = body.getBoolean("enabled")
                changed(apply = true)
            }
            "POST" to "/api/intranet" -> {
                requireRoot()
                if (body.has("gateway")) {
                    val gateway = body.getString("gateway").trim()
                    if (!isValidGateway(gateway)) throw BadRequest("gateway", "Invalid gateway")
                    intranetStore.gateway = gateway
                }
                if (body.has("enabled")) intranetStore.enabled = body.getBoolean("enabled")
                changed(apply = true)
            }
            "POST" to "/api/traffic" -> {
                requireRoot()
                if (body.has("enabled")) trafficStore.enabled = body.getBoolean("enabled")
                changed(apply = true)
            }
            "POST" to "/api/traffic/reset" -> {
                requireRoot()
                RoutingRuntime.resetTraffic()
                changed(apply = false)
            }
            else -> error(404, "not_found", "Unknown endpoint")
        }
    }

    private suspend fun login(request: HttpRequest, remoteAddress: String): HttpResponse {
        val waitMs = throttle.remainingLockMs(remoteAddress)
        if (waitMs > 0) {
            return json(429, JSONObject().put("error", "locked").put("retryAfterSeconds", (waitMs + 999) / 1000))
        }
        val password = JSONObject(request.bodyText.ifEmpty { "{}" }).optString("password")
        val valid = withContext(Dispatchers.Default) { WebSettings.verifyPassword(password) }
        if (!valid) {
            throttle.recordFailure(remoteAddress)
            return error(401, "wrong_password", "Wrong password")
        }
        throttle.recordSuccess(remoteAddress)
        val token = sessions.create()
        val maxAge = WebSessions.SESSION_TTL_MS / 1000
        return json(
            200,
            JSONObject(),
            listOf("Set-Cookie" to "$COOKIE=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=$maxAge"),
        )
    }

    private fun setHotspotEnabled(enabled: Boolean): HttpResponse = runHotspotAction {
        HotspotActions.setEnabled(context, controller, enabled)
    }

    private suspend fun saveHotspotConfig(body: JSONObject): HttpResponse {
        val status = controller.status()
        val current = status.config
        val securityType = body.getInt("securityType")
        val band = body.getInt("band")
        // 只接受 App 本身提供的選項，或維持系統目前的原始值
        if (securityType !in KNOWN_SECURITY_TYPES && securityType != current.securityType) {
            throw BadRequest("security_type", "Unsupported security type")
        }
        if (band !in KNOWN_BANDS && band != current.band) throw BadRequest("band", "Unsupported band")
        // 留空代表沿用目前的密碼
        val passphrase = when {
            securityType == SecurityType.OPEN -> ""
            body.optString("passphrase").isEmpty() -> current.passphrase
            else -> body.getString("passphrase")
        }
        val config = HotspotConfig(
            ssid = body.getString("ssid"),
            passphrase = passphrase,
            securityType = securityType,
            band = band,
            channel = body.getInt("channel"),
            hidden = body.getBoolean("hidden"),
            maxClients = body.getInt("maxClients"),
            autoShutdown = body.getBoolean("autoShutdown"),
            clientIsolation = body.getBoolean("clientIsolation"),
        )
        config.validate(status.capability)?.let { throw BadRequest("validation", it.name) }
        return runHotspotAction { HotspotActions.applyConfig(context, controller, config) }
    }

    /** 背景執行會中斷熱點的操作；同時只允許一個。 */
    private fun runHotspotAction(block: suspend () -> HotspotStatus): HttpResponse {
        if (!hotspotBusy.compareAndSet(false, true)) return error(409, "busy", "Another hotspot action is running")
        lastActionError = null
        actionScope.launch {
            try {
                block()
            } catch (exception: Exception) {
                lastActionError = exception.message ?: exception.toString()
            } finally {
                hotspotBusy.set(false)
            }
        }
        return json(202, JSONObject())
    }

    private fun changed(apply: Boolean): HttpResponse {
        // 服務正在執行（這個伺服器就在其中），只需要重新套用規則
        if (apply) RoutingRuntime.requestApply()
        RoutingRuntime.notifySettingsChanged()
        return json(200, JSONObject())
    }

    private suspend fun state(remoteAddress: String): JSONObject {
        val result = JSONObject()
            .put("mode", PrivilegeSettings.mode.value.name)
            .put("rootFeatures", PrivilegeSettings.rootFeaturesAvailable)
            .put("hotspotBusy", hotspotBusy.get())
            .put("lastActionError", lastActionError ?: JSONObject.NULL)
        try {
            result.put("hotspot", hotspotJson(controller.status()))
        } catch (exception: Exception) {
            result.put("hotspotError", exception.message ?: exception.toString())
        }

        var downstreamIface: String? = null
        try {
            val snapshot = intranetStore.mergeLeases(controller.clients())
            downstreamIface = snapshot.downstream?.iface
            val listing = directory.list(snapshot)
            val traffic = RoutingRuntime.traffic.value
            fun items(list: List<DeviceItem>) = JSONArray(list.map { deviceJson(it, traffic[it.mac]) })
            result.put(
                "devices",
                JSONObject()
                    .put("connected", items(listing.connected))
                    .put("blocked", items(listing.blocked))
                    .put("offline", items(listing.offline)),
            )
            // 讓網頁標出「這台」，避免使用者封鎖或中斷自己
            snapshot.clients.firstOrNull { it.ip == remoteAddress }?.let { result.put("selfMac", it.mac) }
        } catch (exception: Exception) {
            result.put("devicesError", exception.message ?: exception.toString())
        }

        val routingStatus = RoutingRuntime.status.value
        val resolved = JSONObject()
        resolver.resolve(downstreamIface).forEach { (egress, target) ->
            resolved.put(egress.name, JSONObject().put("iface", target.iface).put("dns", target.dns ?: JSONObject.NULL))
        }
        result.put(
            "routing",
            JSONObject()
                .put("enabled", routingStore.enabled)
                .put("defaultEgress", routingStore.defaultEgress.name)
                .put("resolved", resolved)
                .put("activeIface", routingStatus.downstream?.iface ?: JSONObject.NULL)
                .put("activeSubnet", routingStatus.downstream?.subnet ?: JSONObject.NULL)
                .put("error", routingStatus.error ?: JSONObject.NULL),
        )
        result.put("intranet", JSONObject().put("enabled", intranetStore.enabled).put("gateway", intranetStore.gateway))
        result.put("traffic", JSONObject().put("enabled", trafficStore.enabled))
        return result
    }

    private fun hotspotJson(status: HotspotStatus): JSONObject {
        val config = status.config
        val capability = status.capability?.let { capability ->
            val channels = JSONObject()
            capability.channels.forEach { (band, list) -> channels.put(band.toString(), JSONArray(list)) }
            JSONObject().put("maxSupportedClients", capability.maxSupportedClients).put("channels", channels)
        }
        return JSONObject()
            .put("apState", status.apState)
            .put("enabled", status.isEnabled)
            .put("transitioning", status.isTransitioning)
            .put("clientCount", status.clientCount)
            .put("activeChannels", JSONArray(status.activeFrequencies.mapNotNull(::frequencyToChannel)))
            .put("capability", capability ?: JSONObject.NULL)
            .put(
                "config",
                JSONObject()
                    .put("ssid", config.ssid)
                    // 擁有者決定（2026-12-08）網頁要能顯示熱點密碼，與 App 相同；只回給已登入的請求
                    .put("passphrase", config.passphrase)
                    .put("securityType", config.securityType)
                    .put("band", config.band)
                    .put("channel", config.channel)
                    .put("hidden", config.hidden)
                    .put("maxClients", config.maxClients)
                    .put("autoShutdown", config.autoShutdown)
                    .put("clientIsolation", config.clientIsolation),
            )
    }

    private fun deviceJson(item: DeviceItem, traffic: net.oh4ma.advancehotspot.traffic.TrafficStats?): JSONObject =
        JSONObject()
            .put("mac", item.mac)
            .put("ip", item.ip ?: JSONObject.NULL)
            .put("hostname", item.hostname ?: JSONObject.NULL)
            .put("nickname", item.nickname ?: JSONObject.NULL)
            .put("localName", item.localName ?: JSONObject.NULL)
            .put("staticIp", item.staticIp ?: JSONObject.NULL)
            .put("internet", item.policy.internet)
            .put("egress", item.policy.egress.name)
            .put("upKbit", item.limit.upKbit)
            .put("downKbit", item.limit.downKbit)
            .put(
                "traffic",
                traffic?.let {
                    JSONObject()
                        .put("up", it.upBytes)
                        .put("down", it.downBytes)
                        .put("upRate", it.upRate)
                        .put("downRate", it.downRate)
                } ?: JSONObject.NULL,
            )

    private fun requireRoot() {
        if (!PrivilegeSettings.rootFeaturesAvailable) throw BadRequest("requires_root", "This feature needs Root mode")
    }

    private fun mac(body: JSONObject): String =
        normalizeMac(body.getString("mac")) ?: throw BadRequest("mac", "Invalid MAC address")

    private fun egress(name: String, allowInherit: Boolean): Egress =
        Egress.entries.firstOrNull { it.name == name && (allowInherit || it != Egress.INHERIT) }
            ?: throw BadRequest("egress", "Invalid egress")

    private fun kbit(body: JSONObject, key: String): Int =
        body.getInt(key).takeIf { it in 0..MAX_KBIT } ?: throw BadRequest("limit", "Invalid rate limit")

    private fun json(status: Int, body: JSONObject, headers: List<Pair<String, String>> = emptyList()) =
        HttpResponse(status, "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8), API_HEADERS + headers)

    private fun error(status: Int, code: String, message: String?) =
        json(status, JSONObject().put("error", code).put("message", message ?: code))

    private class BadRequest(val code: String, override val message: String) : Exception(message)

    private companion object {
        const val PAGE_ASSET = "web/index.html"
        const val COMPONENTS_ASSET = "web/material.js"
        const val COOKIE = "ah_session"
        const val MAX_NICKNAME_LENGTH = 64
        const val MAX_KBIT = 10_000_000
        val KNOWN_SECURITY_TYPES = setOf(SecurityType.OPEN, SecurityType.WPA2, SecurityType.WPA3_TRANSITION, SecurityType.WPA3)
        val KNOWN_BANDS = setOf(1, 2, 3, 4)

        /** IPv4 或方括號包住的 IPv6，加上可省略的連接埠。 */
        val HOST_PATTERN = Regex("""^(\d{1,3}(\.\d{1,3}){3}|\[[0-9A-Fa-f:.%a-z]+])(:\d{1,5})?$""")

        val API_HEADERS = listOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )
        val ASSET_HEADERS = listOf(
            "Cache-Control" to "max-age=3600",
            "X-Content-Type-Options" to "nosniff",
        )
        val PAGE_HEADERS = API_HEADERS + listOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; " +
                "connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "Referrer-Policy" to "no-referrer",
            "X-Frame-Options" to "DENY",
        )
    }
}

private val MAC_PATTERN = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

/** 轉成系統使用的小寫格式；不是合法的 MAC 位址時回傳 null。 */
fun normalizeMac(value: String): String? = value.trim().lowercase().takeIf { it.matches(MAC_PATTERN) }
