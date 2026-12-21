#!/usr/bin/env python3
# Copyright (C) 2026 Daryan Kamaran Karim
# SPDX-License-Identifier: GPL-3.0-or-later
"""Tessera's guest-side assistant daemon.

Runs configured assistant agents inside the Linux guest and discovers adapter templates
from the guest filesystem. The phone app owns agent profiles, settings and triggers; this
daemon owns process execution and streams output back over a Unix socket at
/run/tessera/assistant.sock (newline-delimited JSON, one request per line).

    {"op":"status"}
    {"op":"adapters"}
    {"op":"run","runId":"...","agent":{"id":"...","command":[...],"promptVia":"stdin","timeoutSec":60},
     "prompt":"...","mode":"text","trigger":"assist_button"}
    {"op":"cancel","runId":"..."}

Standard library only. Logs go to stderr.
"""

import json
import os
import signal
import socket
import subprocess
import sys
import threading
import time

SOCKET_PATH = os.environ.get("TESSERA_ASSISTANT_SOCKET", "/run/tessera/assistant.sock")
PID_PATH = os.environ.get("TESSERA_ASSISTANT_PID", "/run/tessera/assistant.pid")
MAX_LINE_BYTES = 4 * 1024 * 1024
MAX_PROMPT_CHARS = 100000
MAX_ARGS = 32
MAX_ARG_CHARS = 512
MAX_OUTPUT_BYTES = 1024 * 1024
MAX_TIMEOUT_SEC = 300
MIN_TIMEOUT_SEC = 5
MAX_CONNECTIONS = 16
MAX_ADAPTERS = 64
MAX_ADAPTER_FILE_BYTES = 64 * 1024

HERE = os.path.dirname(os.path.abspath(__file__))
ADAPTER_DIRS = [
    os.path.join(HERE, "assistant-adapters"),
    "/run/tessera/assistant-adapters",
    os.path.join(os.path.expanduser("~"), ".config", "tessera", "assistant", "adapters"),
    "/home/user/.config/tessera/assistant/adapters",
    "/etc/tessera/assistant/adapters",
]

ACTIVE_LOCK = threading.Lock()
ACTIVE = {}


def log(*parts):
    print("assistant:", *parts, file=sys.stderr, flush=True)


def _valid_adapter_id(value):
    if not isinstance(value, str) or not 1 <= len(value) <= 64:
        return False
    first = value[0]
    if not ("a" <= first <= "z"):
        return False
    return all(c.islower() or c.isdigit() or c in "_.-" for c in value)


def parse_adapter(raw):
    if not isinstance(raw, dict):
        return None
    ident = raw.get("id")
    if not isinstance(ident, str):
        return None
    ident = ident.strip().lower()
    if not _valid_adapter_id(ident):
        return None
    command = raw.get("command")
    if not isinstance(command, list) or not 1 <= len(command) <= MAX_ARGS:
        return None
    clean_command = []
    for item in command:
        if not isinstance(item, str) or not item or len(item) > MAX_ARG_CHARS:
            return None
        if any(ch in item for ch in "\x00\n\r"):
            return None
        clean_command.append(item)
    if not clean_command[0].strip():
        return None
    prompt_via = str(raw.get("promptVia", "stdin")).strip().lower()
    if prompt_via not in ("stdin", "arg"):
        return None
    modes_raw = raw.get("modes")
    if modes_raw is None:
        modes = ["text", "voice"]
    else:
        if not isinstance(modes_raw, list):
            return None
        wanted = {str(m).strip().lower() for m in modes_raw}
        modes = [m for m in ("text", "voice") if m in wanted]
        if not modes:
            return None
    name = str(raw.get("name", ident)).strip()[:80] or ident
    description = str(raw.get("description", "")).strip()[:500]
    return {
        "id": ident,
        "name": name,
        "description": description,
        "command": clean_command,
        "promptVia": prompt_via,
        "modes": modes,
    }


def discover_adapters():
    found = {}
    order = []
    seen_dirs = set()
    for directory in ADAPTER_DIRS:
        try:
            real = os.path.realpath(directory)
        except OSError:
            continue
        if real in seen_dirs or not os.path.isdir(real):
            continue
        seen_dirs.add(real)
        try:
            names = sorted(os.listdir(real))
        except OSError:
            continue
        for name in names:
            if len(found) >= MAX_ADAPTERS:
                break
            if not name.endswith(".json") or name.startswith("."):
                continue
            path = os.path.join(real, name)
            try:
                if os.path.islink(path) or not os.path.isfile(path):
                    continue
                if os.path.getsize(path) > MAX_ADAPTER_FILE_BYTES:
                    continue
                with open(path, "r", encoding="utf-8") as handle:
                    raw = json.load(handle)
            except (OSError, ValueError):
                continue
            adapter = parse_adapter(raw)
            if adapter and adapter["id"] not in found:
                found[adapter["id"]] = adapter
                order.append(adapter["id"])
    return [found[ident] for ident in order]


