// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import com.daryan.tessera.core.shellQuote

/** What every agent installer, and most guides, assume a Linux system already has. */
internal const val TOOLS_PACKAGES =
    "curl ca-certificates git gnupg python3 python3-pip python3-venv wget unzip xz-utils less nano procps"

/** The apt run shared by both engines; see [RootfsInstaller.installToolsProot]. */
internal const val TOOLS_SCRIPT = "set -e\n" +
    "export DEBIAN_FRONTEND=noninteractive\n" +
    "apt-get update\n" +
    "apt-get install -y --no-install-recommends " + TOOLS_PACKAGES + "\n" +
    "apt-get clean\n" +
    "rm -rf /var/lib/apt/lists/*\n"

sealed interface InstallState {
    val running: Boolean get() = false

    data object Idle : InstallState
    data object Resolving : InstallState { override val running = true }
    data class Downloading(val done: Long, val total: Long) : InstallState { override val running = true }
    data object Extracting : InstallState { override val running = true }
    data object Configuring : InstallState { override val running = true }
    /** Installing curl, git and the other tools installers expect to already be there. */
    data object InstallingTools : InstallState { override val running = true }
    data object Done : InstallState
    /** [output] is everything the failing step printed, for diagnostics; [message] is what the user sees. */
    data class Failed(val message: String, val output: String = "") : InstallState
}

/**
 * Installs a distro's rootfs into app storage for PRoot mode:
 * download (digest-checked) -> extract through PRoot -> [RootfsSetup] -> marker file.
 */
