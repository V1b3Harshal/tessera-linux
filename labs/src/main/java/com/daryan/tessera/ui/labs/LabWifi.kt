// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * What can be done to the saved networks, as the shell does it.
 *
 * Reading the keys is [Lab.wifi]; this is the other half. `cmd wifi` already lists networks with
 * the id the platform knows them by, forgets one by that id, and joins one given a type and a
 * passphrase, and it is written to be run by the uid this app borrows. Every write is checked by
 * re-reading, because `cmd wifi` exits 0 whether or not it did anything.
 */
object LabWifi {

    data class Entry(val id: Int, val ssid: String, val security: String)

    data class State(val enabled: Boolean, val connected: String?)

    enum class Join { CONNECTED, RADIO_OFF, FAILED }

    /** The saved networks `cmd wifi` prints, one row per id, keyed for a merge with the read. */
    suspend fun entries(context: Context, su: String?): List<Entry> {
        val printed = Lab.out(context, su, "cmd wifi list-networks 2>/dev/null") ?: return emptyList()
        return entriesOf(printed)
    }

    internal fun entriesOf(printed: String): List<Entry> {
        val byId = linkedMapOf<Int, Entry>()
        printed.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("Network Id")) return@forEach
            val columns = trimmed.split(Regex("\\s{2,}"))
            if (columns.size < 3) return@forEach
            val id = columns[0].toIntOrNull() ?: return@forEach
            val ssid = columns[1].trim()
            if (ssid.isEmpty()) return@forEach
            val security = columns[2].trim().trimEnd('^')
            byId.putIfAbsent(id, Entry(id, ssid, security))
        }
        return byId.values.sortedBy { it.ssid.lowercase() }
    }

    /** The radio's state and, when something is joined, its name. */
    suspend fun state(context: Context, su: String?): State? {
        repeat(2) {
            val printed = Lab.out(context, su, "cmd wifi status 2>/dev/null") ?: return@repeat
            stateOf(printed)?.let { return it }
        }
        return null
    }

    internal fun stateOf(printed: String): State? = when {
        printed.contains("Wifi is disabled", ignoreCase = true) -> State(false, null)
        printed.contains("Wifi is enabled", ignoreCase = true) -> State(true, connectedOf(printed))
        else -> null
    }

    internal fun connectedOf(printed: String): String? {
        val match = CONNECTED.find(printed) ?: return null
        val name = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
        return name.takeIf { it.isNotEmpty() && !it.startsWith("<") }
    }

    private val CONNECTED = Regex("""SSID:\s*(?:"([^"]*)"|([^,]+))""")

    /** The security type `cmd wifi` wants, from the label the read worked out. */
    fun type(security: String): String = when {
        security.startsWith("WPA3", true) -> "wpa3"
        security.startsWith("WPA", true) -> "wpa2"
        security.startsWith("WEP", true) -> "wep"
        security.equals("OWE", true) -> "owe"
        else -> "open"
    }

    suspend fun connect(context: Context, su: String?, ssid: String, security: String, password: String): Join {
        val before = state(context, su)
        if (before?.enabled == false) return Join.RADIO_OFF
        val type = type(security)
        val command = buildString {
            append("cmd wifi connect-network ").append(Lab.quote(ssid)).append(' ').append(type)
            if (password.isNotEmpty() && type != "open" && type != "owe") {
                append(' ').append(Lab.quote(password))
            }
        }
        val result = Lab.exec(context, su, command)
        if (result == null) return Join.FAILED
        val after = state(context, su)
        val verdict = when {
            before?.enabled == false -> Join.RADIO_OFF
            result.code != 0 -> Join.FAILED
            after?.connected?.equals(ssid, ignoreCase = true) == true -> Join.CONNECTED
            else -> Join.FAILED
        }
        return if (verdict == Join.FAILED && after?.enabled == false) Join.RADIO_OFF else verdict
    }

    suspend fun forget(context: Context, su: String?, id: Int): Boolean {
        Lab.exec(context, su, "cmd wifi forget-network $id")
        return entries(context, su).none { it.id == id }
    }

    suspend fun forgetAll(context: Context, su: String?): Int {
        val before = entries(context, su)
        var gone = 0
        before.forEach { entry ->
            Lab.exec(context, su, "cmd wifi forget-network ${entry.id}")
            if (entries(context, su).none { it.id == entry.id }) gone++
        }
        return gone
    }

    suspend fun add(context: Context, su: String?, network: LabWifiBackup.Network): Boolean {
        val type = type(network.security)
        val command = buildString {
            append("cmd wifi add-network ").append(Lab.quote(network.ssid)).append(' ').append(type)
            if (network.password.isNotEmpty() && type != "open" && type != "owe") {
                append(' ').append(Lab.quote(network.password))
            }
            if (network.hidden) append(" -h")
            if (!network.autojoin) append(" -d")
        }
        return Lab.exec(context, su, command)?.code == 0
    }

    suspend fun importAll(context: Context, su: String?, networks: List<LabWifiBackup.Network>): Int {
        networks.forEach { runCatching { add(context, su, it) } }
        val names = entries(context, su).map { it.ssid.lowercase() }.toSet()
        return networks.count { it.ssid.lowercase() in names }
    }
}

