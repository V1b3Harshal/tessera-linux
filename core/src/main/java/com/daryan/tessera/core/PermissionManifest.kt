// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.serialization.Serializable
import java.io.File
import kotlinx.serialization.json.Json

/**
 * Describes one launchable Linux app and exactly what it may touch. Backends compile this into
 * launch arguments; nothing outside it is mounted or exposed.
 */
@Serializable
data class PermissionManifest(
    val id: String,
    val name: String,
    val description: String = "",
    /** Launcher tab the app is listed under. */
    val category: String = "Apps",
    /** Key into the launcher's icon set. */
    val icon: String = "terminal",
    /** Host path of a PNG icon (store-installed apps); used instead of [icon] when present. */
    val iconFile: String? = null,
    /** Command run inside the container, argv style. */
    val exec: List<String>,
    /**
     * Where the command starts, as a guest path (e.g. /home/user/Phone/projects). Null is the
     * user's home: /root when the app runs as root, /home/user otherwise.
     */
    val cwd: String? = null,
    /** GUI apps get their own X display in their own tab. */
    val gui: Boolean = false,
    /** Distro packages that provide [exec]; offered for install when it's missing. */
    val packages: List<String> = emptyList(),
    val permissions: Permissions = Permissions(),
    /**
     * A whole desktop rather than one app: [exec] is its window manager, and apps opened from
     * its Start menu run inside it, under these permissions. See [DesktopFiles].
     */
    val desktop: Boolean = false,
    /** A Flathub app: where its files are and what to run; see [FlatpakRef]. */
    val flatpak: FlatpakRef? = null,
    /** A web UI this app serves while it runs; null when it has none. */
    val web: WebUi? = null,
) {
    fun validate(): List<String> = buildList {
        if (!ID.matches(id)) add("id '$id' must match ${ID.pattern}")
        if (exec.isEmpty()) add("exec is empty")
        if (gui && !permissions.display) add("gui apps need the display permission")
        if (desktop && !gui) add("a desktop needs gui")
        cwd?.let {
            if (!it.startsWith("/")) add("cwd '$it' must be absolute")
            if (it.split('/').any { part -> part == ".." }) add("cwd '$it' must not contain ..")
        }
        permissions.filesystem.forEach { addAll(it.validate()) }
        packages.forEach { if (!PACKAGE.matches(it)) add("package '$it' is not a valid package name") }
        permissions.devices.forEach {
            if (!it.startsWith("/dev/") || ".." in it) add("device '$it' must be a path under /dev/")
        }
        web?.let { addAll(it.validate()) }
    }

    companion object {
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        /** Debian package names; also keeps them safe to put on an apt command line. */
        private val PACKAGE = Regex("[a-z0-9][a-z0-9+.-]{0,127}")
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): PermissionManifest = json.decodeFromString(serializer(), text)
    }
}

/**
 * A web UI an app serves on loopback while it runs. [port] 0 means find the session's listening
 * port; a fixed one is for servers that always bind the same place. [startCommand] is optional:
 * when set, Tessera can start the UI without a terminal first.
 */
@Serializable
data class WebUi(
    val port: Int = 0,
    val path: String = "/",
    val startCommand: String = "",
    /** none, basic or pair; pair means the harness shows its own pairing link. */
    val auth: String = "none",
    val username: String = "",
    val password: String = "",
) {
    fun validate(): List<String> = buildList {
        if (port !in 0..65535) add("web port $port must be between 0 and 65535")
        if (!path.startsWith("/")) add("web path '$path' must start with /")
        if (".." in path) add("web path '$path' must not contain ..")
        if (auth !in setOf("none", "basic", "pair")) add("web auth '$auth' must be none, basic or pair")
        if (startCommand.isNotBlank() && startCommand.contains('\n')) add("web start command must be one line")
    }
}

