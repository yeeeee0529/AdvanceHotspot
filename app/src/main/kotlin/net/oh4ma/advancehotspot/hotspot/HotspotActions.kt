package net.oh4ma.advancehotspot.hotspot

import android.content.Context
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.oh4ma.advancehotspot.routing.RoutingRuntime

/** App 畫面與網頁設定共用的熱點操作，兩邊的行為才會一致。 */
object HotspotActions {
    /** 暫時中斷連線的冷卻時間（三分鐘）。 */
    const val KICK_HOLD_MS = 3 * 60 * 1000L

    /** 開關熱點並等待結果；熱點關閉時路由服務與通知一併停止，開啟時再帶起來。 */
    suspend fun setEnabled(context: Context, controller: HotspotController, enabled: Boolean): HotspotStatus {
        val status = if (enabled) {
            controller.start()
            controller.awaitApState(ApState.ENABLED)
        } else {
            controller.stop()
            controller.awaitApState(ApState.DISABLED)
        }
        // 剛切換完系統的網路共用狀態可能還沒更新，因此直接傳入結果
        RoutingRuntime.sync(context, hotspotOn = status.isEnabled)
        return status
    }

    /**
     * 寫入設定；熱點開啟中時重新啟動讓新設定生效。呼叫前須先通過 [validate]。
     *
     * 重新啟動期間不呼叫 [RoutingRuntime.sync] 關閉服務，服務（與其中的網頁設定）會持續執行。
     */
    suspend fun applyConfig(context: Context, controller: HotspotController, config: HotspotConfig): HotspotStatus {
        val wasEnabled = controller.status().isEnabled
        controller.applyConfig(config)
        if (!wasEnabled) return controller.status()
        controller.stop()
        controller.awaitApState(ApState.DISABLED)
        controller.start()
        val status = controller.awaitApState(ApState.ENABLED)
        RoutingRuntime.sync(context, hotspotOn = status.isEnabled)
        return status
    }

    /**
     * 暫時中斷連線：封鎖裝置讓系統踢除它，冷卻 [KICK_HOLD_MS] 後只把這台從封鎖名單移除，裝置才能重連。
     * 冷卻期間對其他裝置所做的封鎖變更不受影響。裝置已在封鎖名單中時不做任何事並回傳 false。
     *
     * @param onReleased 冷卻結束、解除封鎖之後呼叫；失敗時帶入例外。
     */
    suspend fun kick(
        controller: HotspotController,
        mac: String,
        onReleased: suspend (Exception?) -> Unit = {},
    ): Boolean {
        val blocked = controller.clients().blockedMacs
        if (mac in blocked) return false
        controller.setBlocked((blocked + mac).distinct())
        // 冷卻結束一定要解除，即使畫面或網頁連線已經離開，因此放在不會被取消的範圍內
        @OptIn(DelicateCoroutinesApi::class)
        GlobalScope.launch {
            delay(KICK_HOLD_MS)
            val failure = try {
                val current = controller.clients().blockedMacs
                if (mac in current) controller.setBlocked((current - mac).distinct())
                null
            } catch (exception: Exception) {
                exception
            }
            onReleased(failure)
        }
        return true
    }
}
