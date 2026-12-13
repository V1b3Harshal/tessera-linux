// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One app, and everything about it that normally needs a computer: its permissions, the app ops
 * the platform runs on, its standby bucket, its battery policy and the package manager's verbs.
 *
 * The reads that the app can do itself are done in-process; the three that only the shell can
 * answer (ops, bucket, battery whitelist) come back empty when it is down, and the screen says
 * so rather than drawing switches that cannot work. Every write is read back, because `cmd
 * appops set` exits zero for an op it refuses to change.
 */
object LabManage {
    private const val PROTECTION_MASK_BASE = 0x0f

    enum class OpMode(val id: String) {
        DEFAULT("default"),
        ALLOW("allow"),
        /** Only while the app is in front: what camera and microphone usually resolve to. */
        FOREGROUND("foreground"),
        IGNORE("ignore"),
        DENY("deny");

        companion object {
            fun from(value: String?): OpMode =
                entries.firstOrNull { it.id == value?.lowercase() } ?: DEFAULT
        }
    }

    enum class Kind { PRIVILEGED, RUNTIME }

    data class Permission(
        val name: String,
        val short: String,
        val kind: Kind,
        val granted: Boolean,
        val changeable: Boolean,
        val protection: String,
    )

    data class Op(val name: String, val label: String, val note: String?, val mode: OpMode)

    enum class Bucket(val id: String, val label: String, val note: String, val settable: Boolean = true) {
        EXEMPTED("exempted", "Exempted", "The system put it here; adb cannot assign this bucket", settable = false),
        ACTIVE("active", "Active", "In use, or very recently was"),
        WORKING_SET("working_set", "Working set", "Used regularly"),
        FREQUENT("frequent", "Frequent", "Used often but not every day"),
        RARE("rare", "Rare", "Used occasionally"),
        RESTRICTED("restricted", "Restricted", "Jobs and alarms are held back further"),
        NEVER("never", "Never", "Never runs unless opened");

        companion object {
            fun from(raw: String?): Bucket? = when (raw?.trim()?.lowercase()) {
                "5", "exempted" -> EXEMPTED
                "10", "active" -> ACTIVE
                "20", "working_set", "working", "default" -> WORKING_SET
                "30", "frequent" -> FREQUENT
                "40", "rare" -> RARE
                "45", "restricted" -> RESTRICTED
                "50", "never" -> NEVER
                else -> null
            }
        }
    }

    data class Detail(
        val packageName: String,
        val label: String,
        val versionName: String?,
        val versionCode: Long,
        val uid: Int,
        val targetSdk: Int,
        val minSdk: Int,
        val abi: String?,
        val dataDir: String?,
        val signature: String?,
        val installer: String?,
        val debuggable: Boolean,
        val systemApp: Boolean,
        val uninstalled: Boolean,
        val suspended: Boolean,
        val enabled: Boolean,
        val hasLauncher: Boolean,
        val permissions: List<Permission>,
        val ops: List<Op>,
        val bucket: Bucket?,
        val batteryUnrestricted: Boolean,
    )

    /** The ops worth a sentence, drawn first and in this order whatever the platform printed. */
    val curatedOps = listOf(
        Triple("RUN_IN_BACKGROUND", "Run in background", "Deny stops it from running in the background"),
        Triple("RUN_ANY_IN_BACKGROUND", "Autostart at boot", "Deny stops it launching itself at boot or from broadcasts"),
        Triple("START_FOREGROUND", "Foreground services", "Deny stops its foreground services"),
        Triple("WAKE_LOCK", "Keep awake", "Deny stops it keeping the device awake"),
        Triple("POST_NOTIFICATION", "Show notifications", "Deny hides its notifications"),
        Triple("READ_CLIPBOARD", "Read clipboard", "Deny stops it reading your clipboard"),
        Triple("SYSTEM_ALERT_WINDOW", "Draw over other apps", "Deny stops it showing over other apps"),
        Triple("REQUEST_INSTALL_PACKAGES", "Install other apps", "Deny stops it installing APKs"),
        Triple("TOAST_WINDOW", "Show toasts", "Deny stops its pop-up messages"),
        Triple("PROJECT_MEDIA", "Capture the screen", "Deny stops it recording or casting the screen"),
        Triple("RECORD_AUDIO", "Use the microphone", "The permission stays; the audio comes back empty"),
        Triple("CAMERA", "Use the camera", "The permission stays; the frames come back black"),
        Triple("VIBRATE", "Vibrate", "Haptic feedback"),
        Triple("MOCK_LOCATION", "Mock location", "Feed the app a fake position"),
        Triple("PICTURE_IN_PICTURE", "Picture in picture", "Shrink into a floating window"),
    )

