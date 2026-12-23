package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiPreviewTest {
    private val offline = EchoMuseUiState(
        errorSeverity = ErrorSeverity.NETWORK_WARNING,
        errorMessage = "Wi-Fiが切断されています",
    )

    @Test
    fun standbyClearsThePreviousError() {
        val shown = offline.preview("standby")!!
        assertEquals(ScreenStage.STANDBY, shown.effectiveStage)
        assertEquals(ErrorSeverity.NONE, shown.errorSeverity)
        assertEquals("", shown.errorMessage)
    }

    @Test
    fun eachPreviewReplacesTheLastOne() {
        val modes = listOf("standby", "connecting", "waking", "listening", "countdown", "thinking", "speaking",
            "pairing", "paired", "suspended", "switching", "auth")
        for (before in modes) for (mode in modes) {
            assertEquals("$before -> $mode", offline.preview(mode)!!, offline.preview(before)!!.preview(mode)!!)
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
