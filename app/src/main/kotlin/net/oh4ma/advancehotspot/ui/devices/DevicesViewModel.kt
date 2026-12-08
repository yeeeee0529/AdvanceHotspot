package net.oh4ma.advancehotspot.ui.devices

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.oh4ma.advancehotspot.devices.DeviceDirectory
import net.oh4ma.advancehotspot.devices.DeviceItem
import net.oh4ma.advancehotspot.devices.DeviceStore
import net.oh4ma.advancehotspot.hotspot.ClientSnapshot
import net.oh4ma.advancehotspot.hotspot.HotspotActions
import net.oh4ma.advancehotspot.hotspot.HotspotController
import net.oh4ma.advancehotspot.intranet.IntranetStore
import net.oh4ma.advancehotspot.intranet.isAssignableAddress
import net.oh4ma.advancehotspot.intranet.isValidGateway
import net.oh4ma.advancehotspot.privilege.PrivilegeSettings
import net.oh4ma.advancehotspot.routing.DevicePolicy
import net.oh4ma.advancehotspot.routing.Egress
import net.oh4ma.advancehotspot.routing.EgressResolver
import net.oh4ma.advancehotspot.routing.ResolvedEgress
import net.oh4ma.advancehotspot.routing.RoutingRuntime
import net.oh4ma.advancehotspot.routing.RoutingStatus
import net.oh4ma.advancehotspot.routing.RoutingStore
import net.oh4ma.advancehotspot.traffic.TrafficLimit
import net.oh4ma.advancehotspot.traffic.TrafficStats
import net.oh4ma.advancehotspot.traffic.TrafficStore

data class DevicesUiState(
    val loaded: Boolean = false,
    val connected: List<DeviceItem> = emptyList(),
    val blocked: List<DeviceItem> = emptyList(),
    /** 目前不在線上、但存有路由策略的裝置。 */
    val offline: List<DeviceItem> = emptyList(),
    val busy: Boolean = false,
    /** 來自 helper 的診斷訊息，原樣顯示。 */
    val failure: String? = null,
    val routingEnabled: Boolean = false,
    val defaultEgress: Egress = Egress.SYSTEM,
    /** 各出口類型目前對應的介面；不在其中代表未連線。 */
    val resolvedEgress: Map<Egress, ResolvedEgress> = emptyMap(),
    val routingStatus: RoutingStatus = RoutingStatus(),
    val intranetEnabled: Boolean = false,
    val gateway: String = "",
    val trafficEnabled: Boolean = false,
    /** 各裝置（MAC）的累計用量與即時速率。 */
    val traffic: Map<String, TrafficStats> = emptyMap(),
    /** 路由、內網與流量需要 root；Shizuku 模式下為 false。 */
    val rootFeatures: Boolean = true,
)

class DevicesViewModel(application: Application) : AndroidViewModel(application) {
    private val controller = HotspotController(application.applicationInfo.sourceDir)
    private val store = DeviceStore(application)
    private val routingStore = RoutingStore(application)
    private val intranetStore = IntranetStore(application)
    private val trafficStore = TrafficStore(application)
    private val resolver = EgressResolver(application)
    private val directory = DeviceDirectory(store, routingStore, intranetStore, trafficStore)
    private val _state = MutableStateFlow(
        DevicesUiState(
            routingEnabled = routingStore.enabled,
            defaultEgress = routingStore.defaultEgress,
            intranetEnabled = intranetStore.enabled,
            gateway = intranetStore.gateway,
            trafficEnabled = trafficStore.enabled,
        ),
    )
    val state: StateFlow<DevicesUiState> = _state.asStateFlow()

    private var latest: ClientSnapshot? = null
    private var refreshJob: Job? = null

    init {
        // 行程被系統回收後服務不一定還在，開啟畫面時確保它在執行
        RoutingRuntime.sync(application)
        viewModelScope.launch {
            RoutingRuntime.status.collect { status -> _state.update { it.copy(routingStatus = status) } }
        }
        viewModelScope.launch {
            RoutingRuntime.traffic.collect { traffic -> _state.update { it.copy(traffic = traffic) } }
        }
        // 各功能的開關在 Shizuku 模式下一律讀到關閉，模式變動時重新讀取
        viewModelScope.launch { PrivilegeSettings.mode.collect { reloadSettings() } }
        // 網頁設定改了儲存的設定時，畫面跟著更新
        viewModelScope.launch { RoutingRuntime.settingsChanges.collect { reloadSettings() } }
    }