    // ---- reading ------------------------------------------------------------------

    suspend fun detail(context: Context, su: String?, packageName: String): Detail? = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.MATCH_UNINSTALLED_PACKAGES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
        val info = runCatching { pm.getPackageInfo(packageName, flags) }.getOrNull() ?: return@withContext null
        val ai = info.applicationInfo
        val label = runCatching { ai?.loadLabel(pm)?.toString() ?: packageName }.getOrDefault(packageName)
        val ops = readOps(context, su, packageName, ai?.uid ?: 0)
        Detail(
            packageName = packageName,
            label = label,
            versionName = info.versionName,
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            },
            uid = ai?.uid ?: 0,
            targetSdk = ai?.targetSdkVersion ?: 0,
            minSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ai?.minSdkVersion ?: 0 else 0,
            abi = ai?.nativeLibraryDir?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
            dataDir = ai?.dataDir,
            signature = signatureOf(info),
            installer = installerOf(context, packageName),
            debuggable = ai != null && (ai.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
            systemApp = ai != null &&
                (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0,
            uninstalled = ai == null,
            suspended = ai != null && (ai.flags and ApplicationInfo.FLAG_SUSPENDED) != 0,
            enabled = ai?.enabled ?: false,
            hasLauncher = runCatching { pm.getLaunchIntentForPackage(packageName) != null }.getOrDefault(false),
            permissions = permissionsOf(pm, info),
            ops = ops,
            bucket = readBucket(context, su, packageName),
            batteryUnrestricted = isBatteryUnrestricted(context, su, packageName),
        )
    }

    private fun permissionsOf(pm: PackageManager, info: PackageInfo): List<Permission> {
        val declared = info.requestedPermissions ?: return emptyList()
        val flags = info.requestedPermissionsFlags ?: IntArray(0)
        val result = ArrayList<Permission>(declared.size)
        for (i in declared.indices) {
            val name = declared[i] ?: continue
            val granted = flags.getOrElse(i) { 0 } and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            val pi = runCatching { pm.getPermissionInfo(name, 0) }.getOrNull()
            val raw = pi?.protectionLevel ?: 0
            val base = raw and PROTECTION_MASK_BASE
            val development = raw and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT != 0
            val privileged = raw and PermissionInfo.PROTECTION_FLAG_PRIVILEGED != 0
            val dangerous = base == PermissionInfo.PROTECTION_DANGEROUS
            val signature = base == PermissionInfo.PROTECTION_SIGNATURE
            // PROTECTION_INTERNAL is 4 and has no constant that is visible everywhere.
            val internal = base == 4
            val kind = when {
                dangerous -> Kind.RUNTIME
                signature || privileged || internal || development -> Kind.PRIVILEGED
                else -> continue
            }
            val parts = ArrayList<String>(3)
            parts.add(
                when {
                    dangerous -> "dangerous"
                    signature -> "signature"
                    internal -> "internal"
                    else -> "normal"
                },
            )
            if (privileged) parts.add("privileged")
            if (development) parts.add("development")
            result.add(
                Permission(
                    name = name,
                    short = name.substringAfterLast('.'),
                    kind = kind,
                    granted = granted,
                    changeable = development || (dangerous && pi != null),
                    protection = if (pi == null) "unknown" else parts.joinToString("|"),
                ),
            )
        }
        return result.sortedWith(compareBy({ it.kind != Kind.PRIVILEGED }, { it.short }))
    }