@Serializable
data class Permissions(
    val filesystem: List<FsGrant> = emptyList(),
    val network: Boolean = false,
    val display: Boolean = false,
    val audio: Boolean = false,
    /**
     * Sound input: what Android records (the phone's microphone, a headset's, a USB audio
     * interface) reaches the app through its PulseAudio ([MicPipe]). Needs [audio], and Android's
     * own microphone permission, asked when the app opens.
     */
    val microphone: Boolean = false,
    /** Device nodes, e.g. /dev/dri/renderD128 or /dev/bus/usb/001/004. */
    val devices: List<String> = emptyList(),
    /** Run as root inside the container. Weakens every other guarantee in chroot mode. */
    val root: Boolean = false,
    /**
     * USB drives and SD cards: each one mounted when the app starts appears at
     * /media/user/<its name>, where Linux file managers look for drives. Android mounts them
     * itself; the raw USB device (in [devices]) gives no access to their files.
     */
    val drives: Boolean = false,
    /**
     * Every USB device, as a PC sees them, for tools like fastboot, adb, heimdall or edl. In
     * chroot mode /dev/bus/usb is shared live, so a device that reconnects under a new number
     * (a phone rebooting into fastboot) is still there; PRoot can only open, through Android,
     * those plugged in when the app starts.
     */
    val usb: Boolean = false,
    /**
     * adb on this phone itself: adb inside reaches the phone's adbd, as `adb shell` from a PC
     * would ([PhoneAdb]). Needs root to turn adbd's port on, and [network] in chroot mode,
     * where the app otherwise has a network of its own without the phone in it.
     */
    val adb: Boolean = false,
)

/**
 * Android's shared storage, and where Linux apps find it. The same folder is mounted twice:
 * at [GUEST] for the friendly path agents are told about, and at [ANDROID] so tools that use
 * absolute Android paths (`/storage/emulated/0/DCIM/...`) work unchanged.
 */
object PhoneStorage {
    const val ANDROID = "/storage/emulated/0"
    const val GUEST = "/home/user/Phone"

    val grants: List<FsGrant>
        get() = listOf(FsGrant(ANDROID, GUEST), FsGrant(ANDROID, ANDROID))
}

/** [this] with the whole of Android's shared storage mounted. Existing grants win. */
fun Permissions.withPhoneStorage(): Permissions {
    val taken = filesystem.mapTo(HashSet()) { it.mountAt }
    return copy(filesystem = filesystem + PhoneStorage.grants.filterNot { it.mountAt in taken })
}

/** [this] without the whole-storage mounts; narrower folder grants are left alone. */
fun Permissions.withoutPhoneStorage(): Permissions = copy(
    filesystem = filesystem.filterNot {
        it.path == PhoneStorage.ANDROID && (it.mountAt == PhoneStorage.GUEST || it.mountAt == PhoneStorage.ANDROID)
    },
)

/** Whether apps with [this] see the whole of Android's shared storage at [PhoneStorage.GUEST]. */
fun Permissions.hasPhoneStorage(): Boolean =
    filesystem.any { it.path == PhoneStorage.ANDROID && it.mountAt == PhoneStorage.GUEST }

/** Exposes an Android path inside the container. */
@Serializable
data class FsGrant(
    val path: String,
    val mountAt: String = path,
    val readOnly: Boolean = false,
) {
    /**
     * The grant with [path] resolved through any symlinks. Do it when a person or agent picks the
     * folder: a link made later, after the grant, would still be followed by the bind, but the
     * path an approval named is then the path recorded.
     */
    fun canonical(): FsGrant {
        val resolved = runCatching { File(path).canonicalPath }.getOrNull()
        return if (resolved != null && resolved != path) copy(path = resolved) else this
    }

    fun validate(): List<String> = buildList {
        for (p in listOf(path, mountAt)) {
            if (!p.startsWith("/")) add("'$p' must be absolute")
            if (p.split('/').any { it == ".." }) add("'$p' must not contain ..")
            // Grants travel to chroot as "src:dst:ro|rw" lines, one per newline. A control
            // character or ':' in a path would forge another bind or device.
            if (p.any { it == ':' || it.code < 0x20 || it.code == 0x7f }) {
                add("'$p' must not contain control characters or ':'")
            }
        }
        val target = mountAt.trimEnd('/').ifEmpty { "/" }
        if (target == "/" || RESERVED.any { target == it || target.startsWith("$it/") }) {
            add("cannot mount over $mountAt")
        }
    }

    private companion object {
        val RESERVED = listOf("/proc", "/sys", "/dev", "/bin", "/sbin", "/lib", "/usr", "/etc")
    }
}
