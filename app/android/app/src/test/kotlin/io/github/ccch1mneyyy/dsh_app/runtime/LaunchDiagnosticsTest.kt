package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class LaunchDiagnosticsTest {
    @Test fun selectionIsNotRunningUntilSpawnedAndAlive() {
        val run = LaunchDiagnostics()
        assertNull(run.currentMode(true))
        run.selected("chroot", null)
        assertNull(run.currentMode(true))
        run.failed("startFailed")
        assertEquals("chroot", run.selectedMode)
        assertFalse(run.spawned)
        assertNull(run.currentMode(false))
        assertEquals("startFailed", run.failureReason)
    }

    @Test fun exitRetainsAttemptButNeverReportsRunning() {
        val run = LaunchDiagnostics()
        run.selected("chroot", null)
        run.spawned()
        assertEquals("chroot", run.currentMode(true))
        run.failed("exit:1")
        assertNull(run.currentMode(false))
        assertTrue(run.spawned)
        assertEquals("exit:1", run.failureReason)
    }

    @Test fun newAttemptCannotInheritPreviousFailureOrFallback() {
        val previous = LaunchDiagnostics()
        previous.selected("chroot", "chrootFailed")
        previous.failed("startFailed")
        val next = LaunchDiagnostics()
        next.selected("chroot", null)
        next.spawned()
        assertNull(next.fallbackReason)
        assertNull(next.failureReason)
        assertEquals("chroot", next.currentMode(true))
    }

    @Test fun aFallbackReasonIsRetainedWhileTheProcessRuns() {
        for (reason in listOf("chrootUnavailable", "safeRecovery")) {
            val run = LaunchDiagnostics()
            run.selected("chroot", reason)
            run.spawned()
            assertEquals("chroot", run.currentMode(true))
            assertEquals(reason, run.fallbackReason)
        }
    }
}
