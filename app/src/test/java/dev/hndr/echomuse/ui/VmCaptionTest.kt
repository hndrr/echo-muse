package dev.hndr.echomuse.ui

import dev.hndr.echomuse.service.WebChatReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
                presentVmReplies(replies, { update ->
                    val line = update.caption ?: return@presentVmReplies
                    val replace = update.replace
                    updates.add(line.text to replace)
                    if (!line.fromNotice) displayed.complete(Unit)
                }) { _, started ->
                    started()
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
                presentVmReplies(replies, { update ->
                    val line = update.caption ?: return@presentVmReplies
                    assertFalse(update.replace)
                    shown.complete(line.text)
                }) { _, started ->
                    started()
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

    @Test fun earlyTextWaitsForPlaybackHeadAndFinalReplacesIt() = runTest {
        val replies = Channel<WebChatReply>(4)
        val updates = mutableListOf<VmPresentation>()
        val buffered = CompletableDeferred<Unit>()
        val start = CompletableDeferred<Unit>()
        val heard = CompletableDeferred<Unit>()
        val job = launch {
            presentVmReplies(replies, { update ->
                updates += update
                if (update.playbackStarted != null) heard.complete(Unit)
            }) { _, started ->
                buffered.complete(Unit)
                start.await()
                started()
                started()
            }
        }
        replies.send(preview)
        kotlinx.coroutines.delay(4500)
        assertTrue(updates.isEmpty())
        replies.send(clip)
        buffered.await()
        assertTrue(updates.isEmpty())
        start.complete(Unit)
        heard.await()
        assertEquals(listOf(VmPresentation(preview, false, clip)), updates)
        replies.send(final)
        replies.close()
        job.join()
        assertEquals(VmPresentation(final, true), updates.last())
        assertEquals(2, updates.size)
    }

    @Test fun finalBeforePlaybackSupersedesPreviewAndQueuedRepliesWaitTheirTurn() = runTest {
        val next = final.copy(text = "次の返事", voices = clip.voices)
        val replies = Channel<WebChatReply>(4)
        for (reply in listOf(preview, clip, final, next)) replies.send(reply)
        replies.close()
        val updates = mutableListOf<VmPresentation>()
        var plays = 0
        presentVmReplies(replies, updates::add) { _, started ->
            assertEquals(plays, updates.size)
            started()
            kotlinx.coroutines.delay(500)
            assertEquals(++plays, updates.size)
        }
        assertEquals(listOf(VmPresentation(final, false, clip), VmPresentation(next, false, next)), updates)
    }

    @Test fun textOnlyAndFailedAudioAlwaysLeaveReadableText() = runTest {
        for (audio in listOf(false, true)) {
            val replies = Channel<WebChatReply>(3)
            replies.send(preview)
            replies.send(final)
            if (audio) replies.send(clip)
            replies.close()
            val updates = mutableListOf<VmPresentation>()
            presentVmReplies(replies, updates::add) { _, _ -> assertTrue(audio) }
            assertEquals(listOf(VmPresentation(final, false)), updates)
        }
    }

    @Test fun audioNoticeGivesTheSidecarABoundedWindow() = runTest {
        val replies = Channel<WebChatReply>(3)
        val updates = mutableListOf<VmPresentation>()
        val job = launch {
            presentVmReplies(replies, updates::add) { _, started -> started() }
        }
        replies.send(clip)
        kotlinx.coroutines.delay(100)
        assertTrue(updates.isEmpty())
        replies.send(preview)
        kotlinx.coroutines.delay(10)
        assertEquals(listOf(VmPresentation(preview, false, clip)), updates)
        replies.close()
        job.join()
    }

    @Test fun cancellationWhileBufferingNeverPublishesStaleText() = runTest {
        val replies = Channel<WebChatReply>(2)
        val waiting = CompletableDeferred<Unit>()
        val job = launch {
            presentVmReplies(replies, { fail("stale presentation") }) { _, _ ->
                waiting.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        replies.send(preview)
        replies.send(clip)
        waiting.await()
        job.cancelAndJoin()
    }
}
