package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import java.io.IOException
import org.junit.Test

class DirectFailureTest {
    private fun classify(lines: List<String>, ready: Long? = null, code: Int = 1) =
        CrashClassifier.classify(code, ready, 50_000, 123, lines, false)

    @Test fun aFailedGuestExecBeforeReadyIsALaunchFailure() {
        val exec = "/bin/sh: 1: exec: /usr/local/bin/dsh: Bad address"
        val failed = classify(listOf(exec))
        assertEquals(FailureKind.LAUNCH_FAILED, failed.kind)
        assertFalse(failed.kind.counts)
        assertEquals(FailureKind.KILLED, classify(listOf(exec), ready = 10_000).kind)
        assertEquals(FailureKind.KILLED, classify(listOf(exec), code = 0).kind)
        // A plugin's own shared-library error is not launch evidence.
        assertEquals(FailureKind.KILLED, classify(listOf("plugin: error while loading shared libraries: helper.so")).kind)
    }

    @Test fun chrootLaunchFailuresGoBackForOneRetryOnly() {
        val launch = classify(listOf("/bin/sh: 1: exec: /usr/local/bin/dsh: Permission denied"))
        assertEquals(FailureKind.LAUNCH_FAILED, launch.kind)
        assertTrue(SafePolicy.chrootLaunchFailed(launch, chroot = true, launchAttempted = true))
        assertFalse(SafePolicy.chrootLaunchFailed(launch, chroot = false, launchAttempted = true))
        assertFalse(SafePolicy.chrootLaunchFailed(launch, chroot = true, launchAttempted = false))
        for (lines in listOf(listOf("dsh: startup failed: plugin missing"), listOf("Killed"), listOf("ENOSPC: no space"))) {
            val f = classify(lines)
            assertFalse(SafePolicy.chrootLaunchFailed(f, chroot = true, launchAttempted = true))
        }
        assertFalse(SafePolicy.chrootLaunchFailed(classify(listOf("/bin/sh: 1: exec: /usr/local/bin/dsh: Permission denied"), ready = 10_000), chroot = true, launchAttempted = true))
        // And the fallback never costs a strike: a launch failure does not count.
        val outcome = SafePolicy.onFailure(SafeState.OFF, 1, launch, true)
        assertEquals(1, outcome.strikes)
        assertFalse(outcome.restartSafe)
    }

    @Test fun chrootSetupExceptionsOnlyCountAfterChrootStepsBegan() {
        val bind = IOException("chroot: cannot bind /storage")
        assertTrue(SafePolicy.chrootStartExceptionFailed(bind, chroot = true, launchAttempted = true))
        assertFalse(SafePolicy.chrootStartExceptionFailed(bind, chroot = true, launchAttempted = false))
        assertFalse(SafePolicy.chrootStartExceptionFailed(bind, chroot = false, launchAttempted = true))
        val full = IOException("write failed: ENOSPC (No space left on device)")
        assertTrue(CrashClassifier.isNoSpaceError(full))
        assertFalse(SafePolicy.chrootStartExceptionFailed(full, chroot = true, launchAttempted = true))
    }

    @Test fun noSpaceAndDshFatalKeepTheirPriority() {
        val exec = "/bin/sh: 1: exec: /usr/local/bin/dsh: Permission denied"
        assertEquals(FailureKind.NO_SPACE, classify(listOf(exec, "ENOSPC: no space")).kind)
        assertEquals(FailureKind.STARTUP_FAILED, classify(listOf(exec, "dsh: startup failed: plugin missing")).kind)
        assertEquals(FailureKind.STARTUP_FAILED, classify(listOf("dsh: startup failed: plugin missing")).kind)
    }
}
