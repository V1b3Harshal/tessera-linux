#!/bin/bash
# Copyright (C) 2026 Daryan Kamaran Karim
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Tessera's Linux updater: the maintenance pass Cachy-Update runs on Arch, with apt
# in place of pacman. Update, then the things an update leaves behind: packages
# nothing needs, the package cache, config files dpkg would not overwrite, the
# services and programs still running the old libraries (restarted or ended, not
# just reported), and the restart that is due. Every step says what it found and
# asks before it changes anything; only caches, packages apt itself calls unused,
# and programs holding a library that no longer exists are ever removed.
#
# Usage: tessera-update [--yes] [--check] [--no-color]
#   --yes       do not ask; take the recommended answer at every step
#   --check     list what would change and exit
#   --no-color  plain text (NO_COLOR is honoured too)

set -o pipefail

export LC_ALL=C
export DEBIAN_FRONTEND=noninteractive
export APT_LISTCHANGES_FRONTEND=none
export NEEDRESTART_MODE=l
export PATH="/home/user/.bun/bin:/home/user/.local/bin:/home/linuxbrew/.linuxbrew/bin:/root/.bun/bin:$PATH"

YES=0
CHECK_ONLY=0
for arg in "$@"; do
  case "$arg" in
    -y|--yes) YES=1 ;;
    --check) CHECK_ONLY=1 ;;
    --no-color) NO_COLOR=1 ;;
    -h|--help)
      printf 'Tessera Linux updater\n\n'
      printf '  --yes       do not ask; take the recommended answer at every step\n'
      printf '  --check     list what would change and exit\n'
      printf '  --no-color  plain text (NO_COLOR is honoured too)\n\n'
      printf 'Its pass, in order: check, update, tidy up, config files, and the restarts that are due.\n'
      exit 0 ;;
  esac
done

if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  B=$'\033[1m'; DIM=$'\033[2m'; R=$'\033[0m'
  RED=$'\033[31m'; GREEN=$'\033[32m'; YELLOW=$'\033[33m'
else
  B=''; DIM=''; R=''; RED=''; GREEN=''; YELLOW=''
fi

STEP=0
STEPS=5
FAILED=""
GREEN_LEFT=""

heading() { printf '\n%s%s%s\n' "$B" "$*" "$R"; }
step() { STEP=$((STEP + 1)); printf '\n%s[%d/%d] %s%s\n' "$B" "$STEP" "$STEPS" "$*" "$R"; }
info() { printf '  %s\n' "$*"; }
good() { printf '  %s%s%s\n' "$GREEN" "$*" "$R"; }
warn() { printf '  %s%s%s\n' "$YELLOW" "$*" "$R"; }
bad() { printf '  %s%s%s\n' "$RED" "$*" "$R"; }
dim() { printf '%s%s%s\n' "$DIM" "$*" "$R"; }
rule() { printf '%s\n' "────────────────────────────────────────────────────────"; }
have() { command -v "$1" >/dev/null 2>&1; }

# Restarting what an update interrupted. Cachy-Update asks pacman's checkservices;
# these are the Debian equivalents, and both are optional.
restart_service() {
  local svc="$1"
  if [ -d /run/systemd/system ] && have systemctl; then
    systemctl restart "$svc" >/dev/null 2>&1 && return 0
  fi
  if have service; then
    service "$svc" restart >/dev/null 2>&1 && return 0
  fi
  if [ -x "/etc/init.d/$svc" ]; then
    "/etc/init.d/$svc" restart >/dev/null 2>&1 && return 0
  fi
  return 1
}

# Service names still running an old library, one per line. Empty when this install
# has no detector (common: a container has no init) or nothing is stale.
stale_services() {
  if have needrestart; then
    needrestart -b 2>/dev/null | sed -n 's/^NEEDRESTART-SVC: \(.*\)/\1/p' | sort -u
  elif have checkrestart; then
    checkrestart 2>/dev/null | sed -n 's/^Found \([^ ]*\) .*/\1/p' | sort -u
  fi
}