class RootfsInstaller(
    private val paths: ContainerPaths,
    private val registry: OciRegistry,
    private val scope: CoroutineScope,
    private val uid: Int,
    private val gid: Int,
    /** Android's own DNS servers, for the tools install apt does; see [HostDns]. */
    private val dns: () -> List<String> = { emptyList() },
) {
    private val _state = MutableStateFlow<InstallState>(InstallState.Idle)
    val state: StateFlow<InstallState> = _state
    private var job: Job? = null
    /** The process the running step started, so cancel reaches its children (tar, apt) too. */
    @Volatile private var childPid = 0

    /** Installs [distro] for PRoot mode, or with [su] for chroot mode (root's own location). */
    fun start(distro: Distro, su: String? = null) {
        if (_state.value.running) return
        job = scope.launch(Dispatchers.IO) {
            _state.value = try {
                if (su == null) install(distro) else installChroot(distro, su)
                InstallState.Done
            } catch (e: CancellationException) {
                InstallState.Idle
            } catch (e: Exception) {
                InstallState.Failed(e.message ?: e.javaClass.simpleName, (e as? InstallFailure)?.output.orEmpty())
            }
        }
    }

    fun cancel() {
        // Cancelling the coroutine only closes its pipes; tar and apt are children of the shell
        // and would keep writing into a system the app is about to delete.
        ProcessTree.killTree(childPid)
        childPid = 0
        job?.cancel()
    }

    /** The distro's image, downloaded and digest-checked; kept across failed attempts. */
    private suspend fun fetch(distro: Distro): Pair<Layer, File> {
        _state.value = InstallState.Resolving
        val layer = registry.resolve(distro, Platform.forAbi(Build.SUPPORTED_ABIS.first()))
        val tarball = File(paths.cacheDir, "rootfs-${layer.digest.substringAfter(':').take(16)}.tar.gz")
        // A same-size cache entry can still be corrupt or swapped; hash it before reuse.
        if (tarball.exists() && !registry.matchesDigest(tarball, layer.digest)) tarball.delete()
        if (tarball.length() != layer.size) {
            _state.value = InstallState.Downloading(0, layer.size)
            registry.download(distro, layer, tarball) { _state.value = InstallState.Downloading(it, layer.size) }
        }
        // The digest proves the bytes are the ones the registry published, not that publishing
        // them was safe. Every entry is checked before root or proot unpacks any of it.
        val unsafe = ArchiveInstaller(registry::matchesDigest).check(tarball, layer.digest)
        if (unsafe != null) {
            tarball.delete()
            throw InstallFailure("The downloaded system failed its archive check: $unsafe", "")
        }
        return layer to tarball
    }

    /**
     * Installs [distro] where chroot mode expects it, as root: unpacked with real ownership
     * into a scratch directory, configured, then moved into place. An existing system there is
     * never replaced.
     */
    private suspend fun installChroot(distro: Distro, su: String) {
        val (layer, tarball) = fetch(distro)
        _state.value = InstallState.Extracting
        val script = File(paths.cacheDir, "chroot-install.sh")
        script.writeText(
            ChrootSetup.script(
                paths.chrootRootfs.path, tarball.path, "${distro.name} ${layer.digest}", dns(),
            ),
        )
        try {
        runInterruptible {
            val proc = ProcessBuilder(su, "-c", "/system/bin/sh ${shellQuote(script.path)}").redirectErrorStream(true).start()
            childPid = pidOf(proc)
            try {
                val output = readTail(proc.inputStream)
                if (proc.waitFor() != 0) throw InstallFailure(output.lastOrNull { it.isNotBlank() } ?: "chroot install failed", output.joinToString("\n"))
            } finally {
                proc.destroy()
            }
        }
        } finally {
            script.delete()
        }
        Provenance.record(paths, ProvenanceRecord("rootfs", distro.name, layer.digest, "docker.io/${distro.repo}:${distro.tag}"))
        tarball.delete()
    }

    private suspend fun install(distro: Distro) {
        val (layer, tarball) = fetch(distro)

        // Extract straight into place: link2symlink records absolute paths, so the tree can't be
        // built elsewhere and moved afterwards (see [StagedRootfs]). The old system is moved
        // aside instead of deleted, so a failed download, extract or apt step leaves the user
        // with the Linux they had rather than with neither.
        _state.value = InstallState.Extracting
        val root = paths.prootRootfs
        StagedRootfs.recover(root, ContainerPaths.INSTALLED_MARKER, StagedRootfs::deleteTree)
        StagedRootfs.rebuild(root, System.currentTimeMillis(), StagedRootfs::deleteTree) {
            val tar = hostTar()
            try {
                // Unzipped here, not with tar's -z: toybox runs /system/bin/zcat for that, which
                // PRoot is refused like tar itself.
                runProot("--link2symlink", "-0", *tar.argv.toTypedArray(), "-xf", "-", "-C", root.path, stdin = tarball)
            } finally {
                tar.file.delete()
            }

            _state.value = InstallState.Configuring
            RootfsSetup.configure(root, uid, gid, dns())
            FakeProc.write(paths.fakeProcDir)
            _state.value = InstallState.InstallingTools
            installToolsProot(root)
            // Inside the rebuild on purpose: a tree without this marker doesn't count as
            // installed, so it must never outlive a failure.
            File(root, ContainerPaths.INSTALLED_MARKER).writeText("${distro.name} ${layer.digest}\n")
        }
        Provenance.record(paths, ProvenanceRecord("rootfs", distro.name, layer.digest, "docker.io/${distro.repo}:${distro.tag}"))
        tarball.delete()
    }

    /**
     * Installs curl, git, python3 and the rest of [TOOLS_PACKAGES] into a freshly extracted
     * PRoot system. Debian's base image has none of them, and an installer that says
     * "curl: command not found" is a dead end for a new user: do the apt step here, once.
     */
    private suspend fun installToolsProot(root: File) {
        val tmp = File(paths.cacheDir, "install-tmp").apply { deleteRecursively(); mkdirs() }
        val argv = buildList {
            add(paths.proot.path)
            add("--kill-on-exit")
            add("--link2symlink")
            add("--root-id")
            add("--rootfs=${root.path}")
            add("--cwd=/root")
            add("--bind=/dev")
            add("--bind=/proc")
            add("--bind=/sys")
            add("--bind=/dev/urandom:/dev/random")
            add("--bind=${tmp.path}:/tmp")
            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("DEBIAN_FRONTEND=noninteractive")
            add("/bin/sh")
            add("-c")
            add(TOOLS_SCRIPT)
        }
        val (output, code) = runInterruptible {
            val proc = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .apply { environment().putAll(paths.prootEnv()) }
                .start()
            childPid = pidOf(proc)
            try {
                readTail(proc.inputStream) to proc.waitFor()
            } finally {
                proc.destroy()
            }
        }
        if (code != 0) {
            throw InstallFailure(
                "Linux is unpacked, but installing curl and the other tools failed: " +
                    (output.lastOrNull { it.isNotBlank() } ?: "exit $code"),
                output.joinToString("\n"),
            )
        }
    }

    /**
     * The last [limit] lines of [input]. apt and tar print a line per file, and the reason a
     * step failed is at the end; holding everything a big image prints is not worth the memory.
     */
    private fun readTail(input: java.io.InputStream, limit: Int = 500): List<String> {
        val lines = ArrayDeque<String>(limit)
        input.bufferedReader().useLines { seq ->
            seq.forEach { line ->
                if (lines.size == limit) lines.removeFirst()
                lines.addLast(line)
            }
        }
        return lines.toList()
    }

    /**
     * A started process's pid. `Process.pid()` is newer than the API this app compiles against
     * on some toolchains, and only cancel needs the number, so a miss just leaves the tree alone.
     */
    private fun pidOf(proc: Process): Int = runCatching {
        (Process::class.java.getMethod("pid").invoke(proc) as Long).toInt()
    }.getOrDefault(0)

    /** A program copied out of /system, and the arguments that run it as tar. */
    private class HostTar(val file: File, val argv: List<String>)

    /**
     * Android's tar, copied into app storage. PRoot opens every program it runs, to read its
     * headers, and Samsung's Android 16 refuses PRoot opening anything under /system/bin
     * (Galaxy S24 to S26, #1) while the app itself may. A copy in app storage runs anywhere.
     * Named tar: /system/bin/tar is usually a link to toybox (or busybox), which picks its
     * command from the name it was run by and refuses names it doesn't know.
     */
    private fun hostTar(): HostTar {
        val copy = File(paths.cacheDir, "host-tools/tar")
        copy.parentFile?.mkdirs()
        File("/system/bin/tar").inputStream().use { input -> copy.outputStream().use { input.copyTo(it) } }
        check(copy.setExecutable(true)) { "couldn't make ${copy.name} executable" }
        return HostTar(copy, listOf(copy.path))
    }

    /** Runs PRoot with [args], feeding it [stdin] gunzipped. */
    private suspend fun runProot(vararg args: String, stdin: File) {
        val (code, output) = runInterruptible {
            val proc = ProcessBuilder(listOf(paths.proot.path) + args)
                .redirectErrorStream(true)
                .apply { environment().putAll(paths.prootEnv()) }
                .start()
            childPid = pidOf(proc)
            // Fed from its own thread: tar's output must keep draining meanwhile.
            val feeder = Thread {
                runCatching {
                    java.util.zip.GZIPInputStream(stdin.inputStream().buffered()).use { input ->
                        proc.outputStream.use { input.copyTo(it) }
                    }
                }
            }.apply { start() }
            try {
                val output = proc.inputStream.bufferedReader().readLines()
                proc.waitFor() to output
            } finally {
                proc.destroy()
                feeder.join()
            }
        }
        if (code != 0) {
            val message = if (ptraceRefused(output)) PTRACE_REFUSED else "extract failed ($code): ${prootErrors(output)}"
            throw InstallFailure(message, output.joinToString("\n"))
        }
    }
}

