package dev.hndr.echomuse.ui

import dev.hndr.echomuse.service.EchoMuseUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateCheckTest {
    private class Fake : UpdateSource {
        var signedIn = true
        var calls = 0
        lateinit var reply: (UpdateResult) -> Unit
        override fun signedIn() = signedIn
        override fun check(done: (UpdateResult) -> Unit) {
            calls++
            reply = done
        }
        override fun signIn(done: (Boolean) -> Unit) = error("unexpected sign-in")
        override fun install(done: (Boolean) -> Unit) = error("unexpected installation")
    }

    private val fake = Fake()
    private val check = UpdateCheck(fake, 42)
    private val next = UpdateResult.Available("new", 43)
    private var result: UpdateResult? = null

    @Test fun onlyNewerBuildsAreOffered() {
        for (code in listOf(41L, 42L, 43L)) {
            check.check(0) { result = it }
            fake.reply(next.copy(code = code))
            assertEquals(if (code > 42) next else UpdateResult.Current, result)
            assertEquals(if (code > 42) next else null, check.available)
        }
    }

    @Test fun backgroundCheckSharesRequestAndKeepsBadgeWhileOffline() {
        check.check(0)
        check.check(1) { result = it }
        assertEquals(1, fake.calls)
        fake.reply(next)
        assertEquals(next, result)
        check.check(899999)
        assertEquals(1, fake.calls)
        check.check(900000)
        assertEquals(2, fake.calls)
        fake.reply(UpdateResult.Unavailable)
        assertEquals(next, check.available)
        check.check(900001) { result = it }
        fake.reply(UpdateResult.Current)
        assertEquals(UpdateResult.Current, result)
        assertNull(check.available)
    }

    @Test fun cancellationAllowsBadgeButNeverOpensDialog() {
        check.check(10) { result = it }
        check.cancelPrompt()
        fake.reply(next)
        assertNull(result)
        assertEquals(next, check.available)
        check.check(11) { result = it }
        fake.reply(UpdateResult.SignIn)
        assertEquals(UpdateResult.SignIn, result)
        assertNull(check.available)
    }

    @Test fun signedOutDoesNotStartAuthenticationAutomatically() {
        fake.signedIn = false
        check.check(0)
        check.check(1) { result = it }
        assertEquals(UpdateResult.SignIn, result)
        assertEquals(0, fake.calls)
    }

    @Test fun standbyHealthRespectsUserChoices() {
        val s = EchoMuseUiState(hasSdkToken = true, isPaired = true, hasMicPermission = true)
        assertEquals("setup", EchoMuseUiState().deployStatus())
        assertEquals("starting", s.deployStatus())
        assertEquals("listening", s.copy(wakeListeningActive = true).deployStatus())
        assertEquals("disabled", s.copy(wakeWordEnabled = false).deployStatus())
        assertEquals("muted", s.copy(hardwareMicMuted = true).deployStatus())
        assertEquals("suspended", s.copy(suspendedVmId = "test").deployStatus())
        assertEquals("permission", s.copy(hasMicPermission = false).deployStatus())
    }
}
