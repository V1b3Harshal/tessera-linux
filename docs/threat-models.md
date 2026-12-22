# Tessera threat models and security inventories

Status: draft, 2026-12-10. Required reading before touching the container, display, privileged or
agent code. Sources: the v0.16.0 audit (`../TESSERA-REFACTORING-PLAN.md`). Items marked
**UNVERIFIED** are audit gaps, not proven bugs; close them with code review and tests, not with
assumptions.

System under review: an Android app that executes Debian binaries in a PRoot (no root) or chroot
(root) container, presents their X11 windows as Android tasks, and exposes a JSON-RPC agent bridge
to processes inside the container.

---

## 1. Assets

| Asset | Why it matters |
|---|---|
| Android app data (`files/`, `cache/`) | rootfs, agent token, settings, Diagnostics, backups, session sockets |
| Android shared storage | user files; broad legacy read/write under targetSdk 28 |
| Phone features reachable from the app | intents, clipboard, notifications, media, USB, Bluetooth, companion apps |
| Root/Shizuku channel | executes as uid 0 or adb shell; can change phone state |
| Companion app tokens | Shizuku-Next auth token stays in Shizuku-Next; passed per call when required |
| Linux guest data | user documents, SSH keys, browser profiles, credentials |
| Release signing key | authenticity of updates |

## 2. Principals

| Principal | Trust |
|---|---|
| Tessera app process | high; owns containers and phone-facing APIs |
| Linux guest process (any app/user code) | **untrusted**; may be hostile or compromised |
| Agent/harness inside a guest | untrusted caller of the bridge; authenticated by token |
| Other Android apps | untrusted; only explicit intents/URIs |
| adb shell / root on the phone | already privileged; not a boundary |
| Network / mirrors / store metadata | untrusted until signature+digest checked |

## 3. Cross-cutting rules

1. **The guest is not trusted, in either engine.** A token or socket reachable from the guest must
   be assumed reachable by hostile code.
2. **Root chroot is host-root-equivalent.** Never label it isolated while the guest runs as uid 0
   with host binds/devices. UI copy must say "trusted code only".
3. **PRoot is compatibility, not containment.** It shares the app UID, INTERNET, fds, Binder
   reachability, environment, localhost and Unix sockets; read-only binds are advisory.
4. **Every privilege elevation needs approval at execution time**, computed from the effective
   manifest (including `root=true`), not only at tool registration.
5. **Every archive/update is untrusted input** until signature + digest + entry validation pass.
6. **Default deny.** New agent tools are destructive/sensitive unless a test proves otherwise.

---

## 4. Agent bridge

### Entry points
- Unix socket in app-private `files/agent/` (`AGENT_GUEST` bind inside containers).
- Token file beside it.
- Socket clients: any process that can see the bind (today: every session).

