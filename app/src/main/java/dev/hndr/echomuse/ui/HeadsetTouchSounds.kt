package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicStatus
import dev.hndr.echomuse.service.EchoMuseRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import java.util.Collections
import java.util.WeakHashMap

internal val MicStatus.suppressTouchSounds: Boolean
    get() = connecting || input == MicInput.HEADSET

// A system click starts the idle SCO playback device even for a silent page
// change. Suppress the click on the actual controls, not the shared audio stream.
internal class HeadsetTouchSounds(private val root: View) : ViewTreeObserver.OnGlobalLayoutListener {
    private val changed = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var suppressed = false

    fun update(status: MicStatus) {
        if (suppressed == status.suppressTouchSounds) return
        if (!status.suppressTouchSounds) return restore()
        suppressed = true
        root.viewTreeObserver?.addOnGlobalLayoutListener(this)
        silence(root)
    }

    // Settings pages and chat controls can be created after SCO is connected.
    override fun onGlobalLayout() {
        if (suppressed) silence(root)
    }

    private fun silence(view: View) {
        if (view.visibility != View.VISIBLE) return
        if (view.isClickable && view.isSoundEffectsEnabled) {
            changed.add(view)
            view.isSoundEffectsEnabled = false
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) silence(view.getChildAt(i))
        }
    }

    fun restore() {
        if (!suppressed) return
        suppressed = false
        root.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(this)
        changed.forEach { it.isSoundEffectsEnabled = true }
        changed.clear()
    }
}

// Dialog controls live outside the activity's view tree. Observe only while
// attached, without replacing the dialog owner's show or dismiss callbacks.
internal fun AlertDialog.Builder.showWithTouchSounds() = create().showWithTouchSounds()

internal fun <T : Dialog> T.showWithTouchSounds(): T = apply {
    show()
    window?.decorView?.trackDialogSounds(
        CoroutineScope(Dispatchers.Main.immediate), EchoMuseRuntime.state.map { it.micStatus },
    )
}

internal fun View.trackDialogSounds(scope: CoroutineScope, statuses: Flow<MicStatus>) {
    val sounds = HeadsetTouchSounds(this)
    val listener = object : View.OnAttachStateChangeListener {
        private var monitor: Job? = null

        override fun onViewAttachedToWindow(view: View) {
            monitor = statuses.distinctUntilChanged().onEach(sounds::update).launchIn(scope)
        }

        override fun onViewDetachedFromWindow(view: View) {
            monitor?.cancel()
            monitor = null
            sounds.restore()
        }
    }
    addOnAttachStateChangeListener(listener)
    if (isAttachedToWindow) listener.onViewAttachedToWindow(this)
}
