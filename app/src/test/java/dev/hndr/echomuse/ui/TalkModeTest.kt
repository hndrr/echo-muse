package dev.hndr.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TalkModeTest {
    @Test fun webChatOverridesBothVoiceAndVideoUntilDeselected() {
        for (video in listOf(false, true)) {
            assertEquals(TalkMode.WEB, TalkMode.selected(web = true, video = video))
            assertEquals(if (video) TalkMode.VIDEO else TalkMode.VOICE, TalkMode.selected(web = false, video = video))
        }
    }
}
