package dev.hndr.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootStartupTest {
    @Test fun restoresAlarmsAndConnectionEvenWhenAndroidSilentlyBlocksTheScreen() {
        val boot = BootStartup()
        val events = mutableListOf<String>()
        boot.restore(30, { events.add("schedule") }, {
            assertTrue(boot.waitingForScreen)
            events.add("service")
        }, { events.add("open") })
        assertEquals(listOf("schedule", "service", "open"), events)
        assertTrue(boot.waitingForScreen)
        boot.screenResumed()
        assertFalse(boot.waitingForScreen)
    }

    @Test fun rejectedLaunchDoesNotLoseTheScheduleOrEnableRecording() {
        val boot = BootStartup()
        var scheduled = false
        boot.restore(34, { scheduled = true }, {
            throw AssertionError("requires a visible activity")
        }, { throw SecurityException() })
        assertTrue(scheduled)
        assertTrue(boot.waitingForScreen)
    }

    @Test fun lateBootBroadcastDoesNotSuspendAnAlreadyVisibleApp() {
        val boot = BootStartup()
        boot.screenResumed()
        boot.restore(30, {}, {}, {})
        assertFalse(boot.waitingForScreen)
    }
}
