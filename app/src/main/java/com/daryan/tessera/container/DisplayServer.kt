// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.daryan.tessera.DisplayViewer
import com.daryan.tessera.files.GuestFiles
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The screens Tessera can hand to an app or to the user: one X server per display and an x11vnc
 * on its own port. The phone views it through AVNC ([DisplayViewer]), so there is no web proxy or
 * noVNC page between them; a display outlives whatever window showed it and is reopened by id.
 *
 * Nothing here assumes a port or a display number. Xvfb picks a free display with `-displayfd`,
 * the VNC port is the first free one in [FIRST_VNC]..[LAST_VNC], and the result is recorded under
 * [REGISTRY] with an opaque [State.id]. Tools use that id; the port is an implementation detail
 * that changes on every start.
 *
 * Every component is checked before start reports success, and stop reaps both, so a failed start
 * or stop can't leave a zombie screen that a later start attaches to.
 */
object DisplayServer {
    /** VNC ports the app allocates. */
    const val FIRST_VNC = 5900
    const val LAST_VNC = 5999

    /** Guest path of the registry; [ContainerPaths.agentDir]/[REGISTRY] is the same folder. */
    const val GUEST_DIR = "/run/tessera/displays"
    const val REGISTRY = "displays"

    /** The session id display servers carry; [ProcessTree]'s startup sweep must leave them up. */
    const val SESSION = "display-server"

    data class Started(val id: String, val display: Int, val vnc: Int)

    /** The address the phone's viewer opens for [vnc]. */
    fun url(vnc: Int): String = DisplayViewer.uri(vnc)

    /** What is actually answering for one display; [ready] needs Xvfb and its VNC listener. */
    data class State(
        val id: String,
        val display: Int,
        val vnc: Int,
        val xvfb: Boolean,
        val vncUp: Boolean,
    ) {
        val ready: Boolean get() = xvfb && vncUp
        val stale: Boolean get() = !ready && (xvfb || vncUp)

        /** The parts that are missing, for a status tool or an error message. */
        val failed: List<String> get() = buildList {
            if (!xvfb) add("Xvfb")
            if (!vncUp) add("x11vnc")
        }

        fun json(): JSONObject = JSONObject()
            .put("id", id)
            .put("display", ":$display")
            .put("vnc", vnc)
            .put("url", url(vnc))
            .put("xvfb", xvfb)
            .put("vncUp", vncUp)
            .put("ready", ready)
            .put("stale", stale)
            .put("failed", org.json.JSONArray(failed))
    }

    /**
     * Starts a display without a window: the caller opens the viewer. Throws with the reason when
     * the container can't run X or VNC, or when a component doesn't come up; a partial stack is
     * rolled back before the error leaves here.
     */
    suspend fun start(backend: ContainerBackend, paths: ContainerPaths, root: Boolean): Started {
        val result = run(backend, paths, root, START)
        val ready = READY.find(result.text)
            ?: throw IllegalStateException(result.err.ifBlank { result.text }.trim().ifBlank {
                "The display didn't start"
            })
        return Started(
            id = ready.groupValues[1],
            display = ready.groupValues[2].toInt(),
            vnc = ready.groupValues[3].toInt(),
        )
    }

