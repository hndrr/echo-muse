package dev.hndr.echomuse.ui

import org.junit.Assert.*
import org.junit.Test

class IdleAvatarLoopTest {
    @Test fun limitsTheNumberOfFramesWithoutSpeedingUpTheLoop() {
        assertEquals(AvatarTiming(30, 100), avatarTiming(3000))
        assertEquals(AvatarTiming(56, 250), avatarTiming(14000))
        assertEquals(AvatarTiming(2, 50), avatarTiming(100))
    }

    @Test fun missingAndInvalidDurationsKeepThePortrait() {
        for (ms in listOf(-1L, 0L, 45L, Long.MAX_VALUE)) assertNull(avatarTiming(ms))
    }
}
