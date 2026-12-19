#!/usr/bin/env python3
"""Build core/src/main/resources/companions.json from the upstream companion apps.

The MCP tools read the generated catalogue at runtime, so a new Shizuku-Next Lab switch,
Labs screen, intent action or aShellYou deeplink appears to an agent after this script runs.
Re-run it whenever an upstream repository changes:

    scripts/companions/sync.py --shizuku /path/to/Shizuku-Next --ashell /path/to/aShellYou

or let it clone/fetch the current default branch into a temporary directory:

    scripts/companions/sync.py --fetch

--check compares the generated JSON with the checked-in file and exits non-zero when stale.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "core/src/main/resources/companions.json"

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
SHIZUKU_REPO = "https://github.com/rushiranpise/Shizuku-Next"
ASHELL_REPO = "https://github.com/DP-Hridayan/aShellYou"
AVNC_REPO = "https://github.com/gujjwal00/avnc"


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def git_meta(repo: Path) -> tuple[str | None, str | None, str | None]:
    if not (repo / ".git").exists():
        return None, None, None
    try:
        commit = subprocess.check_output(
            ["git", "-C", str(repo), "rev-parse", "HEAD"], text=True
        ).strip()
        date = subprocess.check_output(
            ["git", "-C", str(repo), "log", "-1", "--format=%cs"], text=True
        ).strip()
        url = subprocess.check_output(
            ["git", "-C", str(repo), "remote", "get-url", "origin"], text=True
        ).strip()
        url = re.sub(r"^git@github\.com:", "https://github.com/", url)
        url = re.sub(r"\.git$", "", url)
        return commit, date, url
    except (OSError, subprocess.CalledProcessError):
        return None, None, None


def strings_of(root: Path) -> dict[str, str]:
    """English string resources from the first values/strings.xml under the tree."""
    candidates = sorted(root.glob("**/src/main/res/values/strings.xml"))
    candidates += sorted(root.glob("**/resources/src/main/res/values/strings.xml"))
    for path in candidates:
        try:
            tree = ET.parse(path)
        except ET.ParseError:
            continue
        values: dict[str, str] = {}
        for node in tree.getroot().findall("string"):
            name = node.attrib.get("name")
            if name:
                values[name] = "".join(node.itertext()).strip()
        if values:
            return values
    return {}


def title_case(identifier: str) -> str:
    words = identifier.replace("_", " ").lower().split()
    if not words:
        return identifier
    return " ".join(w[:1].upper() + w[1:] for w in words)


def xml_manifest(repo: Path, relative: str) -> ET.Element:
    return ET.parse(repo / relative).getroot()


def resolve_component(namespace: str, name: str) -> str:
    if name.startswith("."):
        return namespace + name
    if "." not in name:
        return namespace + "." + name
    return name


def parse_shizuku(repo: Path) -> dict:
    build = read(repo / "manager/build.gradle")
    namespace = re.search(r'namespace\s*=\s*"([^"]+)"', build).group(1)
    package = re.search(r'applicationId\s*=\s*"([^"]+)"', build).group(1)
    root_build = read(repo / "build.gradle")
    base_version = re.search(r'baseVersionName\s*=\s*"([^"]+)"', root_build)
    version = None
    if base_version:
        version = base_version.group(1) + "-next"
    strings = strings_of(repo)

    manifest = xml_manifest(repo, "manager/src/main/AndroidManifest.xml")
    application = manifest.find("application")
    receivers = []
    providers = []
    for node in application.findall("receiver"):
        name = node.attrib.get(ANDROID_NS + "name") or ""
        exported = node.attrib.get(ANDROID_NS + "exported") == "true"
        actions = []
        for intent in node.findall("intent-filter"):
            for action in intent.findall("action"):
                action_name = action.attrib.get(ANDROID_NS + "name") or ""
                if action_name:
                    actions.append(action_name.replace("${applicationId}", package))
        receivers.append(
            {
                "component": resolve_component(namespace, name),
                "exported": exported,
                "actions": actions,
            }
        )
    for node in application.findall("provider"):
        name = node.attrib.get(ANDROID_NS + "name") or ""
        authority = (node.attrib.get(ANDROID_NS + "authorities") or "").replace(
            "${applicationId}", package
        )
        providers.append(
            {
                "component": resolve_component(namespace, name),
                "authorities": authority,
                "exported": node.attrib.get(ANDROID_NS + "exported") == "true",
            }
        )

    # Actions map, read from the exported receivers so renamed forks keep working.
    def action_ending(suffix: str) -> str | None:
        for receiver in receivers:
            if not receiver["exported"]:
                continue
            for action in receiver["actions"]:
                if action.endswith(suffix):
                    return action
        return None

    actions = {
        "start": action_ending(".START"),
        "stop": action_ending(".STOP"),
        "watchdogOn": action_ending(".WATCHDOG_ON"),
        "watchdogOff": action_ending(".WATCHDOG_OFF"),
        "watchdogToggle": action_ending(".WATCHDOG_TOGGLE"),
        "watchdogStatus": action_ending(".WATCHDOG_STATUS"),
        "shizukuChanged": f"{package}.SHIZUKU_CHANGED",
    }
    lab_action = re.search(
        r'const val ACTION_CHANGED\s*=\s*"([^"]+)"',
        read(repo / "manager/src/main/java/moe/shizuku/manager/manage/LabSwitch.kt"),
    )
    if lab_action:
        actions["labsChanged"] = lab_action.group(1)

    app_const = read(repo / "manager/src/main/java/moe/shizuku/manager/AppConstants.java")
    extras = dict(re.findall(r'EXTRA_(\w+)\s*=\s*"([^"]+)"', app_const))
    main_activity_src = read(repo / "manager/src/main/java/moe/shizuku/manager/MainActivity.kt")
    launch_screens = [{"id": "home", "label": "Home", "kind": "activity"}]
    for constant, value in extras.items():
        if re.search(rf"getBooleanExtra\(AppConstants\.EXTRA_{constant}\b", main_activity_src):
            screen_id = value.removeprefix("show_").removeprefix("open_").removesuffix("_dialog")
            launch_screens.append(
                {
                    "id": screen_id,
                    "label": title_case(screen_id),
                    "kind": "extra",
                    "extra": value,
                    "type": "boolean",
                }
            )

    # Labs detail screens: enum entries, then labels from LabsScreen's entries and strings.xml.
    app_src = read(repo / "manager/src/main/java/moe/shizuku/manager/ui/ShizukuApp.kt")
    detail_block = re.search(r"enum class Detail\b(.*?);", app_src, re.S)
    detail_entries: list[tuple[str, str | None, str | None]] = []
    if detail_block:
        for line in detail_block.group(1).splitlines():
            stripped = line.strip()
            if stripped.startswith("//") or not stripped:
                continue
            match = re.match(r"([A-Z][A-Z0-9_]*)\s*(?:\(([^)]*)\))?\s*,?\s*$", stripped)
            if not match:
                continue
            entry_id, args = match.group(1), match.group(2) or ""
            feature = re.search(r"AppToggleFeature\.([A-Z0-9_]+)", args)
            back = re.search(r"(?:AppToggleFeature\.[A-Z0-9_]+\s*,\s*|\A\s*)([A-Z][A-Z0-9_]*)\s*$", args)
            detail_entries.append(
                (
                    entry_id,
                    feature.group(1) if feature else None,
                    back.group(1) if back and not feature else None,
                )
            )

    feature_labels: dict[str, str] = {}
    toggle_src = read(
        repo / "manager/src/main/java/moe/shizuku/manager/ui/screen/LabsToggleScreen.kt"
    )
    toggle_block = re.search(r"enum class AppToggleFeature\b(.*?);", toggle_src, re.S)
    if toggle_block:
        for match in re.finditer(
            r"([A-Z][A-Z0-9_]*)\(\s*R\.string\.(\w+)", toggle_block.group(1), re.S
        ):
            feature_labels[match.group(1)] = strings.get(match.group(2), title_case(match.group(1)))

    labs_src = read(repo / "manager/src/main/java/moe/shizuku/manager/ui/screen/LabsScreen.kt")
    detail_labels: dict[str, str] = {}
    for match in re.finditer(
        r"LabEntry\(\s*R\.string\.(\w+)[^)]*?Detail\.([A-Z][A-Z0-9_]+)", labs_src, re.S
    ):
        detail_labels[match.group(2)] = strings.get(match.group(1), title_case(match.group(2)))
    for match in re.finditer(
        r"AppToggleFeature\.([A-Z][A-Z0-9_]+)\.titleRes[^;]*?Detail\.([A-Z][A-Z0-9_]+)",
        labs_src,
        re.S,
    ):
        detail_labels[match.group(2)] = feature_labels.get(
            match.group(1), title_case(match.group(2))
        )

    screens = []
    for entry_id, feature, back_to in detail_entries:
        label = detail_labels.get(entry_id)
        if not label and feature:
            label = feature_labels.get(feature)
        if not label:
            for key in (
                f"tab_{entry_id.lower()}",
                f"lab_switch_{entry_id.lower()}",
                f"hiding_signal_{entry_id.lower().removeprefix('hide_')}",
            ):
                if key in strings:
                    label = strings[key]
                    break
        screens.append(
            {
                "id": entry_id,
                "label": label or title_case(entry_id),
                "feature": feature,
                "backTo": back_to,
            }
        )

    # Lab switches.
    switch_src = read(repo / "manager/src/main/java/moe/shizuku/manager/manage/LabSwitch.kt")
    switch_block = re.search(r"enum class LabSwitch\b(.*?)private var redactedWrite", switch_src, re.S)
    switches = []
    if switch_block:
        pattern = re.compile(
            r"([A-Z][A-Z0-9_]*)\(\s*R\.string\.(\w+)\s*,\s*Icons\.[A-Za-z0-9_.]+"
            r"(?:\s*,\s*\"([^\"]+)\")?\s*\)",
            re.S,
        )
        for match in pattern.finditer(switch_block.group(1)):
            switch_id, label_res, setting_key = match.group(1), match.group(2), match.group(3)
            if switch_id == "SERVICE":
                control, how = "start-stop", "shizuku.start / shizuku.stop"
            elif switch_id == "WATCHDOG":
                control, how = "watchdog", "shizuku.watchdog"
            elif switch_id == "FIREWALL":
                control, how = "firewall", f"shizuku.switch id={switch_id}"
            elif setting_key:
                control, how = "setting", f"shizuku.switch id={switch_id}"
            else:
                control, how = "ui", "Shizuku-Next app UI (shizuku.open)"
            switches.append(
                {
                    "id": switch_id,
                    "label": strings.get(label_res, title_case(switch_id)),
                    "settingKey": setting_key,
                    "settingNamespace": "global" if setting_key else None,
                    "control": control,
                    "how": how,
                }
            )

    tabs = []
    tab_block = re.search(r"private val tabs = listOf\((.*?)\)", app_src, re.S)
    if tab_block:
        for res in re.findall(r"R\.string\.(\w+)", tab_block.group(1)):
            tab_id = res.removeprefix("tab_")
            tabs.append({"id": tab_id, "label": strings.get(res, title_case(tab_id))})

    commit, date, origin = git_meta(repo)
    return {
        "id": "shizuku-next",
        "name": strings.get("app_name", "Shizuku-Next"),
        "package": package,
        "namespace": namespace,
        "store": "https://github.com/rushiranpise/Shizuku-Next/releases/latest",
        "upstream": {
            "repo": origin or SHIZUKU_REPO,
            "commit": commit,
            "date": date,
            "version": version,
        },
        "tabs": tabs,
        "screens": screens,
        "switches": switches,
        "launchScreens": launch_screens,
        "extras": extras,
        "actions": actions,
        "receivers": receivers,
        "providers": providers,
    }


def parse_ashell(repo: Path) -> dict:
    build = read(repo / "app/build.gradle.kts")
    namespace = re.search(r'namespace\s*=\s*"([^"]+)"', build).group(1)
    package = re.search(r'applicationId\s*=\s*"([^"]+)"', build).group(1)
    version_name = re.search(r'versionName\s*=\s*"([^"]+)"', build)
    version_code = re.search(r"versionCode\s*=\s*(\d+)", build)
    strings = strings_of(repo)

    manifest = xml_manifest(repo, "app/src/main/AndroidManifest.xml")
    application = manifest.find("application")
    main_component = None
    links = []
    providers = []
    permissions = []
    for node in manifest.findall("uses-permission"):
        name = node.attrib.get(ANDROID_NS + "name")
        if name:
            permissions.append(name)
    for node in application.findall("activity"):
        name = node.attrib.get(ANDROID_NS + "name") or ""
        for intent in node.findall("intent-filter"):
            actions = {
                action.attrib.get(ANDROID_NS + "name")
                for action in intent.findall("action")
            }
            categories = {
                category.attrib.get(ANDROID_NS + "name")
                for category in intent.findall("category")
            }
            if (
                "android.intent.action.MAIN" in actions
                and "android.intent.category.LAUNCHER" in categories
            ):
                main_component = resolve_component(namespace, name)
            for data in intent.findall("data"):
                scheme = data.attrib.get(ANDROID_NS + "scheme")
                host = data.attrib.get(ANDROID_NS + "host")
                path = data.attrib.get(ANDROID_NS + "pathPrefix")
                if scheme in ("http", "https", "ashellyou") and host:
                    link = f"{scheme}://{host}"
                    if path:
                        link += path
                    if link not in links:
                        links.append(link)
    for node in application.findall("provider"):
        name = node.attrib.get(ANDROID_NS + "name") or ""
        authority = (node.attrib.get(ANDROID_NS + "authorities") or "").replace(
            "${applicationId}", package
        )
        if authority:
            providers.append(
                {"component": resolve_component(namespace, name), "authorities": authority}
            )

    deeplink_path = next(repo.glob("**/AppDeeplinkHolder.kt"))
    deeplink_src = read(deeplink_path)
    constants = dict(
        re.findall(
            r'const val (ACTION_\w+)\s*=\s*"([^"]+)"', deeplink_src
        )
    )
    main_src = read(repo / "app/src/main/java/in/hridayan/ashell/activities/MainActivity.kt")
    destination_actions: dict[str, str] = {}
    for match in re.finditer(
        r"(ACTION_\w+)\s*->\s*\{\s*AppDeeplinkHolder\.navigateTo\(DeeplinkDestination\.(\w+)\)",
        main_src,
        re.S,
    ):
        destination_actions[match.group(2)] = constants.get(match.group(1), match.group(1))

    labels = {
        "LOGCAT": strings.get("logcat", "Logcat"),
        "AI_CHAT": "AI chat",
        "PORTS": strings.get("title_port_forwarding", "Port forwarding"),
    }
    screens = [
        {
            "id": "shell",
            "label": "Local shell",
            "kind": "main",
            "action": None,
        }
    ]
    for destination, action in destination_actions.items():
        screens.append(
            {
                "id": destination.lower().replace("_chat", "").replace("_", "-"),
                "label": labels.get(destination, title_case(destination)),
                "kind": "action",
                "action": action,
            }
        )

    shortcuts = []
    shortcuts_path = repo / "app/src/main/res/xml/shortcuts.xml"
    if shortcuts_path.exists():
        root = ET.parse(shortcuts_path).getroot()
        for shortcut in root.findall("shortcut"):
            shortcuts.append(shortcut.attrib.get(ANDROID_NS + "shortcutId"))

    commit, date, origin = git_meta(repo)
    return {
        "id": "ashell",
        "name": strings.get("app_name", "aShell You"),
        "package": package,
        "activity": main_component or f"{namespace}.activities.MainActivity",
        "store": "https://github.com/DP-Hridayan/aShellYou/releases/latest",
        "upstream": {
            "repo": origin or ASHELL_REPO,
            "commit": commit,
            "date": date,
            "version": version_name.group(1) if version_name else None,
            "versionCode": int(version_code.group(1)) if version_code else None,
        },
        "screens": screens,
        "shortcuts": shortcuts,
        "actions": constants,
        "links": links,
        "providers": providers,
        "permissions": permissions,
        "share": {
            "action": "android.intent.action.SEND",
            "type": "text/plain",
            "extra": "android.intent.extra.TEXT",
            "prefillsOnly": True,
        },
    }


def parse_avnc() -> dict:
    # AVNC has no automation actions: displays open through its vnc:// URI scheme.
    return {
        "id": "avnc",
        "name": "AVNC",
        "package": "com.gaurav.avnc",
        "store": "https://f-droid.org/packages/com.gaurav.avnc/",
        "upstream": {
            "repo": AVNC_REPO,
            "commit": None,
            "date": None,
            "version": None,
        },
        "screens": [
            {
                "id": "connect",
                "label": "VNC viewer",
                "kind": "vnc-uri",
                "uri": "vnc://127.0.0.1:<port>",
            }
        ],
        "links": ["vnc://127.0.0.1:<port>"],
    }


def ensure_repo(path: Path, url: str, fetch: bool) -> Path:
    if (path / ".git").exists():
        if fetch:
            subprocess.check_call(["git", "-C", str(path), "fetch", "--depth=1", "origin"])
            subprocess.check_call(["git", "-C", str(path), "reset", "--hard", "FETCH_HEAD"])
        return path
    if fetch:
        path.mkdir(parents=True, exist_ok=True)
        subprocess.check_call(["git", "clone", "--depth=1", url, str(path)])
        return path
    raise SystemExit(
        f"error: {path} is not a git checkout; pass a path or --fetch to clone {url}"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--shizuku",
        type=Path,
        default=Path(os.environ.get("SHIZUKU_NEXT_DIR", "/tmp/opencode/shizuku-next")),
        help="Shizuku-Next checkout (default: $SHIZUKU_NEXT_DIR or /tmp/opencode/shizuku-next)",
    )
    parser.add_argument(
        "--ashell",
        type=Path,
        default=Path(os.environ.get("ASHELL_DIR", "/tmp/opencode/ashell")),
        help="aShellYou checkout (default: $ASHELL_DIR or /tmp/opencode/ashell)",
    )
    parser.add_argument(
        "--fetch",
        action="store_true",
        help="fetch the latest default branch into the checkout (or clone it when missing)",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=OUTPUT,
        help=f"where to write the catalogue (default: {OUTPUT.relative_to(ROOT)})",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="compare with --output instead of writing; exit 1 when different",
    )
    args = parser.parse_args()

    temp_root = None
    shizuku_path = args.shizuku
    ashell_path = args.ashell
    if args.fetch and (not shizuku_path.exists() or not ashell_path.exists()):
        temp_root = Path(tempfile.mkdtemp(prefix="companions-sync-"))
    if args.fetch and not shizuku_path.exists():
        shizuku_path = temp_root / "shizuku-next"
    if args.fetch and not ashell_path.exists():
        ashell_path = temp_root / "ashell"

    shizuku_dir = ensure_repo(shizuku_path, SHIZUKU_REPO, args.fetch)
    ashell_dir = ensure_repo(ashell_path, ASHELL_REPO, args.fetch)

    catalog = {
        "schema": 1,
        "note": "Generated by scripts/companions/sync.py from upstream sources; do not edit by hand.",
        "apps": [
            parse_shizuku(shizuku_dir),
            parse_ashell(ashell_dir),
            parse_avnc(),
        ],
    }
    text = json.dumps(catalog, indent=2, ensure_ascii=False) + "\n"
    if args.check:
        current = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
        if current != text:
            print(f"{args.output} is stale; run scripts/companions/sync.py", file=sys.stderr)
            return 1
        print(f"{args.output} is up to date")
        return 0
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(text, encoding="utf-8")
    print(f"wrote {args.output} ({len(text)} bytes)")
    for app in catalog["apps"]:
        extras = []
        if app.get("screens"):
            extras.append(f"{len(app['screens'])} screens")
        if app.get("switches"):
            extras.append(f"{len(app['switches'])} switches")
        upstream = app.get("upstream", {})
        rev = (upstream.get("commit") or "unpinned")[:7]
        print(f"  {app['id']}: {app['package']} @ {rev}" + (f" ({', '.join(extras)})" if extras else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