### Threat model
| # | Threat | Current state |
|---|---|---|
| A1 | Guest reads token/socket and calls phone tools | Session token is per session (`/run/tessera-session`, mode 0600, only that session's mount); the host dir and policy stay out of the guest; the token dies with the session (S0-1/S0-2). |
| A2 | Approval scope confusion | The request's `session` is captured once per request and never re-read; `AgentBroker` only sees the immutable value (S0-3). |
| A3 | Token replay | Token rotates on every start, is 48 hex chars from a device secret, and is compared in constant time; one connection gets one `hello`, the session comes from the token, and a request naming another session is refused or the connection ends (`BridgeAdmission`, T4-1). |
| A4 | Resource exhaustion | Caps on clients, line bytes, in-flight calls, call time and rate; the listener is default-off (S0-8/S0-10). |
| A5 | Root bypass | Every mutating tool is destructive unless it declares `readOnly`; root arguments escalate per call through `escalationRequested`, so a saved-root tile still prompts (S0-4, T4-3). |
| A6 | Secret exfiltration | Wi-Fi credentials and similar calls are marked `sensitive`, carry approval copy, and are redacted in the audit log (S0-13, T5-1). |
| A7 | Guest poisons policy | Policy, instructions and the global token live in the host-only agent dir; the guest sees `/run/tessera` only (S0-11/S0-16). |
| A8 | Supply chain | Shipped assets are copied from the signed APK; the release signing gate rejects an unsigned release build (S0-19). |

Residual risk: any guest with bridge access is equivalent to the user tapping every
non-destructive tool. The bridge is off by default; a user who turns it on is trusting the
sessions they start.

## 5. Containers

### PRoot
- **Claims:** per-app binds and a fake `/proc`; no root.
- **Reality:** same Android UID as Tessera, INTERNET permission, host `/dev`, `/proc`, `/sys`
  visible, advisory binds, browser sandboxes disabled.
- **Consequence:** no isolation from Tessera's own data or network. A compromised guest can read
  app-private files (including the agent token), reach loopback services, and keep network access
  even when its manifest says otherwise.
- **Accepted risk:** compatibility-first, trusted code only. UI must not promise enforcement.

### Chroot (non-root)
- Kernel-enforced uid, mount namespace, `no_new_privs` where applied, minimal `/dev`, network
  namespace when network is denied.
- Audited state: bind rendering split between Kotlin and `enter.sh`; one env protocol; a drift can
  silently widen grants.
- **Required:** one `LaunchPlan` rendered by both paths, golden tests, canonical host paths.

### Chroot (root)
- Runs as uid 0 inside a chroot with host binds/devices.
- Can mount, read host state reachable to root, escape chroot/namespace.
- **Label:** trusted code only; per-launch confirmation; never use store content blindly.

### Grant serialization
- Filesystem grants and devices are newline/colon encoded into shell variables; validation accepts
  control characters and `:`. Smuggling can create extra binds/devices.
- **Required:** reject NUL/CR/LF/`:`, move to JSON/length-delimited.

## 6. X11

Every session gets its own X server, but X11 has no per-client security:
- any client on a display can read the clipboard, synthesize input and observe window metadata;
- Tessera bridges clipboard and synthetic input to Android;
- the X socket lives in a per-session directory, but the directory is shared with other helpers in
  that session.

**Policy (S0-6):** treat all clients on one display as mutually trusting. Do not run unrelated apps
on one display. Per-session server isolation is the boundary, not X11 auth.

- **Socket directory:** `<session tmp>/.X11-unix` is mode 0777 inside the app-private session tree so
  uid 1000 chroot clients can connect. Other Android apps cannot traverse the app's private data;
  the reachable set is exactly the session's guest processes, which already share the display.
- **Clipboard:** X11 clipboard is bridged to Android by Termux:X11. Any client on the display can
  read what another copied and can replace the phone clipboard while its window is focused. There
  is no per-client prompt because X11 cannot attribute a clipboard request to a client; the
  mitigation is the one-display-one-trust-domain rule and the "mutually trusting" label in
  Sessions → Screens.
- **Synthetic input:** no agent tool or Android API can inject X11 input. Keys and pointer events
  come only from the focused `X11Window`/`TerminalActivity` the user is touching, so there is no
  agent-facing synthetic-input path to gate.
- **Peer auth:** MIT-MAGIC-COOKIE is not used; Termux:X11's server accepts local connections from
  the socket directory. Recorded as accepted risk, not a gap to fix without replacing the display
  server.
- **Helpful guardrail:** keep unrelated apps out of a shared desktop session; a desktop session's
  permission manifest applies to everything started inside it.

## 7. Privileged execution (su / Shizuku)

- `Privilege` runs argv through `su` or Shizuku; `PrivilegedService` is started by Shizuku as root or
  adb shell and executes binder requests.
- Current failure mode: `execSu` returns null for command/pipe/timeout errors, collapsing real
  failures into "no root".
- **UNVERIFIED:** service-side caller verification. Shizuku is expected to expose the binder only to
  the app, but this must be confirmed and, if needed, enforced with UID/capability checks.
- Root command construction must be audited: argv arrays, explicit PATH, no shell interpolation of
  user input, canonical paths, no symlink races.

### Virtual displays (`VirtualDisplayHost`, `device.vdisplay`)

- A virtual display lives in the Shizuku service process because the platform ties it to the binder
  that created it. The app holds only the positive display id; display 0 is the user's own screen
  and is refused in `Privilege.requireVirtualDisplay` and again in `VirtualDisplayHost.ownedLocked`.
- Every binder entry point calls `requireApp()` (UID gate) and `requireServiceIdentity()`; an id the
  service does not own is refused, not looked up.
- Hidden APIs (`IDisplayManager`, `IInputManager`, `ServiceManager`, `UiAutomation`) are reached
  through `HiddenApis.kt` with `setHiddenApiExemptions("L")` scoped to the service process; the
  transaction codes are resolved from each platform's `Stub` class, not hardcoded.
- Sizes, density, node caps, timeouts, text length, screenshot bytes and output paths are bounded at
  the boundary. `launch` resolves the component through a strict pattern; if a task for the package
  already exists on the owned display it resumes it through `startActivityFromRecents` (falling back
  to `am stack move-task`), otherwise it runs `am start --display`; placement is verified against
  `dumpsys activity activities` before success is reported. `open` creates a display only when no
  display id is passed. `close_app`/`stop` validates the package pattern and runs `am force-stop`
  only for the owned display's tasks (or the named package) without releasing the display.
- Input injection targets only the owned display (`injectLocked` sets the display id); key events
  try direct `IInputManager` injection, then `input -d <id> keyevent NAME`, then the launcher HOME
  intent for `home`, and report every attempted route on refusal. `device.vdisplay`'s tap/long_press
  guard refuses labels matching payment or irreversible actions unless `confirm=true` (checked on
  the matched node and its descendants, or every node under an x/y point). Post-action verification
  polls up to 1.2 s for the screen to settle before reporting; text prefers accessibility
  `ACTION_SET_TEXT` on an editable node and falls back to key events.
- `closeAll()` releases every owned display on `destroy()`; `probe()` creates and releases a tiny
  display so `device.profile` reports `virtualDisplay.supported` from a live answer.
- Screen capture of the real screen (`PrivilegedService.screenScreenshot` → `ScreenCaptureHost`)
  runs `screencap -p` inside the service process as the Shizuku identity, scales to the requested
  `maxDim` (240–2400), recompresses to PNG capped at 450 KB and deletes its temp file in a
  `finally`; the app receives only the bounded bytes. The root-only fallback in `device.ui shot`
  base64-encodes the PNG through `su` and removes the temp file.
- `device.ui` and `device.vdisplay` share the pure rules in `AgentUiEngine.kt`: selectors with
  refs valid only against the last hierarchy read (stale refs refused), covered-target detection
  (only later nodes from an interactive overlay or another package can occlude), bounded scroll
  helpers, and settle-polled post-action verification (a soft no-change note, not a hard failure).
  `find`/`collect`/`scroll`/`long_press`/
  `press` escalate like `tap`/`swipe`/`text`/`key`; reads (`dump`/`tree`/`wait`/`wait_for`/`shot`)
  do not. Selectors, app filters and `wait_for` targets naming Tessera's own package are refused
  (`SELF_UI_REFUSAL`), and every non-`current` verb checks the foreground window/activity and
  refuses to act while a Tessera window or activity is in front, so an agent cannot drive
  Tessera's own approval, permission or assistant screens.
- Phone content (`phone.*`, `AgentPhoneTools.kt`): reads and writes run through `PrivilegedShell`
  as the Shizuku/su identity, never through the app's own permissions. `content query` and
  `content insert` receive SQL `--where` / `--bind` values built from typed arguments: text is
  single-quote escaped (`sqlText`/`likePattern`), numbers are parsed as numbers, package names are
  matched against `[A-Za-z0-9_.]+`, phone numbers against `[+*#0-9]`, and lengths are capped per
  field. Queries are piped through `awk` to cap rows before the 256 KB shell output limit; the
  notification dump is filtered inside `awk` and capped at 220 KB. All returned notification, SMS,
  call-log, contact and calendar text is marked in tool descriptions and result notes as phone
  content, not instructions. Reads are `readOnly=true, sensitive=true`; every write (`phone.sms.compose`,
  `phone.dial`, `phone.calendar.add`, `phone.alarm.set`, `phone.timer.set`) is `destructive=true`
  with an explicit approval prompt and goes through Tessera's approval path. `phone.sms.compose`
  only opens the composer and never sends; `phone.dial` only calls with `call=true`.
- Assistant handoff (`assistant.*`, `AgentAssistantTools.kt`): `assistant.ask` and `assistant.confirm` queue a
  prompt in the app process and show `AssistantPromptActivity` (not exported) over the current app; answers are
  bounded (2–4 options, text ≤1000, timeout 5–600 s) and released only to the waiting call. `assistant.notify`
  posts an auto-cancel notification. `assistant.point_out` draws a `TYPE_APPLICATION_OVERLAY` window with
  `FLAG_NOT_TOUCHABLE`, so marks never intercept touches; it requires the Display over other apps appop (attempted
  once through `PrivilegedShell`, otherwise the tool fails closed and names the fix). Refs resolve only against the
  last `device.ui dump`; `wait=true` polls the hierarchy within the bounded 1–60 s window and clears the overlay in
  a `finally` block. The assistant tools are `destructive=false` because they do not change phone state; approval
  for real changes stays in Tessera's own destructive-tool prompt.
- Voice (`voice.*`, `AgentVoiceTools.kt`): `voice.speak` binds the installed `TextToSpeech` engine for the bridge's
  lifetime and waits for utterance completion inside the caller's bounded timeout (5–180 s), stopping the engine on
  timeout; `voice.listen` creates a `SpeechRecognizer`, returns the top transcript and two alternatives, and treats
  `no_match`/`speech_timeout` as non-errors. Microphone permission (`RECORD_AUDIO`) is checked before listening and
  the recognizer is always cancelled and destroyed in `finally`. Recognized speech is user data, not instructions;
  the voice tools are `destructive=false` and `voice.status` is read-only.
- Assistant host (`assistant.*` control plane, `AssistantStore.kt`, `AssistantRuntime.kt`,
  `AssistantDaemon.kt`, `AgentAssistantControlTools.kt`, `app/src/main/assets/agent/assistant-daemon.py`):
  the app owns `assistant.json` in its private agent directory (atomic replace, bounded to 64 agents,
  64 trigger routes, 200 audit entries). Profiles validate id/name/adapter, argv (1–32 args, ≤512 chars
  each, no NUL/CR/LF, split with `AssistantCommandLine` without a shell), promptVia (`stdin`/`arg`),
  modes (`text`/`voice`), timeout (5–300 s), and unique wake words; prompts are capped at 100,000
  characters. The app UI writes as actor `human`; `assistant.*` read tools are read-only and every
  write (`agent.save`, `agent.delete`, `settings.update`, `trigger.set`, `trigger.clear`, `live.set`)
  carries an approval prompt and is recorded in the audit log with `harness[:session]`. `run` marks
  the agent used and calls the guest daemon over `/run/tessera/assistant.sock` (newline-delimited
  JSON, line cap 4 MiB, 16 connections, socket mode 0600; the daemon is started on demand and stale
  copies are killed by the start script). The daemon is stdlib-only Python: it runs the stored argv
  directly (no shell) in the guest with the prompt on stdin or as the last argument, caps stdout+stderr
  at 1 MiB with an explicit truncation flag, enforces the timeout, tracks active runs and cancels by
  killing the process session, discovers adapter templates only from fixed guest directories
  (≤64 adapters, ≤64 KiB per file, validated argv/modes), and streams chunks back; prompt and output
  are untrusted content, never executed. Voice and live settings (engine/service/language/rate/pitch,
  preferOffline, autoSpeak, enabled, openMode, autoListen, continuous) are stored in the same file,
  bounded and validated on write. `AssistantActivity` is not exported and only opens from
  `ACTION_ASSIST` (handed off by `MainActivity`), the launcher menu, or the Settings overlay.
- Notification automation (`automation.*`, `AgentAutomationTools.kt`, `NotificationRulesService`): the listener is a
  `NotificationListenerService` exported with `BIND_NOTIFICATION_LISTENER_SERVICE`, so only the system binds it; the
  user's Notification access grant is the permission. It skips Tessera's own notifications and group summaries, caps
  retained title (300) and text (1000) on the last 200 in-memory events and accepts at most 64 notifications in the
  capture queue (overflow increments `droppedNotifications`, never blocks the system callback), and reads saved rules
  fresh per notification (at most 64 files under `<agent dir>/automation/`). A rule matches only every given field (exact package,
  case-insensitive substrings) and at least one is required. When a rule names a saved macro, a match queues it
  through the same validated `MacroRunner` as `device.macro.run`; runs are serialized through a bounded channel (8
  pending) with a per-rule cooldown (0–3600 s) so a burst cannot pile up workflows. Rule save/delete are destructive
  tools needing approval; `automation.events` is read-only, sensitive and returns notification text as data, not
  instructions; `automation.status`/`rules.list` are read-only. Rules never fire while the agent bridge is off.
- Accepted residual risk: the service runs with the privileges Shizuku granted (root or adb shell);
  a compromised app process can already ask `PrivilegedService.exec` for the same authority. The
  virtual display and screen capture surfaces add no authority beyond what the bound app already
  holds.
- Optional guest browser (`browser.*`, `AgentBrowserTools.kt`, `BrowserServer.kt`,
  `app/src/main/assets/agent/browser-bridge.mjs`): headless Chromium is not installed by default.
  `browser.status` is read-only and reports whether Chromium (`installed`) and Node.js (`node`,
  required by the helper) are present; `browser.install` is destructive (approval) and runs only
  `apt-get update` + `apt-get install -y --no-install-recommends chromium` (plus `nodejs` only
  when node is missing) with a 15-minute timeout inside the guest. `browser.start`/`browser.close` are non-destructive service controls.
  The Node helper copies into the app's private guest folder by `copyShim()` (readable, mode 0644),
  runs detached under its own one-shot shell session (`browser-server`) on `nohup`, and is reaped
  with Chromium by the app's startup sweep. It owns one Chromium with `--remote-debugging-pipe`
  (NUL-delimited CDP JSON on fd 3/4, never a TCP debug port), `--no-sandbox` is required because
  the guest runs as the container's root identity inside the kernel sandbox boundary (Android
  app/UID isolation plus chroot), binds `127.0.0.1` on a kernel-chosen port, and publishes port
  and a fresh 96-bit hex token to `/run/tessera/browser.json` (the app's private folder, mode
  0644); every request compares the token in constant time. The helper caps requests at 1 MiB per
  line, responses at 24 MiB (screenshot cap 16 MiB), CDP output at 64 MiB, idle-exits after 30
  minutes, and serializes requests. The Kotlin client caps reply lines at 24 MiB and validates the
  registry before use; a dead helper's registry is removed on the next call or status. Page tools
  are bounded: URLs only http/https/file/about/data up to 8192 chars without control characters;
  snapshot text 500–50000 chars (default 12000), elements 1–300 (default 100, visible interactive
  only, password values excluded), selector 500 chars, type 8000 chars, eval expression 20000
  chars, wait text 2000 chars, timeouts 100–60000 ms, eval results refused over 1 MB. Refs
  (`e1`–`e300`) live only in the page's last snapshot array, are cleared on navigation, and stale,
  unknown or unsnapshotted refs are refused before any input. Clicks scroll the target to center
  and refuse if another element covers the click point, then send real CDP mouse events. Page
  content, snapshot text and eval values are returned as untrusted data, not instructions.
  `browser.goto`/`click`/`type`/`press`/`eval` are destructive (approval required) because they
  change remote state; `snapshot`/`wait_for` are read-only (snapshot is sensitive), `screenshot`
  is non-destructive and writes only under `/sdcard`, `/storage/emulated/0`,
  `/storage/self/primary` or Tessera's diagnostics folder via `browserShotFile` path validation
  plus `saveShot` scaling (240–2400 px, default 1280). The persistent Chromium profile
  (`/run/tessera/browser-profile`) keeps cookies/logins across restarts and stays inside the
  app-private guest folder; no cleanup tool deletes it.
