package net.oh4ma.advancehotspot.devices

import net.oh4ma.advancehotspot.hotspot.ClientSnapshot
import net.oh4ma.advancehotspot.intranet.IntranetStore
import net.oh4ma.advancehotspot.intranet.buildHostEntries
import net.oh4ma.advancehotspot.intranet.fqdnOf
import net.oh4ma.advancehotspot.intranet.isAssignableAddress
import net.oh4ma.advancehotspot.routing.DevicePolicy
import net.oh4ma.advancehotspot.routing.RoutingStore
import net.oh4ma.advancehotspot.traffic.TrafficLimit
import net.oh4ma.advancehotspot.traffic.TrafficStore

data class DeviceItem(
    val mac: String,
    val ip: String?,
    val hostname: String?,
    val nickname: String?,
    val policy: DevicePolicy,
    /** 這台裝置在內網中的完整名稱，例如 `nas.lan`。 */
    val localName: String? = null,
    val staticIp: String? = null,
    val limit: TrafficLimit = TrafficLimit(),
)

/** 依目前連線狀態與已儲存設定整理出的三組裝置清單。 */
data class DeviceListing(
    val connected: List<DeviceItem>,
    val blocked: List<DeviceItem>,
    /** 目前不在線上、但存有路由策略或固定 IP 的裝置。 */
    val offline: List<DeviceItem>,
)

/** 裝置清單的整理邏輯；App 畫面與網頁設定共用，兩邊顯示的內容才會一致。 */
class DeviceDirectory(
    private val deviceStore: DeviceStore,
    private val routingStore: RoutingStore,
    private val intranetStore: IntranetStore,
    private val trafficStore: TrafficStore,
) {
    fun list(snapshot: ClientSnapshot): DeviceListing {
        snapshot.clients.forEach { client ->
            client.hostname?.let { deviceStore.rememberHostname(client.mac, it) }
        }
        val blocked = snapshot.blockedMacs.toSet()
        val policies = routingStore.policies()
        val connectedMacs = snapshot.clients.map { it.mac }.toSet()
        val staticLeases = intranetStore.staticLeases()
        val limits = trafficStore.limits()
        // 與服務產生名稱檔時使用相同的規則，顯示的名稱才會與實際可解析的一致
        val hosts = if (intranetStore.enabled) {
            val gateway = intranetStore.gateway
            buildHostEntries(
                gateway,
                snapshot.clients.filter { it.ip != null && isAssignableAddress(gateway, it.ip) }.map { client ->
                    client.ip!! to listOf(deviceStore.nickname(client.mac), client.hostname)
                },
            )
        } else {
            emptyList()
        }
        return DeviceListing(
            // 被封鎖的裝置在被踢除前可能還短暫留在連線清單，只顯示在封鎖區
            connected = snapshot.clients.filter { it.mac !in blocked }.map { client ->
                DeviceItem(
                    mac = client.mac,
                    ip = client.ip,
                    hostname = client.hostname,
                    nickname = deviceStore.nickname(client.mac),
                    policy = policies[client.mac] ?: DevicePolicy(),
                    localName = hosts.fqdnOf(client.ip),
                    staticIp = staticLeases[client.mac],
                    limit = limits[client.mac] ?: TrafficLimit(),
                )
            },
            blocked = snapshot.blockedMacs.map { mac ->
                DeviceItem(
                    mac,
                    null,
                    deviceStore.lastHostname(mac),
                    deviceStore.nickname(mac),
                    policies[mac] ?: DevicePolicy(),
                )
            },
            offline = (policies.keys + staticLeases.keys).distinct()
                .filter { it !in connectedMacs && it !in blocked }
                .map { mac ->
                    DeviceItem(
                        mac = mac,
                        ip = null,
                        hostname = deviceStore.lastHostname(mac),
                        nickname = deviceStore.nickname(mac),
                        policy = policies[mac] ?: DevicePolicy(),
                        staticIp = staticLeases[mac],
                    )
                },
        )
    }
}
