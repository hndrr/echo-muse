package dev.hndr.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiPreviewTest {
    private val offline = EchoMuseUiState(
        errorSeverity = ErrorSeverity.NETWORK_WARNING,
        errorMessage = "Wi-Fiが切断されています",
    )
    private val modes = listOf("standby", "connecting", "waking", "listening", "countdown", "thinking", "speaking",
        "pairing", "paired", "suspended", "switching", "auth")

    @Test
    fun standbyClearsThePreviousError() {
        val shown = offline.preview("standby")!!
        assertEquals(ScreenStage.STANDBY, shown.effectiveStage)
        assertEquals(ErrorSeverity.NONE, shown.errorSeverity)
        assertEquals("", shown.errorMessage)
    }

    @Test
    fun eachPreviewReplacesTheLastOne() {
        for (start in listOf(offline, offline.copy(wakeWordEnabled = false))) {
            for (before in modes) for (mode in modes) {
                assertEquals("$before -> $mode", start.preview(mode)!!, start.preview(before)!!.preview(mode)!!)
            }
        }
    }

    @Test
    fun previewsKeepTheWakeWordSetting() {
        for (enabled in listOf(true, false)) for (mode in modes) {
            val shown = offline.copy(wakeWordEnabled = enabled).preview(mode)!!
            assertEquals(mode, enabled, shown.wakeWordEnabled)
            assertEquals("$mode -> reset", enabled, shown.withoutPreview().wakeWordEnabled)
        }
    }

    @Test
    fun setupPreviewsOpenTheirSteps() {
        assertEquals(2, offline.preview("pairing")!!.effectiveSetupStep)
        assertEquals(3, offline.preview("paired")!!.effectiveSetupStep)
        assertEquals(ScreenStage.SETUP, offline.preview("auth")!!.effectiveStage)
    }

    @Test
    fun unknownModeIsRejected() = assertNull(offline.preview("unknown"))
}