    /**
     * Every op the platform reports, the curated ones first with their sentences.
     *
     * `cmd appops get <package>` prints the uid's modes first and the package's after them, with
     * nothing separating the two. They are read separately and the uid mode wins when it is set,
     * because that is the one the platform enforces: a package mode of allow under a uid mode of
     * ignore does not let the app do anything.
     */
    suspend fun readOps(context: Context, su: String?, packageName: String, uid: Int): List<Op> {
        val packageModes = parseOpModes(Lab.out(context, su, "cmd appops get ${Lab.quote(packageName)} 2>/dev/null"))
        val uidModes = if (uid > 0) {
            parseOpModes(Lab.out(context, su, "cmd appops get --uid $uid 2>/dev/null"))
        } else {
            emptyMap()
        }
        fun effective(name: String): OpMode {
            val byUid = uidModes[name]
            return if (byUid != null && byUid != OpMode.DEFAULT) byUid else packageModes[name] ?: OpMode.DEFAULT
        }
        val described = curatedOps.map { (name, label, note) ->
            Op(name, label, note, effective(name))
        }
        val names = described.mapTo(HashSet()) { it.name }
        val rest = (packageModes.keys + uidModes.keys).filterNot { it in names }.sorted()
            .map { name -> Op(name, prettyOpName(name), null, effective(name)) }
        return described + rest
    }

