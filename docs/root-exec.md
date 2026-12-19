# Root command construction

Every place Tessera hands a string to a shell with more privilege than itself, and how that
string stays a script instead of becoming one. Audited for S0-21.

## The one rule

A runtime value becomes part of a root script only through `shellQuote` (`container/Shell.kt`):
one value, one single-quoted word, apostrophe escaped. A name (environment variable, session id
used as a key) is validated by regex first, because quoting protects a value, not a name.

`files/shellQuote` and container helpers share one quoting rule with the same escaping
already use, so there is one implementation to reason about and one to test.

## Inventory

| Builder | How it runs | Interpolated values |
|---|---|---|
| `Privilege.exec` (`su` on stdin, or `-c`) | `su` | none: the caller's script |
| `Privilege` Shizuku path | `sh -c` via binder | none: the caller's script |
| `ChrootBackend.suLaunch` | `su -c` | `PATH`, session env (`envExports`: names checked, values quoted), script path |
| `RootfsInstaller.installChroot` | `su -c` | script path (quoted) |
| `RootfsInstaller` PRoot tools | argv (`ProcessBuilder(listOf(...))`) | none: argv |
| `RootfsInstaller.removeScript` | `su -c` | root path, quoted |
| `ChrootSetup.script` | `su -c` | rootfs, tarball, version, DNS: quoted |
| `OptBundle.installAsRoot` | `su -c` | directory, archive, rootfs, version: quoted; `rm -rf --` and `printf '%s\n'` |
| `LinuxBackup` backup/restore | `su -c` | root, archive: quoted |
| `SessionManager` stale-dir removal | `su -c` | directory (quoted) |
| `SessionManager` launch | argv launch spec | none: argv |
| `ProcessTree.killSessionAsRoot` | `su -c` | session id (regex-validated), signal (Int) |
| `ProcessMonitor.end` | `su -c` | signal, pid (Ints; pid must be positive) |
| `UsbHidSink` writer | `su -c` | device node (quoted) |
| `WebPorts` root scan | `su` on stdin | session id (quoted, regex-validated upstream) |
| `PhantomLimit` | `su -c` | constants only; `device_config`/`settings` by absolute path |
| `ConfigFiles`, `AndroidHandoff`, `Flatpak`, `AppImages`, `Privilege` | `su -c` | every path quoted; AppImage slug regex-validated |
| `SystemApps`, `StoreRegistry`, `ExecOverrides` | fixed read-only queries, argv | none |
| `PrivilegedService.exec` | binder, argv array | none |

## Not exploitable, with the reason

- Integer arguments (`kill -9 1234`) cannot carry shell syntax; the only risk is the target,
  which `pid > 0` closes (a zero or negative pid means a group or everything).
- Option injection: paths handed to `rm` are preceded by `--`, and options that take a path
  (`tar -C`, `tar -f`, `chmod 600`) receive a quoted absolute path, so a leading `-` cannot be
  read as an option.
- PATH: `su` comes from KernelSU, Magisk or the ROM and each sets its own `PATH`, so no script
  assumes a particular value. The chroot launcher exports `ANDROID_PATH` before its first bare
  command; callers pass scripts their actions build from quoted arguments.
- Heredocs: root scripts are fed on stdin; no dynamic heredoc delimiter is built from input.

## Tests

`ShellQuoteTest` (quoting properties, including an apostrophe, `$(...)`, newline, glob and a
leading dash) and `RootScriptTest` (exports quote values, refuse a name carrying syntax, and the
heredoc cannot be closed early).
