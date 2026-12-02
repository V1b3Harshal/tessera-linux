// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.daryan.tessera.files.GuestFiles

/**
 * The screens Tessera can hand to an app or to the user: one X server per display, an x11vnc on
 * its own port, and a noVNC web server in front of it. The app only views the last one, so a
 * display outlives the window that showed it and can be reopened from Sessions.
 *
 * A slot is only allowed to start when all three of its ports are free, and every component is
 * checked before start reports success. Stop reaps all three and only then removes the X lock
 * and socket, so a failed start/stop can't leave a zombie screen that a later start attaches to.
 */
object DisplayServer {
    /** Web ports the app scans; a display answers on one of them. */
    const val FIRST_PORT = 6080
    const val LAST_PORT = 6085

    /** Displays our own script starts, oldest first: port 6080 pairs with display :90. */

    data class Started(val port: Int, val display: Int)

    /** The session id display servers carry; [ProcessTree]'s startup sweep must leave them up. */
    const val SESSION = "display-server"

    /** The page the app's viewer loads for [port]; the host is written out so `localhost` can't pick IPv6. */
    fun url(port: Int): String =
        "http://127.0.0.1:$port/vnc.html?autoconnect=1&resize=scale&reconnect=1"

    /** What is actually answering on one slot; [ready] needs all three components. */
    data class State(
        val port: Int,
        val display: Int,
        val xvfb: Boolean,
        val vnc: Boolean,
        val web: Boolean,
    ) {
        val ready: Boolean get() = xvfb && vnc && web
        val stale: Boolean get() = !ready && (xvfb || vnc || web)

        /** The parts that are missing, for a status tool or an error message. */
        val failed: List<String> get() = buildList {
            if (!xvfb) add("Xvfb")
            if (!vnc) add("x11vnc")
            if (!web) add("websockify")
        }
    }

    /**
     * Starts a display on the first free slot, without a window: the caller opens the viewer.
     * Throws with the reason when the container can't run X, VNC or the web proxy, or when a
     * component doesn't come up; a partial stack is rolled back before the error leaves here.
     */
    suspend fun start(backend: ContainerBackend, paths: ContainerPaths, root: Boolean): Started {
        val result = run(backend, paths, root, START)
        val ready = READY.find(result.text)
            ?: throw IllegalStateException(result.err.ifBlank { result.text }.trim().ifBlank {
                "The display didn't start"
            })
        return Started(ready.groupValues[1].toInt(), ready.groupValues[2].toInt())
    }