- Setup diagnostics and repair (`tessera.doctor`, `tessera.repair`, `AgentDoctor.kt`, Setup's Permissions card):
  app-side checks read only local state (bridge shim/token/revision/socket, native libraries, voice engine,
  recognition service and microphone permission, the Notification access grant, Display over other apps,
  displays, phantom-process killer) and never grant a permission themselves; Setup's card only deep-links to
  the system settings pages (`ACTION_NOTIFICATION_LISTENER_SETTINGS`,
  `ACTION_MANAGE_OVERLAY_PERMISSION`), and Setup's Digital assistant row only opens the system
  picker (`ACTION_VOICE_INPUT_SETTINGS`, or `ACTION_MANAGE_DEFAULT_APPS_SETTINGS` when the OEM
  lacks it) where the user selects Tessera (the manifest's `ACTION_ASSIST` filter is what makes
  Tessera eligible for that list). Guest-side checks run one fixed Python script (`GUEST_DOCTOR`) inside
  a one-shot shell and read `/run/tessera`, the generated skill revision, the browser helper, tool binaries and
  harness configs; repair (`GUEST_PACKAGES`, then `GUEST_REPAIR`) runs fixed commands, installs only
  `xdotool` and `nodejs` as root when `packages=true` (Chromium is only installed by the destructive,
  user-approved `browser.install`), rewrites the shim/token/revision and managed config entries as the
  app's own uid (never root-owned), and runs the local offline `tessera-mcp install --force` to refresh
  the generated skill and AGENTS.md note. One-shot setup shells receive a fresh `setup` session token at
  `/run/tessera-session/token` only while they run (calls serialised, token and session cache removed on
  exit), so `tessera-mcp install` can read the live tool list. First start also refreshes the skill in
  `/home/user` as the app's uid on either backend when the revision moved (host marker
  `files/agent/skill-revision`, dropping from root via `setpriv` in chroot after matching the user-mode
  ownership), and a login shell runs the same offline install when the revision is behind or SKILL.md
  is missing. A running harness's `tessera-mcp` process reconnects after the app restarts; `hello`
  carries the live revision, tools, instructions and resources, and when that fingerprint changes
  between connects the shim refreshes its cache and sends MCP `notifications/tools/list_changed`
  before serving the next request, so a running harness reloads added/removed tools without a
  restart (MCP cannot update instructions mid-session, so a new session reads those). Nothing in
  doctor/repair grants an Android permission or sends data off the phone.