/**
 * The kernel refused PRoot's PTRACE_TRACEME, so nothing at all can run under PRoot. Stock
 * Android 17 still allows it (its policy grants untrusted_app_all ptrace on itself, and GKI
 * has no Yama); ROMs can block it per app, GrapheneOS among them (#14). PRoot then also
 * reports an execve EPERM with advice about seccomp, which doesn't apply.
 */
internal fun ptraceRefused(output: List<String>): Boolean =
    output.any { "ptrace(TRACEME)" in it && "Operation not permitted" in it }

internal const val PTRACE_REFUSED =
    "This phone doesn't let Tessera trace its own processes (ptrace), which PRoot mode needs to run anything. " +
        "Some systems block it per app: on GrapheneOS, turn on Native code debugging for Tessera in its app info " +
        "(Android may also have shown a notification that leads there), then try again. With root, chroot mode doesn't need it."

/** A failed install step, with all it printed: the message keeps only the lines that matter. */
class InstallFailure(message: String, val output: String) : IOException(message)

/**
 * What PRoot said went wrong, for an error message: its "error:" and "warning:" lines name the
 * cause (the failing call and the system's reason); the advice after them is the same every time.
 */
internal fun prootErrors(output: List<String>): String {
    val errors = output.filter { (" error: " in it || " warning: " in it) && !it.startsWith("fatal error") }.distinct()
    return (errors.ifEmpty { output.takeLast(3) }).joinToString(" / ")
}

