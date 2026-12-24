package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ChrootLaunchTest {
    private val runtime = "/data/user/0/io.github.ccch1mneyyy.dsh_app/files/runtime"
    private val root = "$runtime/rootfs"
    private val command = "echo " + '$' + '$' + " > /tmp/dsh-web.pid; exec /usr/local/bin/dsh web --host 127.0.0.1 --port 3080 --no-open"

    private val guest = listOf("HOME=/root", "DSH_GO_RUNTIME_ROOT=$root")
    private val guestCommand = listOf("/bin/sh", "-c", command)

    private val hostEnv = linkedMapOf(
        "PATH" to "/system/bin:/system/xbin", "HOME" to "/files",
        "PROOT_TMP_DIR" to "/tmp", "LD_LIBRARY_PATH" to "/x",
        "TMPDIR" to "/cache/proot-tmp", "ANDROID_ROOT" to "/system",
    )

    private fun plan(
        groups: List<Int> = listOf(1077, 3001),
        env: Map<String, String> = hostEnv,
        binds: List<String> = emptyList(),
        guestEnv: List<String> = guest,
        command: List<String> = guestCommand,
    ) = ChrootLaunch.prepare(File(root), env, 10403, groups, "/system/bin/su", guestEnv, command, binds)

    @Test fun theGuestTemplateMapsOntoAChrootLauncher() {
        val plan = plan()
        assertEquals(listOf("/system/bin/su", "-c", "exec /system/bin/sh '$runtime/chroot-launch.sh'"), plan.command)
        assertEquals(
            mapOf("PATH" to "/system/bin:/system/xbin", "HOME" to "/files", "TMPDIR" to "/cache/proot-tmp",
                "ANDROID_ROOT" to "/system"),
            plan.environment,
        )
        val script = plan.script
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("R='$root'\n"))
        assertTrue(script.contains("exec /system/bin/unshare -m /system/bin/sh \"\$0\"\n"))
        assertTrue(script.contains("/system/bin/mknod \"\$R/dev/null\" c 1 3"))
        assertTrue(script.contains("/system/bin/mknod \"\$R/dev/ptmx\" c 5 2"))
        // The guest runs as the app UID; Node/libuv opens these for child stdio (phone relay).
        assertTrue(script.contains("chmod 666 \"\$R/dev/null\" \"\$R/dev/zero\""))
        assertTrue(script.contains("\"\$R/dev/ptmx\" || fail devnode"))
        assertTrue(script.contains("ln -sfn /proc/self/fd \"\$R/dev/fd\""))
        assertTrue(script.contains("--bind \"\$R/var/lib/dsh-app/shm\" \"\$R/dev/shm\""))
        // toybox mount autodetects --bind only for file-on-file or dir-on-dir: a char device
        // source fell back to losetup and failed the whole launch (exit 97).
        assertFalse(script.contains("--bind /dev/urandom"))
        assertTrue(script.contains("--bind /system \"\$R/system\""))
        assertTrue(script.contains("--bind /apex \"\$R/apex\""))
        assertTrue(script.contains("exec /system/bin/chroot \"\$R\" /usr/bin/setpriv --reuid=10403 --regid=10403 --groups=1077,3001 -- /usr/bin/env -i"))
        assertTrue(script.contains(" 'HOME=/root' 'DSH_GO_RUNTIME_ROOT=$root' \\\n"))
        assertTrue(script.endsWith("  '/bin/sh' '-c' 'echo " + '$' + '$' + " > /tmp/dsh-web.pid; exec /usr/local/bin/dsh web --host 127.0.0.1 --port 3080 --no-open'\n"))
    }

    @Test fun storageBindsBecomeGuestMounts() {
        val binds = listOf("/storage/emulated/0:/sdcard", "/storage", "$root:$root")
        val script = plan(binds = binds).script
        assertTrue(script.contains("mkdir -p \"\$R/sdcard\" && \$M --bind '/storage/emulated/0' \"\$R/sdcard\""))
        assertTrue(script.contains("mkdir -p \"\$R/storage\" && \$M --bind '/storage' \"\$R/storage\""))
        assertFalse(script.contains("--bind '$root:$root'"))
    }

    @Test fun noSupplementaryGroupsClearsThem() {
        val script = plan(groups = emptyList()).script
        assertFalse(script.contains("--groups="))
        assertTrue(script.contains("--regid=10403 --clear-groups -- "))
    }

    @Test fun unknownStorageOrOddArgumentsAreUnsupported() {
        for (binds in listOf(
            listOf("/data/other:/mnt"),
            listOf("/storage/emulated/0:/elsewhere"),
            listOf("/storage/emulated/0:/sdcard", "/storage/emulated/0:/sdcard", "/mnt:/sdcard"),
            listOf("/data/other"),
            listOf("/relative"),
            listOf("/:/"),
        )) {
            try {
                plan(binds = binds)
                fail("expected Unsupported for $binds")
            } catch (_: ChrootLaunch.Unsupported) {
            }
        }
        for (env in listOf(listOf("NOEQUALS"), listOf("1BAD=x"))) {
            try {
                plan(guestEnv = env)
                fail("expected Unsupported for $env")
            } catch (_: ChrootLaunch.Unsupported) {
            }
        }
        try {
            plan(command = emptyList())
            fail("expected Unsupported for an empty command")
        } catch (_: ChrootLaunch.Unsupported) {
        }
        try {
            ChrootLaunch.prepare(File("/rootfs"), hostEnv, 1, emptyList(), "/system/bin/su", guest, guestCommand)
            fail("expected Unsupported for shallow rootfs")
        } catch (_: ChrootLaunch.Unsupported) {
        }
    }

    @Test fun staleEngineSweepTargetsOnlyThisRootfs() {
        val script = ChrootLaunch.reapScript(root, 10403)
        assertTrue(script.contains("R='$root'"))
        // Another app instance in a VM shares the path marker: only our own uid is swept.
        assertTrue(script.contains("U=10403\n"))
        assertTrue(script.contains("stat -c %u"))
        // The uid is read from the process directory, not from the constant in the script.
        assertTrue(script.contains("= \"\$U\""))
        // Ownership comes from the rootfs marker every guest process carries, never from the name.
        assertTrue(script.contains("grep -qx \"DSH_GO_RUNTIME_ROOT=\$R\""))
        // Only the engine itself is killed: the forced-stop leftover holds the fixed port.
        assertTrue(script.contains("*'/lib/bin.js'*) /system/bin/kill -9"))
        assertTrue(script.endsWith("echo \"\$n\"\n"))
        assertEquals(File("$runtime/reap-leftovers.sh"), ChrootLaunch.reapScriptFile(File(runtime)))
        assertEquals(File("$runtime/signal-engine.sh"), ChrootLaunch.signalScriptFile(File(runtime)))
    }

    @Test fun stopSignalsTheEngineAndOurLauncherThroughRoot() {
        // The su-domain engine (and a launcher still in its setup phase) is killed by root:
        // SELinux denies the app's own signal, so a stop without this never completes.
        val launcher = "$runtime/chroot-launch.sh"
        val script = ChrootLaunch.killScript(root, 10403, 15, launcher)
        assertTrue(script.contains("L='$launcher'\n"))
        assertTrue(script.contains("case \"\$S\" in *\"\$L\"*) /system/bin/kill -15"))
        assertTrue(script.contains("continue ;; esac"))
        // The engine itself still only matches this rootfs marker, this uid and lib/bin.js.
        assertTrue(script.contains("grep -qx \"DSH_GO_RUNTIME_ROOT=\$R\""))
        assertTrue(script.contains("*'/lib/bin.js'*) /system/bin/kill -15"))
        assertTrue(script.endsWith("echo \"\$n\"\n"))
        // The plain sweep stays as it was: SIGKILL, no launcher match.
        assertFalse(ChrootLaunch.reapScript(root, 10403).contains("L="))
        assertTrue(ChrootLaunch.reapScript(root, 10403).contains("kill -9"))
    }

    @Test fun identityReadsTheAppUidAndGroups() {
        val status = "Name:\tapp\nUid:\t10403\t10403\t10403\t10403\nGroups:\t1077 3001 3002 \n"
        assertEquals(10403 to listOf(1077, 3001, 3002), ChrootLaunch.identity(status))
        assertEquals(10403 to emptyList<Int>(), ChrootLaunch.identity("Uid:\t10403\t10403\t10403\t10403\n"))
        assertNull(ChrootLaunch.identity("Name:\tapp\n"))
    }

    @Test fun quoteEscapesSingleQuotes() {
        assertEquals("'a'\\''b c'", ChrootLaunch.quote("a'b c"))
        try {
            ChrootLaunch.quote("a\u0000b")
            fail("expected NUL rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