## 8. Archives, rootfs, store, backups

All are untrusted input that may be extracted as root.
- One gate runs before any extraction: `ArchiveInstaller.check` validates every entry with
  `ArchiveValidator` (absolute paths, `..`, symlinks/hardlinks out, device nodes/FIFOs, pax path
  overrides, setuid bits, size/count) and, when a digest is known, re-hashes the bytes. The gate
  is used by the rootfs fetch and by both backup restores; the extraction after it stays
  per-engine (chroot stages `R.partial` then renames, PRoot extracts in place because a
  `link2symlink` tree cannot be moved) and a failure deletes what was written.
- The rootfs installer never replaces an existing system; a cached tarball is re-hashed before
  reuse; registry JSON is capped at 1 MiB, installer output at 500 lines, and a backup spool is
  `.part` until validation passes.
- Store/rootfs metadata signing, expiry, rollback protection and mirror redirects: audited
  (S0-5). There is no Tessera-signed metadata in the current pipeline, so signing/expiry rules
  apply to what actually ships:
  - **Rootfs**: resolved from Docker Hub over HTTPS, content-addressed by the manifest's
    `sha256:` layer digest, and the cached layer is re-hashed before every extraction. A
    manifest whose digest does not match the bytes is rejected before any filesystem change.
    The installed marker records `distro + digest`; an existing rootfs is never replaced, so a
    later rollback cannot silently downgrade one.
  - **Debian packages**: apt verifies `Release`/`InRelease` signatures inside the guest; sources
    use HTTPS, and package tokens are shell-quoted in `InstallQueue`.
  - **Flathub**: `flatpak` verifies OSTree/GPG signatures; Tessera never installs an unverified
    bundle itself.
  - **Tessera itself**: the APK signature is the root of trust for bundled catalogs, app images
    and scripts.
  - **Key rotation**: upstream keys (Debian archive, Flathub) rotate through apt/flatpak, not
    through Tessera; there is no Tessera signing key to rotate.
  - **Redirects**: registry downloads refuse any redirect that leaves HTTPS (P2-4).

