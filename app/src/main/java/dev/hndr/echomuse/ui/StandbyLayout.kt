package dev.hndr.echomuse.ui

import kotlin.math.roundToInt
import kotlin.math.sin

/** Positions on the 960-wide standby canvas, including the extra height on Show 8. */
internal class StandbyLayout(height: Int) {
    private val extra = (height - 480) / 120f
    private fun spacing(show5: Int, show8: Int) = show5 + ((show8 - show5) * extra).roundToInt()

    val side = 24
    val edge = spacing(20, 28)
    val columnWidth = 438
    val headerHeight = 80
    val clockTop = spacing(102, 142)
    val timeSize = spacing(144, 160)
    val summaryTop = spacing(158, 188)
    val clockHeight = summaryTop + 108 // date & weather, then a two-line notice
    val actionsHeight = 74
    val actionsTop = height - edge - actionsHeight

    val portraitSide = spacing(16, 24)
    val portraitTop = spacing(16, 26)
    val portraitWidth = 448
    val portraitHeight = height - 2 * portraitTop
    val portraitLeft = 960 - portraitSide - portraitWidth
    val badgeSize = 116
    val badgeLeft = portraitWidth - badgeSize
    val badgeBottom = portraitHeight - badgeSize
    val circleSize = 392
    val circleTop = (portraitHeight - circleSize) / 2
    val householdTop = (portraitHeight + diameter(badges = true)) / 2 - 25

    // Keep both lines in the gap on tall screens. Otherwise use the lower part
    // of the portrait, below the connection status and above the corner badges.
    val bannerHeight = 56
    private val bannerAboveActions = actionsTop - (clockTop + clockHeight) >= bannerHeight + 4
    private val portraitCenterY = height / 2f

    fun diameter(badges: Boolean) = if (badges) spacing(circleSize, 422) else portraitWidth

    // Shrink before the columns meet. In the middle half of the walk they pass in
    // four separate rows, including the full chat line and both lines of the notice.
    inner class Step(progress: Float, night: Boolean) {
        val slide = progress * progress * (3 - 2 * progress)
        val lift = (minOf(progress, 1 - progress) * 4).coerceAtMost(1f)
        val hop = if (night) 0f else sin(progress * Math.PI * 6).toFloat() * lift
        val columnX = (960 - 2 * side - columnWidth) * slide
        val portraitX = (portraitSide - portraitLeft) * slide
        // Shift the circle within the portrait only while the corner badges are hidden.
        val circleProgress = ((progress - .25f) * 2).coerceIn(0f, 1f)
        val headerY = -12 * lift
        val headerScale = 1 - .2f * lift
        val clockY = -spacing(90, 120) * lift
        val clockScale = 1 - (.59f - .09f * extra) * lift
        val portraitY = spacing(65, 80) * lift + 5 * hop
        val portraitScale = 1 - (.58f - .1f * extra) * lift
        val actionsY = 15 * lift
        val actionsScale = 1 - .34f * lift

        val bannerScale = if (bannerAboveActions) actionsScale else portraitScale
        val bannerCenterX = if (bannerAboveActions) side + columnWidth / 2 + columnX
            else portraitLeft + portraitWidth / 2 + portraitX
        // On the walk, leave the portrait's status and household button visible.
        val bannerCenterY = if (bannerAboveActions) actionsTop - 2 - bannerHeight / 2f * (1 + lift)
            else portraitCenterY + portraitY + (40 + bannerHeight / 2f) * portraitScale
    }
}
