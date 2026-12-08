package net.oh4ma.advancehotspot.web

import java.security.SecureRandom

/**
 * 登入後的工作階段，只存在記憶體中：伺服器重新啟動（熱點重開、更換密碼或連接埠）後需要重新登入。
 * 每次使用都會延長期限。
 */
class WebSessions(
    private val clock: () -> Long,
    private val random: SecureRandom = SecureRandom(),
    private val ttlMs: Long = SESSION_TTL_MS,
) {
    private val expiries = mutableMapOf<String, Long>()

    @Synchronized
    fun create(): String {
        val now = clock()
        expiries.entries.removeAll { it.value <= now }
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        expiries[token] = now + ttlMs
        return token
    }

    @Synchronized
    fun validate(token: String?): Boolean {
        if (token == null) return false
        val now = clock()
        val expiry = expiries[token] ?: return false
        if (expiry <= now) {
            expiries.remove(token)
            return false
        }
        expiries[token] = now + ttlMs
        return true
    }

    @Synchronized
    fun remove(token: String?) {
        if (token != null) expiries.remove(token)
    }

    companion object {
        const val SESSION_TTL_MS = 12 * 60 * 60 * 1000L
        private const val TOKEN_BYTES = 32
    }
}

/** 同一個來源位址連續輸錯密碼 [maxFailures] 次後，暫停接受它的登入 [lockMs]。 */
class LoginThrottle(
    private val clock: () -> Long,
    private val maxFailures: Int = MAX_FAILURES,
    private val lockMs: Long = LOCK_MS,
) {
    private class Entry(var failures: Int, var lockedUntil: Long)

    private val entries = mutableMapOf<String, Entry>()

    /** 還要等多久才能再試；0 代表可以登入。 */
    @Synchronized
    fun remainingLockMs(address: String): Long {
        val entry = entries[address] ?: return 0
        return (entry.lockedUntil - clock()).coerceAtLeast(0)
    }

    @Synchronized
    fun recordFailure(address: String) {
        val entry = entries.getOrPut(address) { Entry(0, 0) }
        entry.failures += 1
        if (entry.failures >= maxFailures) {
            entry.failures = 0
            entry.lockedUntil = clock() + lockMs
        }
    }

    @Synchronized
    fun recordSuccess(address: String) {
        entries.remove(address)
    }

    companion object {
        const val MAX_FAILURES = 5
        const val LOCK_MS = 5 * 60 * 1000L
    }
}