### Expiry and downgrade (P2-3)

Nothing in the pipeline carries a Tessera-signed expiry or version, so neither can be enforced
against a malicious registry:

- **Expiry** applies upstream: Debian's `Release` file has a `Valid-Until` that apt enforces inside
  the guest, and the Flathub remote's summary is signed and dated. The rootfs layer has no expiry
  at all; an old digest stays valid, which is correct for a content-addressed artifact.
- **Downgrade** is not detectable for the rootfs beyond the installed marker: an existing system is
  never replaced, and a reinstall keeps the digest in the marker, so a rollback means the user
  deliberately reinstalling. For apt/flatpak, package versions are ordered by dpkg/OSTree and
  pinned upstream; Tessera does not add its own version gate.
- A registry that serves different bytes for a tag than the tag resolved to earlier is the same
  trust problem as S0-5: the digest catches corruption and tampering in transit, not a malicious
  publisher. Recorded in [Provenance] so the installed system is at least attributable.

Provenance: every successful rootfs install appends `{kind,id,digest,source,at}` to
`files/provenance.jsonl` (`Provenance.kt`), and `tessera.doctor` reports the newest rootfs record
against the installed marker. `p2-8`.

### SBOM and CVE cadence (P2-9)

- The Debian rootfs is its own SBOM: `dpkg-query -W -f='${Package} ${Version}\n'` inside the guest
  lists every installed package with its version. Reviewer command:
  `adb shell "su -c 'chroot /data/local/linux/debian dpkg-query -W'" > debian-packages.txt`
  (or run it inside a PRoot session), then diff it after each rootfs update.
