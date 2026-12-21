package dev.omalauncher.linux

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.storage.PhoneStorage
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class Proot(
    private val context: Context,
) {
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    val filesDir: File = context.filesDir
    // Keep the Linux filesystem under app-private storage. /data/local/tmp is shell_data_file
    // and is not directly accessible to an ordinary app process under Android SELinux.
    val rootfs = File(filesDir, "omachroot")
    val tmpDir = File(filesDir, "tmp")

    val runtimeDir = File(filesDir, "xdg")
    val waylandSocket = File(runtimeDir, "wayland-0")
    val keymap = File(filesDir, "keymap.xkb")

    val home = File(rootfs, "root")
    val applications = File(home, ".local/share/applications")
    val launcherConfig = File(home, ".config/omalauncher")

    /**
     * A listable stand-in for /sys: apps may only read /sys/devices/system/cpu,
     * and tools like btop abort when they can't walk the directories above it.
     */
    private val sysDir = File(filesDir, "sys")

    /** Stand-ins for /proc files Android hides from apps. */
    val procShim = ProcShim(File(filesDir, "proc"))

    @Volatile var graphicsEnv: List<String> = SOFTWARE_ENV

    private val prefs = LauncherData.prefs(context)


    enum class RuntimeMode { PROOT, CHROOT }

    var runtimeMode by mutableStateOf(
        runCatching { RuntimeMode.valueOf(prefs.getString(RUNTIME_MODE, RuntimeMode.CHROOT.name)!!) }
            .getOrDefault(RuntimeMode.PROOT),
    )
        private set

    @Volatile private var chrootCapabilityChecked = false
    @Volatile private var chrootCapabilityAvailable = false

    /**
     * Ask the installed su provider for root explicitly. Magisk displays its normal
     * per-app authorization dialog for this command; KernelSU/Superuser providers
     * handle the same standard su request. A missing su binary is not an error for
     * PROOT mode, so callers decide whether root is mandatory.
     */
    fun requestRootAccess(timeoutSeconds: Long = 120L): Boolean {
        val process = try {
            ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
        } catch (e: Exception) {
            Log.i("proot", "No su provider available", e)
            return false
        }
        return try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
                Log.w("proot", "Root authorization request timed out")
                false
            } else {
                val output = process.inputStream.bufferedReader().use { it.readText().trim() }
                process.exitValue() == 0 && output.lineSequence().lastOrNull()?.trim() == "0"
            }
        } catch (e: Exception) {
            process.destroyForcibly()
            Log.w("proot", "Root authorization request failed", e)
            false
        }
    }

    fun chrootAvailable(force: Boolean = false): Boolean {
        if (!force && chrootCapabilityChecked) return chrootCapabilityAvailable
        val probe = File(filesDir, ".chroot-capability")
        val source = File(probe, "source")
        val target = File(probe, "target")
        val available = runCatching {
            if (!rootfs.isDirectory || !File(rootfs, "usr/bin/setpriv").canExecute()) return@runCatching false
            if ((!source.isDirectory && !source.mkdirs()) || (!target.isDirectory && !target.mkdirs())) return@runCatching false
            val mountProbe = "mount -o bind " +
                shellQuote(source.canonicalPath) + " " + shellQuote(target.canonicalPath) +
                " && umount " + shellQuote(target.canonicalPath)
            val rootProbe = "test \"$(id -u)\" = 0 && command -v unshare >/dev/null && command -v chroot >/dev/null && command -v mount >/dev/null && unshare -m /system/bin/sh -c " + shellQuote(mountProbe)
            val process = ProcessBuilder("su", "-c", rootProbe).redirectErrorStream(true).start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                false
            } else process.exitValue() == 0
        }.getOrDefault(false)
        LauncherData.deleteTree(probe)
        chrootCapabilityChecked = true
        chrootCapabilityAvailable = available
        return available
    }

    fun selectRuntimeMode(mode: RuntimeMode): Boolean {
        if (!stopped || mode != RuntimeMode.CHROOT) return false
        if (!(chrootCapabilityChecked && chrootCapabilityAvailable)) return false
        runtimeMode = RuntimeMode.CHROOT
        prefs.edit { putString(RUNTIME_MODE, RuntimeMode.CHROOT.name) }
        return true
    }

    var cpuPinning by mutableStateOf(prefs.getBoolean(CPU_PINNING, true))
        private set

    fun changeCpuPinning(on: Boolean) {
        cpuPinning = on
        prefs.edit { putBoolean(CPU_PINNING, on) }
    }

    var stopped by mutableStateOf(false)

    private val fastLaneSource = File(nativeDir, "libfastpath.so")
    private val fastLane = File(rootfs, FAST_LANE.removePrefix("/"))

    /**
     * Where proot keeps the files behind hard links, which Android denies apps: each link is a symlink into here
     * (--link2symlink, PROOT_L2S_DIR). Without it they sit next to the link, and a program that links a directory
     * entry by entry (uv out of its cache) trips over them; links made before stay where they are and keep working
     * (patches/proot/0004). Inside the rootfs, so they are on its filesystem and go when it does.
     */
    private val linkStore = File(rootfs, "var/lib/proot/l2s")

    private val dataBinds =
        listOf(
            "$GUEST_HOME/.local/share/omarchy" to LauncherData.omarchyDir(context),
            "$GUEST_HOME/.config/omalauncher/widgets" to LauncherData.widgetsDir(context),
            "$GUEST_HOME/.config/omalauncher/style" to LauncherData.styleDir(context),
            "$GUEST_HOME/.config/omalauncher/home" to LauncherData.homeDir(context),
            "$GUEST_HOME/.config/omarchy/themes" to LauncherData.userThemesDir(context),
            "$GUEST_HOME/.config/omarchy/backgrounds" to LauncherData.userBackgroundsDir(context),
        )

    /**
     * Android's Chinese, Japanese and Korean font, which the guest has none of (Arch's is ~300 MB).
     * Absent on some devices; the guest then goes without, as before.
     */
    private val cjkFont = File("/system/fonts/NotoSansCJK-Regular.ttc")

    /**
     * Explicit host paths for guest tools. Do not bind filesDir itself: it contains the rootfs,
     * and binding it below the rootfs would expose the rootfs recursively.
     *
     * These are app-owned data directories only. Shared storage is exposed separately through
     * /host/android (and the traditional /sdcard path).
     */
    private val hostBinds =
        listOf(
            "/host/omalauncher/home" to LauncherData.homeDir(context),
            "/host/omalauncher/themes" to LauncherData.userThemesDir(context),
            "/host/omalauncher/backgrounds" to LauncherData.userBackgroundsDir(context),
            "/host/omalauncher/widgets" to LauncherData.widgetsDir(context),
            "/host/omalauncher/style" to LauncherData.styleDir(context),
            "/host/omalauncher/omarchy" to LauncherData.omarchyDir(context),
        ) + if (PhoneStorage.supported()) listOf("/host/android" to PhoneStorage.root) else emptyList()

    private val fixedBinds = listOf("/tmp" to tmpDir, "/dev/shm" to tmpDir, GUEST_RUNTIME_DIR to runtimeDir) + dataBinds

    private val storageBinds = if (PhoneStorage.supported()) listOf(PhoneStorage.GUEST to PhoneStorage.root) else emptyList()

    private val binds = fixedBinds + storageBinds + hostBinds

    /** Android's CJK font is the one file bound: the rootfs has only its empty stand-in, which the built-in terminal failed to read as a font. */
    fun hostFile(guestPath: String): File {
        if (guestPath == GUEST_CJK_FONT && cjkFont.isFile) return cjkFont
        for ((guest, host) in binds) {
            if (guestPath == guest || guestPath.startsWith("$guest/")) return File(host, guestPath.removePrefix(guest).removePrefix("/"))
        }
        return File(rootfs, guestPath.removePrefix("/"))
    }

    private val visible by lazy { (listOf(rootfs) + binds.map { it.second }).map { it.canonicalFile } }

    fun guestVisible(real: File) = visible.any { real.startsWith(it) }

    private val storageMount get() = File(rootfs, PhoneStorage.GUEST.removePrefix("/"))

    val guestFs by lazy { GuestFs(::hostFile, ::guestVisible) }

    /**
     * Where a guest path that Linux or a widget names is on the Android side, as the guest sees it:
     * `..` stops at /, links are followed inside the guest. Null for a link in a loop or out of the
     * guest, so no path reaches the launcher's own files ([hostFile] is for paths of our own).
     */
    fun guestFile(guestPath: String): File? = runCatching { guestFs.host(guestPath) }.getOrNull()

    fun guestPath(host: File): String? {
        for ((guest, dir) in binds) {
            if (host.startsWith(dir)) return (guest + "/" + host.relativeTo(dir).path).trimEnd('/')
        }
        return if (host.startsWith(rootfs)) "/" + host.relativeTo(rootfs).path else null
    }

    /** Call once, before any guest runs. */
    fun prepare() {
        discardTmp()
        LauncherData.deleteTree(runtimeDir)
        runtimeDir.mkdirs()
        // proot skips a bind whose host directory is missing, and the guest would then write into the rootfs.
        // The empty mount points make the bound directories show up in listings of their parents.
        for ((guest, host) in dataBinds + hostBinds) {
            host.mkdirs()
            if (rootfs.isDirectory) File(rootfs, guest.removePrefix("/")).mkdirs()
        }
        // Its mount point, so / lists it; Android 10 has none (an empty one is all that's left there).
        if (rootfs.isDirectory) storageMount.let { if (PhoneStorage.supported()) it.mkdirs() else it.delete() }
        releasePacman()
        // An empty stand-in, so fontconfig lists the bound font when it reads the directory.
        if (rootfs.isDirectory) {
            val stub = File(rootfs, GUEST_CJK_FONT.removePrefix("/"))
            if (cjkFont.isFile) {
                stub.parentFile?.mkdirs()
                stub.createNewFile()
            } else {
                stub.delete()
            }
        }
        for (sub in listOf("devices/system/cpu", "class", "block", "bus", "dev", "fs", "kernel")) File(sysDir, sub).mkdirs()
        // The stand-in was bound over /usr/bin/bwrap, which left proot's empty mount point there; no package owned
        // it, so pacman refused to install bubblewrap and everything needing it (glycin, so GTK apps). A real
        // bwrap is never empty.
        File(rootfs, "usr/bin/bwrap").takeIf { it.isFile && it.length() == 0L }?.delete()
        File(filesDir, "bwrap-shim").delete()
    }

    private fun releasePacman() {
        File(rootfs, "var/lib/pacman/db.lck").delete()
        Pacman.dropUnfinished(File(rootfs, "var/lib/pacman/local")).takeIf { it.isNotEmpty() }?.let { Log.w("proot", "unfinished pacman entries dropped: $it") }
    }

    fun stop() {
        stopped = true
        killAll()
        releasePacman()
    }

    private val discardedTmp = File(filesDir, "tmp-discarded")

    private fun discardTmp() {
        discardedTmp.mkdirs()
        if (tmpDir.exists() && !tmpDir.renameTo(File(discardedTmp, System.nanoTime().toString()))) LauncherData.deleteTree(tmpDir)
        tmpDir.mkdirs()
        thread(name = "tmp-discard", isDaemon = true) {
            runCatching { LauncherData.deleteTree(discardedTmp) }.onFailure { Log.w("proot", "old /tmp", it) }
        }
    }

    /**
     * The bwrap stand-in (assets/bwrap-shim.sh): user namespaces are unavailable under proot, so the real one
     * fails. glycin and Codex look for bwrap on PATH, where /usr/local/bin precedes the package's /usr/bin.
     */
    fun managed(): List<Managed> =
        listOf(Managed.asset(context, "bwrap-shim.sh", File(rootfs, "usr/local/bin/bwrap"), Policy.Owned, executable = true)) +
            if (fastLaneSource.isFile) listOf(Managed(fastLane, Policy.Owned) { fastLaneSource.readBytes() }) else emptyList()

    private fun command(
        script: String,
        keepChildren: Boolean,
    ): List<String> {
        return listOf(File(nativeDir, "libproot.so").path) +
            (if (keepChildren) emptyList() else listOf("--kill-on-exit")) +
            listOf("--link2symlink", "-0", "-r", rootfs.path) +
            procShim.binds.flatMap { (guest, host) -> listOf("-b", "${host.path}:$guest") } +
            listOf(
                "-b", "/dev",
                "-b", "/proc",
                "-b", "${sysDir.path}:/sys",
                "-b", "/sys/devices/system/cpu",
            ) + (if (cjkFont.isFile) listOf("-b", "${cjkFont.path}:$GUEST_CJK_FONT") else emptyList()) +
            binds.flatMap { (guest, host) -> listOf("-b", "${host.path}:$guest") } +
            listOf(
                "-w", GUEST_HOME,
                "/usr/bin/env", "-i",
                "HOME=$GUEST_HOME",
                "USER=root",
                "LANG=C.UTF-8",
                "TZ=${java.util.TimeZone.getDefault().id}",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/root/.local/bin:/root/.local/share/mise/shims",
                // mise's default npm installer hardlinks packages out of its store in ~/.cache/mise; under proot
                // (--link2symlink) those become symlinks into the store, and `mise cache clear` after installs and
                // updates then breaks them (Grok: "no platform binary installed"). npm copies the files.
                "MISE_NPM_PACKAGE_MANAGER=npm",
                "DISABLE_AUTOUPDATER=1",
                "OPENCODE_DISABLE_AUTOUPDATE=1",
                "GROK_DISABLE_AUTOUPDATER=1",
                "BROWSER=xdg-open",
                "EDITOR=$EDIT_COMMAND",
                "VISUAL=$EDIT_COMMAND",
                "XDG_RUNTIME_DIR=$GUEST_RUNTIME_DIR",
                "DBUS_SESSION_BUS_ADDRESS=${SessionBus.ADDRESS}",
                "WAYLAND_DISPLAY=${waylandSocket.name}",
                "XDG_SESSION_TYPE=wayland",
                "GDK_BACKEND=wayland",
                "QT_QPA_PLATFORM=wayland",
                "MOZ_ENABLE_WAYLAND=1",
                "SDL_VIDEODRIVER=wayland",
            ) + graphicsEnv +
            // Only once the library is there: the dynamic linker complains on every start about one it can't find.
            (if (cpuPinning && fastLane.isFile) listOf("LD_PRELOAD=$FAST_LANE") else emptyList()) +
            listOf("/bin/sh", "-c", script)
    }

    /**
     * Kills every proot we started and every guest process: before the rootfs
     * is deleted. A SIGKILLed proot doesn't take its tracees along
     * (--kill-on-exit needs a clean exit); they run on untraced and spin, so
     * they go too, found by their executable, proot's loader. Our own
     * processes are the only ones whose /proc entries we can read.
     */
    fun killAll() {
        if (runtimeMode == RuntimeMode.CHROOT) {
            val root = runCatching { rootfs.canonicalPath }.getOrNull() ?: return
            val command = "for d in /proc/[0-9]*; do pid=\$(basename \"\$d\"); r=\$(readlink \"\$d/root\" 2>/dev/null || true); if [ \"\$r\" = " + shellQuote(root) + " ]; then kill -9 \"\$pid\" 2>/dev/null || true; fi; done"
            runCatching {
                val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            }
            return
        }
        val proot = File(nativeDir, "libproot.so").path
        val loader = File(nativeDir, "libproot-loader.so").path
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            val argv0 = runCatching { File(dir, "cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().decodeToString() }.getOrNull()
            val exe = runCatching { android.system.Os.readlink(File(dir, "exe").path) }.getOrNull()
            if (argv0 == proot || exe == loader) runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
        }
    }

    /**
     * A guest `sh -c [script]`, stderr merged into stdout. Needs [prepare] to have run; fails while Linux is [stopped].
     *
     * What the script leaves running is killed when it exits (--kill-on-exit), so a widget's or an agent's command
     * can't pile up background processes. [keepChildren] is for launching an app: one whose launcher starts the real
     * program and exits (VS Code's `code`) lost its window a moment after it opened. proot then stays until the last
     * of them is gone, and exits with that one's status instead of the script's. [killAll] ends them like any other.
     */
    fun process(
        script: String,
        keepChildren: Boolean = false,
    ): ProcessBuilder {
        if (stopped) throw java.io.IOException("Linux is stopped")
        if (runtimeMode == RuntimeMode.CHROOT) return chrootProcess(script, keepChildren)
        return ProcessBuilder(command(script, keepChildren)).apply {
            environment().apply {
                clear()
                put("PROOT_LOADER", File(nativeDir, "libproot-loader.so").path)
                put("PROOT_TMP_DIR", tmpDir.path)
                put("LD_LIBRARY_PATH", nativeDir.path)
                // The real path: proot compares it with the ones it resolved, and /data/user/0 is a symlink.
                if (rootfs.isDirectory && (linkStore.isDirectory || linkStore.mkdirs())) put("PROOT_L2S_DIR", linkStore.canonicalPath)
                if (!cpuPinning) {
                    put("PROOT_HOME_CPU", "off")
                    put("PROOT_FASTPATH", "off")
                }
            }
            redirectErrorStream(true)
        }
    }


    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun chrootProcess(script: String, keepChildren: Boolean): ProcessBuilder {
        if (!chrootAvailable()) throw java.io.IOException("Chroot requirements are unavailable")
        val root = rootfs.canonicalFile
        val data = filesDir.canonicalFile
        if (!root.isDirectory || root.path != File(data, "omachroot").canonicalPath) {
            throw java.io.IOException("Linux rootfs path is not OmaRootLauncher managed")
        }

        // In CHROOT, /tmp and /dev/shm live inside the rootfs. Binding the same
        // app-private tmp directory onto both targets is rejected on some Android
        // kernels/SELinux policies (and was the first failing mount on affected devices).
        // Keep those host binds for PROOT, but don't mount them in the CHROOT namespace.
        val chrootBinds = binds.filterNot { (guest, _) -> guest == "/tmp" || guest == "/dev/shm" }
        val temporaryDirectories = listOf("/tmp")

        val mounts = buildList {
            add("/dev" to File("/dev"))
            add("/proc" to File("/proc"))
            addAll(procShim.binds.toList())
            add("/sys" to sysDir)
            add("/sys/devices/system/cpu" to File("/sys/devices/system/cpu"))
            addAll(chrootBinds)
            if (cjkFont.isFile) add(GUEST_CJK_FONT to cjkFont)
        }.distinctBy { it.first }

        val mountCommands = mounts.map { (guest, host) ->
            val target = File(root, guest.removePrefix("/"))
            if (host.isDirectory) {
                if (!target.exists() && !target.mkdirs()) throw java.io.IOException("Cannot create mount point: $guest")
            } else {
                target.parentFile?.mkdirs()
                if (!target.exists() && !target.createNewFile()) throw java.io.IOException("Cannot create mount point: $guest")
            }
            val canonicalTarget = target.canonicalFile
            if (!canonicalTarget.path.startsWith(root.path + File.separator)) throw java.io.IOException("Unsafe mount point: $guest")
            "mount -o bind " + shellQuote(host.canonicalPath) + " " + shellQuote(canonicalTarget.path)
        }
        // /tmp and /dev/shm are ordinary rootfs directories in CHROOT mode.
        // They need the conventional sticky permissions, but no Android bind mount.
        val temporaryDirectoryCommands = temporaryDirectories.map { guest ->
            val target = File(root, guest.removePrefix("/"))
            if (!target.isDirectory && !target.mkdirs()) {
                throw java.io.IOException("Cannot create CHROOT temporary directory: $guest")
            }
            "chmod 1777 " + shellQuote(target.canonicalPath)
        }
        val unmountCommands = mounts.asReversed().map { (guest, _) ->
            "umount " + shellQuote(File(root, guest.removePrefix("/")).canonicalPath) + " 2>/dev/null || true"
        }

        val environment = mutableListOf(
            "HOME=$GUEST_HOME",
            "USER=root",
            "LANG=C.UTF-8",
            "TZ=" + java.util.TimeZone.getDefault().id,
            "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/root/.local/bin:/root/.local/share/mise/shims",
            "MISE_NPM_PACKAGE_MANAGER=npm",
            "DISABLE_AUTOUPDATER=1",
            "OPENCODE_DISABLE_AUTOUPDATE=1",
            "GROK_DISABLE_AUTOUPDATER=1",
            "BROWSER=xdg-open",
            "EDITOR=" + EDIT_COMMAND,
            "VISUAL=" + EDIT_COMMAND,
            "XDG_RUNTIME_DIR=" + GUEST_RUNTIME_DIR,
            "DBUS_SESSION_BUS_ADDRESS=" + SessionBus.ADDRESS,
            "WAYLAND_DISPLAY=" + waylandSocket.name,
            "XDG_SESSION_TYPE=wayland",
            "GDK_BACKEND=wayland",
            "QT_QPA_PLATFORM=wayland",
            "MOZ_ENABLE_WAYLAND=1",
            "SDL_VIDEODRIVER=wayland",
        )
        environment += graphicsEnv
        if (cpuPinning && fastLane.isFile) environment += "LD_PRELOAD=" + FAST_LANE

        // Fresh rootfs images may not contain setpriv yet. Permit only initial bootstrap commands to use env directly;
        // Bootstrap installs util-linux and verifies setpriv before setup completes. Normal runs retain privilege dropping.
        val hasSetpriv = File(root, "usr/bin/setpriv").let { it.isFile && it.canExecute() }
        if (!hasSetpriv) Log.w("proot", "CHROOT bootstrap: /usr/bin/setpriv is missing; util-linux must be installed before setup completes")
        val guestArgv = (if (hasSetpriv) listOf("/usr/bin/setpriv", "--bounding-set=-all", "--no-new-privs", "/usr/bin/env", "-i") else listOf("/usr/bin/env", "-i")) + environment + listOf("/bin/sh", "-c", script)
        val guestCommand = guestArgv.joinToString(" ") { shellQuote(it) }
        val body = buildString {
            append("set -eu; ")
            mountCommands.forEach { append(it).append("; ") }
            temporaryDirectoryCommands.forEach { append(it).append("; ") }
            append("trap ").append(shellQuote(unmountCommands.joinToString("; "))).append(" EXIT; ")
            append("set +e; chroot ").append(shellQuote(root.path)).append(" ").append(guestCommand).append("; guest_status=\$?; set -e; ")
            append("find_guest_pids() { for p in /proc/[0-9]*; do if [ \"\$(readlink \"\$p/root\" 2>/dev/null || true)\" = ")
                .append(shellQuote(root.path)).append(" ]; then basename \"\$p\"; fi; done; }; ")
            if (keepChildren) {
                append("while [ -n \"\$(find_guest_pids)\" ]; do sleep 1; done; ")
            } else {
                append("for pid in \$(find_guest_pids); do kill -9 \"\$pid\" 2>/dev/null || true; done; ")
            }
            append("exit \"\$guest_status\"")
        }
        return ProcessBuilder("su", "-c", "unshare -m /system/bin/sh -c " + shellQuote(body))
            .redirectErrorStream(true)
    }

    fun ptyCommand(script: String): Pair<List<String>, List<String>> {
        val builder = process(script)
        return builder.command() to builder.environment().map { (name, value) -> "$name=$value" }
    }

    companion object {
        private const val CPU_PINNING = "proot_cpu_pinning"
        private const val RUNTIME_MODE = "linux_runtime_mode"

        const val GUEST_HOME = "/root"

        const val GUEST_DOWNLOADS = "$GUEST_HOME/Downloads"

        const val GUEST_RUNTIME_DIR = "/run/user/0"

        private const val FAST_LANE = "/usr/local/lib/libfastpath.so"

        private const val GUEST_CJK_FONT = "/usr/share/fonts/android/NotoSansCJK-Regular.ttc"
    }
}