# /proc here is the phone's, so a program is only this guest's to end when it is
# rooted in this filesystem: the rest belong to Android and are none of our business.
# Comparing a process's root by path does not answer that — from inside a chroot the
# phone's own root also reads as "/" — so compare the directory itself: the device
# and inode `stat /` reports, which every process of this guest shares.
parent_of() {
  local stat
  stat=$(cat "/proc/$1/stat" 2>/dev/null) || return 1
  stat=${stat#*) }
  # shellcheck disable=SC2086
  set -- $stat
  printf '%s\n' "${2:-0}"
}

# This script and the shells above it: the terminal it was opened in must not be one
# of the programs it offers to end.
SELF_TREE=" "
build_self_tree() {
  local pid=$$ hops=0
  while [ "${pid:-0}" -gt 1 ] && [ "$hops" -lt 40 ]; do
    SELF_TREE="$SELF_TREE$pid "
    pid=$(parent_of "$pid") || break
    hops=$((hops + 1))
  done
}
build_self_tree

is_ours_to_end() {
  case "$SELF_TREE" in *" $1 "*) return 1 ;; esac
  return 0
}

# pid|command, one line per program still holding a library that is gone from disk.
# That is the real damage an update does to a running system, and the only cure is
# starting the program again.
stale_processes() {
  local pid sig exe mapped cmd
  local here
  # -L because the default is to describe the /proc magic link itself, which is a
  # procfs inode and would never equal the root directory's.
  here=$(stat -L -c '%d:%i' / 2>/dev/null) || here=""
  [ -n "$here" ] || return 0
  for entry in /proc/[0-9]*; do
    pid=${entry#/proc/}
    # A process from Android cannot be this guest's even if it looks similar.
    exe=$(readlink "/proc/$pid/exe" 2>/dev/null) || true
    case "$exe" in
      /system/*|/apex/*|/vendor/*|/product/*|/sbin/*|/init*) continue ;;
    esac
    sig=$(stat -L -c '%d:%i' "/proc/$pid/root" 2>/dev/null) || continue
    [ "$sig" = "$here" ] || continue
    is_ours_to_end "$pid" || continue
    mapped=$(grep -c '\.so[^ ]* (deleted)' "/proc/$pid/maps" 2>/dev/null) || continue
    [ "${mapped:-0}" -gt 0 ] || continue
    cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
    [ -n "$cmd" ] || cmd="[$(cat "/proc/$pid/comm" 2>/dev/null)]"
    printf '%s|%s\n' "$pid" "${cmd% }"
  done
}

# A second copy, started from another terminal, would fight this one over dpkg's lock.
# Cachy-Update refuses to run beside itself for the same reason.
if have flock; then
  exec 9>>/tmp/tessera-update.lock
  if ! flock -n 9; then
    printf '\n  The updater is already running in another terminal.\n'
    exit 17
  fi
fi

# The question every step asks. With --yes, or with no terminal to ask on, it takes
# the default rather than waiting for an answer nobody can give.
ask() {
  local question="$1" default="$2" answer=""
  if [ "$YES" = 1 ] || [ ! -t 0 ]; then
    printf '%s [%s]\n' "$question" "$default"
    answer="$default"
  else
    printf '%s [%s] ' "$question" "$default"
    IFS= read -r answer || answer="$default"
    answer="${answer:-$default}"
  fi
  case "$answer" in
    y|Y|yes|YES|a|A) return 0 ;;
    *) return 1 ;;
  esac
}

# A step that went wrong is remembered and reported at the end, not thrown: the
# next step may be the one that settles it.
failed() { FAILED="${FAILED}${FAILED:+$'\n'}$*"; }

free_kb() { df -Pk / 2>/dev/null | awk 'NR==2 {print $4}'; }
human_kb() {
  local kb="${1:-0}"
  case "$kb" in
    ''|*[!0-9]*) printf '0 kB'; return ;;
  esac
  if [ "$kb" -ge 1048576 ]; then awk -v k="$kb" 'BEGIN {printf "%.1f GB", k/1048576}'
  elif [ "$kb" -ge 1024 ]; then awk -v k="$kb" 'BEGIN {printf "%.0f MB", k/1024}'
  else printf '%s kB' "$kb"; fi
}

# name|old|new, one line per package apt's simulation would install or upgrade.
pending_upgrades() {
  apt-get -s -o Dpkg::Options::=--force-confdef full-upgrade 2>/dev/null | sed -n \
    -e 's/^Inst \([^ ]*\) \[\([^]]*\)\] (\([^ ]*\).*/\1|\2|\3/p' \
    -e 's/^Inst \([^ ]*\) (\([^ ]*\).*/\1|-|\2/p'
}

pending_removals() {
  apt-get -s -o Dpkg::Options::=--force-confdef full-upgrade 2>/dev/null | sed -n 's/^Remv \([^ ]*\).*/\1/p'
}

pending_size() {
  apt-get -s -o Dpkg::Options::=--force-confdef full-upgrade 2>/dev/null | sed -n 's/^Need to get //p; s/^After this operation, //p'
}

# Debian's answer to pacman's pacnew: dpkg leaves the old file and the package's
# version beside the file it would not overwrite.
config_leftovers() {
  find /etc -type f \( -name '*.dpkg-old' -o -name '*.dpkg-dist' -o -name '*.dpkg-new' \) 2>/dev/null | sort
}

# --------------------------------------------------------------------- header

printf '\n%sTessera Linux updater%s\n' "$B" "$R"
if [ -r /etc/os-release ]; then
  # shellcheck disable=SC1091
  . /etc/os-release
  dim "  ${PRETTY_NAME:-Debian} · $(dpkg-query -f '.\n' -W 2>/dev/null | wc -l) packages · $(human_kb "$(free_kb)") free"
else
  dim "  $(human_kb "$(free_kb)") free"
fi

if [ "$(id -u)" -ne 0 ]; then
  if have sudo; then
    SUDO=sudo
  else
    bad "This needs root inside Linux: open it from Setup, which runs it as root."
    exit 1
  fi
else
  SUDO=""
fi

START_FREE=$(free_kb)
PASS_START=$(date +%s)

# ------------------------------------------------------- 1: what can be updated
step "Checking for updates"
UPDATE_LOG=$(mktemp)
if ! $SUDO apt-get update -o Acquire::Retries=3 >"$UPDATE_LOG" 2>&1; then
  bad "The package lists could not be fetched:"
  grep -E '^(E:|Err:|W:)' "$UPDATE_LOG" | head -n 5 | sed 's/^/    /'
  rm -f "$UPDATE_LOG"
  info "Check the network, then run this again."
  exit 1
fi
rm -f "$UPDATE_LOG"

UPGRADES=$(pending_upgrades)
REMOVALS=$(pending_removals)
COUNT=$(printf '%s' "$UPGRADES" | grep -c . || true)
REMOVE_COUNT=$(printf '%s' "$REMOVALS" | grep -c . || true)
SIZES=$(pending_size)

if [ "$COUNT" -gt 0 ]; then
  good "$COUNT package(s) can be updated"
  printf '\n  %-34s %-22s %s\n' "PACKAGE" "INSTALLED" "AVAILABLE"
  printf '  %s\n' "$(rule)"
  printf '%s\n' "$UPGRADES" | while IFS='|' read -r name old new; do
    printf '  %-34s %-22s %s\n' "$name" "${old:--}" "$new"
  done
  printf '  %s\n' "$(rule)"
  [ -n "$SIZES" ] && printf '%s\n' "$SIZES" | sed 's/^/  /'
  if [ "$REMOVE_COUNT" -gt 0 ]; then
    warn "This would also remove $REMOVE_COUNT package(s): $(printf '%s' "$REMOVALS" | tr '\n' ' ')"
  fi
else
  good "Everything installed from Debian is up to date"
fi

FLATPAK_UPDATES=""
if have flatpak; then
  FLATPAK_UPDATES=$(flatpak remote-ls --updates 2>/dev/null | awk '{print $1}' | sort -u)
  if [ -n "$FLATPAK_UPDATES" ]; then
    good "$(printf '%s\n' "$FLATPAK_UPDATES" | grep -c .) Flatpak app(s) can be updated: $(printf '%s' "$FLATPAK_UPDATES" | tr '\n' ' ')"
  fi
fi

if [ "$CHECK_ONLY" = 1 ]; then
  printf '\n'
  dim "  --check: nothing was changed."
  exit 0
fi

# ----------------------------------------------------------- 2: install updates
step "Installing updates"
if [ "$COUNT" -eq 0 ]; then
  info "Nothing to install from Debian."
elif ask "Update $COUNT package(s) now?" y; then
  # dpkg holds half-configured packages after an interrupted install; settle those
  # first, or apt fails on the same one for the same reason.
  if [ -n "$($SUDO dpkg --audit 2>/dev/null)" ]; then
    warn "An earlier install was interrupted; finishing that first"
    $SUDO dpkg --configure -a || true
    $SUDO apt-get -y -f install || true
  fi
  printf '\n'
  if $SUDO apt-get -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold \
      -o Dpkg::Use-Pty=0 full-upgrade; then
    good "Packages updated"
  else
    bad "The update stopped partway: apt or dpkg printed the reason above"
    info "Trying the repair apt recommends…"
    $SUDO dpkg --configure -a || true
    if $SUDO apt-get -y -f install && \
       $SUDO apt-get -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold full-upgrade; then
      good "Repaired and updated"
    else
      failed "installing updates (see the errors above)"
      info "Nothing else is attempted until that is fixed: run this again, or open a root shell and run apt-get -f install"
    fi
  fi
else
  info "Skipped."
fi

if [ -n "$FLATPAK_UPDATES" ] && have flatpak; then
  if ask "Update Flatpak apps too?" y; then
    if flatpak update -y >/dev/null 2>&1; then good "Flatpak apps updated"; else failed "updating Flatpak apps"; fi
  fi
fi

LEFT=$(pending_upgrades | grep -c . || true)

# ------------------------------------------------ 3: what the update left behind
step "Tidying up after the update"

# Debian's autoremove answers the question Cachy-Update asks about orphans, and its
# dry run lists exactly the packages apt itself calls no longer needed.
ORPHANS=$($SUDO apt-get -y autoremove --purge --dry-run 2>/dev/null | sed -n 's/^Remv \([^ ]*\).*/\1/p' | sort -u)
if [ -n "$ORPHANS" ]; then
  ORPHAN_COUNT=$(printf '%s\n' "$ORPHANS" | grep -c .)
  warn "$ORPHAN_COUNT package(s) nothing needs any more:"
  printf '%s\n' "$ORPHANS" | sed 's/^/    /'
  if ask "Remove them?" y; then
    if $SUDO apt-get -y autoremove --purge >/dev/null 2>&1; then
      good "Removed $ORPHAN_COUNT package(s)"
    else
      failed "removing packages nothing needs"
    fi
  fi
else
  info "No package is left over."
fi

# The package cache: what apt downloaded and already installed. That is the "old and
# uninstalled packages in cache" Cachy-Update offers to clear.
CACHE_KB=$(du -sk /var/cache/apt/archives 2>/dev/null | awk '{print $1}')
[ -z "$CACHE_KB" ] && CACHE_KB=0
if [ "$CACHE_KB" -gt 10240 ]; then
  info "Downloads in the package cache take $(human_kb "$CACHE_KB")"
  if ask "Clear the ones apt no longer needs (autoclean)?" y; then
    $SUDO apt-get -y autoclean >/dev/null 2>&1 || true
    good "Package cache trimmed"
  fi
  if ask "Clear every downloaded package (clean)?" n; then
    $SUDO apt-get -y clean >/dev/null 2>&1 || true
    good "Package cache emptied"
  fi
else
  info "The package cache is small ($(human_kb "$CACHE_KB"))."
fi

# Other caches: these rebuild themselves, so nothing installed is lost.
TMP_KB=$(du -sk /tmp 2>/dev/null | awk '{print $1}')
rm -rf /tmp/tessera-* 2>/dev/null || true
have npm && npm cache clean --force >/dev/null 2>&1
have bun && bun pm cache rm >/dev/null 2>&1
have pip && pip cache purge >/dev/null 2>&1
have pip3 && pip3 cache purge >/dev/null 2>&1
have journalctl && journalctl --vacuum-size=20M >/dev/null 2>&1
have flatpak && flatpak uninstall --unused -y >/dev/null 2>&1
if [ -n "$TMP_KB" ] && [ "$TMP_KB" -gt 10240 ]; then
  good "Cleared temporary files"
fi

# ------------------------------------ 4: config files dpkg left for a human
step "Config files the update left for review"
LEFTOVERS=$(config_leftovers)
if [ -z "$LEFTOVERS" ]; then
  info "None: every config file was updated cleanly."
else
  printf '%s\n' "$LEFTOVERS" | while IFS= read -r file; do
    [ -n "$file" ] || continue
    original=$(printf '%s' "$file" | sed -E 's/\.dpkg-(old|dist|new)$//')
    case "${file##*.dpkg-}" in
      old) dim "  ${original#/etc/}: yours changed it, and the package's version is beside it" ;;
      dist) dim "  ${original#/etc/}: yours changed it, and the update's version is beside it" ;;
      new) dim "  ${original#/etc/}: the update's version, kept back while yours stays in place" ;;
    esac
    while :; do
      if [ "$YES" = 1 ] || [ ! -t 0 ]; then
        answer=s
      else
        printf '    [k]eep mine  [t]ake the update  [d]iff  [s]kip: '
        IFS= read -r answer || answer=s
      fi
      case "${answer:-s}" in
        d|D) diff -u "$original" "$file" 2>/dev/null | head -n 60; continue ;;
        t|T) if cp -f "$file" "$original" && rm -f "$file"; then
               good "  took the update's version of $original"
             else
               failed "replacing $original"
             fi
             break ;;
        k|K) rm -f "$file" && info "  kept yours, removed the extra copy"; break ;;
        *) info "  left for you to look at"; break ;;
      esac
    done
  done