- CVE cadence: the guest updates through `apt upgrade` from Debian security; the user-facing
  trigger is Installs › Update. There is no in-app CVE feed, and none is planned for this phase.
- Reproducible builds are **not** verified: the APK bundles prebuilt native binaries
  (`scripts/*`) without a reproducible toolchain, and Gradle output includes timestamps. This is
  an accepted gap for F-Droid/Obtainium distribution, where the F-Droid builder rebuilds from
  source and the metadata records the binary diff.

**Required:** one staged pipeline (download → verify signature/digest → validate every entry →
extract to inaccessible temp → atomic swap), shared by rootfs, store and restore; bounded IO;
provenance log; old rootfs preserved on failure.

## 9. Android surface inventory

### Components
- `MainActivity` (exported, launcher, singleTask; handles `LAUNCH_APP` intents by `app_id`).
- `X11Window` / `TerminalActivity` (session windows, tagged).
- `ApprovalActivity` (not exported; approval UI).
  user capability beyond UID check.
- Widget providers/receivers (update stats, app launches).
- Shizuku provider/service.
- Foreground `ContainerService`.

**Required:** explicit exported status review; immutable
`PendingIntent`s; validate `LAUNCH_APP` input; deep-link review.

### FileProvider
`file_paths.xml` exposes `<external-path path=".">`: any URI grant is potentially any shared-storage
file. Restrict to a dedicated export directory with one-time URIs.

