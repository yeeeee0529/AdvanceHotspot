package net.oh4ma.advancehotspot.helper

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.os.Process
import android.util.Base64
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/**
 * 以 `app_process` 啟動、用 shell 身分（uid 2000）執行的指令列進入點。
 *
 * 熱點相關的隱藏 API 會檢查呼叫端的套件名稱與 uid 是否相符，root（uid 0）沒有對應套件而會被拒絕；
 * `com.android.shell` 則同時擁有 `NETWORK_SETTINGS` 與 `TETHER_PRIVILEGED`，所以由 root 降權成 shell 來呼叫。
 * 這個行程不經過 zygote，因此不受隱藏 API 限制。
 *
 * 結果固定以一行 `RESPONSE_PREFIX + JSON` 輸出到 stdout。
 */
// 整個 helper 的目的就是呼叫隱藏 API，且只針對單一 Android 版本
@SuppressLint("PrivateApi")
object HelperMain {
    const val RESPONSE_PREFIX = "AHRESULT:"

    /** `watch` 指令每次狀態變動輸出一行，以此為前綴。 */
    const val EVENT_PREFIX = "AHEVENT:"
    private const val SHELL_PACKAGE = "com.android.shell"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "relay") relay(args)
        val response = try {
            // 一般 app 不該呼叫，但這個行程沒有框架代為建立主執行緒的 Looper
            @Suppress("DEPRECATION")
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val bridge = SoftApBridge(createShellContext())
            if (args.firstOrNull() == "watch") {
                bridge.startWatching { event ->
                    println(EVENT_PREFIX + event)
                    System.out.flush()
                }
                // 父行程關閉管線時 stdin 會讀到 EOF，藉此跟著結束，不留下孤兒行程
                while (System.`in`.read() != -1) {
                    // 輸入內容本身沒有意義，只等待 EOF
                }
                exitProcess(0)
            }
            execute(bridge, args)
        } catch (throwable: Throwable) {
            failure(throwable)
        }
        println(RESPONSE_PREFIX + response)
        System.out.flush()
        exitProcess(if (response.optBoolean("ok")) 0 else 1)
    }

    /**
     * `relay <對外連接埠> <app 內部連接埠>`：網頁設定的轉接，見 [WebRelay]。
     * 綁定成功時輸出 `EVENT_PREFIX + ready`；之後一直執行到 stdin 讀到 EOF（父行程關閉管線）。
     * 綁定失敗則輸出一般的錯誤回應後結束。
     */
    private fun relay(args: Array<String>): Nothing {
        val relay = try {
            val publicPort = args.getOrNull(1)?.toIntOrNull() ?: throw IllegalArgumentException("Missing public port")
            val internalPort = args.getOrNull(2)?.toIntOrNull() ?: throw IllegalArgumentException("Missing internal port")
            WebRelay(publicPort, internalPort)
        } catch (throwable: Throwable) {
            println(RESPONSE_PREFIX + failure(throwable))
            exitProcess(1)
        }
        val server = try {
            relay.bind()
        } catch (throwable: Throwable) {
            println(RESPONSE_PREFIX + failure(throwable))
            System.out.flush()
            exitProcess(1)
        }
        // app_process 預設遇到未捕捉的例外會直接結束行程；改成輸出錯誤，讓 app 知道原因
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            println(RESPONSE_PREFIX + failure(throwable))
            System.out.flush()
            exitProcess(1)
        }
        println(EVENT_PREFIX + "ready")
        System.out.flush()
        Thread({ relay.serve(server) }, "relay-accept").apply { isDaemon = true }.start()
        while (System.`in`.read() != -1) {
            // 只等待 EOF
        }
        exitProcess(0)
    }

    /** 執行 `watch` 以外的單次指令，回傳含 `ok` 欄位的回應；root 的指令列與 Shizuku 的 UserService 共用。 */
    fun execute(bridge: SoftApBridge, args: Array<String>): JSONObject = try {
        val result = when (val command = args.firstOrNull()) {
            "status" -> bridge.status()
            "set-config" -> bridge.applyConfig(decodeJsonArgument(args))
            "clients" -> bridge.clients()
            "set-blocked" -> bridge.setBlocked(decodeJsonArgument(args))
            "start" -> bridge.start()
            "stop" -> bridge.stop()
            else -> throw IllegalArgumentException("Unknown command: $command")
        }
        result.put("ok", true)
    } catch (throwable: Throwable) {
        failure(throwable)
    }

    private fun failure(throwable: Throwable): JSONObject =
        JSONObject().put("ok", false).put("error", unwrap(throwable).toString())

    private fun decodeJsonArgument(args: Array<String>): JSONObject {
        val encoded = args.getOrNull(1) ?: throw IllegalArgumentException("Missing base64 JSON argument")
        return JSONObject(String(Base64.decode(encoded, Base64.URL_SAFE), Charsets.UTF_8))
    }

    /**
     * 取得以 `com.android.shell` 身分對外呼叫的 Context。
     *
     * 由系統 Context 衍生出來的套件 Context 會沿用 `android` 作為 op package name，
     * 系統服務比對 uid 時會拒絕，因此另外包一層覆寫身分。
     */
    fun createShellContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        // Shizuku 的 UserService 行程啟動時已建立過 ActivityThread，重複建立會失敗，所以先沿用現有的
        val activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            ?: activityThreadClass.getMethod("systemMain").invoke(null)
        val systemContext = activityThreadClass.getMethod("getSystemContext").invoke(activityThread) as Context
        return ShellContext(systemContext.createPackageContext(SHELL_PACKAGE, 0))
    }

    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getOpPackageName(): String = SHELL_PACKAGE

        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()
    }

    private tailrec fun unwrap(throwable: Throwable): Throwable {
        val cause = (throwable as? InvocationTargetException)?.targetException ?: return throwable
        return unwrap(cause)
    }
}