def validate_run(request):
    agent = request.get("agent")
    if not isinstance(agent, dict):
        raise ValueError("agent must be an object")
    command = agent.get("command")
    if not isinstance(command, list) or not 1 <= len(command) <= MAX_ARGS:
        raise ValueError("agent.command must contain 1 to %d arguments" % MAX_ARGS)
    clean = []
    for index, item in enumerate(command):
        if not isinstance(item, str) or not item or len(item) > MAX_ARG_CHARS:
            raise ValueError("agent.command[%d] is invalid" % index)
        if any(ch in item for ch in "\x00\n\r"):
            raise ValueError("agent.command[%d] contains control characters" % index)
        clean.append(item)
    if not clean[0].strip():
        raise ValueError("agent.command[0] must name an executable")
    prompt_via = str(agent.get("promptVia", "stdin")).strip().lower()
    if prompt_via not in ("stdin", "arg"):
        raise ValueError("agent.promptVia must be stdin or arg")
    timeout = agent.get("timeoutSec", 60)
    if not isinstance(timeout, (int, float)) or isinstance(timeout, bool):
        raise ValueError("agent.timeoutSec must be a number")
    timeout = int(timeout)
    if not MIN_TIMEOUT_SEC <= timeout <= MAX_TIMEOUT_SEC:
        raise ValueError("agent.timeoutSec must be %d to %d" % (MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC))
    prompt = request.get("prompt")
    if not isinstance(prompt, str) or not prompt.strip():
        raise ValueError("prompt is required")
    if len(prompt) > MAX_PROMPT_CHARS:
        raise ValueError("prompt must be at most %d characters" % MAX_PROMPT_CHARS)
    mode = str(request.get("mode", "text")).strip().lower()
    if mode not in ("text", "voice"):
        raise ValueError("mode must be text or voice")
    modes = agent.get("modes")
    if isinstance(modes, list) and modes and mode not in [str(m).lower() for m in modes]:
        raise ValueError("agent does not support %s mode" % mode)
    agent_id = str(agent.get("id", "")).strip()[:80]
    trigger = str(request.get("trigger", "")).strip()[:48]
    run_id = str(request.get("runId", "")).strip()[:80] or ("run-%d" % int(time.time() * 1000))
    return {
        "runId": run_id,
        "agentId": agent_id,
        "command": clean,
        "promptVia": prompt_via,
        "timeoutSec": timeout,
        "prompt": prompt,
        "mode": mode,
        "trigger": trigger,
    }


class RunHandle:
    def __init__(self, proc, lock):
        self.proc = proc
        self.lock = lock
        self.reason = None

    def stop(self, reason):
        with self.lock:
            if self.reason is None:
                self.reason = reason
            proc = self.proc
        if proc is None or proc.poll() is not None:
            return
        try:
            os.killpg(proc.pid, signal.SIGTERM)
        except OSError:
            try:
                proc.terminate()
            except OSError:
                pass
        try:
            proc.wait(timeout=1.0)
        except Exception:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except OSError:
                try:
                    proc.kill()
                except OSError:
                    pass


class Connection:
    def __init__(self, conn):
        self.conn = conn
        self.reader = conn.makefile("rb")
        self.write_lock = threading.Lock()
        self.closed = False

    def send(self, payload):
        data = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
        with self.write_lock:
            if self.closed:
                raise BrokenPipeError("connection closed")
            try:
                self.conn.sendall(data)
            except OSError:
                self.closed = True
                raise

    def read_request(self):
        line = self.reader.readline(MAX_LINE_BYTES + 1)
        if not line:
            return None
        if len(line) > MAX_LINE_BYTES:
            raise ValueError("request line too large")
        return line.decode("utf-8", "replace")


