// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.daryan.tessera.files.GuestFiles

/**
 * The screens Tessera can hand to an app or to the user: one X server per display, an x11vnc on
 * its own port, and a noVNC web server in front of it. The app only views the last one, so a
 * display outlives the window that showed it and can be reopened from Sessions.
 */
object DisplayServer {
    /** Web ports the app scans; a display answers on one of them. */
    const val FIRST_PORT = 6080
    const val LAST_PORT = 6085

    /** Displays our own script starts, oldest first; X socket :90 answers the first port. */
    private const val FIRST_DISPLAY = 90

    data class Started(val port: Int, val display: Int)

    /**
     * Starts a display on the first free slot, without a window: the caller opens the viewer.
     * Throws with the reason when the container can't run X, VNC or the web proxy.
     */
    suspend fun start(backend: ContainerBackend, paths: ContainerPaths, root: Boolean): Started {
        val result = run(backend, paths, root, "display-start", START)
        val ready = READY.find(result.text)
            ?: throw IllegalStateException(result.err.ifBlank { result.text }.trim().ifBlank {
                "The display didn't start"
            })
        return Started(ready.groupValues[1].toInt(), ready.groupValues[2].toInt())
    }

    /** Ends the display answering on [port]: its web proxy, VNC server and X server, and any app on that screen. */
    suspend fun stop(backend: ContainerBackend, paths: ContainerPaths, root: Boolean, port: Int) {
        require(port in FIRST_PORT..LAST_PORT) { "Not a display port: $port" }
        val result = run(backend, paths, root, "display-stop", stopScript(port))
        if (!result.ok) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "The display didn't stop" },
        )
    }

    private suspend fun run(
        backend: ContainerBackend,
        paths: ContainerPaths,
        root: Boolean,
        sessionId: String,
        script: String,
    ): GuestShell.Result = GuestFiles.start(
        backend, paths, emptyList(), root = root, sessionId = sessionId, network = true,
    ).use { it.run(script) }

    private val READY = Regex("""DISPLAY_READY (\d+) (\d+)""")

    private const val PREREQUISITES =
        "command -v Xvfb >/dev/null && command -v x11vnc >/dev/null && " +
            "command -v websockify >/dev/null && [ -d /usr/share/novnc ]"

    /**
     * Finds a free slot, starts the three programs there and waits until the web port answers.
     * stdout is one DISPLAY_READY line, which the app reads back.
     */
    private val START = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        if ! $PREREQUISITES; then
          echo "Xvfb, x11vnc and noVNC are needed; install xvfb x11vnc novnc websockify" >&2
          exit 1
        fi
        mkdir -p /tmp/tessera-displays
        for i in 0 1 2 3 4 5; do
          port=$((6080+i))
          n=$((90+i))
          vnc=$((5900+i))
          [ -e "/tmp/.X11-unix/X${'$'}n" ] && continue
          (exec 3<>"/dev/tcp/127.0.0.1/${'$'}port") 2>/dev/null && continue
          nohup Xvfb ":${'$'}n" -screen 0 1280x800x24 </dev/null >"/tmp/tessera-x-${'$'}port.log" 2>&1 &
          sleep 1
          nohup x11vnc -display ":${'$'}n" -rfbport "${'$'}vnc" -localhost -nopw -forever -shared -noshm -quiet \
            -o "/tmp/tessera-vnc-${'$'}port.log" </dev/null >/dev/null 2>&1 &
          nohup websockify --web /usr/share/novnc "127.0.0.1:${'$'}port" "127.0.0.1:${'$'}vnc" \
            </dev/null >"/tmp/tessera-web-${'$'}port.log" 2>&1 &
          printf '%s\n' "${'$'}n" >"/tmp/tessera-displays/${'$'}port"
          t=0
          while [ "${'$'}t" -lt 20 ]; do
            if (exec 3<>"/dev/tcp/127.0.0.1/${'$'}port") 2>/dev/null; then
              echo "DISPLAY_READY ${'$'}port ${'$'}n"
              exit 0
            fi
            t=$((t+1))
            sleep 0.5
          done
          echo "The display on port ${'$'}port didn't come up" >&2
          exit 1
        done
        echo "All six displays are already in use" >&2
        exit 1
    """.trimIndent()

    /**
     * Kills what answers on [port]. The start script pairs port 6080 with display :90 and so on,
     * so the screen number follows from the port; displays started elsewhere have no such pairing,
     * and only their web proxy can be found by port.
     */
    fun stopScript(port: Int): String = """
        export PATH=/usr/sbin:/usr/bin:/sbin:/bin
        n=$((90 + port - 6080))
        # The brackets keep the pattern from matching this script's own command line.
        pkill -f "[w]ebsockify.*:$port" 2>/dev/null
        pkill -f "[x]11vnc -display :${'$'}n " 2>/dev/null
        pkill -f "[X]vfb :${'$'}n " 2>/dev/null
        rm -f "/tmp/tessera-displays/$port"
        echo DISPLAY_STOPPED
    """.trimIndent()
}
