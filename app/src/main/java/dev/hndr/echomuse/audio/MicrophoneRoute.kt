package dev.hndr.echomuse.audio

/** A Bluetooth playback device alone is not evidence of a working microphone. */
enum class MicInput { NONE, BUILT_IN, HEADSET, OTHER }

data class MicStatus(
    val input: MicInput = MicInput.NONE,
    val connecting: Boolean = false,
    val unavailable: Boolean = false,
    val muted: Boolean = false,
    val silentHeadset: Boolean = false,
    val switchUnavailable: Boolean = false,
)

internal enum class RouteAction { REQUEST, RELEASE, KEEP }

/**
 * Owned by the recording loop. An SCO broadcast only authorizes a routing attempt.
 * Only AudioRecord can confirm the input. Never retry a failed request on every frame.
 */
internal class MicrophoneRoute {
    private enum class Phase { IDLE, REQUESTED, CONNECTED, FAILED }
    private var phase = Phase.IDLE
    private var deadline = 0L
    private var retryAt = 0L
    private var retryDelay = FIRST_RETRY
    private var connectedAt = 0L
    val gate = MicFrameGate()

    private companion object {
        const val FIRST_RETRY = 3_000L
        const val SLOW_RETRY = 30_000L
        const val MAX_RETRY = 300_000L
    }

    val requested get() = phase == Phase.REQUESTED || phase == Phase.CONNECTED
    val connecting get() = phase == Phase.REQUESTED
    val failed get() = phase == Phase.FAILED

    fun retry() {
        if (failed && !gate.silentBuiltIn) {
            phase = Phase.IDLE
            retryDelay = FIRST_RETRY
        }
    }

    fun update(
        now: Long, automatic: Boolean, headset: Boolean, muted: Boolean,
        transportReady: Boolean, routed: Boolean, recording: Boolean,
        alarmPlaying: Boolean = false, switchUnavailable: Boolean = false,
    ): RouteAction {
        if (!automatic || !headset || muted || alarmPlaying) {
            val release = requested
            phase = Phase.IDLE
            retryDelay = FIRST_RETRY
            return if (release) RouteAction.RELEASE else RouteAction.KEEP
        }
        // Brief digital silence on return to the built-in mic is not a user
        // action. Keep a pending retry and its backoff across the mute.
        if (gate.silentBuiltIn) {
            if (!requested) return RouteAction.KEEP
            phase = Phase.IDLE
            return RouteAction.RELEASE
        }
        // With no switch signal, do not leave the built-in input before we
        // can tell silence at boot (or after a disconnect) from a live mic.
        val canRequest = recording && (!switchUnavailable || gate.liveBuiltIn)
        when (phase) {
            Phase.IDLE -> if (canRequest) return request(now)
            Phase.REQUESTED -> {
                if (transportReady && routed) {
                    phase = Phase.CONNECTED
                    connectedAt = now
                } else if (now >= deadline) return fail(now)
            }
            Phase.CONNECTED -> {
                if (now - connectedAt >= SLOW_RETRY) retryDelay = FIRST_RETRY
                if (!transportReady || !routed) return fail(now)
            }
            Phase.FAILED -> if (canRequest && now >= retryAt) return request(now)
        }
        return RouteAction.KEEP
    }

    private fun request(now: Long): RouteAction {
        deadline = now + 6000
        phase = Phase.REQUESTED
        return RouteAction.REQUEST
    }

    fun fail(now: Long, silent: Boolean = false): RouteAction {
        // A brief reconnect is useful for a dropped call. A silent or flapping
        // route needs a longer pause even if SCO itself reported CONNECTED.
        if (silent) retryDelay = maxOf(retryDelay, SLOW_RETRY)
        phase = Phase.FAILED
        retryAt = now + retryDelay
        retryDelay = (retryDelay * 2).coerceIn(SLOW_RETRY, MAX_RETRY)
        return RouteAction.RELEASE
    }
}

/** Notify on a verified transition, never on an intermediate NONE or a mute. */
internal class MicNotice {
    private var previous = MicInput.NONE
    private var reported = false

    fun update(automatic: Boolean, status: MicStatus): String? {
        if (!automatic || status.muted) {
            previous = MicInput.NONE
            reported = false
            return null
        }
        if (status.input == MicInput.NONE) return null
        val fallback = previous == MicInput.HEADSET && status.input == MicInput.BUILT_IN
        previous = status.input
        if (status.input == MicInput.HEADSET || (!status.unavailable && !status.connecting)) reported = false
        if (status.input != MicInput.BUILT_IN) return null
        if (fallback || (!reported && status.unavailable)) {
            reported = true
            return if (fallback) "本体マイクに切り替えました" else "ヘッドフォンのマイクを使えないため、本体マイクを使用中です"
        }
        return null
    }
}

/**
 * On athena the SCO transport and AudioRecord can both report success while the
 * driver supplies nothing but zeroes. Confirm a signal before advertising the mic.
 * Once confirmed, a quiet or locally muted headset must not activate a room mic.
 */
internal class HeadsetSignal {
    private var firstFrame: Long? = null
    private var verified = false

    enum class Result { WAITING, LIVE, UNAVAILABLE }

    companion object {
        // The athena I2S line idles at ±1 and can begin with a 0x5555 fill pattern.
        // Require variation within a frame before declaring a live headset.
        fun idlePattern(samples: ShortArray): Boolean {
            var low = Int.MAX_VALUE
            var high = Int.MIN_VALUE
            for (sample in samples) {
                val value = sample.toInt()
                if (value == 0x5555 || value == 0xaaaa.toShort().toInt()) continue
                low = minOf(low, value)
                high = maxOf(high, value)
                if (high - low > 6) return false
            }
            return true
        }
    }

    fun reset() {
        firstFrame = null
        verified = false
    }

    fun check(now: Long, zero: Boolean): Result {
        if (!zero) verified = true
        if (verified) return Result.LIVE
        val since = firstFrame ?: now.also { firstFrame = it }
        return if (now - since >= 2000L) Result.UNAVAILABLE else Result.WAITING
    }
}

/** Route changes can generate digital zeros. Those are neither speech nor a privacy switch. */
internal class MicFrameGate {
    private var input = MicInput.NONE
    private var settleUntil = 0L
    private var zeroFrames = 0
    var liveBuiltIn = false
        private set
    var silentBuiltIn = false
        private set

    fun accept(now: Long, status: MicStatus, zero: Boolean): Boolean {
        if (status.input != input || status.connecting || status.muted) {
            input = status.input
            settleUntil = now + 600
            zeroFrames = 0
        }
        val live = input != MicInput.NONE && !status.muted
        if (live && zero && !status.connecting && now >= settleUntil) zeroFrames++ else zeroFrames = 0
        liveBuiltIn = input == MicInput.BUILT_IN && live && !zero
        // An intermediate NONE or late SCO frame cannot release a privacy mute.
        if (liveBuiltIn) silentBuiltIn = false
        if (input == MicInput.BUILT_IN && zeroFrames >= 15) silentBuiltIn = true
        return live && !silentBuiltIn && (!zero || (!status.connecting && now >= settleUntil))
    }
}