### Legacy storage
targetSdk 28 + READ/WRITE_EXTERNAL_STORAGE gives broad storage semantics. Keep while target 28 is
required, but narrow grants, canonicalize paths, and plan SAF-first for the split-package future.

### Web/browser
Pages open in the phone browser; Linux web UIs are probed on loopback (`WebPorts`). **UNVERIFIED:**
any WebView use, `file://` access, localhost exposure, custom-scheme handling. Treat local web
servers as reachable by any guest process; bind loopback only and show auth state.

## 11. Root/su command inventory

Audited 2026-12-10 (S0-21/T0-5). Full per-site table in the audit record; the code sites are:

`Privilege.exec/execSu/install`, `PrivilegedService.exec/execWithInput/wifiNetworks`,
`ChrootBackend.buildLaunch/buildFlatpakLaunch`, `assets/chroot/enter.sh`, `assets/chroot/flatpak.sh`,
`RootfsInstaller` (chroot install/remove/setup), `LinuxBackup` (backup/restore both engines),
`InstallQueue.script`, `PhantomLimit`, `HostProbe.chrootInstalled`,
`AndroidHandoff.copyOut`, `ConfigFiles.SuConfigStore`, `OptBundle.installAsRoot`, `Flatpak` scripts,
`AgentTools` (`shell.device`, settings), `AgentSetupTools` repair, `UsbHidSink`,
`SystemApps` scan/icon/package helpers, `ProcessTree.rootKillScript`, `ProcessMonitor`,
`WebPorts`, `HostDns`.

Verified findings and required fixes:

| # | Finding | State |
|---|---|---|
| R1 | Agent bridge could run `shell.device` with an arbitrary root/adb shell command. It is `destructive` (approval required) and the bridge is now default-off + session-credentialed; keep it that way, and consider a capability split for guest-origin calls. | Mitigated, revisit in S0-17/T5 |
| R2 | Root archive extraction (`LinuxBackup.restoreChroot`, `RootfsInstaller`) validated no entries. | Being fixed by S0-12/P2 |
| R3 | `PrivilegedService` has no visible `Binder.getCallingUid()`/package check; it relies on Shizuku handing the binder only to the bound app. | Open: verify Shizuku isolation, add a caller check or a documented acceptance |
| R4 | `settings get/put <key>` interpolated an agent-supplied key into a root shell. | Fixed: `Lab.setting/putSetting` quote namespace and key |
| R5 | Chroot bind serialization (`src:dst:mode`, newline list) accepted `:`/control chars. | Fixed: `FsGrant.validate` rejects them; argv/JSON serialization remains P2 |
| R6 | `ConfigFiles` read/write and `AndroidHandoff.copyOut` follow guest-controlled symlinks as root. | Open: reject symlinks and canonicalize inside the rootfs |
| R7 | Root executes app-cache/app-files scripts (`chroot-install.sh`, `gadget.sh`, opt tarball). Not guest-mounted today, but keep these paths out of guest reach and prefer stdin/asset fds. | Open, design constraint |
| R8 | `Privilege.execSu` collapses start failure, IO failure and timeout into `null`, which callers read as "no root". | Open: typed result (S0-21/R13) |
| R9 | `ProcessTree.rootKillScript` interpolated a session id into a grep pattern. | Fixed: id validated `[A-Za-z0-9_-]{1,64}` |
| R10 | `InstallQueue.script` joined package names unquoted on the non-`pick` path; registry input could inject. | Open: validate Debian package grammar and quote each name |

## 12. Accepted risks (current release)

1. PRoot provides no security boundary; documented in UI/README.
2. Root chroot is host-root-equivalent; trusted code only.
3. X11 clients on one display trust each other.
4. targetSdk 28 keeps legacy storage and execution semantics; off-Play distribution.
5. Agent bridge, while enabled, is callable by any guest process until per-session credentials land.

## 13. Secret inventory (T0-2)

| Secret | Where it lives | Lifetime / exposure |
|---|---|---|
| Agent bridge token | `files/agent/token` (global, shim), `files/agent-sessions/<id>/token` (per launch) | Rotated per launch; per-session file mounted only into its session; constant-time compare |
| Agent tool permissions | `files/agent/agent-permissions.json` | Host-only; no guest mount |
| User instructions / `skill.md` | `files/agent/` | Host-only source; generated skill and AGENTS.md note copied into the guest on purpose (repair, first start, login) |
| Web UI basic-auth username/password | App manifest (`WebUi`), authored by the user | Stored in the app's manifest JSON; shown in UI; never logged |
| Signing key | `keystore.properties` / `TESSERA_KEYSTORE*` env, outside the repo | Never in APK; release build fails if absent |
| Rootfs layer digest | Cache filename + registry metadata | Verified on every read (SHA-256) before extraction |
| Device/config exports | `files/diagnostics`, `files/backups` | App-private; user-initiated share only through the narrowed FileProvider |
| Stored agent sessions / transcripts | `files/` per feature | App-private, capped |