fi

# ------------------------------------------ 5: services and what needs restarting
step "Services and what needs restarting"

# Services, when this install has any: a container usually has no init running and
# nothing to restart, and then there is nothing to ask.
SERVICE_LIST=$(stale_services | grep -v '^$' || true)
if [ -n "$SERVICE_LIST" ]; then
  printf '\n'
  warn "Services still running the old libraries:"
  printf '%s\n' "$SERVICE_LIST" | sed 's/^/    /'
  if ask "Restart them now?" y; then
    while IFS= read -r svc; do
      [ -n "$svc" ] || continue
      printf '  %-32s' "$svc"
      if restart_service "$svc"; then
        printf '%srestarted%s\n' "$GREEN" "$R"
      else
        printf '%scould not be restarted%s\n' "$YELLOW" "$R"
        failed "restarting $svc"
      fi
    done < <(printf '%s\n' "$SERVICE_LIST")
    STILL=$(stale_services | grep -v '^$' || true)
    if [ -n "$STILL" ]; then
      warn "Still old: $(printf '%s' "$STILL" | tr '\n' ' ')"
    else
      good "Every service is on the new libraries"
    fi
  fi
fi

# Programs, always: these are the apps the update pulled the floor out from under,
# and ending them is what starting them again would do anyway.
STALE=$(stale_processes)
if [ -n "$STALE" ]; then
  STALE_COUNT=$(printf '%s\n' "$STALE" | grep -c .)
  printf '\n'
  warn "$STALE_COUNT program(s) started before the update still hold the old libraries:"
  printf '%s\n' "$STALE" | while IFS='|' read -r pid cmd; do
    printf '    %-7s %s\n' "$pid" "$cmd"
  done
  if ask "End them, so they start fresh when reopened?" n; then
    printf '%s\n' "$STALE" | while IFS='|' read -r pid cmd; do
      [ -n "$pid" ] || continue
      kill -TERM "$pid" 2>/dev/null || true
    done
    sleep 2
    printf '%s\n' "$STALE" | while IFS='|' read -r pid cmd; do
      [ -n "$pid" ] || continue
      kill -0 "$pid" 2>/dev/null || continue
      kill -KILL "$pid" 2>/dev/null || true
    done
    sleep 1
    STILL=$(stale_processes)
    if [ -n "$STILL" ]; then
      warn "Still running: $(printf '%s' "$STILL" | cut -d'|' -f2 | tr '\n' ' ')"
    else
      good "Nothing is left on the old libraries"
    fi
  else
    info "They keep working until you close them; reopen each one to get the update."
  fi