    /** 由畫面定期呼叫；前一次還沒結束時直接略過。 */
    fun refresh() {
        if (refreshJob?.isActive == true || _state.value.busy) return
        refreshJob = viewModelScope.launch {
            try {
                show(intranetStore.mergeLeases(controller.clients()))
                _state.update { it.copy(failure = null) }
            } catch (exception: Exception) {
                _state.update { it.copy(loaded = true, failure = exception.message ?: exception.toString()) }
            }
        }
    }

    fun rename(mac: String, nickname: String) {
        store.setNickname(mac, nickname)
        latest?.let(::show)
    }

    fun setBlocked(mac: String, blocked: Boolean) {
        val current = latest ?: return
        val updated = if (blocked) current.blockedMacs + mac else current.blockedMacs - mac
        _state.update { it.copy(busy = true, failure = null) }
        viewModelScope.launch {
            try {
                refreshJob?.join()
                controller.setBlocked(updated.distinct())
                show(intranetStore.mergeLeases(controller.clients()))
            } catch (exception: Exception) {
                _state.update { it.copy(failure = exception.message ?: exception.toString()) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /** 暫時中斷連線，細節見 [HotspotActions.kick]；冷卻期間不佔用忙碌狀態。 */
    fun disconnect(mac: String) {
        val current = latest ?: return
        if (mac in current.blockedMacs) return
        _state.update { it.copy(busy = true, failure = null) }
        viewModelScope.launch {
            try {
                refreshJob?.join()
                HotspotActions.kick(controller, mac) { failure ->
                    if (failure != null) {
                        _state.update { it.copy(failure = failure.message ?: failure.toString()) }
                    } else {
                        withContext(Dispatchers.Main) { refresh() }
                    }
                }
                show(intranetStore.mergeLeases(controller.clients()))
            } catch (exception: Exception) {
                _state.update { it.copy(failure = exception.message ?: exception.toString()) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun setRoutingEnabled(enabled: Boolean) {
        routingStore.enabled = enabled
        _state.update { it.copy(routingEnabled = enabled) }
        RoutingRuntime.sync(getApplication())
    }

    fun setTrafficEnabled(enabled: Boolean) {
        trafficStore.enabled = enabled
        _state.update { it.copy(trafficEnabled = enabled) }
        RoutingRuntime.sync(getApplication())
    }

    fun resetTraffic() = RoutingRuntime.resetTraffic()

    fun setLimit(mac: String, limit: TrafficLimit) {
        trafficStore.setLimit(mac, limit)
        latest?.let(::show)
        RoutingRuntime.requestApply()
    }

    fun setIntranetEnabled(enabled: Boolean) {
        intranetStore.enabled = enabled
        _state.update { it.copy(intranetEnabled = enabled) }
        RoutingRuntime.sync(getApplication())
    }

    /** 回傳 false 代表位址不合法，設定沒有變更。 */
    fun setGateway(gateway: String): Boolean {
        if (!isValidGateway(gateway)) return false
        intranetStore.gateway = gateway
        _state.update { it.copy(gateway = gateway) }
        RoutingRuntime.requestApply()
        return true
    }

    /** 傳入空白代表取消固定 IP；回傳 false 代表位址不在內網網段內。 */
    fun setStaticIp(mac: String, ip: String): Boolean {
        val trimmed = ip.trim()
        if (trimmed.isNotEmpty() && !isAssignableAddress(intranetStore.gateway, trimmed)) return false
        intranetStore.setStaticLease(mac, trimmed.ifEmpty { null })
        latest?.let(::show)
        RoutingRuntime.requestApply()
        return true
    }

    fun setDefaultEgress(egress: Egress) {
        routingStore.defaultEgress = egress
        _state.update { it.copy(defaultEgress = egress) }
        RoutingRuntime.requestApply()
    }

    fun setPolicy(mac: String, policy: DevicePolicy) {
        routingStore.setPolicy(mac, policy)
        latest?.let(::show)
        RoutingRuntime.requestApply()
    }

    private fun show(snapshot: ClientSnapshot) {
        latest = snapshot
        val listing = directory.list(snapshot)
        _state.update { previous ->
            previous.copy(
                loaded = true,
                connected = listing.connected,
                blocked = listing.blocked,
                offline = listing.offline,
                resolvedEgress = resolver.resolve(snapshot.downstream?.iface),
            )
        }
    }

    /** 重新讀取各功能的開關與全域設定，例如網頁設定修改之後。 */
    private fun reloadSettings() {
        _state.update {
            it.copy(
                rootFeatures = PrivilegeSettings.rootFeaturesAvailable,
                routingEnabled = routingStore.enabled,
                defaultEgress = routingStore.defaultEgress,
                intranetEnabled = intranetStore.enabled,
                gateway = intranetStore.gateway,
                trafficEnabled = trafficStore.enabled,
            )
        }
        latest?.let(::show)
    }
}