def pump_output(stream, name, chunks, truncated, state, connection, request_id, handle, run_id):
    try:
        while True:
            data = stream.read(16384)
            if not data:
                break
            if isinstance(data, str):
                data = data.encode("utf-8", "replace")
            if len(chunks[0]) < MAX_OUTPUT_BYTES:
                room = MAX_OUTPUT_BYTES - len(chunks[0])
                piece = data[:room]
                chunks[0].extend(piece)
                if len(data) > room:
                    truncated[0] = True
                text = piece.decode("utf-8", "replace")
                if text:
                    try:
                        connection.send({
                            "id": request_id,
                            "event": "chunk",
                            "stream": name,
                            "runId": run_id,
                            "text": text,
                        })
                    except OSError:
                        state["disconnected"] = True
                        handle.stop("disconnected")
            else:
                truncated[0] = True
    except Exception as exc:  # noqa: BLE001 - pump threads must not take the daemon down
        log("output pump failed:", exc)
    finally:
        try:
            stream.close()
        except OSError:
            pass


def execute_run(request, connection, request_id):
    spec = validate_run(request)
    run_id = spec["runId"]
    argv = list(spec["command"])
    if spec["promptVia"] == "arg":
        argv.append(spec["prompt"])
    env = dict(os.environ)
    env.update({
        "TESSERA_ASSISTANT": "1",
        "TESSERA_ASSISTANT_AGENT": spec["agentId"],
        "TESSERA_ASSISTANT_MODE": spec["mode"],
        "TESSERA_ASSISTANT_TRIGGER": spec["trigger"],
        "PYTHONUNBUFFERED": "1",
    })
    home = os.path.expanduser("~")
    cwd = home if os.path.isdir(home) else "/"
    started = time.monotonic()
    try:
        proc = subprocess.Popen(
            argv,
            cwd=cwd,
            env=env,
            stdin=subprocess.PIPE if spec["promptVia"] == "stdin" else subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
    except FileNotFoundError:
        return {
            "ok": False,
            "agentId": spec["agentId"],
            "error": "command not found in the Linux guest: %s" % argv[0],
            "exitCode": None,
            "timedOut": False,
            "cancelled": False,
            "truncated": False,
            "durationMs": 0,
            "output": "",
        }
    except PermissionError:
        return {
            "ok": False,
            "agentId": spec["agentId"],
            "error": "command is not executable in the Linux guest: %s" % argv[0],
            "exitCode": None,
            "timedOut": False,
            "cancelled": False,
            "truncated": False,
            "durationMs": 0,
            "output": "",
        }
    except OSError as exc:
        return {
            "ok": False,
            "agentId": spec["agentId"],
            "error": "could not start %s: %s" % (argv[0], exc),
            "exitCode": None,
            "timedOut": False,
            "cancelled": False,
            "truncated": False,
            "durationMs": 0,
            "output": "",
        }

    handle = RunHandle(proc, threading.Lock())
    with ACTIVE_LOCK:
        ACTIVE[run_id] = handle
    try:
        connection.send({"id": request_id, "event": "start", "runId": run_id, "pid": proc.pid})
    except OSError:
        handle.stop("disconnected")
    if spec["promptVia"] == "stdin" and proc.stdin is not None:
        try:
            proc.stdin.write((spec["prompt"] + "\n").encode("utf-8"))
            proc.stdin.close()
        except OSError:
            pass
    out_chunks = [bytearray()]
    err_chunks = [bytearray()]
    truncated = [False]
    state = {"disconnected": False}
    out_thread = threading.Thread(
        target=pump_output,
        args=(proc.stdout, "stdout", out_chunks, truncated, state, connection, request_id, handle, run_id),
        daemon=True,
    )
    err_thread = threading.Thread(
        target=pump_output,
        args=(proc.stderr, "stderr", err_chunks, truncated, state, connection, request_id, handle, run_id),
        daemon=True,
    )
    out_thread.start()
    err_thread.start()
    timed_out = False
    try:
        proc.wait(timeout=spec["timeoutSec"])
    except subprocess.TimeoutExpired:
        timed_out = True
        handle.stop("timeout")
        try:
            proc.wait(timeout=1.0)
        except Exception:
            pass
    except Exception as exc:  # noqa: BLE001
        log("wait failed:", exc)
        handle.stop("error")
    out_thread.join(timeout=2.0)
    err_thread.join(timeout=2.0)
    cancelled = handle.reason == "cancelled" or handle.reason == "disconnected"
    duration_ms = int((time.monotonic() - started) * 1000)
    stdout = out_chunks[0].decode("utf-8", "replace")
    stderr = err_chunks[0].decode("utf-8", "replace")
    exit_code = proc.returncode
    ok = exit_code == 0 and not timed_out and not cancelled
    result = {
        "ok": ok,
        "agentId": spec["agentId"],
        "runId": run_id,
        "exitCode": exit_code,
        "timedOut": timed_out,
        "cancelled": cancelled,
        "truncated": truncated[0],
        "durationMs": duration_ms,
        "output": stdout,
        "stderr": stderr,
        "error": "",
    }
    if timed_out:
        result["error"] = "agent timed out after %ds" % spec["timeoutSec"]
    elif cancelled and handle.reason == "cancelled":
        result["error"] = "cancelled"
    return result


def handle_request(request, connection, request_id):
    op = request.get("op")
    if op == "status":
        return {
            "ok": True,
            "result": {
                "pid": os.getpid(),
                "python": sys.version.split()[0],
                "socket": SOCKET_PATH,
                "adapters": discover_adapters(),
                "activeRuns": len(ACTIVE),
            },
        }
    if op == "adapters":
        return {"ok": True, "result": {"adapters": discover_adapters()}}
    if op == "cancel":
        run_id = str(request.get("runId", "")).strip()
        if not run_id:
            return {"ok": False, "error": "runId is required"}
        with ACTIVE_LOCK:
            handle = ACTIVE.get(run_id)
        if handle is None:
            return {"ok": True, "result": {"cancelled": False, "runId": run_id}}
        handle.stop("cancelled")
        return {"ok": True, "result": {"cancelled": True, "runId": run_id}}
    if op == "run":
        try:
            result = execute_run(request, connection, request_id)
        except ValueError as exc:
            return {"ok": False, "error": str(exc)}
        return {"ok": True, "result": result}
    return {"ok": False, "error": "unknown op %r" % (op,)}


def serve_connection(conn):
    connection = Connection(conn)
    try:
        while True:
            try:
                raw = connection.read_request()
            except ValueError as exc:
                try:
                    connection.send({"id": None, "done": True, "ok": False, "error": str(exc)})
                except OSError:
                    pass
                break
            if raw is None:
                break
            raw = raw.strip()
            if not raw:
                continue
            request_id = None
            try:
                request = json.loads(raw)
                if not isinstance(request, dict):
                    raise ValueError("request must be an object")
                request_id = request.get("id")
                response = handle_request(request, connection, request_id)
            except ValueError as exc:
                response = {"ok": False, "error": str(exc)}
            except Exception as exc:  # noqa: BLE001
                log("request failed:", exc)
                response = {"ok": False, "error": "internal error: %s" % exc}
            payload = {"id": request_id, "done": True}
            payload.update(response)
            try:
                connection.send(payload)
            except OSError:
                break
    except OSError:
        pass
    finally:
        connection.closed = True
        try:
            connection.reader.close()
        except OSError:
            pass
        try:
            conn.close()
        except OSError:
            pass


def main():
    try:
        if os.path.exists(SOCKET_PATH) or os.path.islink(SOCKET_PATH):
            os.unlink(SOCKET_PATH)
        directory = os.path.dirname(SOCKET_PATH)
        if directory:
            os.makedirs(directory, exist_ok=True)
        server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        server.bind(SOCKET_PATH)
        try:
            os.chmod(SOCKET_PATH, 0o600)
            # A chroot guest shell runs as root, while the app connects as its own uid; hand the
            # socket to the app so the private agent-guest folder stays the only way in.
            app_uid = int(os.environ.get("TESSERA_ASSISTANT_UID", "-1"))
            if os.geteuid() == 0 and app_uid > 0:
                os.chown(SOCKET_PATH, app_uid, app_uid)
        except (OSError, ValueError) as exc:
            log("could not set socket ownership:", exc)
        server.listen(16)
        with open(PID_PATH, "w", encoding="utf-8") as handle:
            handle.write(str(os.getpid()) + "\n")
        log("listening on", SOCKET_PATH, "pid", os.getpid())
        slots = threading.BoundedSemaphore(MAX_CONNECTIONS)
        while True:
            try:
                conn, _ = server.accept()
            except InterruptedError:
                continue
            if not slots.acquire(blocking=False):
                try:
                    conn.close()
                except OSError:
                    pass
                continue

            def worker(sock=conn):
                try:
                    serve_connection(sock)
                finally:
                    slots.release()

            threading.Thread(target=worker, daemon=True).start()
    finally:
        try:
            os.unlink(SOCKET_PATH)
        except OSError:
            pass
        try:
            if os.path.exists(PID_PATH):
                os.unlink(PID_PATH)
        except OSError:
            pass


if __name__ == "__main__":
    main()