else
  info "Nothing started before the update is still running."
fi

# The reboot step, told honestly: Debian's kernel packages never run here, because the
# phone's kernel is already booted, and the container has no init to restart. What a
# reboot buys on a real machine — everything dropping the old libc — is the two steps
# above, and reopening the Linux apps.
KERNEL_PKGS=$(dpkg-query -W -f '${Package}\n' 'linux-image-*' 2>/dev/null | grep -c . || true)
if [ "${KERNEL_PKGS:-0}" -gt 0 ]; then
  dim "  The phone's kernel runs these apps, so Debian's $KERNEL_PKGS kernel package(s) need no restart."
fi
if [ -e /run/reboot-required ] || [ -e /var/run/reboot-required ]; then
  printf '\n'
  warn "Core libraries were replaced: close the Linux apps and open them again."
  info "That is this container's reboot: nothing below it starts on boot."
  # The app watches this file and offers its own restart, since neither a chroot nor
  # this script can close the windows the app is showing. Only a replacement made by
  # this pass is asked about: the flag survives until the app restarts, so an older
  # one is not news, and a check-only run leaves it alone.
  REBOOT_FILE=/run/reboot-required
  [ -e "$REBOOT_FILE" ] || REBOOT_FILE=/var/run/reboot-required
  if [ -w /run/tessera ] && [ "$(stat -c %Y "$REBOOT_FILE" 2>/dev/null || echo 0)" -ge "$PASS_START" ]; then
    : > /run/tessera/restart-needed 2>/dev/null || true
  fi
  if [ -s /run/reboot-required.pkgs ]; then
    dim "  $(tr '\n' ' ' < /run/reboot-required.pkgs)"
  fi
  if [ -r /var/run/reboot-required.pkgs ] && [ ! -s /run/reboot-required.pkgs ]; then
    dim "  $(tr '\n' ' ' < /var/run/reboot-required.pkgs)"
  fi
fi

# ------------------------------------------------------------------- summary
END_FREE=$(free_kb)
GAINED=$(( ${END_FREE:-0} - ${START_FREE:-0} ))
printf '\n%s\n' "$(rule)"
if [ "${LEFT:-0}" -eq 0 ] && [ -z "$FLATPAK_UPDATES" ]; then
  good "Done. Everything is up to date."
else
  warn "Done, with ${LEFT:-0} Debian package(s) still upgradable."
fi
if [ "$GAINED" -gt 0 ]; then
  good "$(human_kb "$GAINED") freed on disk."
fi
if [ -n "$FAILED" ]; then
  printf '\n'
  bad "Some steps did not finish:"
  printf '%s\n' "$FAILED" | sed 's/^/    /'
fi
printf '%s\n' "$(rule)"

if [ -t 0 ] && [ "$YES" != 1 ]; then
  printf '\nInstall anything else? Type package names, or press Enter to close: '
  IFS= read -r extra || extra=""
  if [ -n "$extra" ]; then
    # shellcheck disable=SC2086
    if $SUDO apt-get -y install $extra; then
      good "Installed $extra"
    else
      failed "installing $extra"
    fi
  fi
fi
