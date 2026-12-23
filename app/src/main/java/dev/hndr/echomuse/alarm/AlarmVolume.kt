package dev.hndr.echomuse.alarm

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

internal object AlarmVolume {
    const val DEFAULT = 50
    const val STEP = 5

    fun clamp(percent: Int) = percent.coerceIn(1, 100)

    // The ringtone loops at the last level until the call or ring changes.
    fun quietLevels(inCall: Boolean): Flow<Boolean> {
        if (inCall) return flowOf(true)
        return flow {
            while (true) {
                emit(false)
                delay(4_000L)
                // Leave room for the wake word over the built-in speaker.
                emit(true)
                delay(2_500L)
            }
        }
    }

    // A quadratic fader gives finer adjustments near the quiet end. Never change
    // system volume, so other apps and Muse calls keep their own settings.
    fun gain(percent: Int, quiet: Boolean = false): Float {
        val level = clamp(percent) / 100f
        return level * level * if (quiet) 0.35f else 1f
    }
}