    /** Ends the display answering on [port]: its web proxy, VNC server and X server, and any app on that screen. */
    suspend fun stop(backend: ContainerBackend, paths: ContainerPaths, root: Boolean, port: Int) {
        require(port in FIRST_PORT..LAST_PORT) { "Not a display port: $port" }
        val result = run(backend, paths, root, stopScript(port))
        if (!result.ok || !result.text.contains("DISPLAY_STOPPED")) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "The display didn't stop" },
        )
    }

    /**
     * What really answers on each of our six slots: the X socket, the VNC listener and the web
     * server, not just the web port. Empty when nothing is running.
     */
    suspend fun status(backend: ContainerBackend, paths: ContainerPaths, root: Boolean): List<State> {
        val result = run(backend, paths, root, STATUS)
        return STATE.findAll(result.text).map { m ->
            State(
                port = m.groupValues[1].toInt(),
                display = m.groupValues[2].toInt(),
                xvfb = m.groupValues[3] == "1",
                vnc = m.groupValues[4] == "1",
                web = m.groupValues[5] == "1",
            )
        }.toList()
    }

    private suspend fun run(
        backend: ContainerBackend,
        paths: ContainerPaths,
        root: Boolean,
        script: String,
    ): GuestShell.Result = GuestFiles.start(
        backend, paths, emptyList(), root = root, sessionId = SESSION, network = true, freshTmp = false,
    ).use { it.run(script) }

    private val READY = Regex("""DISPLAY_READY (\d+) (\d+)""")
    private val STATE = Regex("""DISPLAY_STATE (\d+) (\d+) ([01]) ([01]) ([01])""")

    private const val PREREQUISITES =
        "command -v Xvfb >/dev/null && command -v x11vnc >/dev/null && " +
            "command -v websockify >/dev/null && [ -d /usr/share/novnc ]"

    /**
     * Finds a free slot, starts the three programs there and waits until each answers. stdout is
     * one DISPLAY_READY line, which the app reads back; stderr names the component that failed.
     *
     * A slot is skipped when its X socket, its VNC port or its web port is taken. The VNC check is
     * what stops a start from reusing an old x11vnc on :99 while its own x11vnc fails to bind:
     * the viewer would then show the wrong screen (bug report, BUG-5).
     */
    private val START = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        if ! $PREREQUISITES; then
          echo "Xvfb, x11vnc and noVNC are needed; install xvfb x11vnc novnc websockify" >&2
          exit 1
        fi
        dir=/run/tessera/displays
        mkdir -p "${'$'}dir"
        cleanup() {
          [ -n "${'$'}wpid" ] && kill "${'$'}wpid" 2>/dev/null
          [ -n "${'$'}vpid" ] && kill "${'$'}vpid" 2>/dev/null
          [ -n "${'$'}xpid" ] && kill "${'$'}xpid" 2>/dev/null
          sleep 1
          [ -n "${'$'}wpid" ] && kill -9 "${'$'}wpid" 2>/dev/null
          [ -n "${'$'}vpid" ] && kill -9 "${'$'}vpid" 2>/dev/null
          [ -n "${'$'}xpid" ] && kill -9 "${'$'}xpid" 2>/dev/null
          rm -f "/run/tessera/displays/${'$'}port" "/tmp/.X${'$'}{n}-lock" "/tmp/.X11-unix/X${'$'}{n}"
        }
        for i in 0 1 2 3 4 5; do
          port=$((6080+i))
          n=$((90+i))
          vnc=$((5900+i))
          # A live display in this slot is recorded in the shared agent folder; /tmp is private
          # to each container shell, so the X lock can't be seen from here. If the record is
          # stale, kill what it names and reuse the slot.
          if [ -f "/run/tessera/displays/${'$'}{port}" ]; then
            read ox ov ow on2 <"/run/tessera/displays/${'$'}{port}" 2>/dev/null
            # Only a record written by this version (four fields, matching display) may name
            # processes; an older or truncated one is just removed.
            if [ "${'$'}on2" = "${'$'}n" ] && [ -n "${'$'}ox" ] && kill -0 "${'$'}ox" 2>/dev/null; then
              continue
            fi
            if [ "${'$'}on2" = "${'$'}n" ]; then
              for pid in ${'$'}ow ${'$'}ov ${'$'}ox; do
                kill -KILL "${'$'}pid" 2>/dev/null
              done
            fi
            rm -f "/run/tessera/displays/${'$'}{port}"
          fi
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{port}") 2>/dev/null && continue
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null && continue
          # The slot is free: drop what a killed server left behind, then make sure nothing
          # from an earlier run still owns the display or the web port.
          rm -f "/tmp/.X${'$'}{n}-lock" "/tmp/.X11-unix/X${'$'}{n}"
          pkill -f "[w]ebsockify.*:${'$'}{port}( |$)" 2>/dev/null
          pkill -f "[x]11vnc -display :${'$'}{n} " 2>/dev/null
          pkill -f "[X]vfb :${'$'}{n} " 2>/dev/null
          rm -f "/run/tessera/displays/${'$'}{port}" "/tmp/.X${'$'}{n}-lock" "/tmp/.X11-unix/X${'$'}{n}"
          xpid=; vpid=; wpid=
          nohup Xvfb ":${'$'}{n}" -screen 0 1280x800x24 </dev/null >"/tmp/tessera-x-${'$'}{port}.log" 2>&1 &
          xpid=$!
          t=0
          while [ "${'$'}t" -lt 20 ]; do
            [ -S "/tmp/.X11-unix/X${'$'}{n}" ] && break
            kill -0 "${'$'}xpid" 2>/dev/null || break
            t=$((t+1))
            sleep 0.25
          done
          if [ ! -S "/tmp/.X11-unix/X${'$'}{n}" ] || ! kill -0 "${'$'}xpid" 2>/dev/null; then
            message=$(tail -n 3 "/tmp/tessera-x-${'$'}{port}.log" 2>/dev/null)
            cleanup
            echo "Xvfb could not start on :${'$'}{n}${'$'}{message:+: ${'$'}message}" >&2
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
            message=$(tail -n 3 "/tmp/tessera-vnc-${'$'}{port}.log" 2>/dev/null)
            cleanup
            echo "x11vnc could not listen on 127.0.0.1:${'$'}{vnc} (busy port or another display)${'$'}{message:+: ${'$'}message}" >&2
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
            message=$(tail -n 3 "/tmp/tessera-web-${'$'}{port}.log" 2>/dev/null)
            cleanup
            echo "websockify could not listen on 127.0.0.1:${'$'}{port} (busy port or duplicate)${'$'}{message:+: ${'$'}message}" >&2
            exit 1
          fi
          printf '%s %s %s %s\n' "${'$'}xpid" "${'$'}vpid" "${'$'}wpid" "${'$'}n" >"/run/tessera/displays/${'$'}{port}"
          echo "DISPLAY_READY ${'$'}{port} ${'$'}{n}"
          exit 0
        done
        echo "All six displays are already in use" >&2
        exit 1
    """.trimIndent()

    /**
     * Ends the three components of [port]'s slot: SIGTERM, a short grace, then SIGKILL for
     * anything still matching. The X lock and socket are removed only after the processes are
     * gone, so a later start can't attach to a screen that is still shutting down.
     *
     * The pattern is by display number as well as by recorded PID, because a start that failed
     * after x11vnc or Xvfb came up has no PID file. The brackets keep the patterns from matching
     * this script's own command line.
     */
    fun stopScript(port: Int): String = """
        port=$port
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        n=$((90 + port - 6080))
        file="/run/tessera/displays/${'$'}{port}"
        xpid=; vpid=; wpid=
        if [ -f "${'$'}file" ]; then
          read xpid vpid wpid n2 < "${'$'}file" 2>/dev/null
          # A record from an older build (or a truncated one) doesn't name this slot's
          # processes; its numbers could be any unrelated PID.
          [ "${'$'}n2" = "${'$'}n" ] || { xpid=; vpid=; wpid=; }
        fi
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
        left=$(pgrep -af "[w]ebsockify.*:${'$'}{port}( |$)|[x]11vnc -display :${'$'}{n} |[X]vfb :${'$'}{n} " 2>/dev/null | tr '\n' ' ')
        if [ -n "${'$'}left" ]; then
          echo "Could not stop display ${'$'}{port} (uid ${'$'}(id -u)): ${'$'}{left}" >&2
          exit 1
        fi
        echo DISPLAY_STOPPED
    """.trimIndent()

    /**
     * Reports each slot where anything is still alive. Xvfb is checked through the PID recorded
     * in the shared agent folder because the X socket lives in the shell's private /tmp. The VNC
     * and web checks catch a display whose proxy answers while its screen is gone (BUG-8).
     */
    private val STATUS = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        for i in 0 1 2 3 4 5; do
          port=$((6080+i))
          n=$((90+i))
          vnc=$((5900+i))
          x=0; v=0; w=0
          if [ -f "/run/tessera/displays/${'$'}{port}" ]; then
            read xpid vpid wpid n2 <"/run/tessera/displays/${'$'}{port}" 2>/dev/null
            if [ "${'$'}n2" = "${'$'}n" ] && [ -n "${'$'}xpid" ] && kill -0 "${'$'}xpid" 2>/dev/null; then
              x=1
            fi
          fi
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{vnc}") 2>/dev/null && v=1
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}{port}") 2>/dev/null && w=1
          if [ "${'$'}x" = 1 ] || [ "${'$'}v" = 1 ] || [ "${'$'}w" = 1 ]; then
            echo "DISPLAY_STATE ${'$'}{port} ${'$'}{n} ${'$'}x ${'$'}v ${'$'}w"
          fi
        done
    """.trimIndent()
}