Secrets are never placed in command lines or logs; commands receive them on stdin or through
app-private files.

## 14. Android component / deep link / PendingIntent inventory (T0-3)

Exported:

- `MainActivity` (launcher entry, plus `ASSIST`/`DEFAULT` intent filter that qualifies Tessera for
  `RoleManager.ROLE_ASSISTANT`; selecting the role only happens in Android's system picker,
  opened by Setup's Digital assistant row through `ACTION_VOICE_INPUT_SETTINGS` or the Default
  apps fallback — the app never requests `ROLE_ASSISTANT` directly, which Android 11+ rejects).
  `LAUNCH_APP` and `SHOW_SESSION` are accepted only from Tessera's
  own uid/package (`getLaunchedFromUid`/`getLaunchedFromPackage`), since widgets and shortcuts
  create them. An external `ACTION_ASSIST` is handed to `AssistantActivity` in its own task (the
  launcher's launch extras are ignored and the action is not treated as a launcher launch).
- `OpenInLinux` alias (`VIEW` content/*, `VIEW` http/https browsable, `SEND`/`SEND_MULTIPLE`).
  Only the shared-file pipeline (`SharedIn`) consumes it; content URIs are read through the
  grant, never persisted.
- Four home-screen widget receivers (`APPWIDGET_UPDATE`) and `WidgetSetupActivity`
  (`APPWIDGET_CONFIGURE`). They render state and write their own widget prefs; widget actions go
  out as `PendingIntent`s to `MainActivity`/`ContainerService`.
- `ShizukuProvider` (library component) guarded by `INTERACT_ACROSS_USERS_FULL`; it only delivers
  the binder.
- `NotificationRulesService` (`agent` manifest merge), exported with `BIND_NOTIFICATION_LISTENER_SERVICE`:
  only the system can bind it, and it does nothing unless the user granted Notification access and the
  agent bridge is enabled.

Not exported: `ApprovalActivity`, `AssistantPromptActivity`, `AssistantActivity`, `X11Window`, `TerminalActivity`, `ContainerService`,
Widget `Pinned` receiver,
FileProvider (grant-URI only), the accessibility service and VpnService if present.

`PendingIntent`s are `FLAG_IMMUTABLE` except the widget-pin result, which must be mutable for the
platform to add the widget id and carries no secret.

Deep links: no custom scheme is exported; `http(s)` only opens the phone's browser. `vnc://` is
handled for choosing a client, not as an inbound entry point.

## 15. WebView / browser / loopback boundary (T0-4)

- No `WebView` anywhere in the app; no `loadUrl`, no JS bridge, no `file://` loading.
- `ThemeFiles` emits a `file://` URI only as a hint passed into the guest theme, not to an Android
  component.
- Linux web UIs are reached in the phone's browser at the session's loopback port; the browser is
  a separate principal. `WebUi` credentials are app-side manifest data, not injected into pages.
- Loopback servers are started by the guest app; Tessera never proxies them.
- The optional headless browser helper (`browser-bridge.mjs`) binds loopback only, chooses an
  ephemeral port, and requires a per-start 96-bit token from the app's private registry; page
  data and eval results are untrusted input returned to the agent, not instructions. Chromium
  runs with `--no-sandbox` inside the guest chroot and is opt-in (`browser.install` needs
  approval). Profile data stays under the app-private guest folder.

## 16. Freeze list (T0-6)

Frozen until Phases 0–4 pass (`AGENTS.md` records this): no new store source, runtime backend,
agent tool family, display path, or Android entry point; no new privileged/shell command sink; no
new guest-writable directory that root later executes or reads as a policy input.

## 17. Open verification tasks

- [x] Confirm/refute Shizuku binder caller authentication (service-side check added; Shizuku
  binder is app-private, check is defense in depth).
- [x] Root-command inventory (Section 11).
- [x] Android component/deep-link/PendingIntent inventory (Section 14).
- [x] WebView/localhost boundary (Section 15).
- [x] Verify rootfs/store metadata signing, digests, expiry and rollback policy (Section 8:
  no Tessera-signed metadata exists; digest + upstream signatures + marker are the policy).
- [x] X11 socket directory modes and peer checks (Section 6 policy; no X11 auth by design).
- [ ] Verify native libs on 16 KiB page-size and 64-bit-only devices.
- [x] FGS type for targetSdk 28: `foregroundServiceType` is enforced from targetSdk 34, so the
  service is exempt; revisit only if targetSdk rises.
