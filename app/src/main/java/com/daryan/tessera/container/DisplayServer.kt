// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.daryan.tessera.files.GuestFiles
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The screens Tessera can hand to an app or to the user: one X server per display, an x11vnc on
 * its own port, and a noVNC web server in front of it. The app only views the last one, so a
 * display outlives the window that showed it and can be reopened from Sessions.
 *
 * Nothing here assumes a port or a display number. Xvfb picks a free display with `-displayfd`,
 * the VNC and web ports are the first free ones in [FIRST_PORT]..[LAST_PORT], and the result is
 * recorded under [REGISTRY] with an opaque [State.id]. Tools and the UI use that id; the port is
 * an implementation detail that changes on every start.
 *
 * Every component is checked before start reports success, and stop reaps all three, so a failed
 * start or stop can't leave a zombie screen that a later start attaches to.
 */
object DisplayServer {
    /** Web ports the app allocates; a display answers on one of them. */
    const val FIRST_PORT = 6080
    const val LAST_PORT = 6199

    /** VNC ports the app allocates. */
    const val FIRST_VNC = 5900
    const val LAST_VNC = 5999

    /** Guest path of the registry; [ContainerPaths.agentDir]/[REGISTRY] is the same folder. */
    const val GUEST_DIR = "/run/tessera/displays"
    const val REGISTRY = "displays"

    /** The session id display servers carry; [ProcessTree]'s startup sweep must leave them up. */
    const val SESSION = "display-server"

    data class Started(val id: String, val port: Int, val display: Int, val vnc: Int)

    /** The page the app's viewer loads for [port]; the host is written out so `localhost` can't pick IPv6. */
    fun url(port: Int): String =
        "http://127.0.0.1:$port/vnc.html?autoconnect=1&resize=scale&reconnect=1"

    /** What is actually answering for one display; [ready] needs all three components. */
    data class State(
        val id: String,
        val port: Int,
        val display: Int,
        val vnc: Int,
        val xvfb: Boolean,
        val vncUp: Boolean,
        val web: Boolean,
    ) {
        val ready: Boolean get() = xvfb && vncUp && web
        val stale: Boolean get() = !ready && (xvfb || vncUp || web)

        /** The parts that are missing, for a status tool or an error message. */
        val failed: List<String> get() = buildList {
            if (!xvfb) add("Xvfb")
            if (!vncUp) add("x11vnc")
            if (!web) add("websockify")
        }

        fun json(): JSONObject = JSONObject()
            .put("id", id)
            .put("port", port)
            .put("display", ":$display")
            .put("vnc", vnc)
            .put("url", url(port))
            .put("xvfb", xvfb)
            .put("vncUp", vncUp)
            .put("websockify", web)
            .put("ready", ready)
            .put("stale", stale)
            .put("failed", org.json.JSONArray(failed))
    }

    /**
     * Starts a display without a window: the caller opens the viewer. Throws with the reason when
     * the container can't run X, VNC or the web proxy, or when a component doesn't come up; a
     * partial stack is rolled back before the error leaves here.
     */
    suspend fun start(backend: ContainerBackend, paths: ContainerPaths, root: Boolean): Started {
        val result = run(backend, paths, root, START)
        val ready = READY.find(result.text)
            ?: throw IllegalStateException(result.err.ifBlank { result.text }.trim().ifBlank {
                "The display didn't start"
            })
        return Started(
            id = ready.groupValues[1],
            port = ready.groupValues[2].toInt(),
            display = ready.groupValues[3].toInt(),
            vnc = ready.groupValues[4].toInt(),
        )
    }

