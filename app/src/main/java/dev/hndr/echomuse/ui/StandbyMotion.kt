package dev.hndr.echomuse.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import kotlin.random.Random

internal class StandbyMotion(
    private val layout: StandbyLayout,
    private val panel: View,
    private val lake: View,
    private val shade: View,
    private val portrait: View,
    private val circle: View,
    private val badges: View,
    private val household: View,
    private val clock: View,
    private val talk: View,
    private val header: View,
) {
    private var step = layout.Step(0f, false)
    private var left = false
    private var held = false
    private var nextWalk = 0L
    private var nextShift = 0L
    private var drift = 0
    /** The badges take the outer side, so the circle leans toward the middle of the screen. */
    var badgesShown = false
        set(value) {
            field = value
            placeCircle()
        }
    private val shifts = listOf(4f to -3f, -3f to 4f, 3f to 3f, -4f to -4f)
    private val animator = ValueAnimator.ofFloat(0f, 1f)

    fun touch(down: Boolean) {
        held = down
        if (down) animator.pause() else animator.resume()
    }

    fun stop() {
        panel.animate().cancel()
        if (animator.isStarted) animator.end()
        held = false
        nextWalk = 0L
    }

    fun tick(active: Boolean, night: Boolean) {
        if (!active) {
            stop()
            return
        }
        if (held || animator.isStarted) return
        val now = SystemClock.uptimeMillis()
        if (nextWalk == 0L) {
            nextWalk = now + Random.nextLong(300_000, 600_001)
            nextShift = now + 30_000
        }
        if (now >= nextWalk) {
            nextWalk = now + Random.nextLong(300_000, 600_001)
            start(night)
        } else if (now >= nextShift) {
            val (x, y) = shifts[drift]
            drift = (drift + 1) % shifts.size
            panel.animate().translationX(x).translationY(y).setDuration(2000).start()
            nextShift = now + 30_000
        }
    }

    private fun start(night: Boolean) {
        left = !left
        animator.duration = if (night) 4200 else 3200
        animator.removeAllUpdateListeners()
        animator.addUpdateListener {
            val t = it.animatedFraction
            step = layout.Step(if (left) t else 1f - t, night)
            lake.translationX = 55 - 110 * step.slide
            shade.alpha = step.slide
            portrait.move(step.portraitX, step.portraitY, step.portraitScale, 3 * step.hop)
            placeCircle()
            // Change corners while faded out. A transparent view still takes taps.
            badges.translationX = if (step.circleProgress < .5f) 0f else -layout.badgeLeft.toFloat()
            badges.alpha = 1 - step.lift
            badges.visibility = if (badges.alpha > 0f) View.VISIBLE else View.INVISIBLE
            header.move(step.columnX, step.headerY, step.headerScale, 0f)
            clock.move(step.columnX, step.clockY, step.clockScale, -1.5f * step.hop)
            talk.move(step.columnX, step.actionsY, step.actionsScale, 0f)
        }
        animator.start()
    }

    fun positionTitle(title: View, bannerVisible: Boolean) {
        val fit = step.titleFit(title.height, badgesShown, bannerVisible)
        title.translationY = fit.y
        title.scaleX = fit.scale
        title.scaleY = fit.scale
    }

    fun positionBanner(banner: View) {
        banner.x = panel.translationX + step.bannerCenterX - banner.width / 2f
        banner.y = panel.translationY + step.bannerCenterY - banner.height / 2f
        banner.scaleX = step.bannerScale
        banner.scaleY = step.bannerScale
    }

    private fun placeCircle() {
        val diameter = layout.diameter(badgesShown)
        val space = layout.portraitWidth - diameter
        circle.scaleX = diameter.toFloat() / layout.circleSize
        circle.scaleY = circle.scaleX
        circle.translationX = space * step.circleProgress
        household.translationX = space * (step.circleProgress - .5f)
    }

    private fun View.move(x: Float, y: Float, scale: Float, angle: Float) {
        translationX = x
        translationY = y
        scaleX = scale
        scaleY = scale
        rotation = angle
    }
}
