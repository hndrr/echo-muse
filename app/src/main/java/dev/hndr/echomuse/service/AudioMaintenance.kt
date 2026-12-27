package dev.hndr.echomuse.service

import android.os.SystemClock

/** Called under the same runtime lock that starts calls. Never renew an expired reservation. */
internal class AudioMaintenance {
    private var owner: String? = null
    private var expiresAt = 0L

    fun active(now: Long = SystemClock.elapsedRealtime()) = owner != null && now < expiresAt

    fun update(operation: String, id: String, now: Long, idle: Boolean): Boolean {
        if (!id.matches(Regex("[0-9a-f]{32}"))) return false
        when (operation) {
            "acquire" -> if (!idle || active(now)) return false
            "renew" -> if (!idle || !active(now) || owner != id) return false
            "release" -> {
                if (owner != id) return false
                owner = null
                return true
            }
            else -> return false
        }
        owner = id
        expiresAt = now + 120_000
        return true
    }
}
