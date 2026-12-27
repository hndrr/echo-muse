package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.content.ContextWrapper
import android.content.DialogInterface
import android.view.View
import android.view.Window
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

    @Test fun topicDiscardConfirmationLooksUpItsOwnWindowForTouchSoundsAfterShowing() {
        val context = ContextWrapper(null)
        val dialog = object : AlertDialog(context) {
            var shown = false
            var windowChecked = false
            override fun show() { shown = true }
            override fun getWindow(): Window? {
                windowChecked = shown
                return null
            }
        }
        val builder = object : AlertDialog.Builder(context) {
            override fun setTitle(title: CharSequence) = this
            override fun setNegativeButton(text: CharSequence, listener: DialogInterface.OnClickListener?) = this
            override fun setPositiveButton(text: CharSequence, listener: DialogInterface.OnClickListener?) = this
            override fun create() = dialog
            override fun show(): AlertDialog = error("Plain Builder.show() bypasses headset touch sounds")
        }
        builder.showTopicDiscardDialog {}
        assertTrue(dialog.windowChecked)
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
