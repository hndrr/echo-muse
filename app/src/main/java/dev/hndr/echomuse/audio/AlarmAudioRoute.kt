package dev.hndr.echomuse.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The main thread owns alarm playback. Only the capture loop touches AudioManager. */
internal class AlarmAudioRoute {
    @Volatile var ringing = false
    @Volatile var previewing = false
    val active get() = ringing || previewing
    private val sco = MutableStateFlow(false)

    // Publish before checking active, so even a simultaneous alarm either sees
    // this request and waits for release, or prevents it from starting.
    fun beginSco(): Boolean {
        sco.value = true
        if (!active) return true
        endSco()
        return false
    }

    fun endSco() {
        sco.value = false
    }

    suspend fun awaitSpeaker() {
        // Never suppress an alarm if the audio driver stalls.
        if (sco.value) withTimeoutOrNull(1_000L) { sco.first { !it } }
    }
}
