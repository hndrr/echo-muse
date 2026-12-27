package dev.hndr.echomuse.ui

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicStatus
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
        root.viewTreeObserver.addOnGlobalLayoutListener(this)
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
        root.viewTreeObserver.removeOnGlobalLayoutListener(this)
        changed.forEach { it.isSoundEffectsEnabled = true }
        changed.clear()
    }
}
