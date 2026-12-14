# Working on Tessera

Notes for whoever (human or agent) picks this up next. Keep it current when the
workflow changes.

## What this is

An Android app that runs Debian programs as native-looking windows. Kotlin +
Jetpack Compose; a Linux guest runs under PRoot (no root) or chroot (root), and
its X11 windows are presented by `X11Window`; pages open in the phone's own
browser and Linux screens in AVNC. An MCP
bridge (`:agent`) lets a coding agent drive Android and the guest.

Modules, in dependency order (`:app` depends on all of them):

- `core/` — models and ports shared by the rest: the permission manifest, session
  lifecycle, archive validator, shell quoting, the terminal style settings, and the
  UI request bus the agent posts through. No Compose, no launcher graph.
- `container/` — everything that runs Linux: backends (`ProotBackend.kt`,
  `ChrootBackend.kt`), guest shells (`GuestShell.kt`), sessions, installs and the
  store, display servers (`DisplayServer.kt`), notifications/media/USB/backups. No
  Compose: the colors it themes Linux apps with arrive as a `Palette` from the
  launcher (`PaletteSource`), so a window and Tessera agree on the palette.
- `labs/` — the phone-side work behind Labs (debloat, intents, watchers,
  accessibility, Wi-Fi backups, device info, the log), with no Compose and no
  screens. Its manifest declares the labs services, boot receiver and
  `LabTriggerProvider`. The screens that drive it live in `app/ui/labs/`, so the
  headless `:agent` can depend on the work without a UI toolkit.
- `agent/` — MCP server tools (`AgentTools.kt`), setup tools (`AgentSetupTools.kt`:
  `tessera.doctor`, `tessera.repair`, `tessera.capabilities`), prompts
  (`AgentPrompts.kt`), JSON-RPC/socket bridge (`AgentBridge.kt`); talks to the
  rest through `ContainerHost`.
- `app/src/main/java/com/daryan/tessera/` — the launcher itself: `ui/` (the Labs
  screens in `ui/labs/`, the shared UI kit in `ui/Icons.kt` and `ui/common/`), `MainActivity`,
  `X11Window`, `LauncherViewModel`, `LauncherContainer` (the composition root that
  implements `ContainerHost`), `files/GuestFiles.kt` (one-shot guest shells for file
  and display tools).
- `app/src/main/assets/agent/` — `tessera-mcp` shim and
  `camoufox-mcp-server.mjs` (installed into the guest by repair).
- `app/src/main/assets/chroot/enter.sh` — chroot setup (binds, X socket, DNS).

## Security and refactor freeze

Read `docs/threat-models.md` before changing the container, display, privileged or agent code.
The project is in a hardening phase tracked in `../TESSERA-REFACTORING-PLAN.md` and
`../REFACTOR-TRACKER.md`: no new store/runtime/agent/display capability until the Phase 0–4 gates
pass. PRoot is compatibility, not isolation; root chroot is trusted-code-only.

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

Settings → Health check shows the same answers `tessera.doctor` gives, with a Repair button
(`AgentDoctor` in `agent/AgentDoctor.kt` is the one implementation both call).

Then drive the bridge directly instead of the UI. The app exposes a Unix socket
and gives every launch its own token (S0-1: no shared credential):

- socket: `/data/user/0/com.daryan.tessera/files/agent-guest/agent.sock`
- token: `/data/user/0/com.daryan.tessera/files/agent-sessions/<session>/token`,
  written when that app is started. Start a Terminal first, then read
  `files/agent-sessions/*/token`; `files/agent/token` is the old global one and
  is refused.

Newline-delimited JSON over `nc -U`, as **root** (the socket is app-private):
send `{"id":1,"method":"hello","token":"<session>:<secret>"}`, then a request
such as `{"id":2,"method":"tools/call","params":{"name":"tessera.doctor","arguments":{}}}`.
Keep the connection open long enough for the answer — and for destructive tools,
through the approval prompt: closing the socket cancels the call. After installing
a new build, run `tessera.doctor` (expect `0 failed`); use `tessera.repair` when it
reports a fixable problem.

```sh
adb push doctor.sh /data/local/tmp/ && adb shell "su -c 'sh /data/local/tmp/doctor.sh'"
```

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
- `mali-gpu` is the active development branch and tracks `fork/mali-gpu`. CI builds every
  branch (`.github/workflows/build.yml`); releases without signing secrets are built as the
  `profile` variant because `assembleRelease` fails by design without a real key. It
  already contains the local merge of upstream PR #42 (still open upstream), so
  it is not one focused upstream change; continue on it, or cherry-pick onto a
  fresh branch for separate work.
- Commits: short imperative subject, optional body explaining the bug and the
  fix. Do not commit built APKs, keystores or `keystore.properties`; device test
  builds stay in `app/build/outputs/apk/release/`.