    /** Ends the display with [id]: its VNC server, X server and any app on that screen. */
    suspend fun stop(backend: ContainerBackend, paths: ContainerPaths, root: Boolean, id: String) {
        require(id.matches(ID)) { "Not a display id: $id" }
        val result = run(backend, paths, root, stopScript(id))
        if (!result.ok || !result.text.contains("DISPLAY_STOPPED")) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "The display didn't stop" },
        )
        registry(paths).resolve(id)?.file?.delete()
    }

    /**
     * What really answers for every recorded display: the Xvfb process and the VNC listener, not
     * just the port. Empty when nothing is running.
     *
     * The app can't see the guest's processes (Android hides other uids' /proc entries, and a
     * root chroot's PIDs are not the app's), so [guest] checks the recorded Xvfb PIDs inside the
     * container. When that check can't run, a live VNC listener stands in for Xvfb: x11vnc exits
     * when its X server disappears.
     */
    suspend fun status(
        paths: ContainerPaths,
        guest: suspend (String) -> GuestShell.Result,
    ): List<State> {
        val report = runCatching { guest(XVFB_STATE) }.getOrNull()
        val alive = if (report?.ok == true) {
            LIVE.findAll(report.text).associate { it.groupValues[1].toInt() to (it.groupValues[2] == "1") }
        } else {
            null
        }
        return registry(paths).all().map { entry ->
            val vncUp = up(entry.vnc)
            entry.state(vncUp = vncUp, xvfb = alive?.get(entry.xpid) ?: vncUp)
        }
    }

    /**
     * The same answer from this side only: a live VNC listener means x11vnc and the X server it
     * serves are up (x11vnc exits with its display). For polling in the UI, which must not pay
     * for a guest shell every couple of seconds. A record whose listener is gone is reaped here,
     * so a screen that died or was cut doesn't stay listed. [status] is the authoritative one.
     */
    fun localStatus(paths: ContainerPaths): List<State> = registry(paths).all().mapNotNull { entry ->
        val vncUp = up(entry.vnc)
        if (!vncUp) entry.file.delete()
        if (vncUp) entry.state(vncUp = true, xvfb = true) else null
    }

    private val LIVE = Regex("""DISPLAY_XVFB (\d+) ([01])""")

    /** Prints one line per recorded Xvfb PID: what the app's /proc cannot answer. */
    private val XVFB_STATE = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        for f in $GUEST_DIR/d*; do
          [ -f "${'$'}f" ] || continue
          read port n vnc xpid vpid wpid < "${'$'}f" 2>/dev/null || continue
          [ -n "${'$'}xpid" ] || continue
          if kill -0 "${'$'}xpid" 2>/dev/null; then
            echo "DISPLAY_XVFB ${'$'}xpid 1"
          else
            echo "DISPLAY_XVFB ${'$'}xpid 0"
          fi
        done
    """.trimIndent()

    private fun Registry.Entry.state(vncUp: Boolean, xvfb: Boolean) =
        State(id, display, vnc, xvfb, vncUp)

    private fun up(port: Int): Boolean = runCatching {
        Socket().use {
            it.connect(InetSocketAddress("127.0.0.1", port), 200)
            true
        }
    }.getOrDefault(false)

    private suspend fun run(
        backend: ContainerBackend,
        paths: ContainerPaths,
        root: Boolean,
        script: String,
    ): GuestShell.Result = GuestFiles.start(
        backend, paths, emptyList(), root = root, sessionId = SESSION, network = true, freshTmp = false,
    ).use { it.run(script) }

    private val READY = Regex("""DISPLAY_READY (\S+) (\d+) (\d+)""")
    private val ID = Regex("""d\d+-\d+""")

    private const val PREREQUISITES =
        "command -v Xvfb >/dev/null && command -v x11vnc >/dev/null"

    /**
     * Picks a free VNC port, lets Xvfb pick a free display (`-displayfd`), then starts x11vnc and
     * waits until both answer. stdout is one DISPLAY_READY line, which the app reads back; stderr
     * names the component that failed. A mkdir lock serializes concurrent starts.
     */
    private val START = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        if ! $PREREQUISITES; then
          echo "Xvfb and x11vnc are needed; install xvfb x11vnc" >&2
          exit 1
        fi
        dir=$GUEST_DIR
        mkdir -p "${'$'}dir"
        lock="${'$'}dir/.lock"
        i=0
        while ! mkdir "${'$'}lock" 2>/dev/null; do
          i=$((i+1))
          if [ "${'$'}i" -gt 50 ]; then echo "Another display is starting" >&2; exit 1; fi
          sleep 0.1
        done
        f=/tmp/tessera-displayfd-$$
        xpid=; vpid=; n=
        cleanup() {
          [ -n "${'$'}vpid" ] && kill "${'$'}vpid" 2>/dev/null
          [ -n "${'$'}xpid" ] && kill "${'$'}xpid" 2>/dev/null
          sleep 1
          [ -n "${'$'}vpid" ] && kill -9 "${'$'}vpid" 2>/dev/null
          [ -n "${'$'}xpid" ] && kill -9 "${'$'}xpid" 2>/dev/null
          [ -n "${'$'}n" ] && rm -f "/tmp/.X${'$'}{n}-lock" "/tmp/.X11-unix/X${'$'}{n}"
          rm -f "${'$'}f"
          rmdir "${'$'}lock" 2>/dev/null
        }
        freeport() {
          p=${'$'}1
          while [ "${'$'}p" -le "${'$'}2" ]; do
            if ! (exec 3<>"/dev/tcp/127.0.0.1/${'$'}p") 2>/dev/null; then echo "${'$'}p"; return 0; fi
            p=$((p+1))
          done
          return 1
        }
        vnc=${'$'}(freeport $FIRST_VNC $LAST_VNC)
        if [ -z "${'$'}vnc" ]; then
          echo "No free VNC port in $FIRST_VNC-$LAST_VNC" >&2
          cleanup
          exit 1
        fi
        # Xvfb writes the display number it picked once it is ready to accept connections.
        : > "${'$'}f"
        Xvfb -displayfd 9 -screen 0 1280x800x24 -nolisten tcp 9>"${'$'}f" \
          </dev/null >"/tmp/tessera-x-${'$'}{vnc}.log" 2>&1 &
        xpid=$!
        t=0
        while [ "${'$'}t" -lt 40 ]; do
          [ -s "${'$'}f" ] && break
          kill -0 "${'$'}xpid" 2>/dev/null || break
          t=$((t+1))
          sleep 0.25
        done
        n=${'$'}(head -n 1 "${'$'}f" 2>/dev/null)
        if [ -z "${'$'}n" ] || ! kill -0 "${'$'}xpid" 2>/dev/null; then
          message=${'$'}(tail -n 3 "/tmp/tessera-x-${'$'}{vnc}.log" 2>/dev/null)
          cleanup
          echo "Xvfb could not start${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        t=0
        while [ "${'$'}t" -lt 20 ]; do
          [ -S "/tmp/.X11-unix/X${'$'}{n}" ] && break
          kill -0 "${'$'}xpid" 2>/dev/null || break
          t=$((t+1))
          sleep 0.25
        done
        if [ ! -S "/tmp/.X11-unix/X${'$'}{n}" ] || ! kill -0 "${'$'}xpid" 2>/dev/null; then
          message=${'$'}(tail -n 3 "/tmp/tessera-x-${'$'}{vnc}.log" 2>/dev/null)
          cleanup
          echo "Xvfb reported :${'$'}{n} but its socket never appeared${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        nohup x11vnc -display ":${'$'}{n}" -rfbport "${'$'}{vnc}" -localhost -nopw -forever -shared -noshm -quiet \
          -o "/tmp/tessera-vnc-${'$'}{vnc}.log" </dev/null >/dev/null 2>&1 &
        vpid=$!
        t=0
        while [ "${'$'}t" -lt 20 ]; do
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null && break
          kill -0 "${'$'}vpid" 2>/dev/null || break
          t=$((t+1))
          sleep 0.25
        done
        if ! (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null || ! kill -0 "${'$'}vpid" 2>/dev/null; then
          message=${'$'}(tail -n 3 "/tmp/tessera-vnc-${'$'}{vnc}.log" 2>/dev/null)
          cleanup
          echo "x11vnc could not listen on 127.0.0.1:${'$'}{vnc}${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        id="d${'$'}(date +%s)-$$"
        # Six columns keep the old records readable; the first and last are the web proxy an
        # older Tessera ran, written as 0 so a legacy stop script still finds Xvfb and x11vnc.
        printf '%s %s %s %s %s %s\n' 0 "${'$'}n" "${'$'}vnc" "${'$'}xpid" "${'$'}vpid" 0 >"${'$'}dir/${'$'}id"
        rm -f "${'$'}f"
        rmdir "${'$'}lock" 2>/dev/null
        echo "DISPLAY_READY ${'$'}id ${'$'}n ${'$'}vnc"
    """.trimIndent()

    /**
     * Ends the components of [id]: SIGTERM, a short grace, then SIGKILL for anything still
     * matching. The patterns use both the recorded PIDs and the display/ports, because a start
     * that failed after a component came up may not have recorded it. A record from an older
     * Tessera also has a websockify process in its first column, so that is reaped the same way.
     */
    fun stopScript(id: String): String = """
        id='$id'
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        file="$GUEST_DIR/${'$'}id"
        if [ ! -f "${'$'}file" ]; then echo "No display ${'$'}id" >&2; exit 1; fi
        read port n vnc xpid vpid wpid < "${'$'}file" 2>/dev/null
        # Older records store 0 for the web proxy, and a 0 here would signal this shell's
        # whole process group, so only real PIDs are killed.
        for pid in ${'$'}wpid ${'$'}vpid ${'$'}xpid; do
          [ "${'$'}pid" -gt 1 ] 2>/dev/null && kill -TERM "${'$'}pid" 2>/dev/null
        done
        pkill -TERM -f "[w]ebsockify.*:${'$'}{port}( |$)" 2>/dev/null
        pkill -TERM -f "[x]11vnc -display :${'$'}{n} " 2>/dev/null
        pkill -TERM -f "[X]vfb :${'$'}{n} " 2>/dev/null
        t=0
        while [ "${'$'}t" -lt 20 ]; do
          if ! pgrep -f "[w]ebsockify.*:${'$'}{port}( |$)" >/dev/null 2>&1 &&
             ! pgrep -f "[x]11vnc -display :${'$'}{n} " >/dev/null 2>&1 &&
             ! pgrep -f "[X]vfb :${'$'}{n} " >/dev/null 2>&1; then
            break
          fi
          t=$((t+1))
          sleep 0.25
        done
        for pid in ${'$'}wpid ${'$'}vpid ${'$'}xpid; do
          [ "${'$'}pid" -gt 1 ] 2>/dev/null && kill -KILL "${'$'}pid" 2>/dev/null
        done
        pkill -KILL -f "[w]ebsockify.*:${'$'}{port}( |$)" 2>/dev/null
        pkill -KILL -f "[x]11vnc -display :${'$'}{n} " 2>/dev/null
        pkill -KILL -f "[X]vfb :${'$'}{n} " 2>/dev/null
        sleep 0.5
        rm -f "${'$'}file" "/tmp/.X${'$'}{n}-lock" "/tmp/.X11-unix/X${'$'}{n}"
        left=${'$'}(pgrep -af "[w]ebsockify.*:${'$'}{port}( |$)|[x]11vnc -display :${'$'}{n} |[X]vfb :${'$'}{n} " 2>/dev/null | tr '\n' ' ')
        if [ -n "${'$'}left" ]; then
          echo "Could not stop display ${'$'}id: ${'$'}left" >&2
          exit 1
        fi
        echo DISPLAY_STOPPED
    """.trimIndent()

    // ---- registry (the app reads the same folder the guest writes) --------------------------

    class Registry(private val dir: File) {
        data class Entry(
            val id: String,
            val display: Int,
            val vnc: Int,
            val xpid: Int,
            val vpid: Int,
            val file: File,
        )

        fun all(): List<Entry> = dir.listFiles { f -> f.isFile && ID.matches(f.name) }
            .orEmpty()
            .mapNotNull { file ->
                val parts = runCatching { file.readText().trim().split(Regex("\\s+")) }.getOrNull()
                    ?: return@mapNotNull null
                if (parts.size < 6) return@mapNotNull null
                val ints = parts.take(6).map { it.toIntOrNull() ?: return@mapNotNull null }
                // Old records are "web display vnc xpid vpid webpid"; the new ones keep the shape.
                Entry(file.name, ints[1], ints[2], ints[3], ints[4], file)
            }
            // A record a broken stop left behind can point at a port a later screen reused. The
            // newest record owns the port; older shadows are ignored (the app may not be able to
            // unlink them, since the guest creates them as root).
            .sortedByDescending { it.id.substringAfter('d').substringBefore('-').toLongOrNull() ?: 0 }
            .distinctBy { it.vnc }

        fun resolve(id: String): Entry? = all().firstOrNull { it.id == id }
    }

    fun registry(paths: ContainerPaths): Registry =
        Registry(File(paths.agentDir, REGISTRY).apply { mkdirs() })
}
