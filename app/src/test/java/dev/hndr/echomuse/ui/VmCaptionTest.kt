package dev.hndr.echomuse.ui

import dev.hndr.echomuse.service.WebChatReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VmCaptionTest {
    private val clip = WebChatReply("", listOf(flowOf(byteArrayOf(1))), fromNotice = true)
    private val preview = WebChatReply("短い返事", emptyList(), fromNotice = true)
    private val final = WebChatReply("短い返事。", emptyList())

    @Test fun captionChangesInPlaceBeforeTheVoiceFinishes() = runBlocking {
        withTimeout(3000) {
            val replies = Channel<WebChatReply>(4)
            val playing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val displayed = CompletableDeferred<Unit>()
            val updates = mutableListOf<Pair<String, Boolean>>()
            val job = launch {
                presentVmReplies(replies, { line, replace ->
                    updates.add(line.text to replace)
                    if (!line.fromNotice) displayed.complete(Unit)
                }) {
                    playing.complete(Unit)
                    release.await()
                }
            }
            replies.send(clip)
            playing.await()
            replies.send(preview)
            replies.send(final)
            replies.send(preview)
            replies.close()
            displayed.await()
            assertTrue(job.isActive)
            release.complete(Unit)
            job.join()
            assertEquals(listOf("短い返事" to false, "短い返事。" to true), updates)
        }
    }

    @Test fun noSidecarStillShowsChatTextDuringPlaybackAndInterruptStopsAudio() = runBlocking {
        withTimeout(3000) {
            val replies = Channel<WebChatReply>(4)
            val playing = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val shown = CompletableDeferred<String>()
            val job = launch {
                presentVmReplies(replies, { line, replace ->
                    assertFalse(replace)
                    shown.complete(line.text)
                }) {
                    try {
                        playing.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
            }
            replies.send(clip)
            playing.await()
            replies.send(final)
            assertEquals(final.text, shown.await())
            job.cancelAndJoin()
            assertTrue(stopped.isCompleted)
        }
    }
}
