// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/**
 * The one terminal updater: check, install, repair, clean and update outside-apt tools, modeled
 * on the updater CachyOS ships. Setup and the side menu only open it; there is no second update
 * path in the app, so "update" always means the same complete pass.
 */
object LinuxUpdate {
    private const val PRELUDE =
        "export LC_ALL=C DEBIAN_FRONTEND=noninteractive APT_LISTCHANGES_FRONTEND=none\n"

    /** Printed after an update when a library or service still runs the old version. */
    private const val REBOOT_MARKER = "TESSERA_REBOOT_NEEDED"

    /**
     * What makes the downloads go away: apt's own cache and unused dependencies, plus the caches
     * the outside-apt tools keep. Only caches are touched; installed programs and user files stay.
     */
    private const val CLEANUP = """
        apt-get -y autoremove --purge || true
        apt-get -y autoclean || true
        apt-get -y clean || true
        rm -rf /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/* /tmp/tessera-* 2>/dev/null || true
        if command -v npm >/dev/null 2>&1; then npm cache clean --force >/dev/null 2>&1 || true; fi
        if command -v bun >/dev/null 2>&1; then bun pm cache rm >/dev/null 2>&1 || true; fi
        if command -v pip >/dev/null 2>&1; then pip cache purge >/dev/null 2>&1 || true; fi
        if command -v flatpak >/dev/null 2>&1; then flatpak uninstall --unused -y >/dev/null 2>&1 || true; fi
        if command -v journalctl >/dev/null 2>&1; then journalctl --vacuum-size=20M >/dev/null 2>&1 || true; fi
        echo "Free space after cleanup: $(df -h / | awk 'NR==2{print $4}')"
    """

    /**
     * apt leaves changed config files as .dpkg-old / .dpkg-dist instead of overwriting them.
     * Like CachyOS's pacnew step, list them for review; deleting one silently could lose settings.
     */
    private const val CONFIG_FILES = """
        pending=$(find /etc -type f \( -name '*.dpkg-old' -o -name '*.dpkg-dist' -o -name '*.dpkg-new' \) 2>/dev/null)
        if [ -n "${'$'}pending" ]; then
          echo "Config files the update left for review:"
          printf '%s\n' "${'$'}pending"
        fi
    """

    private const val REBOOT_CHECK = """
        if [ -e /run/reboot-required ] || [ -e /var/run/reboot-required ]; then
          echo $REBOOT_MARKER
          [ -s /run/reboot-required.pkgs ] && cat /run/reboot-required.pkgs
        fi
    """

    /**
     * Tools installed outside apt — agents from GitHub, npm/bun/pipx globals, Flatpak apps.
     * Each has its own updater; a missing one is skipped, and one that fails does not stop the rest.
     */
    private const val TOOLS_UPDATE = """
        if command -v opencode >/dev/null 2>&1; then echo "Updating opencode"; opencode upgrade || true; fi
        if command -v hermes >/dev/null 2>&1; then echo "Updating hermes"; hermes update || true; fi
        if command -v hermes-agent >/dev/null 2>&1; then echo "Updating hermes-agent"; hermes-agent update || true; fi
        if command -v npm >/dev/null 2>&1; then echo "Updating npm globals"; npm update -g --no-fund --no-audit || true; fi
        if command -v bun >/dev/null 2>&1; then echo "Updating bun globals"; bun update -g || bun update --global || true; fi
        if command -v pnpm >/dev/null 2>&1; then echo "Updating pnpm"; npm install -g pnpm@latest || true; fi
        if command -v pipx >/dev/null 2>&1; then echo "Updating pipx apps"; pipx upgrade-all || true; fi
        if command -v uv >/dev/null 2>&1; then echo "Updating uv"; uv self update || true; fi
        if command -v brew >/dev/null 2>&1; then echo "Updating Homebrew"; brew update && brew upgrade || true; fi
        if command -v rustup >/dev/null 2>&1; then echo "Updating Rust toolchains"; rustup update || true; fi
        if command -v cargo-install-update >/dev/null 2>&1; then echo "Updating cargo binaries"; cargo install-update -a || true; fi
        if command -v flatpak >/dev/null 2>&1; then echo "Updating Flatpak apps"; flatpak update -y || true; fi
    """

