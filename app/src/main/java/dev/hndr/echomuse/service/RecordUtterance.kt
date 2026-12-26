package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.MicResampler
import dev.hndr.echomuse.audio.MuseVoiceNote
import dev.hndr.echomuse.audio.SpeechDetector
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel

internal suspend fun recordUtterance(source: ReceiveChannel<ByteArray>, seconds: Int, onSpeech: () -> Unit): ByteArray? {
    val note = MuseVoiceNote()
    val resampler = MicResampler()
    var frames = 0
    SpeechDetector().use { detector ->
        for (raw in source) {
            currentCoroutineContext().ensureActive()
            val frame = resampler.convert(raw)
            val speech = detector.speech(frame)
            val wasRecording = note.recording
            val result = note.push(frame, speech)
            if (!wasRecording && note.recording) withContext(Dispatchers.Main.immediate) { onSpeech() }
            if (result != null) return result
            if (++frames >= seconds * 25 && !speech && !note.recording) return null
        }
        throw DuoProblem("マイクの聞き取りが停止しました。")
    }
}
