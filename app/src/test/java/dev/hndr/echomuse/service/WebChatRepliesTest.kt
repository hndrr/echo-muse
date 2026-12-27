package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.VmVoiceNotFound
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.MuseTurn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WebChatRepliesTest {
    private var replies = WebChatReplies(ChatReceipt("mine", "main"))
    private fun feed(name: String, id: String, text: String = "", parent: String? = null, session: String = "main", comment: Boolean = false) =
        replies.feed(JSONObject().put("type", "event").put("event", name).put("payload",
            JSONObject().put("message_id", id).put("session_id", session)
                .put("reply_to_message_id", parent).put("display_text", text).put("text", text)
                .put("metadata", JSONObject().put("is_commentary", comment))))

    @Test fun aVoiceTranscriptOnlyUpdatesOurOwnBubbleAndNeverBecomesAReply() {
        replies = WebChatReplies(ChatReceipt("mine", "main"), voiceNote = true)
        assertNull(feed("message.user", "another", "別の人"))
        assertNull(feed("message.user", "mine", "別のスレッド", session = "other"))
        assertNull(feed("message.user", "mine", "。[file:audio/wav hello.wav]"))
        val caption = feed("message.user", "mine", "こんにちは。\n[file:audio/wav workspace/user/files/voice_note-64.wav]")!!
        assertEquals("こんにちは。", caption.userTranscript)
        assertTrue(caption.text.isEmpty() && caption.voices.isEmpty() && replies.awaitingText)
        assertEquals("やあ", feed("message.assistant", "a", "やあ")?.text)
    }

    @Test fun dictionaryIsRestrictedToOurShortVoiceNoteAndWholeWords() {
        replies = WebChatReplies(ChatReceipt("mine", "main"), voiceNote = true, shortUtterance = true)
        for (text in listOf("Ummm.", "UMM!", "ummmm…")) {
            assertEquals("うん", feed("message.user", "mine", text)?.userTranscript)
        }
        for (text in listOf("Bye!", "Thankyou", "Thank you.", "THANK YOU。")) {
            assertNull(feed("message.user", "mine", text))
        }
        for (text in listOf("バイバイ", "OK!", "Thank you, Muse", "Bye って何？", "Umm, no", "はい")) {
            assertEquals(text, feed("message.user", "mine", text)?.userTranscript)
        }
        assertEquals("Bye!", feed("message.assistant", "a", "Bye!")?.text)
        replies = WebChatReplies(ChatReceipt("mine", "main"), voiceNote = true)
        assertEquals("Bye!", feed("message.user", "mine", "Bye!")?.userTranscript)
    }

    @Test fun hintIsNotDisplayedAsSpeech() {
        replies = WebChatReplies(ChatReceipt("mine", "main"), voiceNote = true, shortUtterance = true,
            voiceHint = SHORT_VOICE_HINT)
        assertNull(feed("message.user", "mine", SHORT_VOICE_HINT))
        assertNull(feed("message.user", "mine", SHORT_VOICE_HINT.take(26)))
        assertNull(feed("message.user", "mine", "$SHORT_VOICE_HINT\nBye!"))
        assertEquals("うん", feed("message.user", "mine", "$SHORT_VOICE_HINT\nUmmm.\n[file:voice.wav]")?.userTranscript)
    }

    @Test fun onlyPlaysCompletedRepliesToOurMessageOnce() {
        assertNull(feed("message.assistant", "old", "前回"))
        assertNull(feed("message.assistant", "wrong", "別の会話", "mine", "side"))
        assertNull(feed("message.assistant", "tool", "途中経過", "mine", comment = true))
        assertNull(feed("delta.text_append", "a", "考え中", "mine"))
        assertEquals("おはよう。", feed("delta.message_done", "a", "おはよう。", "mine")?.text)
        assertNull(feed("message.assistant", "a", "おはよう。", "mine"))
        assertNull(feed("message.assistant", "v", "[voice](sandbox://irodori/x.wav)", "mine"))
        assertEquals("今日は？", feed("message.assistant", "b", "今日は？", "mine")?.text)
    }

    @Test fun respectsTheUserWindowForRepliesWithoutParents() {
        feed("message.user", "mine")
        assertEquals("こんばんは。", feed("message.assistant", "a", "こんばんは。")?.text)
        feed("message.user", "other")
        assertNull(feed("message.assistant", "b", "他の人へ"))
    }

    @Test fun mp3IsSharedBetweenTheNoticeAndTheFinalReply() = runBlocking {
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flowOf(it.toByteArray()) })
        val early = replies.earlyVoice("reply_voice123.mp3")!!
        assertEquals("reply_voice123.mp3", String(early.voices.single().single()))
        val reply = feed("message.assistant", "a",
            "本文。[voice](sandbox://irodori/reply_voice123.wav)[voice](sandbox://irodori/reply_voice123.mp3)", "mine")!!
        assertEquals("本文。", reply.text)
        assertTrue(reply.voices.isEmpty())
        assertNull(replies.earlyVoice("reply_voice123.mp3"))
    }

    @Test fun vmVoiceCanArriveAfterTheCaptionAndIsNeverPlayedTwice() = runBlocking {
        val requested = mutableListOf<String>()
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { file ->
            flow {
                requested.add(file)
                emit(byteArrayOf(1))
            }
        })
        val link = "[voice]\n(sandbox://irodori/voice1.wav)"
        assertNull(feed("message.assistant", "x", link, "other"))
        assertNull(feed("message.assistant", "c", link, "mine", comment = true))
        assertNull(feed("message.assistant", "s", link, "mine", session = "other"))
        yield()
        assertTrue(requested.isEmpty())
        assertNull(feed("delta.text_append", "a", link, "mine"))
        yield()
        assertEquals(listOf("voice1.wav"), requested)
        val caption = feed("delta.message_done", "a", "こんにちは", "mine")!!
        assertEquals("こんにちは", caption.text)
        assertTrue(caption.voices.isEmpty())
        val late = feed("message.assistant", "assistant-msg-a", "こんにちは\n$link", "mine")!!
        assertEquals("", late.text)
        assertArrayEquals(byteArrayOf(1), late.voices.single().single())
        assertNull(feed("message.assistant", "a", link, "mine"))
        assertNull(feed("message.assistant", "b", link, "mine"))
        val second = feed("message.assistant", "z", "[voice](sandbox://irodori/voice2.wav)", "mine")!!
        second.voices.single().single()
        assertEquals(listOf("voice1.wav", "voice2.wav"), requested)
    }

    @Test fun replacedDraftCanNeverPlayTheWrongFile() = runBlocking {
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flowOf(it.toByteArray()) })
        assertNull(feed("delta.text_append", "a", "[voice](sandbox://irodori/draft.wav)", "mine"))
        yield()
        val row = feed("delta.message_done", "a", "[voice](sandbox://irodori/real.wav)", "mine")!!
        assertEquals("real.wav", String(row.voices.single().single()))
    }

    @Test fun earlyAudioDoesNotConsumeTheLateCaptionOrReplayTheLink() = runBlocking {
        val audio = FirstVoice(this) { flowOf(it.toByteArray()) }
        replies = WebChatReplies(ChatReceipt("mine", "main"), audio)
        val first = replies.earlyVoice("a.wav")!!
        assertEquals("a.wav", String(first.voices.single().single()))
        assertNull(replies.earlyVoice("a.wav"))
        assertTrue(replies.awaitingText)
        val caption = feed("message.assistant", "a", "おはよう。[voice](sandbox://irodori/a.wav)", "mine")!!
        assertEquals("おはよう。", caption.text)
        assertTrue(caption.voices.isEmpty())
        assertNull(replies.earlyCaption("a.wav", "先行字幕"))
        assertNull(replies.earlyVoice("b.wav"))
    }

    @Test fun earlyTextKeepsTheTurnOpenUntilVoiceAndFinalText() = runBlocking {
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flowOf(byteArrayOf(1)) })
        val first = replies.earlyCaption(null, "先に表示")!!
        assertTrue(first.textOnlyNotice)
        assertTrue(first.voices.isEmpty())
        assertTrue(replies.awaitingText)
        assertFalse(replies.complete)
        assertNull(replies.earlyCaption(null, "先に表示"))
        assertArrayEquals(byteArrayOf(1), replies.earlyVoice("a.wav")!!.voices.single().single())
        assertNull(replies.earlyCaption("a.wav", "先に表示"))
        val done = feed("message.assistant", "a", "確定文。[voice](sandbox://irodori/a.wav)", "mine")!!
        assertEquals("確定文。", done.text)
        assertTrue(done.voices.isEmpty())
    }

    @Test fun aDraftMayArriveBeforeItsWavExists() = runBlocking {
        var reads = 0
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flow {
            if (++reads == 1) throw VmVoiceNotFound()
            emit(byteArrayOf(1))
        } })
        val link = "[voice](sandbox://irodori/only.wav)"
        assertNull(feed("delta.text_append", "a", link, "mine"))
        yield()
        assertEquals(1, reads)
        val row = feed("delta.message_done", "a", link, "mine")!!
        assertArrayEquals(byteArrayOf(1), row.voices.single().single())
        assertEquals(2, reads)
    }

    @Test fun onlyAFreshIdleRelayMayProbeBeforeItsFirstCaption() = runBlocking {
        val ack = ChatReceipt("mine", "side", isThread = true)
        assertFalse(WebChatReplies(ack).canRecheckFirstReply)
        val audio = FirstVoice(this) { flowOf(byteArrayOf(1)) }
        assertFalse(WebChatReplies(ack, audio, fresh = true).canRecheckFirstReply)
        replies = WebChatReplies(ack, fresh = true)
        assertTrue(replies.canRecheckFirstReply)
        replies.feed(JSONObject("""{"type":"event","event":"task.status",
            "payload":{"session_id":"side","reply_to_message_id":"mine","status":"running"}}"""))
        assertFalse(replies.canRecheckFirstReply)
        replies = WebChatReplies(ack, fresh = true)
        feed("message.assistant", "a", "調べるね。", "mine", "side")
        assertFalse(replies.canRecheckFirstReply)
    }

    @Test fun historyCannotSupplyTheBodyOfAStatusOnlyCompletionInEitherOrder() {
        val ack = ChatReceipt("mine", "side", isThread = true)
        fun status(parent: String) = JSONObject("""{"type":"event","event":"task.status",
            "payload":{"session_id":"side","reply_to_message_id":"$parent","status":"completed"}}""")
        val snapshot = MuseTurn(ack).apply {
            feed(JSONObject("""{"type":"event","event":"message.assistant",
                "payload":{"session_id":"side","message_id":"a","reply_to_message_id":"mine","display_text":"答え"}}"""))
        }
        for (statusFirst in listOf(false, true)) {
            replies = WebChatReplies(ack, fresh = true)
            if (statusFirst) replies.feed(status("mine"))
            assertNull(replies.catchUp(ack.copy(messageId = "different"), snapshot))
            assertFalse(replies.complete)
            assertNull(replies.completion?.liveText)
            assertEquals("答え", replies.catchUp(ack, snapshot)?.text)
            if (!statusFirst) {
                replies.feed(status("different"))
                assertFalse(replies.complete)
                assertNull(replies.completion?.liveText)
                assertFalse(replies.canSettle)
                replies.feed(status("mine"))
            }
            assertFalse(replies.complete)
            assertTrue(replies.canSettle)
            assertEquals(RelayCompletion(null), replies.completion)
        }
    }

    @Test fun liveReplacementSupersedesAnEarlierHistoryCaption() {
        val ack = ChatReceipt("mine", "side", isThread = true)
        val snapshot = MuseTurn(ack).apply {
            feed(JSONObject("""{"type":"event","event":"message.assistant",
                "payload":{"session_id":"side","message_id":"a","reply_to_message_id":"mine","display_text":"途中"}}"""))
        }
        val status = JSONObject("""{"type":"event","event":"task.status",
            "payload":{"session_id":"side","reply_to_message_id":"mine","status":"completed"}}""")
        for (statusFirst in listOf(false, true)) {
            replies = WebChatReplies(ack, fresh = true)
            replies.catchUp(ack, snapshot)
            if (statusFirst) replies.feed(status)
            assertFalse(replies.complete)
            feed("message.assistant", "a", "答え", "mine", "side")
            if (!statusFirst) {
                assertNull(replies.completion)
                replies.feed(status)
            }
            assertEquals("答え", replies.completion?.liveText)
            assertTrue(replies.complete)
        }
    }

    @Test fun relayDefersFileReadsWithoutSettlingOnProgressText() = runBlocking {
        feed("message.assistant", "a", "確認するね。", "mine")
        kotlinx.coroutines.delay(3200)
        assertFalse(replies.canSettle)
        assertTrue(replies.awaitingText)
        assertFalse(replies.complete)
        replies.feed(JSONObject("""{"type":"event","event":"task.status","payload":{"reply_to_message_id":"mine","status":"completed"}}"""))
        assertTrue(replies.complete)
        assertTrue(replies.canSettle)
        assertFalse(replies.hasAudio)
    }

    @Test fun progressDoesNotShortenTheWaitForTheAnswer() = runBlocking {
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flowOf(it.toByteArray()) })
        assertEquals("調べてみるね。", feed("message.assistant", "a", "調べてみるね。", "mine")?.text)
        assertTrue(replies.awaitingText)
        val final = feed("message.assistant", "b", "答え。[voice](sandbox://irodori/result.wav)", "mine")!!
        assertEquals("答え。", final.text)
        assertEquals("result.wav", String(final.voices.single().single()))
        replies.feed(JSONObject("""{"type":"event","event":"task.status","payload":{"reply_to_message_id":"mine","status":"completed"}}"""))
        assertTrue(replies.complete)
    }

    @Test fun aNoticeCanReplaceADifferentDraftOrRetryAMissingOne() = runBlocking {
        for (draft in listOf("wrong.wav", "ready.wav")) {
            val reads = mutableListOf<String>()
            val audio = FirstVoice(this) { file -> flow {
                reads.add(file)
                if (reads.size == 1 && file == "ready.wav") throw VmVoiceNotFound()
                emit(file.toByteArray())
            } }
            audio.prepare(draft)
            yield()
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
            audio.whenReadable("ready.wav") { ready.complete(Unit) }
            kotlinx.coroutines.withTimeout(1000) { ready.await() }
            assertEquals("ready.wav", String(audio.confirm("ready.wav").single()))
            assertEquals(listOf(draft, "ready.wav"), reads)
        }
    }

    @Test fun vmVoiceOnlyReplyCountsAsAnAnswer() = runBlocking {
        replies = WebChatReplies(ChatReceipt("mine", "main"), FirstVoice(this) { flowOf(byteArrayOf()) })
        val result = feed("message.assistant", "x", "[voice](sandbox://irodori/reply.wav)", "mine")!!
        assertTrue(result.text.isEmpty())
        assertEquals(1, result.voices.size)
        assertFalse(replies.awaitingText)
    }
}