/**
 * The file an export writes and an import reads.
 *
 * The shape is the one the app this was ported from writes - a JSON array of `ssid`, `security`
 * and `password` - so a file from either app opens in the other. Compressed and password-wrapped
 * files are told apart by their first bytes rather than by their name.
 */
object LabWifiBackup {

    data class Network(
        val ssid: String,
        val password: String,
        val security: String,
        val hidden: Boolean = false,
        val autojoin: Boolean = true,
    )

    enum class Format { PLAIN, COMPRESSED }

    enum class Kind { TEXT, GZIP, ENCRYPTED, UNKNOWN }

    sealed interface Decoded {
        data class Networks(val networks: List<Network>) : Decoded
        data object NeedsPassword : Decoded
        data object Failed : Decoded
    }

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val ITERATIONS = 100_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val MIN_CONTAINER_BYTES = 1 + SALT_BYTES + IV_BYTES + TAG_BITS / 8
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ALGORITHM = "AES"

    fun canEncrypt(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    fun kind(bytes: ByteArray): Kind = when {
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte() -> Kind.GZIP
        bytes.firstOrNull { it != ' '.code.toByte() && it != '\t'.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() }
            ?.let { it == '['.code.toByte() || it == '{'.code.toByte() } == true -> Kind.TEXT
        bytes.size >= MIN_CONTAINER_BYTES && bytes[0].toInt() in 0 until Format.entries.size -> Kind.ENCRYPTED
        else -> Kind.UNKNOWN
    }

    fun encode(networks: List<Network>, format: Format, password: String?): ByteArray? {
        val body = when (format) {
            Format.PLAIN -> text(networks).toByteArray(Charsets.UTF_8)
            Format.COMPRESSED -> gzip(text(networks).toByteArray(Charsets.UTF_8))
        }
        if (password.isNullOrEmpty()) return body
        if (!canEncrypt()) return null
        return encrypt(body, password, format)
    }

    fun decode(bytes: ByteArray, password: String?): Decoded {
        val body = when (kind(bytes)) {
            Kind.UNKNOWN -> return Decoded.Failed
            Kind.ENCRYPTED -> {
                if (password.isNullOrEmpty()) return Decoded.NeedsPassword
                if (!canEncrypt()) return Decoded.Failed
                val opened = decrypt(bytes, password) ?: return Decoded.Failed
                return decode(opened, password = null)
            }
            Kind.GZIP -> runCatching { gunzip(bytes) }.getOrNull() ?: return Decoded.Failed
            Kind.TEXT -> bytes
        }
        val networks = runCatching { parse(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return Decoded.Failed
        return Decoded.Networks(networks)
    }

    fun fileName(format: Format, encrypted: Boolean, stamp: String): String {
        val base = if (format == Format.PLAIN) "json" else "json.gz"
        return "tessera-wifi-$stamp.$base" + if (encrypted) ".bin" else ""
    }

    fun text(networks: List<Network>): String {
        val array = JSONArray()
        networks.forEach { network ->
            array.put(
                JSONObject().apply {
                    put("ssid", network.ssid)
                    put("security", JSONArray().put(network.security.trim().uppercase().ifEmpty { "OPEN" }))
                    put("password", network.password)
                    if (network.hidden) put("hidden", true)
                    if (!network.autojoin) put("autojoin", false)
                },
            )
        }
        return array.toString()
    }

    fun parse(text: String): List<Network> {
        val trimmed = text.trim()
        val array = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("networks") ?: JSONArray()
        }
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val ssid = item.optString("ssid").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Network(
                ssid = ssid,
                password = item.optString("password"),
                security = securityLabel(item.opt("security")),
                hidden = item.optBoolean("hidden", false),
                autojoin = item.optBoolean("autojoin", true),
            )
        }
    }

    private fun securityLabel(value: Any?): String {
        val first = when (value) {
            is JSONArray -> value.optString(0)
            is String -> value
            else -> ""
        }
        val name = first.trim().uppercase().ifEmpty { "OPEN" }
        return if (name == "OPEN") "Open" else name
    }

    private fun gzip(content: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(content) }
        out.toByteArray()
    }

    private fun gunzip(content: ByteArray): ByteArray =
        GZIPInputStream(content.inputStream()).use { it.readBytes() }

    private fun encrypt(content: ByteArray, password: String, format: Format): ByteArray {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(TAG_BITS, iv))
        return byteArrayOf(format.ordinal.toByte()) + salt + iv + cipher.doFinal(content)
    }

    private fun decrypt(container: ByteArray, password: String): ByteArray? = runCatching {
        val salt = container.copyOfRange(1, 1 + SALT_BYTES)
        val iv = container.copyOfRange(1 + SALT_BYTES, 1 + SALT_BYTES + IV_BYTES)
        val body = container.copyOfRange(1 + SALT_BYTES + IV_BYTES, container.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(body)
    }.getOrNull()

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val stretched = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(stretched, ALGORITHM)
    }
}
