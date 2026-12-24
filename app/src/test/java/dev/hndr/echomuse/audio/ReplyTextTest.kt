package dev.hndr.echomuse.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyTextTest {
    @Test fun hidesVoiceFiles() {
        val body = "明日の天気を確認します。"
        for (voice in listOf("[voice](sandbox://irodori/reply_voice2.wav)",
            "[voice]\n(sandbox:/irodori/reply.wav)", "sandbox:/mnt/data/sample.mp3", "[音声](https://a.example/clip.mp3)")) {
            assertEquals(body, visibleReply("$body\n\n$voice"))
        }
    }
}
