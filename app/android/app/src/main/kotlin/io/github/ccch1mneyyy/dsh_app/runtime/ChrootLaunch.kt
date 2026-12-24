package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File

/**
 * Root-only launch: enter the unpacked rootfs with a real chroot inside a private mount
 * namespace. It is the only launch method the app has; the guest environment and command
 * come from the runtime manifest template.
 *
 * Needs working root (su) plus Android's toybox unshare/mount/chroot. A storage bind the
 * launcher does not understand is [Unsupported] and the caller refuses the start.
 */
object ChrootLaunch {
    /** Fallback reasons. */
    const val FAILED = "chrootFailed"
    const val UNSUPPORTED = "chrootUnsupported"
    const val UNAVAILABLE = "chrootUnavailable"

    /** Exit code of the generated script when the namespace or a mount failed before DSH. */
    const val SETUP_FAILED = 97

    const val SCRIPT = "chroot-launch.sh"

    /** Host tools the launcher runs before it enters the rootfs. */
    private val HOST_TOOLS = listOf(
        "/system/bin/sh", "/system/bin/unshare", "/system/bin/mount", "/system/bin/chroot", "/system/bin/mknod",
    )

    /** `su` is provided by Magisk/KernelSU/APatch at one of these fixed places. */
    private val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su")

    /** Device nodes recreated inside the tmpfs /dev: name to major/minor. */
    private val DEVICES = listOf(
        "null" to "1 3", "zero" to "1 5", "full" to "1 7", "random" to "1 8",
        "urandom" to "1 9", "tty" to "5 0", "ptmx" to "5 2",
    )

    /** Guest paths the launcher binds over inside the rootfs (host sees the host, not the rootfs). */
    private val FIXED_GUEST = listOf(
        "/dev", "/proc", "/dev/fd", "/dev/stdin", "/dev/stdout", "/dev/stderr",
        "/dev/shm", "/sys", "/sys/fs/selinux", "/system", "/apex",
    )

    class Unsupported(reason: String) : IllegalArgumentException("chroot: unsupported launch ($reason)")

    data class Plan(
        /** Host argv: `<su> -c "exec /system/bin/sh '<script path>'"`. */
        val command: List<String>,
        /** Host environment for the su child only; the guest environment travels inside [script]. */
        val environment: Map<String, String>,
        /** The generated launcher, written to [scriptFile] before the start. */
        val script: String,
    )

    fun findSu(): String? = SU_PATHS.firstOrNull { File(it).exists() }

    fun available(): String? = when {
        HOST_TOOLS.any { !File(it).canExecute() } || findSu() == null -> UNAVAILABLE
        else -> null
    }

    /** Beside the rootfs, inside the app-private runtime directory. */
    fun scriptFile(runtimeDir: File): File = File(runtimeDir, SCRIPT)

    /** The app's own UID and supplementary groups, parsed from `/proc/self/status`. */
    fun identity(status: String): Pair<Int, List<Int>>? {
        val lines = status.lineSequence()
        val uid = lines.firstOrNull { it.startsWith("Uid:") }
            ?.removePrefix("Uid:")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull() ?: return null
        val groupLine = lines.firstOrNull { it.startsWith("Groups:") }
        val groups = groupLine?.removePrefix("Groups:")?.trim()?.split(Regex("\\s+"))
            ?.filter { it.isNotEmpty() }?.mapNotNull { it.toIntOrNull() }.orEmpty()
        return uid to groups
    }

    /** Host argv: the found `su` runs the generated script. */
    fun command(runtimeDir: File, su: String): List<String> =
        listOf(su, "-c", "exec /system/bin/sh ${quote(scriptFile(runtimeDir).absolutePath)}")

    /** Single-quotes one shell word; guest values are arbitrary text. */
    fun quote(value: String): String {
        require('\u0000' !in value) { "chroot: invalid shell argument" }
        return "'" + value.replace("'", "'\\''") + "'"
    }

    /** Guest paths of the storage binds ([PhoneStorage.binds] `host:guest` or `host`). */
    fun bindsTargets(binds: List<String>): List<String> {
        val targets = ArrayList<String>()
        for (value in binds) {
            val parts = value.split(':')
            if (parts.size !in 1..2 || parts.any { !absolutePath(it) }) throw Unsupported("bind")
            val host = parts[0]
            val guest = parts.getOrElse(1) { host }
            if (guest !in setOf("/storage", "/sdcard")) throw Unsupported("bind")
            if (guest !in targets) targets += guest
        }
        return targets
    }