/**
 * The root-side install for chroot mode, as one shell script: what [RootfsSetup] does for
 * PRoot, but with real root (so no APT sandbox tweak is needed beyond Android's network rules)
 * and in a directory the app can't write itself.
 */
object ChrootSetup {
    fun script(root: String, tarball: String, marker: String, dns: List<String> = emptyList()): String = """
        set -e
        R='$root'
        T="${'$'}R.partial"
        if [ -e "${'$'}R/usr/bin/env" ]; then echo "A Linux system is already at ${'$'}R"; exit 0; fi
        # Something unusable in the way: keep it aside rather than delete it.
        [ -e "${'$'}R" ] && mv "${'$'}R" "${'$'}R.old-${'$'}(date +%s)"
        rm -rf "${'$'}T"; mkdir -p "${'$'}T"
        /system/bin/tar -xzf '$tarball' -C "${'$'}T"
        rm -f "${'$'}T/etc/resolv.conf" "${'$'}T/etc/hosts"
        printf '%s' ${shellQuote(HostDns.resolvConf(dns))} > "${'$'}T/etc/resolv.conf"
        printf '127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n' > "${'$'}T/etc/hosts"
        # apt downloads as _apt, which isn't in Android's network groups.
        [ -d "${'$'}T/etc/apt/apt.conf.d" ] && echo 'APT::Sandbox::User "root";' > "${'$'}T/etc/apt/apt.conf.d/99launcher"
        for f in "${'$'}T"/etc/apt/sources.list.d/*.sources; do
          [ -f "${'$'}f" ] && sed -i 's/^Components:.*/Components: main contrib non-free non-free-firmware/' "${'$'}f"
        done
        # Groups Android gives apps, named so id and bash stay quiet.
        for g in aid_inet:3003 aid_net_raw:3004 aid_everybody:9997; do
          grep -q "^${'$'}{g%%:*}:" "${'$'}T/etc/group" || echo "${'$'}{g%%:*}:x:${'$'}{g#*:}:" >> "${'$'}T/etc/group"
        done
        mkdir -p "${'$'}T/home/user" "${'$'}T/root"
        # Tools every installer assumes are already there: Debian's base image has no curl,
        # git or python3, and "command not found" is a dead end for a new user.
        for d in dev proc sys; do mount -o bind "/${'$'}d" "${'$'}T/${'$'}d" 2>/dev/null || true; done
        if ! chroot "${'$'}T" /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive /bin/sh -c 'apt-get update && apt-get install -y --no-install-recommends $TOOLS_PACKAGES && apt-get clean && rm -rf /var/lib/apt/lists/*' > "${'$'}T.apt.log" 2>&1; then
          for d in dev proc sys; do umount "${'$'}T/${'$'}d" 2>/dev/null || umount -l "${'$'}T/${'$'}d" 2>/dev/null || true; done
          reason="${'$'}(tail -n 1 "${'$'}T.apt.log" 2>/dev/null)"
          rm -f "${'$'}T.apt.log"
          echo "Couldn't install curl and the other tools: ${'$'}{reason:-no output}"
          exit 1
        fi
        for d in dev proc sys; do umount "${'$'}T/${'$'}d" 2>/dev/null || umount -l "${'$'}T/${'$'}d" 2>/dev/null || true; done
        rm -f "${'$'}T.apt.log"
        echo '$marker' > "${'$'}T/${ContainerPaths.INSTALLED_MARKER}"
        mv "${'$'}T" "${'$'}R"
        echo "Installed at ${'$'}R"
    """.trimIndent()

