package dev.hndr.echomuse.ui

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StandbyLayoutTest {
    @Test fun controlsUseTheOuterEdgesOnBothSides() {
        for (height in listOf(480, 600)) with(StandbyLayout(height)) {
            // Leave room for the 9px warning frame and the panel's 4px drift.
            assertTrue(listOf(side, edge, portraitSide, portraitTop).all { it in 14..30 })
            assertEquals(edge, height - actionsTop - actionsHeight)
            assertTrue(clockTop + clockHeight < actionsTop)
            val end = Step(1f, false)
            assertEquals(960f - side, side + columnWidth + end.columnX, .01f)
            assertEquals(portraitSide.toFloat(), portraitLeft + end.portraitX, .01f)
            assertEquals(1f, end.circleProgress, 0f)
        }
    }

    @Test fun commandResultsUseTheGapOnShow8AndThePortraitOnShorterScreens() {
        for (height in listOf(480, 540, 600)) with(StandbyLayout(height)) {
            for (progress in listOf(0f, 1f)) {
                val step = Step(progress, false)
                val top = step.bannerCenterY - bannerHeight / 2f
                val bottom = top + bannerHeight
                assertEquals(1f, step.bannerScale, 0f)
                assertTrue(bottom < actionsTop)
                if (height == 600) {
                    assertEquals(side + columnWidth / 2f + step.columnX, step.bannerCenterX, .01f)
                    assertTrue(top > clockTop + clockHeight)
                } else {
                    assertEquals(portraitLeft + portraitWidth / 2f + step.portraitX, step.bannerCenterX, .01f)
                    assertTrue(bottom < portraitTop + badgeBottom)
                }
            }
        }
    }

    @Test fun errorAndWifiHintStayInsideTheCircleAndAboveTheBannerDuringBothWalks() {
        // Including the hint, fixed errors reach 5 Japanese or 6 English lines.
        // Exception details can fill all 7. Mixed fonts also have different line heights.
        val heights = (2..7).flatMap { listOf(it * 34, it * 27) } + listOf(122, 176, 203)
        for (height in listOf(480, 540, 599, 600)) with(StandbyLayout(height)) {
            for (night in listOf(false, true)) for (i in 0..200) {
                val step = Step(i / 200f, night)
                val bannerTop = step.bannerCenterY - bannerHeight / 2f * step.bannerScale
                for (badges in listOf(false, true)) for (textHeight in heights) {
                    val frame = "height=$height night=$night step=$i badges=$badges title=$textHeight"
                    val fit = step.titleFit(textHeight, badges, bannerVisible = true)
                    val half = textHeight * fit.scale / 2
                    assertTrue(frame, fit.scale > 0 && fit.scale <= 1 && fit.y <= 0)
                    assertTrue(frame, hypot(140 * fit.scale, half - fit.y) < 184)
                    assertTrue(frame, fit.y - half > -124) // Bottom of the update badge.
                    val lowerEdge = (fit.y + half) * diameter(badges) / circleSize
                    val bottom = height / 2f + step.portraitY +
                        (lowerEdge + 10 * abs(step.hop)) * step.portraitScale
                    assertTrue(frame, bottom < bannerTop)
                }
            }
        }
    }

    @Test fun titleReturnsToTheCenterWhenTheErrorShrinksOrTheBannerGoesAway() {
        for (height in listOf(480, 540, 600)) with(StandbyLayout(height)) {
            for (progress in listOf(0f, 1f)) {
                val step = Step(progress, false)
                val example = step.titleFit(4 * 34, badges = true, bannerVisible = true)
                assertEquals(1f, example.scale, 0f)
                if (height == 600) assertEquals(0f, example.y, 0f) else assertTrue(example.y < 0)
                for (visible in listOf(false, true)) for (lines in 1..7) {
                    if (visible && height < 600 && lines > 2) continue
                    val fit = step.titleFit(lines * 34, badges = true, bannerVisible = visible)
                    assertEquals(1f, fit.scale, 0f)
                    assertEquals(0f, fit.y, 0f)
                }
            }
        }
    }

    @Test fun fullWidthCommandResultClearsTheNoticeAndActionsThroughoutBothWalks() {
        for (height in 480..600) with(StandbyLayout(height)) {
            for (night in listOf(false, true)) for (i in 0..200) {
                val step = Step(i / 200f, night)
                val frame = "height=$height night=$night progress=$i/200"
                // One and two lines share the same height. Shorter messages are centered in this box.
                val halfWidth = columnWidth / 2f * step.bannerScale
                val halfHeight = bannerHeight / 2f * step.bannerScale
                assertTrue(frame, step.bannerCenterX - halfWidth > 13 && step.bannerCenterX + halfWidth < 947)
                val actionsY = actionsTop + actionsHeight / 2f * (1 - step.actionsScale) + step.actionsY
                assertTrue(frame, step.bannerCenterY + halfHeight < actionsY)
                // Include the clock's 5px overhang and up to 1.5 degrees of rotation.
                val clockX = side - 5 + (columnWidth + 5) / 2f + step.columnX
                val clockHalf = ((columnWidth + 5) / 2f + 4 * abs(step.hop)) * step.clockScale
                val clockBottom = clockTop + step.clockY + clockHeight / 2f +
                    (clockHeight / 2f + 6 * abs(step.hop)) * step.clockScale
                assertTrue(frame, step.bannerCenterY - halfHeight > clockBottom ||
                    abs(step.bannerCenterX - clockX) > halfWidth + clockHalf)
            }
        }
    }

    @Test fun cornerBadgesClearTheCharacterAndHouseholdButton() {
        for (height in listOf(480, 540, 600)) with(StandbyLayout(height)) {
            assertEquals(portraitWidth, diameter(badges = false))
            val radius = diameter(badges = true) / 2f
            val dx = portraitWidth - radius - badgeSize / 2f
            val dy = (portraitHeight - badgeSize) / 2f
            assertTrue(hypot(dx, dy) > radius + badgeSize / 2f)
            assertTrue(radius + 228 / 2 < badgeLeft)
            assertTrue(householdTop + 48 <= portraitHeight)
            assertEquals(portraitHeight, badgeBottom + badgeSize)
        }
    }

    @Test fun dayAndNightWalksKeepSeparateRowsWhileCrossing() {
        for (height in listOf(480, 540, 600)) with(StandbyLayout(height)) {
            for (night in listOf(false, true)) for (i in 0..200) {
                val step = Step(i / 200f, night)
                val frame = "height=$height night=$night progress=$i/200"
                if (step.lift < 1f) {
                    // Badges are still visible. The portrait stays on its own side.
                    assertTrue(frame, step.circleProgress == 0f || step.circleProgress == 1f)
                    val dx = portraitLeft + portraitWidth / 2f + step.portraitX -
                        (side + columnWidth / 2f + step.columnX)
                    val halfWidth = (portraitWidth + portraitHeight * .053f * abs(step.hop)) / 2
                    assertTrue(frame, abs(dx) > halfWidth * step.portraitScale + columnWidth / 2 * step.headerScale)
                }
                val headerBottom = edge + headerHeight / 2f * (1 + step.headerScale) + step.headerY
                val clockCenter = clockTop + clockHeight / 2f + step.clockY
                // Up to 1.5 degrees of rotation at the clock's outer corners.
                val clockHalf = (clockHeight / 2f + 6 * abs(step.hop)) * step.clockScale
                assertTrue(frame, headerBottom < clockCenter - clockHalf)
                if (step.lift == 1f) {
                    val center = height / 2f + step.portraitY
                    val radius = portraitWidth / 2f * step.portraitScale
                    val actionsY = actionsTop + actionsHeight / 2f * (1 - step.actionsScale) + step.actionsY
                    assertTrue(frame, clockCenter + clockHalf < center - radius)
                    assertTrue(frame, center + radius < actionsY)
                    assertTrue(frame, actionsY + actionsHeight * step.actionsScale < height - 13)
                }
            }
        }
    }
}
