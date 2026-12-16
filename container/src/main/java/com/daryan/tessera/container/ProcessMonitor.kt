// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** One process of Tessera's, as the task manager shows it. */
data class GuestProcess(
    val pid: Int,
    val ppid: Int,
    /**
     * The session it belongs to: the [SESSION_ENV] it inherited, or for Tessera's own processes
     * the session they serve. [HELPERS] for what serves none.
     */
    val session: String,
    /** The kernel's short name for it (comm). */
    val name: String,
    /** Its full command line, when readable. */
    val command: String,
    /** R running, S sleeping, D waiting on disk, Z zombie, T stopped… */
    val state: Char,
    /** Share of one CPU core since the last sample, like top: 100 is one core flat out. */
    val cpu: Float,
    /** Resident memory, in bytes. */
    val memory: Long,
    val threads: Int,
    val uid: Int,
) {
    val root get() = uid == 0
}

/** [GuestProcess.session] of Tessera's own processes that serve no session. */
const val HELPERS = "tessera"

/**
 * Samples Tessera's processes every [intervalMs] once it has settled: every process running as
 * the app's uid (except the app itself), and, with [su] (chroot mode), those running as root
 * that carry [SESSION_ENV] or [HELPER_ENV], read by a root reader started once rather than
 * asking su again every sample. Nothing Tessera started is left out: orphaned helpers whose
 * parent is long gone show up too, under [HELPERS].
 *
 * A [watch] can be collected again after it was cancelled, as the task manager's tab is left
 * and reopened: the root reader and the previous CPU times survive it, and [close] is what ends
 * the reader.
 */
