# Working on Tessera

Notes for whoever (human or agent) picks this up next. Keep it current when the
workflow changes.

## What this is

An Android app that runs Debian programs as native-looking windows. Kotlin +
Jetpack Compose; a Linux guest runs under PRoot (no root) or chroot (root), and
its X11 windows are presented by `X11Window`; pages open in the phone's own
browser and Linux screens in AVNC. An MCP
bridge (`agent/`) lets a coding agent drive Android and the guest.

Main source areas, under `app/src/main/java/com/daryan/tessera/`:

- `agent/` — MCP server tools (`AgentTools.kt`), setup tools (`AgentSetupTools.kt`:
  `tessera.doctor`, `tessera.repair`, `tessera.capabilities`), prompts
  (`AgentPrompts.kt`), JSON-RPC/socket bridge (`AgentBridge.kt`).
- `container/` — backends (`ProotBackend.kt`, `ChrootBackend.kt`), guest shells
  (`GuestShell.kt`), display servers (`DisplayServer.kt`).
- `files/GuestFiles.kt` — one-shot guest shells for file and display tools.
- `ui/` — launcher, Setup, Sessions/Displays.
- `app/src/main/assets/agent/` — `tessera-mcp` shim and
  `camoufox-mcp-server.mjs` (installed into the guest by repair).
- `app/src/main/assets/chroot/enter.sh` — chroot setup (binds, X socket, DNS).

## Build and test

```sh
./gradlew assembleDebug testDebugUnitTest   # normal loop
./gradlew assembleRelease                   # installable build
```

Release signing uses `keystore.properties` in the repo root (ignored, never
commit it) or `TESSERA_KEYSTORE*` env vars; otherwise the debug key. Bump
`versionCode`/`versionName` in `app/build.gradle.kts` when a build has to be
distinguishable, and add `fastlane/metadata/android/en-US/changelogs/<code>.txt`
for a release. A `v*` tag triggers CI release publishing on upstream, so do not
push one unless that is intended.

Native pieces (only needed once, or when changing them) are documented in
`README.md` and `docs/native-binaries.md`: `scripts/proot/`, `scripts/x11/`,
`scripts/gpu/`, `scripts/usb/`, `scripts/theme/`.

## Testing on a device

Root device, chroot backend is what development has used:

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -n com.daryan.tessera/.MainActivity
```

Then drive the bridge directly instead of the UI. The app exposes a Unix socket
and a token:

- socket: `/data/user/0/com.daryan.tessera/files/agent/agent.sock`
- token: `/data/user/0/com.daryan.tessera/files/agent/token`

Newline-delimited JSON over `nc -U`: send
`{"id":1,"method":"hello","token":"<token>"}`, then a request such as
`{"id":2,"method":"tools/call","params":{"name":"tessera.doctor","arguments":{}}}`.
Keep the connection open long enough for the answer. After installing a new
build, run `tessera.doctor` (expect `0 failed`); use `tessera.repair` when it
reports a fixable problem.

## Displays

Displays are allocated, not slotted: `display.start` returns an id and free
ports, and every other display tool takes that id. The registry lives at
`/run/tessera/displays/<id>` inside the guest. Do not hardcode 6080/5900 or a
`:90` display number.

The X socket must live in the session's cache directory
(`cache/sessions/<session>/tmp/.X11-unix`), not in a one-shot shell's tmpfs:
the X server outlives the shell that started it, and `GuestFiles` shells bind
that directory (`Permissions.display = true`) so `display.input`/xdotool can
reach the same server. `DisplayServer.status` checks liveness inside the guest
(Android's `/proc` hides root guest PIDs from the app).

## Git layout

- The only remote is `fork` = `V1b3Harshal/tessera-linux`, and
  `remote.pushDefault=fork`: all work is committed and pushed there.
- Do not push branches, tags or pull requests to `daryan044/tessera-linux`.
  That repository is read-only reference; the project is maintained on the fork.
  If an upstream change is ever needed, add a temporary fetch-only remote.
- `main` is a local snapshot of the upstream state and has no tracking remote;
  do not force it over `fork/main`.
- `mali-gpu` is the active development branch and tracks `fork/mali-gpu`. It
  already contains the local merge of upstream PR #42 (still open upstream), so
  it is not one focused upstream change; continue on it, or cherry-pick onto a
  fresh branch for separate work.
- Commits: short imperative subject, optional body explaining the bug and the
  fix. Do not commit built APKs, keystores or `keystore.properties`; device test
  builds stay in `app/build/outputs/apk/release/`.