    /** Every guest path the launch binds over, for hard-link lease checks. */
    fun guestBinds(rootPath: String, binds: List<String>): List<String> =
        FIXED_GUEST + bindsTargets(binds)

    /**
     * Maps the prepared guest environment and command onto a chroot script for the app's own
     * [uid] and supplementary [groups], so rootfs files stay writable by the app later.
     */
    fun prepare(
        rootfs: File,
        hostEnv: Map<String, String>,
        uid: Int,
        groups: List<Int>,
        su: String,
        guestEnv: List<String>,
        guestCommand: List<String>,
        binds: List<String> = emptyList(),
    ): Plan {
        val rootPath = rootfs.canonicalPath
        if (rootPath.count { it == '/' } < 2) throw Unsupported("path")
        if (guestEnv.any { '=' !in it || !Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it.substringBefore('=')) }) {
            throw Unsupported("environment")
        }
        if (guestCommand.isEmpty()) throw Unsupported("command")
        val storage = linkedMapOf<String, String>()
        for (value in binds) {
            val parts = value.split(':')
            if (parts.size !in 1..2 || parts.any { !absolutePath(it) }) throw Unsupported("bind")
            val host = parts[0]
            val guest = parts.getOrElse(1) { host }
            when {
                guest == "/storage" && "/storage" !in storage -> storage["/storage"] = host
                guest == "/sdcard" && "/sdcard" !in storage -> storage["/sdcard"] = host
                else -> throw Unsupported("bind")
            }
        }
        val host = linkedMapOf<String, String>()
        hostEnv.forEach { (key, value) -> if (!key.startsWith("PROOT_") && key != "LD_LIBRARY_PATH") host[key] = value }
        val runtimeDir = File(rootPath).parentFile ?: throw Unsupported("path")
        return Plan(command(runtimeDir, su), host, script(rootPath, uid, groups, storage, guestEnv, guestCommand))
    }

    /** Script file the sweep is written to (beside the rootfs). */
    fun reapScriptFile(runtimeDir: File): File = File(runtimeDir, "reap-leftovers.sh")

    /** Script file a stop signal is written to (beside the rootfs). */
    fun signalScriptFile(runtimeDir: File): File = File(runtimeDir, "signal-engine.sh")

    /**
     * Root-side sweep run before every start (its script is passed to `su -c`). The engine runs
     * under `su` (the su domain), so the app's own uid sweep cannot read its /proc entries and
     * never signals it: after a force-stop the stale engine keeps listening on the fixed port.
     * Root sees those processes, so match the rootfs marker every guest process carries in its
     * environment and kill this rootfs' engine (`lib/bin.js`) only. Only processes of the app's
     * own [uid] are killed (other app instances in a VM share the path). Prints the number killed.
     */
    fun reapScript(rootPath: String, uid: Int): String = killScript(rootPath, uid, 9)

    /**
     * Root-side signal for this rootfs' engine ([reapScript] with another [signal]) and, when
     * [scriptPath] is given, for a launcher still in its setup phase: its command line names our
     * launcher script before the guest command (and its uid) is in place. The engine inherits the
     * `su` domain, where SELinux refuses the app's own signal and /proc reads. Prints the number
     * signalled.
     */
    fun killScript(rootPath: String, uid: Int, signal: Int, scriptPath: String? = null): String = buildString {
        appendLine("R=${quote(rootPath)}")
        if (scriptPath != null) appendLine("L=${quote(scriptPath)}")
        appendLine("U=$uid")
        appendLine("n=0")
        appendLine("for d in /proc/[0-9]*; do")
        appendLine("  [ -r \"\$d/cmdline\" ] || continue")
        appendLine("  S=\$(/system/bin/tr '\\0' ' ' < \"\$d/cmdline\")")
        if (scriptPath != null) {
            appendLine("  case \"\$S\" in *\"\$L\"*) /system/bin/kill -$signal \"\${d#/proc/}\" 2>/dev/null && n=\$((n+1)); continue ;; esac")
        }
        appendLine("  [ -r \"\$d/environ\" ] || continue")
        appendLine("  [ \"\$(/system/bin/stat -c %u \"\$d\" 2>/dev/null)\" = \"\$U\" ] || continue")
        appendLine("  /system/bin/tr '\\0' '\\n' < \"\$d/environ\" 2>/dev/null | /system/bin/grep -qx \"DSH_GO_RUNTIME_ROOT=\$R\" || continue")
        appendLine("  case \"\$S\" in")
        appendLine("    *'/lib/bin.js'*) /system/bin/kill -$signal \"\${d#/proc/}\" 2>/dev/null && n=\$((n+1)) ;;")
        appendLine("  esac")
        appendLine("done")
        appendLine("echo \"\$n\"")
    }

    private fun absolutePath(value: String): Boolean =
        value.startsWith('/') && value != "/" &&
            value.none { it == ':' || it == '\n' || it == '\u0000' } &&
            value.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private fun script(
        rootPath: String,
        uid: Int,
        groups: List<Int>,
        storage: Map<String, String>,
        guestEnv: List<String>,
        guestCommand: List<String>,
    ): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("# dsh-app chroot launch, rewritten on every start. Exit $SETUP_FAILED = setup failed before DSH.")
        appendLine("R=${quote(rootPath)}")
        // su may reset PATH; the system toybox mount resolves its helpers from it.
        appendLine("PATH=/system/bin:/system/xbin; export PATH")
        appendLine("if [ -z \"\${DSH_APP_CHROOT_NS:-}\" ]; then")
        appendLine("  DSH_APP_CHROOT_NS=1; export DSH_APP_CHROOT_NS")
        appendLine("  exec /system/bin/unshare -m /system/bin/sh \"\$0\"")
        appendLine("fi")
        appendLine("unset DSH_APP_CHROOT_NS")
        appendLine("M=/system/bin/mount")
        appendLine("fail() { echo \"[dsh-app] chroot: \$1 failed\" >&2; exit $SETUP_FAILED; }")
        appendLine("cd \"\$R/root\" || fail cwd")
        appendLine("mkdir -p \"\$R/system\" \"\$R/apex\" || fail mkdir")
        appendLine("\$M -t tmpfs tmpfs \"\$R/dev\" || fail dev")
        appendLine("mkdir -p \"\$R/dev/pts\" \"\$R/dev/shm\" || fail mkdir")
        appendLine("\$M --rbind /dev/pts \"\$R/dev/pts\" || fail devpts")
        for ((name, numbers) in DEVICES) {
            appendLine("/system/bin/mknod \"\$R/dev/$name\" c $numbers || fail devnode")
        }
        // mknod lands 0600 root-owned on a fresh tmpfs; the guest runs as the app UID and
        // Node/libuv opens /dev/null for child stdio, so hand the nodes over.
        appendLine("chmod 666 " + DEVICES.joinToString(" ") { "\"\$R/dev/${it.first}\"" } + " || fail devnode")
        for ((link, target) in listOf("fd" to "/proc/self/fd", "stdin" to "/proc/self/fd/0",
            "stdout" to "/proc/self/fd/1", "stderr" to "/proc/self/fd/2")) {
            appendLine("ln -sfn $target \"\$R/dev/$link\" || fail link")
        }
        // No /dev node binds: toybox mount only autodetects a bind for file-on-file or
        // dir-on-dir; any other source goes through losetup and fails the whole launch.
        appendLine("\$M --bind \"\$R/var/lib/dsh-app/shm\" \"\$R/dev/shm\" || fail shm")
        appendLine("\$M --rbind /proc \"\$R/proc\" || fail proc")
        appendLine("\$M --rbind /sys \"\$R/sys\" || fail sys")
        appendLine("\$M --bind \"\$R/var/lib/dsh-app/empty\" \"\$R/sys/fs/selinux\" || fail selinux")
        appendLine("\$M --bind /system \"\$R/system\" || fail system")
        appendLine("\$M --bind /apex \"\$R/apex\" || fail apex")
        for ((guest, source) in storage) {
            appendLine("mkdir -p \"\$R$guest\" && \$M --bind ${quote(source)} \"\$R$guest\" || fail storage")
        }
        append("exec /system/bin/chroot \"\$R\" /usr/bin/setpriv --reuid=$uid --regid=$uid ")
        if (groups.isEmpty()) append("--clear-groups ") else append("--groups=${groups.joinToString(",")} ")
        append("-- /usr/bin/env -i")
        for (entry in guestEnv) append(" ${quote(entry)}")
        appendLine(" \\")
        append("  " + guestCommand.joinToString(" ") { quote(it) })
        append("\n")
    }
}
