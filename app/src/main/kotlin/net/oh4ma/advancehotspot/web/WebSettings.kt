package net.oh4ma.advancehotspot.web

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class WebConfig(
    val enabled: Boolean = false,
    val port: Int = WebSettings.DEFAULT_PORT,
    val hasPassword: Boolean = false,
    /** 每次更換密碼都會改變，伺服器據此讓舊的登入失效。 */
    val passwordStamp: String = "",
)

/** 網頁設定伺服器目前的狀態，給 App 畫面顯示。 */
sealed interface WebServerState {
    data object Stopped : WebServerState

    data class Running(val port: Int) : WebServerState

    /** 通常是連接埠已被其他程式占用。 */
    data class Failed(val message: String) : WebServerState
}

/** 網頁設定的開關、連接埠與密碼；由 [net.oh4ma.advancehotspot.App] 在啟動時初始化。 */
object WebSettings {
    const val DEFAULT_PORT = 8080
    const val MIN_PASSWORD_LENGTH = 8
    val PORT_RANGE = 1024..65535

    private const val PREFERENCES = "web"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PORT = "port"
    private const val KEY_PASSWORD_HASH = "password_hash"

    /** 明文只給 App 畫面顯示；網頁登入仍以雜湊驗證。 */
    private const val KEY_PASSWORD = "password"

    private lateinit var preferences: SharedPreferences
    private val _config = MutableStateFlow(WebConfig())
    val config: StateFlow<WebConfig> = _config.asStateFlow()

    val serverState = MutableStateFlow<WebServerState>(WebServerState.Stopped)

    fun init(context: Context) {
        preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        publish()
    }

    /** 沒有設定密碼時不能開啟；回傳 false 代表沒有變更。 */
    fun setEnabled(enabled: Boolean): Boolean {
        if (enabled && !_config.value.hasPassword) return false
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        publish()
        return true
    }

    /** 回傳 false 代表連接埠不在 [PORT_RANGE] 內。 */
    fun setPort(port: Int): Boolean {
        if (port !in PORT_RANGE) return false
        preferences.edit().putInt(KEY_PORT, port).apply()
        publish()
        return true
    }

    /** 計算雜湊需要一點時間，請在背景執行緒呼叫；回傳 false 代表密碼太短。 */
    fun setPassword(password: String): Boolean {
        if (password.length < MIN_PASSWORD_LENGTH) return false
        preferences.edit()
            .putString(KEY_PASSWORD_HASH, PasswordHash.create(password))
            .putString(KEY_PASSWORD, password)
            .apply()
        publish()
        return true
    }

    /** 目前的密碼，給 App 畫面顯示；在加入明文儲存之前設定的密碼會是 null。 */
    fun currentPassword(): String? = preferences.getString(KEY_PASSWORD, null)

    /** 計算雜湊需要一點時間，請在背景執行緒呼叫。 */
    fun verifyPassword(password: String): Boolean {
        val stored = preferences.getString(KEY_PASSWORD_HASH, null) ?: return false
        return PasswordHash.verify(stored, password)
    }

    private fun publish() {
        val hash = preferences.getString(KEY_PASSWORD_HASH, null)
        _config.value = WebConfig(
            enabled = preferences.getBoolean(KEY_ENABLED, false) && hash != null,
            port = preferences.getInt(KEY_PORT, DEFAULT_PORT).takeIf { it in PORT_RANGE } ?: DEFAULT_PORT,
            hasPassword = hash != null,
            passwordStamp = hash?.substringAfter(':')?.substringBefore(':').orEmpty(),
        )
    }
}

/**
 * 以 PBKDF2-HMAC-SHA256 儲存密碼，格式為 `迭代次數:salt:雜湊`（後兩者為 Base64）。
 * 網頁登入只比對雜湊；明文另存於 App 私有設定，只用來在 App 畫面顯示。
 */
object PasswordHash {
    private const val ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    fun create(password: String, random: SecureRandom = SecureRandom()): String {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val encoder = Base64.getEncoder()
        return "$ITERATIONS:${encoder.encodeToString(salt)}:${encoder.encodeToString(derive(password, salt, ITERATIONS))}"
    }

    fun verify(stored: String, password: String): Boolean {
        val parts = stored.split(':')
        if (parts.size != 3) return false
        val iterations = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return false
        val decoder = Base64.getDecoder()
        val (salt, expected) = try {
            decoder.decode(parts[1]) to decoder.decode(parts[2])
        } catch (exception: IllegalArgumentException) {
            return false
        }
        // 固定時間比較，避免從回應時間推測內容
        return MessageDigest.isEqual(derive(password, salt, iterations), expected)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