    /**
     * Deletes the system at [root] and what installs left beside it, as root; its last line says
     * why when it fails. Sessions mount in namespaces of their own, so this shell shouldn't see
     * their mounts, but rm follows a mount it does see: with one left inside (a user's own, say),
     * phone storage could go with it. So any mount there stops it before anything is deleted.
     * Built in to the shell, so a root shell short of tools can still check.
     */
    fun removeScript(root: String): String = """
        export PATH=/system/bin:${'$'}PATH
        R=${shellQuote(root)}
        P="${'$'}{R%/*}"
        case "${'$'}R" in
          /data/local/*/*) ;;
          *) echo "Not removing ${'$'}R: it isn't Tessera's folder."; exit 2 ;;
        esac
        while read -r id parent dev base point rest; do
          case "${'$'}point" in
            "${'$'}P"|"${'$'}P"/*) echo "Nothing was removed: ${'$'}point is still mounted. Restart the phone and try again."; exit 3 ;;
          esac
        done < /proc/self/mountinfo
        rm -rf -- "${'$'}R" "${'$'}R.partial" "${'$'}R".old-*
        rmdir "${'$'}P" 2>/dev/null
        if [ -e "${'$'}R" ]; then echo "Couldn't remove all of ${'$'}R."; exit 1; fi
        echo "Removed ${'$'}R"
    """.trimIndent()

    /** Runs [removeScript] through [su]; null when it's gone, else why not. */
    fun remove(su: String, root: String): String? = runCatching {
        val p = ProcessBuilder(su, "-c", removeScript(root)).redirectErrorStream(true).start()
        val output = p.inputStream.bufferedReader().readLines()
        if (p.waitFor() == 0) null else output.lastOrNull { it.isNotBlank() } ?: "Root access was refused."
    }.getOrElse { it.message ?: "Couldn't start the removal." }
}