    /**
     * The numeric terminal menu the Setup screen opens, modeled on the one-line updaters Linux
     * distros ship: check, install, repair, clean, or all of it, without memorizing apt.
     */
    fun menuScript(): String = PRELUDE + """
        pause(){ printf '\nPress Enter to return to the menu…'; read -r _; }
        title(){ printf '\n\033[1m== %s ==\033[0m\n\n' "${'$'}*"; }
        confirm(){ printf '%s [y/N] ' "${'$'}1"; read -r answer; case "${'$'}answer" in y|Y) return 0;; *) return 1;; esac; }
        reboot_note(){
          $REBOOT_CHECK
          if [ -e /run/reboot-required ] || [ -e /var/run/reboot-required ]; then
            printf '\nRestart Linux (close its apps) before relying on the updated libraries.\n'
          fi
        }
        post_update(){
          $CLEANUP
          $CONFIG_FILES
          reboot_note
          if command -v needrestart >/dev/null 2>&1; then
            needrestart -b 2>/dev/null | sed -n 's/^NEEDRESTART-SVC:\(.*\)/Service still on the old library: \1/p'
          fi
        }
        upgradable(){ apt-get -s -o Dpkg::Options::=--force-confold upgrade | sed -n '/^Inst /s/^Inst \([^ ]*\).*/\1/p'; }
        check(){
          title 'Checking for updates'
          apt-get update || { pause; return; }
          list="${'$'}(upgradable)"
          if [ -n "${'$'}list" ]; then
            printf 'Packages that will be updated:\n\n%s\n' "${'$'}list"
          else
            printf 'Debian packages are up to date.\n'
          fi
          pause
        }
        install_updates(){
          title 'Installing updates'
          apt-get update || { pause; return; }
          list="${'$'}(upgradable)"
          if [ -n "${'$'}list" ]; then
            printf 'Packages that will be updated:\n\n%s\n\n' "${'$'}list"
            confirm 'Install these updates?' || { printf 'Nothing changed.\n'; pause; return; }
            dpkg --configure -a || true
            apt-get -f install -y || true
            apt-get -y -o Dpkg::Options::=--force-confold -o Dpkg::Options::=--force-confdef upgrade || { pause; return; }
          else
            printf 'Debian packages are up to date.\n\n'
          fi
          post_update
          pause
        }
        tool_updates(){
          title 'Updating tools installed outside apt'
          $TOOLS_UPDATE
          printf 'Done.\n'
          pause
        }
        full_upgrade(){
          title 'Full upgrade (apt may remove or replace packages)'
          apt-get update || { pause; return; }
          apt-get -s -o Dpkg::Options::=--force-confold full-upgrade | sed -n '/^Inst /s/^Inst \([^ ]*\).*/Will change: \1/p'
          confirm 'Run the full upgrade? apt may remove packages.' || { printf 'Nothing changed.\n'; pause; return; }
          dpkg --configure -a || true
          apt-get -f install -y || true
          apt-get -y -o Dpkg::Options::=--force-confold -o Dpkg::Options::=--force-confdef full-upgrade || { pause; return; }
          $TOOLS_UPDATE
          post_update
          pause
        }
        repair(){
          title 'Fixing broken packages'
          dpkg --configure -a || true
          apt-get update || { pause; return; }
          apt-get -y --fix-broken install || true
          post_update
          pause
        }
        clean(){
          title 'Cleaning downloads and caches'
          $CLEANUP
          $CONFIG_FILES
          pause
        }
        while :; do
          clear
          printf '\033[1mTessera Linux updater\033[0m\n\n'
          printf '  1) Check for updates\n'
          printf '  2) Install updates\n'
          printf '  3) Fix broken packages\n'
          printf '  4) Clean downloads and caches\n'
          printf '  5) Do everything (recommended)\n'
          printf '  6) Full upgrade (may remove packages)\n'
          printf '  7) Update tools (opencode, hermes, npm/bun/pipx, flatpak)\n'
          printf '  0) Exit\n\n'
          printf 'Choice [0-7]: '
          read -r choice
          case "${'$'}choice" in
            1) check;;
            2) install_updates;;
            3) repair;;
            4) clean;;
            5)
              install_updates
              repair
              clean
              ;;
            6) full_upgrade;;
            7) tool_updates;;
            0|"") break;;
            *) printf 'Unknown choice.\n'; sleep 1;;
          esac
        done
    """.trimIndent()
}
