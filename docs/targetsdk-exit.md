# Leaving targetSdk 28 (D4)

The app targets API 28 on purpose. This document records why, what breaks at 29+, and the
only exit paths that keep PRoot and chroot mode working. It is a design note, not a schedule.

## Why 28

- **`exec()` from the app's data directory.** From API 29 on, SELinux labels app data files
  `app_data_file`, and `execve()` on them is denied for the app's own domain. Both backends
  execute binaries under `filesDir`: `proot`, the loaders, the guest's `/bin/sh`, and every
  package the user installs. Bumping `targetSdk` without moving those files turns the app into
  a launcher that cannot start a container.
- **Legacy storage.** The app reads the user's Downloads/Documents to import backups and
  rootfs tarballs, and writes session logs there on request. Scoped storage removes that.
- **Bluetooth HID.** The code paths use the pre-31 `BLUETOOTH`/`BLUETOOTH_ADMIN` grants and
  `Adapter` APIs; targetSdk 31+ forces the runtime `BLUETOOTH_CONNECT` model.
- **Foreground services.** targetSdk 34 enforces `foregroundServiceType`; the container service
  has no honest type in the current manifest (see `threat-models.md` §17).

None of these is fatal, but together they are a rewrite of the execution model, not a flag.

## Option A — keep one APK, ship two targets (recommended)

Two product flavours from one source tree:

| Variant | targetSdk | Distributor | Container |
| --- | --- | --- | --- |
| `legacy` (today) | 28 | F-Droid/Obtainium, sideload | PRoot + chroot, full feature set |
| `modern` | 34+ | nobody yet | read-only viewer: connect to an existing session started by `legacy`, no `exec` of app-data binaries |

The modern variant exists to keep the code honest (permissions, FGS types, scoped storage) and
would only be published if Android ever refuses to install targetSdk 28 packages. F-Droid
already builds and signs what it publishes, so the legacy variant stays the real product.

## Option B — move execution out of app data

Copy `proot`, the loaders and the rootfs to a directory the app may execute from. On API 29+
that means one of:

- `/data/local/tmp` — world-writable, so every app on the phone can tamper with the guest.
  Only acceptable for a debug build.
- A `noexec`-free path owned by a helper app with a different SELinux domain — requires
  shipping and installing a second APK and a signed boundary between them.
- The Shizuku/root helper process executing on the app's behalf — the current `Privilege`
  backend, but for PRoot it would mean running the whole container as root, which the PRoot
  backend exists to avoid.

Option B is the only path that keeps the same single-APK product at a modern targetSdk, and
it trades the app's security model for it. The honest summary: PRoot in an Android app is a
targetSdk-28 feature until a platform-sanctioned exec location exists.

## Exit criteria for whichever option is chosen

1. `assembleRelease` and `assembleProfile` both build with the new target and the checks in
   `.github/workflows/build.yml` (`lintDebug`, unit tests, profile fallback) stay green.
2. The launch/stop smoke test from `T4-10` runs on API 34+ and on the oldest supported device.
3. `docs/threat-models.md` §9 and §17 are updated in the same change: component exports,
   FGS type, storage access and the exec location.
4. Release notes state which variant is which, and F-Droid metadata pins the legacy one until
   the modern one is genuinely usable.
5. No silent fallback: if the container cannot start on the modern variant, the UI says so
   and points at the legacy build instead of failing at first `exec`.
