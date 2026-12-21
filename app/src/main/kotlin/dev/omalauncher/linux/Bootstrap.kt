package dev.omalauncher.linux

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.StringRes
import dev.omalauncher.R
import dev.omalauncher.system.CountingInputStream
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.net.openHttp
import dev.omalauncher.upgrade.Provisioner
import dev.omalauncher.upgrade.StepJournal
import dev.omalauncher.upgrade.writeAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

private const val TAG = "bootstrap"
private const val ROOTFS_URL = "http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"
private const val TARBALL = "ArchLinuxARM-aarch64-latest.tar.gz"

private const val NETWORK_TRIES = 3

private const val FORK_CHECK_SECONDS = 30L

private const val TARBALL_SPACE = 900_000_000L

private const val SYSTEM_SPACE = 2_100_000_000L

private class NoRetry(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

private fun Throwable.outOfSpace() =
    generateSequence(this) { it.cause }.any {
        (it is ErrnoException && it.errno == OsConstants.ENOSPC) || it.message?.contains("ENOSPC") == true
    }

private fun gigabytes(bytes: Long) = "%.1f GB".format(bytes / 1e9)

private val PACKAGES =
    listOf(
        "foot", "ttf-dejavu", "btop", "fastfetch", "ttf-jetbrains-mono", "ttf-nerd-fonts-symbols-mono",
        "neovim", "starship", "eza", "bat", "fd", "ripgrep", "fzf", "zoxide", "tmux", "gum", "jq", "tealdeer",
        "man-db", "less", "dua-cli", "inxi", "whois", "git", "bash-completion", "pulseaudio", "pulseaudio-alsa", "micro",
        // What scripts and the Arch wiki take for granted: `hostname`, and `sudo -u` to run a service as its own user
        // (`su postgres` says the account expired, as Arch locks system accounts).
        "inetutils", "sudo", "util-linux",
    )

/** Firmware and kernel modules are useless under proot; pacman never unpacks them. */
private const val NO_EXTRACT = "NoExtract = usr/lib/firmware/* usr/lib/modules/*"

val CORE_PACKAGES = PACKAGES.toSet()

enum class Stage(
    @StringRes val label: Int,
) {
    Download(R.string.linux_stage_download),
    Extract(R.string.linux_stage_extract),
    Configure(R.string.linux_stage_configure),
    Packages(R.string.linux_stage_packages),
    Agents(R.string.linux_stage_agents),
}

sealed interface LinuxState {
    data object Checking : LinuxState

    data object NotInstalled : LinuxState

    data class Installing(
        val stage: Stage,
        val step: String,
        val progress: Float?,
        val log: List<String>,
    ) : LinuxState

    data class Failed(
        val stage: Stage,
        val message: String,
        val log: List<String>,
    ) : LinuxState

    data object Installed : LinuxState

    data object Removing : LinuxState
}

private class Step(
    val id: String,
    val stage: Stage,
    @StringRes val label: Int,
    val network: Boolean,
    val optional: Boolean = false,
    val isDone: (() -> Boolean)? = null,
    val run: suspend () -> Unit,
)

class Bootstrap(
    private val context: Context,
    private val proot: Proot,
    private val agents: AgentStore,
    private val pacman: Pacman,
    private val provisioner: Provisioner,
) {
    private val _state = MutableStateFlow<LinuxState>(LinuxState.Checking)
    val state = _state.asStateFlow()

    val isInstalled get() = _state.value == LinuxState.Installed

    val wanted get() = File(proot.filesDir, "rootfs-steps.json").exists() || choiceFile.exists()

    private val _updates = MutableStateFlow<JobState>(JobState.Idle)
    val updates = _updates.asStateFlow()

    private val log = OutputTail(2_000)
    // Load only after the preflight has repaired stale Android app-data ownership.
    private val journal by lazy { StepJournal(File(proot.filesDir, "rootfs-steps.json")) }

    private val choiceFile get() = File(proot.filesDir, "setup-agents")

    val chosenAgents: List<Agent>
        get() = runCatching { choiceFile.readLines() }.getOrDefault(emptyList()).mapNotNull { bin -> AGENTS.find { it.bin == bin } }

    fun choose(picked: List<Agent>) {
        proot.filesDir.mkdirs()
        choiceFile.writeText(picked.joinToString("") { it.bin + "\n" })
    }

    private var stage = Stage.Download
    private var step = ""

    private val steps =
        listOf(
            Step("rootfs", Stage.Download, R.string.linux_step_download, network = true) { installRootfs() },
            Step("etc-2", Stage.Configure, R.string.linux_step_configure, network = false) { configure() },
            Step("forks-1", Stage.Configure, R.string.linux_step_forks, network = false, isDone = { journal.setupComplete }) {
                checkForks()
            },
            Step("machine-id-1", Stage.Configure, R.string.linux_step_configure, network = false) { writeMachineId() },
            // Keep the extracted tree writable by the app while host-side configuration is being written.
            // chroot setup commands still run as root; switch ownership only after all direct host writes finish.
            Step("rootfs-owner-1", Stage.Configure, R.string.linux_step_configure, network = false) { setRootfsOwnershipAsRoot() },
            Step("keyring-1", Stage.Configure, R.string.linux_step_keyring, network = false) {
                guest("pacman-key --init && pacman-key --populate archlinuxarm")
            },
            // The ALARM image ships a kernel and firmware (~1 GB, split into sub-packages) we can't use.
            Step("no-kernel-1", Stage.Configure, R.string.linux_step_no_kernel, network = false) {
                guest("pacman -Rdd --noconfirm linux-aarch64 \$(pacman -Qq | grep ^linux-firmware); true")
            },
            Step("packages-3", Stage.Packages, R.string.linux_step_packages, network = true) {
                try {
                    guest(pacmanInstall(if (journal.ranAny("packages-")) pacman.withoutRemoved(PACKAGES) else PACKAGES, refresh = true))
                    guest("test -x /usr/bin/setpriv && /usr/bin/setpriv --no-new-privs /usr/bin/true")
                } catch (e: IllegalStateException) {
                    if (Mirrors.downloadFailed(log.toList())) {
                        Mirrors.rotate(proot.rootfs, log.toList())
                        Mirrors.clearSyncDatabases(proot.rootfs)
                    }
                    throw e
                }
            },
            Step("opencode-npm-options-1", Stage.Configure, R.string.linux_step_configure, network = false) { dropOpenCodeNpmOptions() },
            Step("keymap-1", Stage.Packages, R.string.linux_step_keymap, network = false, isDone = { proot.keymap.exists() }) { compileKeymap() },
        )

    private fun Step.done() = isDone?.invoke() ?: (id in journal)

    private suspend fun Step.attempt() {
        repeat(if (network) NETWORK_TRIES - 1 else 0) { n ->
            try {
                return run()
            } catch (e: Exception) {
                if (e is NoRetry || e is CancellationException) throw e
                Log.w(TAG, "step $id attempt ${n + 2}/$NETWORK_TRIES failed", e)
                log.add(text(R.string.linux_log_retrying, "${e.javaClass.simpleName}: ${e.message}", n + 2, NETWORK_TRIES))
                kotlinx.coroutines.delay(5_000L * (n + 1))
            }
        }
        run()
    }

    suspend fun run() =
        withContext(Dispatchers.IO) {
            try {
                // CHROOT requires Android root. Calling the standard su entry point here
                // lets Magisk show its normal authorization dialog before setup starts.
                // PROOT remains usable without root.
                if (proot.runtimeMode == Proot.RuntimeMode.CHROOT && !proot.requestRootAccess()) {
                    throw IOException("Для CHROOT необходимо разрешить root-доступ в Magisk (или другом su-менеджере).")
                }
                // When the user presses "Try again" after an incomplete rootfs extraction,
                // remove the partial tree as root first. rmdir is insufficient because the
                // failed extraction may have created thousands of files; deleteRootfsAsRoot()
                // validates the exact dedicated path before running rm -rf.
                val previousState = _state.value
                if (previousState is LinuxState.Failed && !journal.setupComplete && "rootfs" !in journal) {
                    deleteRootfsAsRoot()
                }
                _state.value = LinuxState.Installing(Stage.Configure, "Проверка и исправление прав данных приложения", null, log.toList())
                repairAppDataOwnership()
                when {
                    journal.setupComplete -> update()
                    !choiceFile.exists() -> {
                        _state.value = LinuxState.NotInstalled
                        runCatching { deleteRootfsAsRoot() }.onFailure { Log.e(TAG, "leftover rootfs", it) }
                        return@withContext
                    }
                    else -> setup()
                }
                _state.value = LinuxState.Installed
            } catch (e: Throwable) {
                if (cancelled) {
                    Log.i(TAG, "setup cancelled")
                    return@withContext
                }
                Log.e(TAG, "setup failed", e)
                _state.value = LinuxState.Failed(stage, e.message ?: e.toString(), log.toList())
            }
        }

    fun installedWhileStopped(): Boolean {
        if (!journal.setupComplete) return false
        _state.value = LinuxState.Installed
        return true
    }

    @Volatile private var cancelled = false

    @Volatile private var connection: HttpURLConnection? = null

    val cancellable get() = !journal.setupComplete && !cancelled

    /**
     * Stops an install that hasn't completed: the download and the unpack stop at their next block. The caller kills
     * guest commands, waits for [run] to return, then calls [remove]. False when there's nothing to cancel.
     */
    fun cancel(): Boolean {
        if (!cancellable) return false
        cancelled = true
        connection?.disconnect()
        return true
    }

    private fun checkCancelled() {
        if (cancelled) throw CancellationException("cancelled")
    }

    fun failBeforeSetup(error: Throwable) {
        Log.e(TAG, "Linux preparation failed before setup", error)
        _state.value = LinuxState.Failed(Stage.Configure, error.message ?: error.javaClass.simpleName, log.toList())
    }

    suspend fun install(picked: List<Agent>) {
        withContext(Dispatchers.IO) {
            _state.value = LinuxState.Installing(Stage.Configure, "Проверка и исправление прав данных приложения", null, log.toList())
            repairAppDataOwnership()
            choose(picked)
        }
        run()
    }

    /**
     * Deletes the rootfs and what we recorded about it. Callers stop guest
     * processes first. Launcher data (themes, widgets) lives outside it and stays.
     */
    suspend fun remove() =
        withContext(Dispatchers.IO) {
            _state.value = LinuxState.Removing
            backlog = emptyList()
            pacman.lock.withLock {
                try {
                    deleteRootfsAsRoot()
                } catch (e: Exception) {
                    Log.e(TAG, "rootfs not fully deleted", e)
                }
                journal.reset()
                provisioner.forgetAll()
                choiceFile.delete()
                proot.keymap.delete()
                context.cacheDir.listFiles { f -> f.name.startsWith(TARBALL) }?.forEach { it.delete() }
                log.clear()
                cancelled = false
            }
            _state.value = LinuxState.NotInstalled
        }

    private suspend fun setup() {
        for (step in steps) {
            if (step.done()) continue
            checkCancelled()
            report(step.stage, text(step.label))
            try {
                step.attempt()
                journal.mark(step.id)
            } catch (e: Exception) {
                if (!step.optional || e is CancellationException) throw e
                log.add(text(R.string.linux_log_step_failed, text(step.label), "${e.message}"))
            }
        }
        installAgents()
        checkCancelled()
        journal.completeSetup()
    }

    private suspend fun update() {
        val pending = steps.filterNot { it.done() }
        val blocking = pending.takeWhile { !it.network }
        for (step in blocking) {
            report(step.stage, text(step.label))
            step.run()
            journal.mark(step.id)
        }
        backlog = pending.drop(blocking.size)
    }

    private var backlog: List<Step> = emptyList()

    private val backlogRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun runBacklog() {
        if (!backlogRunning.compareAndSet(false, true)) return
        try {
            runSteps()
        } finally {
            backlogRunning.set(false)
        }
    }

    private suspend fun runSteps() =
        withContext(Dispatchers.IO) {
            val todo = backlog.filterNot { it.done() }
            if (todo.isEmpty()) return@withContext
            for (step in todo) {
                _updates.value = JobState.Working(step.label, emptyList())
                try {
                    pacman.lock.withLock { step.attempt() }
                    journal.mark(step.id)
                } catch (e: Throwable) {
                    Log.w(TAG, "update step ${step.id} failed", e)
                    _updates.value = JobState.Failed(log.toList().takeLast(12) + (e.message ?: e.toString()))
                    return@withContext
                }
            }
            _updates.value = JobState.Idle
        }

    private suspend fun installAgents() {
        val chosen = chosenAgents
        for (agent in chosen) {
            if (agents.isInstalled(agent)) continue
            checkCancelled()
            try {
                report(Stage.Agents, text(R.string.linux_step_agent, agent.name))
                guest(agents.installScript(agent))
                agents.onInstalled(agent)
            } catch (e: IllegalStateException) {
                log.add(text(R.string.linux_log_agent_failed, agent.name))
            }
        }
        chosen.firstOrNull { agents.isInstalled(it) }?.let(agents::choose)
    }

    private fun report(
        stage: Stage,
        step: String,
        progress: Float? = null,
    ) {
        this.stage = stage
        this.step = step
        if (journal.setupComplete && _state.value == LinuxState.Installed) return
        _state.value = LinuxState.Installing(stage, step, progress, log.toList())
    }

    private fun installRootfs() {
        check(!journal.setupComplete) { "refusing to replace a set-up system" }
        // prepareRootfsDirectory() removes stale contents as root and recreates an app-writable
        // mount point. Do not delete that directory from the app process: app-private filesDir is
        // not writable by the app, so it cannot recreate the directory after deleting it.
        prepareRootfsDirectory()
        val tarball =
            try {
                obtainTarball()
            } catch (e: Exception) {
                throw if (e.outOfSpace()) outOfSpace(e) else e
            }
        try {
            extract(tarball)
        } catch (e: Exception) {
            if (e is NoRetry || e is CancellationException || e.outOfSpace()) {
                runCatching { deleteRootfsAsRoot() }
                throw if (e is NoRetry || e is CancellationException) e else outOfSpace(e)
            }
            if (tarball.parentFile == context.cacheDir) tarball.delete()
            throw e
        }
        tarball.delete()
    }

    /**
     * Android can leave the package data directory owned by the previous appId after
     * an update/reinstall. Repair it as root before touching setup-agents or the journal.
     */
    private fun repairAppDataOwnership() {
        val uid = android.os.Process.myUid()
        val gid = android.system.Os.getgid()
        val path = shellQuote(context.dataDir.canonicalPath)
        val rootfsPath = shellQuote(proot.rootfs.canonicalPath)
        // Keep the potentially multi-gigabyte rootfs out of recursive ownership repair.
        // Its ownership is managed separately by the rootfs setup steps.
        val command =
            "chown $uid:$gid $path && " +
                "find $path -path $rootfsPath -prune -o -exec chown $uid:$gid {} + && " +
                "(restorecon $path >/dev/null 2>&1 || true) && " +
                "find $path -path $rootfsPath -prune -o -exec restorecon {} + >/dev/null 2>&1 && " +
                "test \"\$(stat -c %u $path)\" = $uid"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IOException("Не удалось исправить права данных OmaRootLauncher: $output")
        }
        Log.i(TAG, "app data ownership verified: uid=$uid gid=$gid path=${context.dataDir}")
    }

    /** Deletes only the dedicated OmaRootLauncher rootfs; Android app UID cannot remove root-owned chroot files. */
    private fun deleteRootfsAsRoot() {
        val root = proot.rootfs.canonicalPath
        val expectedRoot = File(proot.filesDir, "omachroot").canonicalPath
        if (root != expectedRoot) {
            throw IOException("Refusing to delete unexpected rootfs path: $root")
        }
        val quoted = shellQuote(root)
        val command = "rm -rf -- $quoted && test ! -e $quoted"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IOException("Cannot delete OmaRootLauncher rootfs: $output")
        }
    }

    /** Creates the app-private rootfs location with app ownership so the installer can safely stream files into it. */
    private fun prepareRootfsDirectory() {
        val uid = android.os.Process.myUid()
        val gid = android.system.Os.getgid()
        val root = shellQuote(proot.rootfs.canonicalPath)
        val command = "rm -rf -- $root && mkdir -p -- $root && chown $uid:$gid -- $root && chmod 0700 -- $root && (restorecon -RF $root >/dev/null 2>&1 || true)"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw IOException("Cannot prepare OmaRootLauncher rootfs: $output")
        }
    }

    private fun requireSpace(bytes: Long) {
        val free = proot.filesDir.usableSpace
        if (free < bytes) {
            throw NoRetry(text(R.string.linux_error_no_space, gigabytes(bytes), gigabytes(free)))
        }
    }

    private fun outOfSpace(e: Exception) =
        NoRetry(text(R.string.linux_error_out_of_space, gigabytes(TARBALL_SPACE + SYSTEM_SPACE)), e)

    /** The server's "latest" moves: a download resumes only while If-Range says it's still the same file. */
    private fun obtainTarball(): File {
        val external = context.getExternalFilesDir(null)?.let { File(it, TARBALL) }
        if (external != null && external.exists()) return external
        val target = File(context.cacheDir, TARBALL)
        if (target.exists()) return target
        val partial = File(context.cacheDir, "$TARBALL.part")
        val validator = File(context.cacheDir, "$TARBALL.version")
        requireSpace(TARBALL_SPACE - (if (partial.exists()) partial.length() else 0L) + SYSTEM_SPACE)
        report(Stage.Download, text(R.string.linux_step_download), 0f)
        val conn = openHttp(ROOTFS_URL)
        connection = conn
        try {
            checkCancelled()
            download(conn, partial, validator)
        } finally {
            connection = null
            conn.disconnect()
        }
        checkCancelled()
        check(partial.renameTo(target)) { text(R.string.linux_error_move_download) }
        validator.delete()
        return target
    }

    private fun download(
        conn: HttpURLConnection,
        partial: File,
        validator: File,
    ) {
        // A partial file is resumable only when the validator from the same response exists.
        // Otherwise start from byte zero; appending an unrelated response corrupts the archive.
        val savedValidator = validator.takeIf { partial.isFile && it.isFile }
            ?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        val have = if (savedValidator != null) partial.length() else 0L
        if (have == 0L) {
            partial.delete()
            validator.delete()
        } else {
            conn.setRequestProperty("Range", "bytes=$have-")
            conn.setRequestProperty("If-Range", savedValidator)
        }

        val status = conn.responseCode
        if (status == 416) {
            partial.delete()
            validator.delete()
            throw IOException("Server rejected the saved download range; retrying from the beginning")
        }
        val resumed = status == HttpURLConnection.HTTP_PARTIAL && have > 0L
        if (status == HttpURLConnection.HTTP_PARTIAL && !resumed) {
            throw IOException("Server returned partial content without a matching local partial file")
        }
        if (status != HttpURLConnection.HTTP_OK && !resumed) {
            throw IOException(text(R.string.linux_error_http, status))
        }

        val total = if (resumed) {
            val range = conn.getHeaderField("Content-Range")
                ?: throw IOException("Missing Content-Range in resumed download")
            val match = Regex("^bytes (\\d+)-(\\d+)/(\\d+|\\*)$").matchEntire(range.trim())
                ?: throw IOException("Invalid Content-Range: $range")
            val rangeStart = match.groupValues[1].toLong()
            val rangeEnd = match.groupValues[2].toLong()
            if (rangeStart != have || rangeEnd < rangeStart) {
                partial.delete()
                validator.delete()
                throw IOException("Download range does not continue at byte $have: $range")
            }
            val expectedBody = rangeEnd - rangeStart + 1L
            if (conn.contentLengthLong > 0L && conn.contentLengthLong != expectedBody) {
                partial.delete()
                validator.delete()
                throw IOException("Partial response length does not match Content-Range: $range")
            }
            match.groupValues[3].toLongOrNull() ?: -1L
        } else {
            conn.contentLengthLong
        }

        (conn.getHeaderField("ETag") ?: conn.getHeaderField("Last-Modified"))
            ?.takeIf { it.isNotBlank() }?.let(validator::writeText) ?: validator.delete()

        conn.inputStream.use { input ->
            java.io.FileOutputStream(partial, resumed).use { out ->
                val buf = ByteArray(1 shl 16)
                var done = if (resumed) have else 0L
                var lastReport = done
                while (true) {
                    checkCancelled()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done - lastReport >= 4L * 1024L * 1024L) {
                        lastReport = done
                        report(
                            Stage.Download,
                            if (total > 0) text(R.string.linux_step_downloaded, done shr 20, total shr 20)
                            else text(R.string.linux_step_downloaded_unknown, done shr 20),
                            if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null,
                        )
                    }
                }
                out.fd.sync()
            }
        }
        check(total <= 0L || partial.length() == total) {
            "Downloaded archive size mismatch: expected=$total actual=${partial.length()}"
        }
    }

    private fun extract(tarball: File) {
        report(Stage.Extract, text(R.string.linux_step_extract_start), 0f)
        val root = proot.rootfs
        // installRootfs() owns rootfs preparation. Never clear it here: extraction must
        // operate on the directory that was prepared exactly once for this transaction.
        requireSpace(SYSTEM_SPACE)
        check(root.isDirectory && root.canonicalFile == File(proot.filesDir, "omachroot").canonicalFile) {
            "OmaRootLauncher rootfs directory is missing or points outside app storage: ${root.absolutePath}"
        }
        journal.reset()
        provisioner.forgetAll()
        val total = tarball.length()
        val counter = CountingInputStream(tarball.inputStream())
        TarArchiveInputStream(GZIPInputStream(BufferedInputStream(counter, 1 shl 16), 1 shl 16)).use { tar ->
            var count = 0
            while (true) {
                checkCancelled()
                val entry = tar.nextEntry ?: break
                val name = entry.name.removePrefix("./").trimEnd('/')
                if (name.isEmpty() || skipEntry(name)) continue
                // Resolve archive names lexically, without canonicalPath: canonicalPath follows
                // existing symlinks and can redirect a later archive entry to the link target.
                val rootPath = root.toPath().toAbsolutePath().normalize()
                val entryPath = rootPath.resolve(name).normalize()
                check(entryPath.startsWith(rootPath) && entryPath != rootPath) {
                    "Unsafe path in Arch archive: $name"
                }
                val file = entryPath.toFile()
                val parent = file.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    createArchiveDirectoryAsRoot(parent)
                }
                when {
                    entry.isDirectory -> {
                        if (!file.isDirectory && !file.mkdirs() && !file.isDirectory) {
                            // Android may deny mkdir(2) for this external location even after
                            // the rootfs mount point was prepared. Fall back to su and return
                            // ownership to the app for the later host-side configuration.
                            createArchiveDirectoryAsRoot(file)
                        }
                    }
                    entry.isSymbolicLink -> {
                        // Use the lexical destination path. canonicalPath would follow an
                        // existing link and could create this link at the wrong location.
                        Files.deleteIfExists(entryPath)
                        val linkPath = entryPath.toString()
                        val target = entry.linkName
                        // Absolute targets are interpreted inside chroot. Relative targets
                        // must remain within the rootfs after lexical resolution.
                        if (!target.startsWith("/")) {
                            val resolvedTarget = entryPath.parent.resolve(target).normalize()
                            check(resolvedTarget.startsWith(rootPath)) {
                                "Unsafe symlink target in Arch archive: $name -> $target"
                            }
                        }
                        // The rootfs directory is app-owned during extraction, so create the
                        // symlink directly first. Starting one "su -c ln" process per archive
                        // symlink is extremely expensive on Android (thousands of process launches).
                        // Fall back to root only on devices/filesystems that deny app symlink creation.
                        try {
                            Files.createSymbolicLink(entryPath, java.nio.file.Paths.get(target))
                        } catch (e: Exception) {
                            Log.d(TAG, "Unprivileged symlink creation failed; retrying as root: $linkPath", e)
                            createRootSymlink(target, linkPath)
                        }
                    }
                    // Hard links aren't allowed in app storage; copy the target instead.
                    entry.isLink -> {
                        val target = File(root, entry.linkName.removePrefix("./"))
                        if (target.exists()) target.copyTo(file, overwrite = true)
                    }
                    entry.isFile -> file.outputStream().use { tar.copyTo(it) }
                    else -> continue
                }
                if (!entry.isSymbolicLink) {
                    // Do not silently ignore chmod failures: env, setpriv and the dynamic
                    // loader must retain executable/readable modes for both runtime modes.
                    val minimumOwnerMode = if (entry.isDirectory) 0x1c0 else 0x180 // 0700 / 0600
                    try {
                        Os.chmod(file.path, (entry.mode and 0x1ff) or minimumOwnerMode)
                    } catch (e: Exception) {
                        throw IOException("Cannot apply archive mode to $name (mode=${entry.mode.toString(8)}): ${e.message}", e)
                    }
                }
                if (++count % 500 == 0) {
                    report(Stage.Extract, context.resources.getQuantityString(R.plurals.linux_step_extracted, count, count), counter.count.toFloat() / total)
                }
            }
        }
        // Do not let configuration/pacman run against an incomplete or incorrectly unpacked tree.
        for (required in listOf("etc", "etc/pacman.conf", "usr", "usr/bin", "usr/bin/env", "usr/bin/setpriv", "usr/lib", "usr/lib/libc.so.6", "var")) {
            val requiredPath = File(root, required)
            check(requiredPath.exists()) { "Arch rootfs extraction is incomplete: missing $required" }
        }
        check(File(root, "usr/bin/env").canExecute()) { "Arch rootfs has a non-executable /usr/bin/env" }
        check(File(root, "usr/bin/setpriv").canExecute()) { "Arch rootfs has a non-executable /usr/bin/setpriv" }
        // Ownership is switched to root by the journaled rootfs-owner step, after configure()
        // and writeMachineId() have finished their host-side writes.
    }

    /**
     * Fallback for archive directories when Android rejects File.mkdirs().
     * The new directory is handed back to the app UID because configure() writes into /etc
     * before the rootfs ownership-switch step.
     */
    private fun createArchiveDirectoryAsRoot(directory: File) {
        val rootPath = proot.rootfs.canonicalPath
        val path = directory.toPath().toAbsolutePath().normalize().toString()
        val expectedRoot = File(proot.filesDir, "omachroot").canonicalPath
        check(rootPath == expectedRoot && path.startsWith("$rootPath/")) {
            "Refusing to create directory outside Arch rootfs: $path"
        }
        val uid = android.os.Process.myUid()
        val gid = android.system.Os.getgid()
        val quoted = shellQuote(path)
        val command = "mkdir -p -- $quoted && chown $uid:$gid -- $quoted && chmod 0755 -- $quoted && test -d $quoted"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IOException(
                "Cannot create Arch directory: $path " +
                    "(exists=${directory.exists()}, isDirectory=${directory.isDirectory}, " +
                    "parentWritable=${directory.parentFile?.canWrite()}): $output",
            )
        }
    }

    /** Creates a validated link as root because Android may deny symlink(2) to the app UID. */
    private fun createRootSymlink(target: String, linkPath: String) {
        // /data/user/0 may resolve to /data/data. Compare canonical paths consistently
        // instead of mixing canonical rootfs with the extractor's lexical entryPath.
        val rootPath = proot.rootfs.canonicalFile
        val requested = File(linkPath)
        val parent = requested.parentFile?.canonicalFile
            ?: throw IOException("Invalid Arch symlink path: $linkPath")
        val canonicalLink = File(parent, requested.name).path
        check(parent.toPath().startsWith(rootPath.toPath())) {
            "Symlink path escapes Arch rootfs: $linkPath (root=${rootPath.path}, parent=${parent.path})"
        }
        val command = "ln -s -- " + shellQuote(target) + " " + shellQuote(canonicalLink)
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IOException("Cannot create Arch symlink $canonicalLink -> $target: $output")
        }
    }
    /** chroot tools such as pacman-key/gpg require root-owned system files. */
    private fun setRootfsOwnershipAsRoot() {
        val rootPath = proot.rootfs.canonicalPath
        val expectedRoot = File(proot.filesDir, "omachroot").canonicalPath
        check(rootPath == expectedRoot) { "Unexpected Arch rootfs path: $rootPath" }
        val quoted = shellQuote(rootPath)
        val command = "chown -R 0:0 $quoted && chmod 0755 $quoted"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(10, TimeUnit.MINUTES) || process.exitValue() != 0) {
            process.destroyForcibly()
            throw IOException("Cannot set Arch rootfs ownership: $output")
        }
    }

    private fun skipEntry(name: String) =
        name == "boot" ||
            name.startsWith("boot/") ||
            name.startsWith("usr/lib/firmware/") ||
            name.startsWith("usr/lib/modules/") ||
            // /dev is supplied by Android at runtime (PROOT bind or chroot bind mount).
            // Never extract the archive's /dev directory or its contents into app storage.
            name == "dev" ||
            name.startsWith("dev/")

    private fun configure() {
        val root = proot.rootfs
        File(root, "etc/resolv.conf").apply {
            delete()
            writeText(LinuxDns.resolvConf(emptyList(), null))
        }
        File(root, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        File(root, "etc/locale.conf").writeText("LANG=C.UTF-8\n")
        File(root, Mirrors.PATH).writeText(Mirrors.mirrorlist(Mirrors.ordered(Mirrors.country(context))))
        // pacman drops privileges and uses Landlock for downloads; neither works under proot.
        // Its low-speed timeout aborts big packages on slow phone connections, every retry.
        val conf = File(root, "etc/pacman.conf")
        conf.writeText(
            conf
                .readText()
                .replace(Regex("(?m)^(DownloadUser|CheckSpace|DisableSandbox|DisableDownloadTimeout|NoExtract)\\b.*\n"), "")
                .replaceFirst("[options]", "[options]\nDisableSandbox\nDisableDownloadTimeout\n$NO_EXTRACT"),
        )
    }

    /**
     * The image's /etc/machine-id is empty for systemd to fill at first boot, and the guest never boots: D-Bus
     * and what asks it for the machine's id called that invalid. An id that's there is kept.
     */
    private fun writeMachineId() {
        val file = File(proot.rootfs, "etc/machine-id")
        if (runCatching { file.readText() }.getOrDefault("").isBlank()) file.writeText(java.util.UUID.randomUUID().toString().replace("-", "") + "\n")
    }

    private fun dropOpenCodeNpmOptions() {
        val config = File(proot.home, MISE_GLOBAL_CONFIG)
        if (!config.isFile || Files.isSymbolicLink(config.toPath())) return
        val text = config.readText()
        val fixed = withoutOpenCodeNpmOptions(text)
        if (fixed != text) writeAtomically(config, fixed.toByteArray())
    }

    private fun compileKeymap() {
        guest(
            "xkbcli compile-keymap --layout us > /tmp/keymap.xkb || " +
                "/usr/lib/xkbcommon/xkbcli-compile-keymap --layout us > /tmp/keymap.xkb",
        )
        // Clients mmap the keymap and parse it as a C string.
        writeAtomically(proot.keymap, proot.hostFile("/tmp/keymap.xkb").readBytes() + 0)
    }

    /**
     * Runs a pipeline, the smallest guest command that forks. Some custom ROM kernels (4.14, with Android's cgroup v2
     * freezer backported but not its follow-up, upstream 05b289263772) make every fork of a traced process restart
     * forever (#105), and the next step, pacman-key, would hang without a word. Such a phone gets an error naming the cause.
     */
    private fun checkForks() {
        val testCommand = "echo forks | cat"
        log.add("Process check command: $testCommand")
        log.add("Android SDK: ${android.os.Build.VERSION.SDK_INT}")
        log.add("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        log.add("Build fingerprint: ${android.os.Build.FINGERPRINT}")
        log.add("Kernel: ${System.getProperty("os.version")}")
        log.add("Runtime: ${proot.runtimeMode}")
        log.add("Rootfs: ${proot.rootfs.canonicalPath}")
        val process = proot.process(testCommand).start()
        val output = StringBuffer()
        val reader = thread(isDaemon = true) {
            runCatching { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
        }
        if (process.waitFor(FORK_CHECK_SECONDS, TimeUnit.SECONDS)) {
            reader.join(1_000)
            output.toString().lineSequence().filter { it.isNotBlank() }.forEach(log::add)
            log.add("Process check exit code: ${process.exitValue()}")
            check(process.exitValue() == 0 && "forks" in output) { text(R.string.linux_error_cant_run, process.exitValue()) }
            return
        }
        log.add("Process check timed out after $FORK_CHECK_SECONDS seconds")
        log.add("Captured guest output: " + output.toString().ifBlank { "<empty>" })
        process.destroyForcibly()
        // The guest shell may outlive the killed launcher process in CHROOT mode.
        proot.killAll()
        log.add("Guest processes terminated after timeout")
        error(text(R.string.linux_error_kernel))
    }

    private fun text(
        @StringRes id: Int,
        vararg args: Any,
    ) = context.getString(id, *args)

    private fun guest(script: String) {
        log.add("$ $script")
        val code = proot.run(script) { line -> if (log.add(line)) report(stage, step) }
        check(code == 0) { text(R.string.linux_error_command, script.take(60), code) }
    }
}