/** First-boot configuration of a freshly extracted rootfs. Plain file edits, no guest code runs. */
object RootfsSetup {
    fun configure(root: File, uid: Int, gid: Int, dns: List<String> = emptyList()) {
        val etc = File(root, "etc").apply { mkdirs() }

        // Android has no /etc/resolv.conf, and image ones may be symlinks into /run. Automatic:
        // Android's own servers replace these as sessions start (HostDns).
        replace(File(etc, "resolv.conf"), HostDns.resolvConf(dns))
        replace(File(etc, "hosts"), "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")

        // apt drops privileges to _apt for downloads, which PRoot's fake root can't do.
        File(etc, "apt/apt.conf.d").takeIf { it.isDirectory }?.let {
            File(it, "99launcher").writeText("APT::Sandbox::User \"root\";\n")
        }
        enableAllComponents(etc)

        // Non-root sessions run as the app's real uid; give it a name and a home.
        val shell = if (File(root, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
        appendLineIfMissing(File(etc, "passwd"), "user:", "user:x:$uid:$gid:User:/home/user:$shell")
        appendLineIfMissing(File(etc, "group"), "user:", "user:x:$gid:")
        val appId = uid % 100_000
        // Supplementary groups Android gives every app; named so `id` and bash stay quiet.
        for ((name, id) in listOf(
            "aid_inet" to 3003, "aid_net_raw" to 3004, "aid_everybody" to 9997,
            "aid_${appId}_cache" to 20_000 + appId, "aid_${appId}_all" to 50_000 + appId,
        )) {
            appendLineIfMissing(File(etc, "group"), "$name:", "$name:x:$id:user")
        }
        File(root, "home/user").mkdirs()
        File(root, "root").mkdirs()
    }

    /**
     * Container images ship Debian with only `main` enabled; desktop users expect contrib and
     * non-free too (fonts, codecs, firmware, unrar, ...). Rewrites deb822 Components lines.
     */
    fun enableAllComponents(etc: File) {
        val sources = File(etc, "apt/sources.list.d").listFiles { f -> f.name.endsWith(".sources") }.orEmpty()
        for (f in sources) {
            val lines = f.readLines()
            val fixed = lines.map { line ->
                if (!line.startsWith("Components:")) return@map line
                val have = line.removePrefix("Components:").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                "Components: " + (have + DEBIAN_COMPONENTS.filterNot { it in have }).joinToString(" ")
            }
            if (fixed != lines) f.writeText(fixed.joinToString("\n", postfix = "\n"))
        }
    }

    private val DEBIAN_COMPONENTS = listOf("main", "contrib", "non-free", "non-free-firmware")

    private fun replace(f: File, content: String) {
        f.delete() // drops a dangling symlink rather than writing through it
        f.writeText(content)
    }

    private fun appendLineIfMissing(f: File, prefix: String, line: String) {
        val existing = if (f.exists()) f.readLines() else emptyList()
        if (existing.none { it.startsWith(prefix) }) {
            f.writeText((existing + line).joinToString("\n", postfix = "\n"))
        }
    }
}

/**
 * Stand-ins for /proc files Android's SELinux policy hides from apps. Without them htop, top,
 * uptime and friends fail. Bound over the real paths by [ProotBackend].
 */
object FakeProc {
    val NAMES = listOf("stat", "loadavg", "uptime", "version", "vmstat", "filesystems", "cpuinfo", "sys/kernel/cap_last_cap")

    /** A core without SVE (Cortex-A78), for [withoutSve]. */
    const val NO_SVE_PART = "0xd41"

    /**
     * [cpuinfo] with every core named a Cortex-A78, unless the kernel lists SVE. LLVM, and so
     * llvmpipe's shader JIT, picks instructions by core model rather than by what the kernel
     * enables: Cortex-X3 and A715 have SVE, Android kernels leave it off, and OpenGL apps
     * drawing in software died of SIGILL. enter.sh and flatpak.sh do the same in chroot mode.
     */
    fun withoutSve(cpuinfo: String): String {
        val sve = cpuinfo.lineSequence().any { it.startsWith("Features") && "sve" in it.substringAfter(':').split(' ', '\t') }
        if (sve) return cpuinfo
        return cpuinfo.replace(Regex("^(CPU part\\s*:\\s*).*$", RegexOption.MULTILINE)) { it.groupValues[1] + NO_SVE_PART }
    }

    /**
     * Once: drops the shaders llvmpipe compiled in [rootfs] before [withoutSve], which Mesa's
     * disk cache doesn't key by core. enter.sh does the same in chroot mode.
     */
    fun clearSveShaders(rootfs: File) {
        for (cache in listOf(File(rootfs, "root/.cache"), File(rootfs, "home/user/.cache"))) {
            val marker = File(cache, ".tessera-no-sve")
            if (!cache.isDirectory || marker.exists()) continue
            File(cache, "mesa_shader_cache").deleteRecursively()
            File(cache, "mesa_shader_cache_db").deleteRecursively()
            marker.createNewFile()
        }
    }

    fun write(
        dir: File,
        cpus: Int = Runtime.getRuntime().availableProcessors(),
        kernel: String = System.getProperty("os.version") ?: "6.1.0",
        cpuinfo: String = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault(""),
    ) {
        fun put(name: String, text: String) = File(dir, name).apply { parentFile?.mkdirs() }.writeText(text)
        put("cpuinfo", withoutSve(cpuinfo))
        put("stat", buildString {
            append("cpu  ${cpus * 1000} 0 ${cpus * 500} ${cpus * 90000} 0 0 0 0 0 0\n")
            repeat(cpus) { append("cpu$it 1000 0 500 90000 0 0 0 0 0 0\n") }
            append("intr 0\nctxt 0\nbtime ${System.currentTimeMillis() / 1000}\n")
            append("processes 0\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n")
        })
        put("loadavg", "0.12 0.07 0.02 2/165 765\n")
        put("uptime", "1000.00 900.00\n")
        put("version", "Linux version $kernel (launcher@android) #1 SMP PREEMPT\n")
        put("vmstat", listOf(
            "nr_free_pages 100000", "nr_inactive_anon 0", "nr_active_anon 0", "nr_inactive_file 0",
            "nr_active_file 0", "nr_dirty 0", "nr_writeback 0", "pgpgin 0", "pgpgout 0",
            "pswpin 0", "pswpout 0", "pgfault 0", "pgmajfault 0",
        ).joinToString("\n", postfix = "\n"))
        put("filesystems", listOf(
            "nodev\tsysfs", "nodev\ttmpfs", "nodev\tproc", "nodev\tdevpts", "\text4", "\tf2fs", "\tvfat",
        ).joinToString("\n", postfix = "\n"))
        put("sys/kernel/cap_last_cap", "40\n")
    }
}
