package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs `dsh web` in the unpacked rootfs through the app's chroot launcher ([ChrootLaunch]),
 * using the runtime manifest configuration. Reports ready after the token and socket.
 */
class DshProcess(
    private val context: Context,
    private val manifest: RuntimeManifest,
    private val rootfs: File,
    private val listener: Listener,
) {
    interface Listener {
        /** Raw display line and a separate copy with streamed private-key bodies removed. */
        fun onLog(line: String, stream: String, storageLine: String = line)
        fun onReady(source: DshProcess, baseUrl: String, token: String)
        fun onExit(source: DshProcess, code: Int, expected: Boolean)
        /** Called under the process monitor: enqueue owner updates without waiting for its lock. */
        fun onStartupFailure(source: DshProcess)
        /** The start is busy turning PRoot's fake hard links into real files (true), or done (false). */
        fun onTidying(active: Boolean) {}
    }

    @Volatile private var process: Process? = null
    @Volatile private var stopping = false
    @Volatile private var expectedExit = false
    @Volatile private var readyReported = false
    private val startupSignal = CountDownLatch(1)
    @Volatile private var waiter: Thread? = null
    @Volatile private var stopper: Thread? = null
    // Share captured identities across launcher replacement within this app
    // process. Both capture and cleanup use the shared state's monitor.
    private val cleanupState by lazy {
        RuntimeProcessOwnership.cleanupState(rootfs.canonicalPath, AndroidProcess.myUid())
    }
    private val cleanupKnown get() = cleanupState.known
    var port: Int = DEFAULT_PORT
        private set

    @Volatile var startupError: String? = null
        private set

    @Volatile var startupTokenTimedOut: Boolean = false
        private set

    /** The launch command got the phone-control overlay (see [PhoneGuest.launchArg]). */
    var phoneMounted: Boolean = false
        private set

    /** This process runs under a real chroot ([ChrootLaunch]); fixed before it can be spawned. */
    var chroot: Boolean = false
        private set

    /** True only once chroot-specific launch setup (script write or process spawn) begins. */
    @Volatile var chrootLaunchAttempted: Boolean = false
        private set

    val launchDiagnostics = LaunchDiagnostics()
    val executionMode: String? get() = launchDiagnostics.currentMode(process?.isAlive == true)

    /**
     * [binds] are the phone storage binds (`host` or `host:guest`) from [PhoneStorage.binds].
     * [safe] boots the rescue profile instead of `web` (see [SafeMode.profileArg]).
     */
    fun start(
        guestEnv: Map<String, String>,
        binds: List<String> = emptyList(),
        safe: Boolean = false,
        phone: Boolean = false,
        searchOverlay: Boolean = false,
        authOverlay: Boolean = false,
        speechOverlay: Boolean = false,
        onLaunchMethod: ((String) -> Unit)? = null,
    ) {
        check(process == null) { "already started" }
        val cleanup = reapStrays(allowObservationGap = true)
        check(!cleanup.ownedRemaining) { "runtime cleanup incomplete; stop the engine and retry" }
        if (!cleanup.complete) listener.onLog("[dsh-app] starting with incomplete process observation; no captured runtime identities remain", "system")
        val pidFile = File(rootfs, "tmp/dsh-web.pid")
        pidFile.delete() // also removes a stale/dangling symlink; never reuse a previous run's PID
        check(!java.nio.file.Files.exists(pidFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "cannot remove stale runtime pid file" }
        val rootPath = rootfs.canonicalPath
        // The port is fixed at DEFAULT_PORT. A force-stop leaves the old engine running (it is in
        // the su domain, so reapStrays cannot see it); it still holds the port, so kill it first.
        reapLeftovers(rootPath)
        port = DEFAULT_PORT
        check(waitPortFree(port)) { "port $port is still in use; stop whatever holds it and retry" }
        // Old PRoot/tawcroot launches left fake hard links no other launcher can read: turn them
        // into real files before chroot enters the tree.
        if (L2sMigration.pending(rootfs)) tidyLinks(binds)
        if (TawcrootLinks.pending(rootfs)) untangleTawcroot()

        val launchArgv = manifest.launchArgv
        check(launchArgv.isNotEmpty()) { "runtime manifest has no launch.argv" }
        val envAt = launchArgv.indexOf("/usr/bin/env")
        check(envAt >= 0 && launchArgv.getOrNull(envAt + 1) == "-i") { "runtime manifest has no guest environment" }
        val vars = mapOf(
            "{ROOTFS}" to rootPath,
            "{PORT}" to port.toString(),
        )
        fun expand(s: String) = vars.entries.fold(s) { acc, (k, v) -> acc.replace(k, v) }

        // PRoot/tawcroot's Node resolved through a preload DNS hook; chroot runs the runtime's own.
        val effectiveGuestEnv = LinkedHashMap(guestEnv).apply { put("DSH_GO_RUNTIME_ROOT", rootPath) }
        val guest = ArrayList<String>()
        var at = envAt + 2
        while (at < launchArgv.size) {
            val arg = launchArgv[at]
            if (arg == GUEST_ENV) {
                effectiveGuestEnv.forEach { (k, v) -> guest += "$k=$v" }
                at++
                break
            }
            if ('=' !in arg || !ENV_NAME.matches(arg.substringBefore('='))) break
            guest += expand(arg)
            at++
        }
        check(at <= launchArgv.size && launchArgv.drop(at).isNotEmpty()) { "runtime manifest has no guest command" }
        // Only overlays successfully prepared for this launch; cleanup may leave an old file behind.
        // Also require the file in place (a missing --patch file stops DSH).
        var searchPending = !safe && searchOverlay && SessionSearchGuest.file(rootfs).isFile
        // Subscription sign-in: the same rule for the auth bridge overlay.
        var authPending = !safe && authOverlay && AppAuthGuest.file(rootfs).isFile
        // On-device voice input: the recognizer's phone settings, same rule.
        var speechPending = !safe && speechOverlay && SpeechGuest.file(rootfs).isFile
        var profileSelected = false
        val guestCommand = ArrayList<String>()
        for (arg in launchArgv.drop(at)) {
            val selected = SafeMode.profileArg(arg, safe)
            if (selected != null) profileSelected = true
            // Phone control: add its --patch overlay to `dsh web` (never in safe mode).
            val withPhone = if (phone && !safe && !phoneMounted) PhoneGuest.launchArg(selected ?: arg) else null
            if (withPhone != null) phoneMounted = true
            val withSearch = if (searchPending) SessionSearchGuest.launchArg(withPhone ?: selected ?: arg) else null
            if (withSearch != null) searchPending = false
            val withAuth = if (authPending) AppAuthGuest.launchArg(withSearch ?: withPhone ?: selected ?: arg) else null
            if (withAuth != null) authPending = false
            val withSpeech = if (speechPending) SpeechGuest.launchArg(withAuth ?: withSearch ?: withPhone ?: selected ?: arg) else null
            if (withSpeech != null) speechPending = false
            guestCommand += expand(withSpeech ?: withAuth ?: withSearch ?: withPhone ?: selected ?: arg)
        }
        check(!safe || profileSelected) { "safe mode: this runtime's launch command has no `dsh web` to replace" }

        val hostEnv = linkedMapOf<String, String>()
        hostEnv["PATH"] = "/system/bin:/system/xbin"
        hostEnv["HOME"] = context.filesDir.absolutePath
        hostEnv["ANDROID_ROOT"] = System.getenv("ANDROID_ROOT") ?: "/system"
        hostEnv["ANDROID_DATA"] = System.getenv("ANDROID_DATA") ?: "/data"
        manifest.launchEnv.forEach { (k, v) -> hostEnv[k] = expand(v) }
        val su = ChrootLaunch.findSu() ?: throw IllegalStateException("chroot: su is not available")
        val (uid, groups) = ChrootLaunch.identity(File("/proc/self/status").readText())
            ?: throw IllegalStateException("chroot: cannot read the app identity")
        val plan = ChrootLaunch.prepare(rootfs, hostEnv, uid, groups, su, guest, guestCommand, binds)
        val builder = ProcessBuilder(plan.command).directory(context.filesDir)
        builder.environment().apply {
            clear()
            putAll(plan.environment)
        }
        chroot = true
        launchDiagnostics.selected(MODE, null)

        readyReported = false
        listener.onLog("[dsh-app] launch method: $MODE${if (safe) " (safe recovery)" else ""}", "system")
        listener.onLog("[dsh-app] launching ${plan.command.joinToString(" ") { redact(it) }}", "system")
        // stop() came in while this was being prepared: don't launch at all.
        if (stopping) {
            listener.onExit(this, 0, true)
            return
        }
        onLaunchMethod?.invoke(MODE)
        chrootLaunchAttempted = true
        val script = ChrootLaunch.scriptFile(File(rootPath).parentFile!!)
        script.writeText(plan.script)
        script.setReadable(true, false)
        script.setExecutable(true, false)
        chrootLaunchAttempted = false
        if (stopping) {
            listener.onExit(this, 0, true)
            return
        }
        chrootLaunchAttempted = true
        val p = builder.start()
        process = p
        launchDiagnostics.spawned()
        val out = pump(p.inputStream.bufferedReader(), "stdout")
        val err = pump(p.errorStream.bufferedReader(), "stderr")
        waiter = thread(name = "dsh-wait", isDaemon = true) {
            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            startupSignal.countDown()
            // The fatal message is usually the last output: let the pumps drain it before reporting.
            try {
                out.join(2000)
                err.join(2000)
            } catch (_: InterruptedException) {
            }
            // Report after a running stop() has finished: its killStrays() must not hit the next launch.
            val stopThread = synchronized(this) {
                process = null
                stopper
            }
            stopThread?.join()
            // An unexpected parent exit can leave children behind too. Keep the
            // controller's ownership until this UID sweep has finished.
            if (stopThread == null) killStrays()
            listener.onExit(this, code, expectedExit)
        }
        // The port deadline starts only after a token. A stuck loader/Node can emit nothing.
        thread(name = "dsh-start-deadline", isDaemon = true) {
            if (startupSignal.await(TOKEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return@thread
            synchronized(this) {
                // Token detection and stop share this lock; a late deadline cannot retire either.
                if (process === p && p.isAlive && !readyReported && !stopping) {
                    startupTokenTimedOut = true
                    failStart("no startup token received within ${TOKEN_TIMEOUT_MS / 1000}s")
                }
            }
        }
        if (stopping) stop()
    }

    /**
     * Earlier PRoot launches left fake hard links under `/root/.l2s`: make them real files
     * ([L2sMigration]) so the chroot can read every name. On an IO error every name stays
     * readable and this start fails; the next start carries on from there.
     */
    private fun tidyLinks(binds: List<String>) {
        val started = System.nanoTime()
        val result = try {
            L2sMigration(rootfs, ::syncFilesystems,
                guestBinds = ChrootLaunch.guestBinds(rootfs.canonicalPath, binds)).run(onSlow = { listener.onTidying(true) })
        } catch (e: Exception) {
            listener.onLog("[dsh-app] chroot: tidying PRoot links stopped (${e.javaClass.simpleName}: ${e.message})", "system")
            throw IllegalStateException("tidying PRoot links: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            listener.onTidying(false)
        }
        if (result is L2sMigration.Result.NotEnoughSpace) {
            listener.onLog("[dsh-app] chroot: files from an earlier launch need ${result.need shr 20} MB plus " +
                "${L2sMigration.MARGIN shr 20} MB spare to start, ${result.free shr 20} MB free", "system")
            throw IllegalStateException("files from an earlier launch need ${result.need shr 20} MB free, ${result.free shr 20} MB free")
        }
        listener.onLog("[dsh-app] moved ${(result as L2sMigration.Result.Done).links} PRoot links to real files in ${(System.nanoTime() - started) / 1_000_000} ms", "system")
    }

    /**
     * Earlier tawcroot launches left emulated hard links: turn them into files
     * ([TawcrootLinks]). Without room this start fails with what to do; nothing is lost.
     */
    private fun untangleTawcroot() {
        val started = System.nanoTime()
        val result = try {
            TawcrootLinks(rootfs, ::syncFilesystems).run(onSlow = { listener.onTidying(true) })
        } finally {
            listener.onTidying(false)
        }
        if (result is TawcrootLinks.Result.NotEnoughSpace) {
            throw IllegalStateException("files from the tawcroot launch need ${result.need shr 20} MB plus " +
                "${L2sMigration.MARGIN shr 20} MB spare to start, ${result.free shr 20} MB free; free up space and retry")
        }
        val done = result as TawcrootLinks.Result.Done
        listener.onLog("[dsh-app] turned ${done.names} tawcroot-linked names into files in ${(System.nanoTime() - started) / 1_000_000} ms", "system")
        if (done.unseen) {
            listener.onLog(
                "[dsh-app] tawcroot: conversion incomplete (${done.unreadableDirs} unreadable path(s), ${done.missingObjects} missing object(s)); kept link store so data can still be recovered",
                "system",
            )
        }
    }

    /** Waits for cleanup and exit reporting; zero waits until completion. */
    fun awaitExit(millis: Long = 0): Boolean {
        // The waiter joins the stopper before reporting exit. Startup can fail
        // after spawning but before allocating it, so await the stopper then.
        val ending = waiter ?: stopper
        ending?.join(millis)
        return ending?.isAlive != true
    }

    /** Preserve a startup failure through cleanup and the service's later STOP. */
    @Synchronized fun failStart(message: String) {
        if (stopping) {
            // STOP may have preceded spawn, then setup failed before start's final stop().
            // Preserve its expected-exit/error facts while cleaning any process now present.
            stop(expected = false)
            return
        }
        startupError = message
        listener.onLog("[dsh-app] start failed: $message", "system")
        listener.onStartupFailure(this)
        stop(expected = false)
    }

    /**
     * Stop DSH itself first (pid file written by the launch command), then the chroot
     * script, then every remaining owned process.
     */
    @Synchronized fun stop(expected: Boolean = true) {
        stopping = true
        startupSignal.countDown()
        if (expected) expectedExit = true
        if (stopper != null) return
        val p = process ?: return
        stopper = thread(name = "dsh-stop", isDaemon = true) {
            try {
                val node = if (p.isAlive) guestRecord() else null
                if (node != null) signalOwned(node, OsConstants.SIGTERM)
                else if (!chroot && p.isAlive) p.destroy() // no su: an ordinary app-uid child
                // The chroot engine is spawned by `su` and inherits the su domain, where
                // SELinux refuses this uid's /proc reads and signals: p.destroy() and
                // signalOwned() are both denied and p would wait forever. Signal it through
                // root, like the stale sweep before a start.
                if (chroot && p.isAlive) rootSignal(OsConstants.SIGTERM)
                waitExit(p, 5000)
                if (chroot && p.isAlive) {
                    rootSignal(OsConstants.SIGKILL)
                    waitExit(p, 2000)
                }
            } finally {
                try {
                    if (p.isAlive) p.destroyForcibly()
                } finally {
                    // Reap children before waiting: an OEM Process.waitFor may not
                    // return until they exit. The waiter still retains this owner.
                    killStrays()
                    p.waitFor()
                }
            }
        }
    }

    private fun waitExit(p: Process, millis: Long): Boolean {
        val deadline = System.nanoTime() + millis * 1_000_000L
        while (p.isAlive && System.nanoTime() < deadline) Thread.sleep(100)
        return !p.isAlive
    }

    /** Guest `dsh web` identity, retained through the final pre-signal PID-reuse check. */
    @Synchronized private fun guestRecord(): RuntimeProcessRecord? = synchronized(cleanupState) {
        captureGuestRecord()
    }

    private fun captureGuestRecord(): RuntimeProcessRecord? {
        return try {
            val pid = File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return null
            val records = processSnapshot().records
            val owned = RuntimeProcessOwnership.owned(records, setOf(rootfs.absolutePath, rootfs.canonicalPath), AndroidProcess.myPid())
            owned.forEach { cleanupKnown[it.pid] = it.started }
            val record = owned.firstOrNull { it.pid == pid } ?: return null
            if (record.argv.any { it.contains("/opt/node") || it.contains("dsh") }) record else null
        } catch (_: Exception) {
            null
        }
    }

    private fun signalOwned(record: RuntimeProcessRecord, value: Int) = runCatching {
        val current = RuntimeProcessOwnership.stat(File("/proc/${record.pid}/stat").readText())
        if (current?.second == record.started && Os.stat("/proc/${record.pid}").st_uid == AndroidProcess.myUid()) {
            Os.kill(record.pid, value)
        }
    }

    private fun pump(reader: java.io.BufferedReader, stream: String) = thread(name = "dsh-$stream", isDaemon = true) {
        val redactor = LogRedactor()
        try {
            reader.useLines { lines ->
                lines.forEach { line ->
                    listener.onLog(line, stream, redactor.line(line))
                    if (!readyReported) detectToken(line)
                }
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized private fun detectToken(line: String) {
        if (readyReported || stopping) return
        val match = TOKEN_URL.find(line) ?: return
        val url = match.value
        val token = TOKEN_PARAM.find(url)?.groupValues?.get(1) ?: return
        readyReported = true
        startupSignal.countDown()
        val base = "http://127.0.0.1:$port"
        thread(name = "dsh-ready", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 90_000
            var delayMs = 20L
            while (System.currentTimeMillis() < deadline && !stopping && process?.isAlive == true) {
                if (canConnect(port)) {
                    listener.onReady(this, base, token)
                    return@thread
                }
                Thread.sleep(delayMs)
                delayMs = when {
                    delayMs < 50L -> 50L
                    delayMs < 100L -> 100L
                    else -> 250L
                }
            }
            if (!stopping && process?.isAlive == true) {
                failStart("token seen but port $port never accepted connections")
            }
        }
    }

    /**
     * Kills guest processes left over from an earlier launch of this rootfs. The engine runs under
     * `su` (the su domain), so [reapStrays] cannot read its `/proc` entries and never signals it:
     * after a force-stop the stale engine keeps listening on the fixed port. Root can see them, so
     * match the rootfs marker every guest process carries in its environment.
     */
    private fun reapLeftovers(rootPath: String) {
        val runtimeDir = File(rootPath).parentFile ?: return
        val script = ChrootLaunch.reapScriptFile(runtimeDir)
        val killed = runRootScript(
            script, ChrootLaunch.reapScript(rootPath, AndroidProcess.myUid()), "stale engine sweep",
        ) ?: return
        if (killed > 0) listener.onLog("[dsh-app] stopped $killed stale engine process(es) from an earlier launch", "system")
    }

    /**
     * Signals this rootfs' engine through `su` ([ChrootLaunch.killScript] also matches a launcher
     * still in its setup phase). True when a process was signalled.
     */
    private fun rootSignal(signal: Int): Boolean {
        val rootPath = rootfs.canonicalPath
        val runtimeDir = File(rootPath).parentFile ?: return false
        val name = if (signal == OsConstants.SIGKILL) "SIGKILL" else "SIGTERM"
        val scriptBody = ChrootLaunch.killScript(
            rootPath, AndroidProcess.myUid(), signal, ChrootLaunch.scriptFile(runtimeDir).absolutePath,
        )
        val killed = runRootScript(ChrootLaunch.signalScriptFile(runtimeDir), scriptBody, "$name signal") ?: return false
        if (killed > 0) listener.onLog("[dsh-app] sent $name to $killed engine process(es)", "system")
        return killed > 0
    }

    /** Writes [body] to [script], runs it through `su`, and reads the count it prints (null: failed). */
    private fun runRootScript(script: File, body: String, what: String): Int? {
        val su = ChrootLaunch.findSu() ?: return null
        return try {
            script.writeText(body)
            script.setReadable(true, false)
            val p = ProcessBuilder(su, "-c", "exec /system/bin/sh ${ChrootLaunch.quote(script.absolutePath)}")
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                listener.onLog("[dsh-app] $what timed out", "system")
                return null
            }
            out.lineSequence().map { it.trim() }.lastOrNull { it.toIntOrNull() != null }?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            listener.onLog("[dsh-app] $what failed (${e.javaClass.simpleName}: ${e.message})", "system")
            null
        }
    }

    /** Waits until [port] can be bound again, so the fixed port becomes usable after a stop. */
    private fun waitPortFree(port: Int, millis: Long = 5_000L): Boolean {
        val deadline = System.nanoTime() + millis * 1_000_000L
        while (true) {
            val free = try {
                ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).close()
                true
            } catch (_: Exception) {
                false
            }
            if (free) return true
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(50)
        }
    }

    /** Reads only this app's uid. Environment values are used for ownership, never logged. */
    private val processReader = object : RuntimeProcessReader {
        override fun pids(): List<Int> = (File("/proc").listFiles() ?: throw IOException("cannot enumerate /proc"))
            .mapNotNull { it.name.toIntOrNull() }
        override fun uid(pid: Int): Int? = try {
            Os.stat("/proc/$pid").st_uid
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT || error.errno == OsConstants.ESRCH) null else throw error
        } catch (_: NoSuchFileException) { null }
        private fun text(pid: Int, name: String): String = Files.readAllBytes(File("/proc/$pid/$name").toPath()).toString(Charsets.UTF_8)
        override fun stat(pid: Int): String = text(pid, "stat")
        override fun command(pid: Int): String = text(pid, "cmdline")
        override fun environment(pid: Int): String = text(pid, "environ")
        override fun cwd(pid: Int): String = Os.readlink("/proc/$pid/cwd")
    }

    private fun processSnapshot(known: Set<Int> = emptySet()): RuntimeProcessSnapshot =
        RuntimeProcessOwnership.scan(processReader, AndroidProcess.myUid(), AndroidProcess.myPid(), known)

    private fun remember(snapshot: RuntimeProcessSnapshot) {
        snapshot.retired.forEach { cleanupKnown.remove(it) }
        for (record in snapshot.records) {
            if (cleanupKnown[record.pid]?.let { it != record.started } == true) cleanupKnown.remove(record.pid)
        }
    }

    /** Reap a captured process tree before releasing #17 ownership to another launch. */
    @Synchronized fun killStrays(): Boolean = reapStrays().complete

    internal data class CleanupResult(val complete: Boolean, val ownedRemaining: Boolean)

    /** Unknown ambient processes are not proof of ownership. Startup may
     * continue after reaping every captured identity, while
     * killStrays itself still reports the observation as incomplete. */
    @Synchronized internal fun reapStrays(allowObservationGap: Boolean = false): CleanupResult = synchronized(cleanupState) {
        reapStraysLocked(allowObservationGap)
    }

    private fun reapStraysLocked(allowObservationGap: Boolean): CleanupResult {
        val myPid = AndroidProcess.myPid()
        val roots = setOf(rootfs.absolutePath, rootfs.canonicalPath)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (true) {
            // A persisted bare PID can be reused by a hidden, unrelated process.
            // Only captured identities supplement the current /proc enumeration.
            val snapshot = processSnapshot(cleanupKnown.keys)
            remember(snapshot)
            val owned = RuntimeProcessOwnership.owned(snapshot.records, roots, myPid, cleanupKnown)
            owned.forEach { cleanupKnown[it.pid] = it.started }
            val ownedRemaining = owned.isNotEmpty() || cleanupKnown.isNotEmpty()
            if (!ownedRemaining && snapshot.observed) return CleanupResult(true, false)
            owned.forEach { signalOwned(it, OsConstants.SIGKILL) }
            if ((!ownedRemaining && allowObservationGap) || System.nanoTime() >= deadline) {
                listener.onLog("[dsh-app] cleanup incomplete: ${owned.size} owned process(es) remain; " +
                    "${snapshot.uncertain.size} process observation(s) unavailable" +
                    if (snapshot.enumerationFailed) "; /proc enumeration unavailable" else "", "system")
                return CleanupResult(false, ownedRemaining)
            }
            Thread.sleep(25)
        }
    }

    private fun redact(arg: String): String {
        val eq = arg.indexOf('=')
        if (eq <= 0) return arg
        val key = arg.substring(0, eq)
        return if (SECRET_KEY.containsMatchIn(key)) "$key=***" else arg
    }

    companion object {
        const val MODE = "chroot"
        const val DEFAULT_PORT = 3080
        const val GUEST_ENV = "{GUEST_ENV}"
        // Bootstrap budget (not a device measurement); token-to-port retains its own 90 seconds.
        private const val TOKEN_TIMEOUT_MS = 180_000L
        private val TOKEN_URL = Regex("""https?://[^\s'"]*[?&#]token=[A-Za-z0-9._~%-]+""")
        private val TOKEN_PARAM = Regex("""[?&#]token=([A-Za-z0-9._~%-]+)""")
        private val SECRET_KEY = Regex("(?i)(key|token|secret|password)")
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        fun canConnect(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500); true }
        } catch (_: Exception) {
            false
        }

    }
}

/** One sync(2): finished copies and renames are on disk before anything depends on them. */
internal fun syncFilesystems() {
    val sync = ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
    sync.inputStream.use { it.readBytes() }
    val code = sync.waitFor()
    if (code != 0) throw IOException("sync exited with $code")
}