class ProcessMonitor(private val su: String?, private val intervalMs: Long = 10_000) : Closeable {
    private val ticksPerSecond = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1)
    private val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)

    /** Kept between collections: asking su again on every visit was a visible pause. */
    private var reader: RootReader? = null
    private var readerFailed = false

    /** Last sample's CPU times, kept too, so the first sample after a visit isn't all zeroes. */
    private val last = HashMap<Int, Pair<Long, Long>>()

    /** Raw fields for one process, before CPU is worked out. */
    internal data class Raw(val pid: Int, val session: String, val stat: String, val statm: String, val uid: Int, val cmdline: String)

    fun watch(): Flow<List<GuestProcess>> = flow {
        var sample = 0
        while (true) {
            val now = System.nanoTime()
            val raws = merge(rootSample() + readOwn())
            val seen = HashSet<Int>()
            val list = raws.mapNotNull { raw ->
                seen += raw.pid
                parse(raw, now, last)
            }
            last.keys.retainAll(seen)
            emit(attribute(list))
            // Two quick passes give the first CPU reading something to compare against; after
            // that the tab is mostly being read, so the /proc pass (hundreds of forks) waits.
            delay(if (sample++ < 2) 1_000 else intervalMs)
        }
    }.flowOn(Dispatchers.IO)

    /** The root side of one sample, or empty where root isn't allowed or the shell has died. */
    private fun rootSample(): List<Raw> {
        val command = su ?: return emptyList()
        if (reader == null && !readerFailed) {
            reader = runCatching { RootReader(command, android.os.Process.myUid()) }.getOrNull()
            readerFailed = reader == null
        }
        val r = reader ?: return emptyList()
        return runCatching { r.sample() }.getOrElse {
            runCatching { r.close() }
            reader = null
            readerFailed = true
            emptyList()
        }
    }

    override fun close() {
        runCatching { reader?.close() }
        reader = null
    }

    /** What the app can see without root: every process running as its own uid but itself. */
    private fun readOwn(proc: File = File("/proc")): List<Raw> {
        val marker = "$SESSION_ENV="
        val self = android.os.Process.myPid()
        val mine = android.os.Process.myUid()
        return proc.listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            if (dir.name.toInt() == self) return@mapNotNull null
            // Reading another app's environ only gets EACCES, and there are hundreds of those;
            // the owner check is one cheap stat and skips them all.
            val uid = runCatching { Os.stat(dir.path).st_uid }.getOrNull() ?: return@mapNotNull null
            if (uid != mine) return@mapNotNull null
            val env = runCatching { File(dir, "environ").readBytes() }.getOrNull() ?: return@mapNotNull null
            val session = String(env).split('\u0000').firstOrNull { it.startsWith(marker) }?.removePrefix(marker).orEmpty()
            runCatching {
                Raw(
                    pid = dir.name.toInt(),
                    session = session,
                    stat = File(dir, "stat").readText(),
                    statm = File(dir, "statm").readText(),
                    uid = uid,
                    cmdline = File(dir, "cmdline").readBytes().let { String(it).replace('\u0000', ' ').trim() },
                )
            }.getOrNull()
        }
    }

    private fun parse(raw: Raw, now: Long, last: HashMap<Int, Pair<Long, Long>>): GuestProcess? {
        val stat = raw.stat
        val open = stat.indexOf('(')
        val close = stat.lastIndexOf(')')
        if (open < 0 || close < open) return null
        // After the name: state, ppid, … utime is the 12th, stime the 13th, threads the 18th.
        val f = stat.substring(close + 2).trim().split(' ')
        if (f.size < 18) return null
        val ticks = (f[11].toLongOrNull() ?: 0) + (f[12].toLongOrNull() ?: 0)
        val before = last[raw.pid]
        last[raw.pid] = ticks to now
        val cpu = if (before == null || now <= before.second) 0f
        else ((ticks - before.first).toFloat() / ticksPerSecond) / ((now - before.second) / 1e9f) * 100f
        return GuestProcess(
            pid = raw.pid,
            ppid = f[1].toIntOrNull() ?: 0,
            session = raw.session,
            name = stat.substring(open + 1, close),
            command = raw.cmdline,
            state = f[0].firstOrNull() ?: '?',
            // Rounded to what the task manager prints: a sample that shows the same numbers
            // is the same value, so an idle tab is not redrawn every time it is sampled.
            cpu = cpu.coerceAtLeast(0f).roundToInt().toFloat(),
            memory = ((raw.statm.trim().split(' ').getOrNull(1)?.toLongOrNull() ?: 0) * pageSize / ONE_MB) * ONE_MB,
            threads = f[17].toIntOrNull() ?: 1,
            uid = raw.uid,
        )
    }

    /** A root shell, started once, that prints every container process each time it's asked. */
    private class RootReader(su: String, appUid: Int) : Closeable {
        private val process = ProcessBuilder(su).redirectErrorStream(false).start()
        private val out: BufferedReader = process.inputStream.bufferedReader()

        init {
            process.outputStream.write((script(appUid) + "\n").toByteArray())
            process.outputStream.flush()
        }

        fun sample(): List<Raw> {
            if (!process.isAlive) throw IOException("root reader stopped")
            process.outputStream.write('\n'.code)
            process.outputStream.flush()
            val list = mutableListOf<Raw>()
            while (true) {
                val line = out.readLine() ?: throw IOException("root reader stopped")
                if (line == "END") break
                val p = line.split('\u001f')
                if (p.size < 6) continue
                list += Raw(p[0].toIntOrNull() ?: continue, p[1], p[2], p[3], p[4].toIntOrNull() ?: -1, p[5].trim())
            }
            return list
        }

        override fun close() {
            runCatching { process.outputStream.close() }
            process.destroy()
        }

        companion object {
            /**
             * One pass over /proc finds Tessera's processes: only root's (chroot's X server, su)
             * and the app's own uid can carry [SESSION_ENV] or [HELPER_ENV], so every other
             * process on the phone is skipped before its environ is read. Fields are split by
             * \037, records by newlines; END closes a sample.
             *
             * It forks as little as it can: one `ps` for every pid and uid, and a builtin read
             * of each candidate's environ. Asking `stat` about each of the phone's ~900
             * processes and `grep`/`tr` about each root one cost a fork apiece, and a sample
             * took fifteen seconds — the task manager spent them "measuring".
             */
            private fun script(appUid: Int): String = """
                while read -r _; do
                  ps -A -o PID=,UID= | while read -r pid uid; do
                    case "${'$'}uid" in 0|$appUid) ;; *) continue ;; esac
                    # The shell doing the reading is not a process worth showing.
                    [ "${'$'}pid" = "${'$'}${'$'}" ] && continue
                    env=
                    { read -r env < "/proc/${'$'}pid/environ"; } 2>/dev/null
                    case "${'$'}env" in
                      *"$SESSION_ENV="*|*"$HELPER_ENV="*) ;;
                      *) continue ;;
                    esac
                    s=${'$'}(tr '\000' '\n' < "/proc/${'$'}pid/environ" 2>/dev/null | grep -a -m1 "^$SESSION_ENV=" | cut -d= -f2-)
                    st=${'$'}(cat "/proc/${'$'}pid/stat" 2>/dev/null) || continue
                    sm=${'$'}(cat "/proc/${'$'}pid/statm" 2>/dev/null)
                    # Through cat: toybox tr reading the cmdline of a process that has just
                    # exited never returns, and kept a core busy long after the app was gone.
                    cl=${'$'}(cat "/proc/${'$'}pid/cmdline" 2>/dev/null | tr '\000\n' '  ')
                    printf '%s\037%s\037%s\037%s\037%s\037%s\n' "${'$'}pid" "${'$'}s" "${'$'}st" "${'$'}sm" "${'$'}uid" "${'$'}cl"
                  done
                  echo END
                done
            """.trimIndent()
        }
    }

    companion object {
        private val X11_TAG = Regex("-tag linux-(\\S+)")

        /** The step memory is reported in, since that is the precision the task manager prints. */
        private const val ONE_MB = 1024L * 1024

        /** One [Raw] per pid: the one naming a session, where a process matched twice. */
        internal fun merge(raws: List<Raw>): List<Raw> =
            raws.groupBy { it.pid }.values.map { same -> same.firstOrNull { it.session.isNotEmpty() } ?: same.first() }

        /**
         * Gives Tessera's own processes, which carry no [SESSION_ENV], the session they serve:
         * a session's X server by its window tag, PRoot or su by the guest under them. The rest
         * go under [HELPERS].
         */
        internal fun attribute(list: List<GuestProcess>): List<GuestProcess> {
            val session = HashMap<Int, String>()
            list.forEach { p ->
                val s = p.session.ifEmpty { X11_TAG.find(p.command)?.groupValues?.get(1).orEmpty() }
                if (s.isNotEmpty()) session[p.pid] = s
            }
            // Up from the guests: a launcher (proot, su, unshare) takes its child's session.
            // Indexed by parent so each pid looks only at its own children, not the whole list.
            val children = list.groupBy { it.ppid }
            repeat(4) {
                list.forEach { p ->
                    if (p.pid !in session) {
                        children[p.pid]?.firstOrNull { it.pid in session }?.let { session[p.pid] = session.getValue(it.pid) }
                    }
                }
            }
            return list.map { it.copy(session = session[it.pid] ?: HELPERS) }
        }

        /**
         * Ends [pid]: asks it to quit (TERM), then insists (KILL) if it's still there a moment
         * later. Processes of another uid (root, in chroot mode) need [su].
         */
        suspend fun end(pid: Int, uid: Int, su: String?) {
            val own = uid == android.os.Process.myUid()
            fun signal(sig: Int) {
                if (own) android.os.Process.sendSignal(pid, sig)
                // A zero or negative pid is a process group or every process, not this one.
                else if (su != null && pid > 0) runCatching { ProcessBuilder(su, "-c", "kill -$sig $pid").start().waitFor() }
            }
            signal(15)
            // Programs we can't see (root/chroot) never look gone from here, so a longer wait
            // just made "End task" feel stuck. Short grace, then force.
            delay(350)
            signal(9)
        }
    }
}
