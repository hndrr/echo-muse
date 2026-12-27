package dev.hndr.echomuse.ui

import android.content.ContextWrapper
import android.view.View
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetTouchSoundsTest {
    private class Button(var sound: Boolean) : View(ContextWrapper(null)) {
        lateinit var listener: OnAttachStateChangeListener
        override fun addOnAttachStateChangeListener(value: OnAttachStateChangeListener) { listener = value }
        override fun isClickable() = true
        override fun isSoundEffectsEnabled() = sound
        override fun setSoundEffectsEnabled(enabled: Boolean) { sound = enabled }
    }

    @Test fun dialogTracksTheCurrentRouteAndRestoresOnlyTheSoundsItDisabled() = runTest {
        val status = MutableStateFlow(MicStatus(MicInput.HEADSET))
        val cancel = Button(true)
        val silent = Button(false)
        for (button in listOf(cancel, silent)) {
            button.trackDialogSounds(this, status)
            button.listener.onViewAttachedToWindow(button)
        }
        yield()
        assertFalse(cancel.sound)
        assertFalse(silent.sound)
        status.value = MicStatus(MicInput.BUILT_IN)
        yield()
        assertTrue(cancel.sound)
        assertFalse(silent.sound)
        status.value = MicStatus(connecting = true)
        yield()
        assertFalse(cancel.sound)
        cancel.listener.onViewDetachedFromWindow(cancel)
        silent.listener.onViewDetachedFromWindow(silent)
        assertTrue(cancel.sound)
        assertFalse(silent.sound)
        status.value = MicStatus(MicInput.HEADSET)
        yield()
        assertTrue(cancel.sound)
    }
}