    /** Ends the display with [id]: its web proxy, VNC server, X server and any app on that screen. */
    suspend fun stop(backend: ContainerBackend, paths: ContainerPaths, root: Boolean, id: String) {
        require(id.matches(ID)) { "Not a display id: $id" }
        val result = run(backend, paths, root, stopScript(id))
        if (!result.ok || !result.text.contains("DISPLAY_STOPPED")) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "The display didn't stop" },
        )
        registry(paths).resolve(id)?.file?.delete()
    }

    /** Ends the display answering on [port]; kept for the UI and older callers. */
    suspend fun stop(backend: ContainerBackend, paths: ContainerPaths, root: Boolean, port: Int) {
        val id = registry(paths).resolve(port)
            ?: throw IllegalStateException("No display is running on port $port")
        stop(backend, paths, root, id.id)
    }

    /**
     * What really answers for every recorded display: the Xvfb process, the VNC listener and the
     * web server, not just the web port. Empty when nothing is running.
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
            val web = up(entry.port)
            val vncUp = up(entry.vnc)
            entry.state(web = web, vncUp = vncUp, xvfb = alive?.get(entry.xpid) ?: vncUp)
        }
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

    private fun Registry.Entry.state(web: Boolean, vncUp: Boolean, xvfb: Boolean) =
        State(id, port, display, vnc, xvfb, vncUp, web)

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

    private val READY = Regex("""DISPLAY_READY (\S+) (\d+) (\d+) (\d+)""")
    private val ID = Regex("""d\d+-\d+""")

    private const val PREREQUISITES =
        "command -v Xvfb >/dev/null && command -v x11vnc >/dev/null && " +
            "command -v websockify >/dev/null && [ -d /usr/share/novnc ]"

    /**
     * Picks free ports, lets Xvfb pick a free display (`-displayfd`), then starts VNC and the web
     * proxy and waits until each answers. stdout is one DISPLAY_READY line, which the app reads
     * back; stderr names the component that failed. A mkdir lock serializes concurrent starts.
     */
    private val START = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        if ! $PREREQUISITES; then
          echo "Xvfb, x11vnc and noVNC are needed; install xvfb x11vnc novnc websockify" >&2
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
        xpid=; vpid=; wpid=; n=
        cleanup() {
          [ -n "${'$'}wpid" ] && kill "${'$'}wpid" 2>/dev/null
          [ -n "${'$'}vpid" ] && kill "${'$'}vpid" 2>/dev/null
          [ -n "${'$'}xpid" ] && kill "${'$'}xpid" 2>/dev/null
          sleep 1
          [ -n "${'$'}wpid" ] && kill -9 "${'$'}wpid" 2>/dev/null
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
        port=${'$'}(freeport $FIRST_PORT $LAST_PORT)
        vnc=${'$'}(freeport $FIRST_VNC $LAST_VNC)
        if [ -z "${'$'}port" ] || [ -z "${'$'}vnc" ]; then
          echo "No free display port in $FIRST_PORT-$LAST_PORT / $FIRST_VNC-$LAST_VNC" >&2
          cleanup
          exit 1
        fi
        # Xvfb writes the display number it picked once it is ready to accept connections.
        : > "${'$'}f"
        Xvfb -displayfd 9 -screen 0 1280x800x24 -nolisten tcp 9>"${'$'}f" \
          </dev/null >"/tmp/tessera-x-${'$'}{port}.log" 2>&1 &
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
          message=${'$'}(tail -n 3 "/tmp/tessera-x-${'$'}{port}.log" 2>/dev/null)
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
          message=${'$'}(tail -n 3 "/tmp/tessera-x-${'$'}{port}.log" 2>/dev/null)
          cleanup
          echo "Xvfb reported :${'$'}{n} but its socket never appeared${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        nohup x11vnc -display ":${'$'}{n}" -rfbport "${'$'}{vnc}" -localhost -nopw -forever -shared -noshm -quiet \
          -o "/tmp/tessera-vnc-${'$'}{port}.log" </dev/null >/dev/null 2>&1 &
        vpid=$!
        t=0
        while [ "${'$'}t" -lt 20 ]; do
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null && break
          kill -0 "${'$'}vpid" 2>/dev/null || break
          t=$((t+1))
          sleep 0.25
        done
        if ! (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null || ! kill -0 "${'$'}vpid" 2>/dev/null; then
          message=${'$'}(tail -n 3 "/tmp/tessera-vnc-${'$'}{port}.log" 2>/dev/null)
          cleanup
          echo "x11vnc could not listen on 127.0.0.1:${'$'}{vnc}${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        nohup websockify --web /usr/share/novnc "127.0.0.1:${'$'}{port}" "127.0.0.1:${'$'}{vnc}" \
          </dev/null >"/tmp/tessera-web-${'$'}{port}.log" 2>&1 &
        wpid=$!
        t=0
        while [ "${'$'}t" -lt 20 ]; do
          kill -0 "${'$'}wpid" 2>/dev/null || break
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{port}") 2>/dev/null && break
          t=$((t+1))
          sleep 0.25
        done
        if ! kill -0 "${'$'}wpid" 2>/dev/null || ! (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{port}") 2>/dev/null; then
          message=${'$'}(tail -n 3 "/tmp/tessera-web-${'$'}{port}.log" 2>/dev/null)
          cleanup
          echo "websockify could not listen on 127.0.0.1:${'$'}{port}${'$'}{message:+: ${'$'}message}" >&2
          exit 1
        fi
        id="d${'$'}(date +%s)-$$"
        printf '%s %s %s %s %s %s\n' "${'$'}port" "${'$'}n" "${'$'}vnc" "${'$'}xpid" "${'$'}vpid" "${'$'}wpid" >"${'$'}dir/${'$'}id"
        rm -f "${'$'}f"
        rmdir "${'$'}lock" 2>/dev/null
        echo "DISPLAY_READY ${'$'}id ${'$'}port ${'$'}n ${'$'}vnc"
    """.trimIndent()

    /**
     * Ends the three components of [id]: SIGTERM, a short grace, then SIGKILL for anything still
     * matching. The patterns use both the recorded PIDs and the display/ports, because a start
     * that failed after a component came up may not have recorded it.
     */
    fun stopScript(id: String): String = """
        id='$id'
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        file="$GUEST_DIR/${'$'}id"
        if [ ! -f "${'$'}file" ]; then echo "No display ${'$'}id" >&2; exit 1; fi
        read port n vnc xpid vpid wpid < "${'$'}file" 2>/dev/null
        for pid in ${'$'}wpid ${'$'}vpid ${'$'}xpid; do
          kill -TERM "${'$'}pid" 2>/dev/null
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
          kill -KILL "${'$'}pid" 2>/dev/null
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
            val port: Int,
            val display: Int,
            val vnc: Int,
            val xpid: Int,
            val vpid: Int,
            val wpid: Int,
            val file: File,
        )

        fun all(): List<Entry> = dir.listFiles { f -> f.isFile && ID.matches(f.name) }
            .orEmpty()
            .mapNotNull { file ->
                val parts = runCatching { file.readText().trim().split(Regex("\\s+")) }.getOrNull()
                    ?: return@mapNotNull null
                if (parts.size < 6) return@mapNotNull null
                val ints = parts.take(6).map { it.toIntOrNull() ?: return@mapNotNull null }
                Entry(file.name, ints[0], ints[1], ints[2], ints[3], ints[4], ints[5], file)
            }

        fun resolve(id: String): Entry? = all().firstOrNull { it.id == id }

        fun resolve(port: Int): Entry? = all().firstOrNull { it.port == port }
    }

    fun registry(paths: ContainerPaths): Registry =
        Registry(File(paths.agentDir, REGISTRY).apply { mkdirs() })
}