    fun parseOpModes(output: String?): LinkedHashMap<String, OpMode> {
        val modes = LinkedHashMap<String, OpMode>()
        output?.lineSequence()?.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val fields = trimmed.split(':')
            if (fields.size < 2) return@forEach
            val op = fields[fields.size - 2].trim()
            if (op.isEmpty() || !op.all { it.isUpperCase() || it == '_' || it.isDigit() }) return@forEach
            modes[op] = OpMode.from(fields.last().trim().substringBefore(';').trim().substringBefore(' '))
        }
        return modes
    }

    fun prettyOpName(name: String): String {
        if (name.isEmpty()) return name
        if (!name.all { it.isUpperCase() || it == '_' || it.isDigit() }) return name
        val words = name.split('_').filter { it.isNotEmpty() }
        if (words.isEmpty()) return name
        return words.joinToString(" ") { it.lowercase() }.replaceFirstChar { it.titlecase() }
    }

    private suspend fun readBucket(context: Context, su: String?, packageName: String): Bucket? =
        Bucket.from(Lab.out(context, su, "am get-standby-bucket ${Lab.quote(packageName)} 2>/dev/null"))

    private suspend fun isBatteryUnrestricted(context: Context, su: String?, packageName: String): Boolean {
        val output = Lab.out(context, su, "dumpsys deviceidle whitelist 2>/dev/null") ?: return false
        return output.lineSequence().any { it.trim().substringAfter(',', "").trim() == packageName }
    }

    private fun signatureOf(info: PackageInfo): String? = runCatching {
        @Suppress("DEPRECATION")
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(32) + "…"
    }.getOrNull()

    private fun installerOf(context: Context, packageName: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(packageName)
        }
    }.getOrNull()

    // ---- writing ------------------------------------------------------------------

    /**
     * Writes an op at both levels, because only the uid mode is enforced: `cmd appops set <pkg>`
     * alone leaves camera and microphone at whatever the uid says and the change is invisible.
     * [readOpMode] then answers with the mode the platform actually reports.
     */
    suspend fun setOp(context: Context, su: String?, packageName: String, op: String, mode: OpMode): Boolean {
        if (!shellOk(context, su, "cmd appops set ${Lab.quote(packageName)} $op ${mode.id}")) return false
        shellOk(context, su, "cmd appops set --uid ${Lab.quote(packageName)} $op ${mode.id}")
        val now = readOpMode(context, su, packageName, op) ?: return false
        return when (mode) {
            // Default means "stop overriding"; whatever the platform derives from the permission
            // after that is the answer, not a failure.
            OpMode.DEFAULT -> true
            // A few ops have no plain allow or deny: camera and microphone store "allowed while
            // in front" as foreground, "denied" as ignore, and an op whose default is allow
            // stores an explicit allow as default. All of those are the same outcome.
            OpMode.ALLOW -> now == OpMode.ALLOW || now == OpMode.FOREGROUND || now == OpMode.DEFAULT
            OpMode.DENY -> now == OpMode.DENY || now == OpMode.IGNORE
            else -> now == mode
        }
    }

    /** The mode the platform enforces for one op: the uid mode when set, else the package's. */
    private suspend fun readOpMode(context: Context, su: String?, packageName: String, op: String): OpMode? {
        val output = Lab.out(context, su, "cmd appops get ${Lab.quote(packageName)} $op 2>/dev/null") ?: return null
        var byUid: OpMode? = null
        var byPackage: OpMode? = null
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val value = trimmed.substringAfterLast(':').trim().substringBefore(';').trim().substringBefore(' ')
            if (trimmed.startsWith("Uid mode:")) byUid = OpMode.from(value) else byPackage = OpMode.from(value)
        }
        return byUid?.takeIf { it != OpMode.DEFAULT } ?: byPackage
    }

    suspend fun setPermission(context: Context, su: String?, packageName: String, permission: String, grant: Boolean): Boolean {
        val verb = if (grant) "grant" else "revoke"
        if (!shellOk(context, su, "pm $verb --user current ${Lab.quote(packageName)} $permission")) return false
        return granted(context, packageName, permission) == grant
    }

    private fun granted(context: Context, packageName: String, permission: String): Boolean? = runCatching {
        val info = context.packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        val declared = info.requestedPermissions ?: return@runCatching null
        val flags = info.requestedPermissionsFlags ?: return@runCatching null
        val index = declared.indexOf(permission)
        if (index < 0) return@runCatching null
        flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
    }.getOrNull()

    suspend fun setBucket(context: Context, su: String?, packageName: String, bucket: Bucket): Boolean {
        if (!shellOk(context, su, "am set-standby-bucket ${Lab.quote(packageName)} ${bucket.id}")) return false
        return readBucket(context, su, packageName) == bucket
    }

    suspend fun setBatteryUnrestricted(context: Context, su: String?, packageName: String, unrestricted: Boolean): Boolean {
        val sign = if (unrestricted) "+" else "-"
        val ran = shellOk(context, su, "dumpsys deviceidle whitelist $sign$packageName") ||
            shellOk(context, su, "cmd deviceidle whitelist $sign$packageName")
        return ran && isBatteryUnrestricted(context, su, packageName) == unrestricted
    }

    suspend fun forceStop(context: Context, su: String?, packageName: String): Boolean =
        shellOk(context, su, "am force-stop ${Lab.quote(packageName)}")

    suspend fun clearData(context: Context, su: String?, packageName: String): Boolean =
        shellOk(context, su, "pm clear --user current ${Lab.quote(packageName)}")

    suspend fun setSuspended(context: Context, su: String?, packageName: String, suspended: Boolean): Boolean {
        val verb = if (suspended) "suspend" else "unsuspend"
        return shellOk(context, su, "pm $verb --user current ${Lab.quote(packageName)}")
    }

    suspend fun setDisabled(context: Context, su: String?, packageName: String, disabled: Boolean): Boolean {
        val verb = if (disabled) "disable-user" else "enable"
        if (!shellOk(context, su, "pm $verb --user current ${Lab.quote(packageName)}")) return false
        val now = runCatching { context.packageManager.getApplicationInfo(packageName, 0).enabled }.getOrNull()
            ?: return false
        return now != disabled
    }

    suspend fun uninstallForUser(context: Context, su: String?, packageName: String): Boolean {
        if (!shellOk(context, su, "pm uninstall --user current ${Lab.quote(packageName)}")) return false
        return runCatching {
            context.packageManager.getApplicationInfo(packageName, 0)
            false
        }.getOrDefault(true)
    }

    suspend fun restoreSystemApp(context: Context, su: String?, packageName: String): Boolean {
        if (!shellOk(context, su, "pm install-existing --user current ${Lab.quote(packageName)}")) return false
        return runCatching { context.packageManager.getApplicationInfo(packageName, 0) != null }.getOrDefault(false)
    }

    /** Runs [command] and asks the shell for its status, which is what makes failure visible. */
    private suspend fun shellOk(context: Context, su: String?, command: String): Boolean {
        val code = Lab.out(context, su, "{ $command ; } > /dev/null 2>&1; echo \$?")
            ?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()?.toIntOrNull()
        return code == 0
    }
}
