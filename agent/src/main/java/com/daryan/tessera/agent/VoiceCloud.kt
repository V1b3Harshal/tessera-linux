// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.roundToInt

internal const val VOICE_KEY_ALIAS = "tessera.voice.keys"
private const val VOICE_KEY_FILE = "voice-keys.json"
private const val VOICE_PROVIDER_FILE = "voice-providers.json"
private const val VOICE_KEY_MAX_PER_PROVIDER = 20
private const val VOICE_MAX_PROVIDERS = 32
private const val VOICE_TTS_CHUNK_CHARS = 2400
private const val VOICE_HTTP_MAX_RESPONSE = 16 * 1024 * 1024
private const val VOICE_MAX_TEMPLATE_CHARS = 262_144
private val MULTIPART_BOUNDARY = Regex("(?i)(?:^|;)\\s*boundary=(?:\"([^\"]+)\"|([^;\\s]+))")
private val MULTIPART_BOUNDARY_TOKEN = Regex("^[A-Za-z0-9'()+_,-./:=?]{1,70}$")

internal val VOICE_PROVIDER_ID = Regex("^[a-z][a-z0-9_.-]{0,47}$")
internal val VOICE_HEADER_NAME = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}$")
private val VOICE_TEMPLATE_NAME = Regex("^[A-Za-z0-9_.-]+$")
private val VOICE_TEMPLATE_FILTERS = setOf("json", "xml", "url", "base64", "lower", "upper")
private val VOICE_TTS_TEMPLATE_VARS = setOf(
    "key", "language", "text", "voice", "rate", "pitch", "rateDelta", "pitchDelta", "ratePct", "pitchPct",
)
private val VOICE_STT_TEMPLATE_VARS = setOf("key", "language", "audioBase64", "audioSize")
private val VOICE_PATH_PART = Regex("^[A-Za-z0-9_-]+$")

internal class VoiceHttpException(val status: Int, message: String) : Exception(message)

internal data class VoiceKeyEntry(
    val provider: String,
    val id: String,
    val label: String,
    val secret: String,
    val meta: JSONObject = JSONObject(),
)

internal fun maskVoiceSecret(secret: String): String =
    if (secret.length <= 4) "••••" else "••••" + secret.takeLast(4)

internal fun voiceKeyCooldownMs(status: Int): Long = when {
    status == 429 -> 60_000L
    status == 402 -> 3_600_000L
    status == 401 || status == 403 -> 300_000L
    status == 408 || status == 0 || status in 500..599 -> 20_000L
    else -> 0L
}

/** Removes the exact key (and its common encoded forms) from an error before it leaves the vault boundary. */
internal fun redactVoiceSecret(message: String?, secret: String): String {
    val text = message ?: "failed"
    if (secret.isEmpty()) return text
    val masked = maskVoiceSecret(secret)
    val variants = linkedSetOf(
        secret,
        URLEncoder.encode(secret, "UTF-8"),
        URLEncoder.encode(secret, "UTF-8").replace("+", "%20"),
        Base64.getEncoder().encodeToString(secret.toByteArray(Charsets.UTF_8)),
        Base64.getUrlEncoder().withoutPadding().encodeToString(secret.toByteArray(Charsets.UTF_8)),
    )
    var clean = text
    for (variant in variants) {
        if (variant.length >= 4) clean = clean.replace(variant, masked)
    }
    return clean
}

internal fun validateVoiceProviderId(raw: String): String {
    val clean = raw.trim().lowercase(Locale.ROOT)
    if (clean == "system") {
        throw IllegalArgumentException("provider id 'system' is reserved for the Android TextToSpeech/SpeechRecognizer defaults")
    }
    if (!VOICE_PROVIDER_ID.matches(clean)) {
        throw IllegalArgumentException(
            "provider id must start with a letter and use lowercase letters, digits, '.', '_' or '-' (at most 48 characters)",
        )
    }
    return clean
}

internal fun validateVoiceProviderSetting(raw: Any?, field: String): String {
    if (raw == null || raw == JSONObject.NULL) return "system"
    if (raw !is String) throw IllegalArgumentException("$field must be a provider id or null")
    val clean = raw.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || clean == "system") return "system"
    return validateVoiceProviderId(clean)
}

internal fun normalizeVoiceLanguageTag(raw: String?): String =
    raw?.trim().orEmpty().lowercase(Locale.ROOT).replace('_', '-')

internal fun voiceProviderSupportsLanguage(spec: VoiceProviderSpec, languageTag: String?): Boolean {
    if (spec.languages.isEmpty()) return true
    val wanted = normalizeVoiceLanguageTag(languageTag)
    if (wanted.isEmpty() || wanted == "und") return true
    val wantedBase = wanted.substringBefore('-')
    return spec.languages.any { raw ->
        val item = normalizeVoiceLanguageTag(raw)
        item == wanted || item.substringBefore('-') == wantedBase
    }
}

/**
 * Providers to try for one spoken reply or one microphone turn, best first. `system` keeps the
 * Android defaults and disables cloud routing. Any other value names the preferred provider;
 * every other configured provider that has keys, the capability and the language follows in
 * priority order, and the system engine is handled by the caller after the chain runs out.
 */
internal fun voiceProviderOrder(
    preferred: String?,
    specs: List<VoiceProviderSpec>,
    available: Set<String>,
    supports: (VoiceProviderSpec) -> Boolean,
): List<VoiceProviderSpec> {
    val want = preferred?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (want.isEmpty() || want == "system") return emptyList()
    val eligible = specs
        .filter { it.id in available && supports(it) }
        .sortedWith(compareBy<VoiceProviderSpec> { it.priority }.thenBy { it.id })
    val leading = eligible.firstOrNull { it.id == want }
    return if (leading == null) eligible else listOf(leading) + eligible.filter { it.id != want }
}

private fun validateVoiceKeyMeta(raw: JSONObject?): JSONObject {
    val clean = JSONObject()
    if (raw == null) return clean
    if (raw.length() > 32) throw IllegalArgumentException("key meta supports at most 32 entries")
    for (name in raw.keys()) {
        if (!Regex("^[A-Za-z0-9_.-]{1,64}$").matches(name)) {
            throw IllegalArgumentException("key meta name '$name' must use letters, digits, '.', '_' or '-'")
        }
        when (val value = raw.opt(name)) {
            is String -> {
                if (value.length > 2048 || value.contains('\r') || value.contains('\n')) {
                    throw IllegalArgumentException("key meta $name must be a single line of at most 2048 characters")
                }
                clean.put(name, value)
            }
            is Number, is Boolean -> clean.put(name, value)
            else -> throw IllegalArgumentException("key meta $name must be a string, number or boolean")
        }
    }
    return clean
}

/** API keys are stored per provider id in an AES/GCM file sealed with an Android Keystore key. */
internal class VoiceKeyVault(context: Context) {
    private val file = File(context.applicationContext.filesDir, VOICE_KEY_FILE)
    private val lock = Any()
    private val cooldowns = ConcurrentHashMap<String, Long>()
    private var cache: MutableMap<String, MutableList<VoiceKeyEntry>>? = null

    private fun cooldownKey(provider: String, id: String) = "$provider:$id"

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(VOICE_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                VOICE_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun readLocked(): MutableMap<String, MutableList<VoiceKeyEntry>> {
        cache?.let { return it }
        val loaded = LinkedHashMap<String, MutableList<VoiceKeyEntry>>()
        if (file.isFile) {
            runCatching {
                val envelope = JSONObject(file.readText())
                val iv = Base64.getDecoder().decode(envelope.getString("iv"))
                val data = Base64.getDecoder().decode(envelope.getString("data"))
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
                val root = JSONObject(String(cipher.doFinal(data), Charsets.UTF_8))
                val keys = root.optJSONObject("keys") ?: JSONObject()
                for (provider in keys.keys()) {
                    val array = keys.optJSONArray(provider) ?: continue
                    val list = ArrayList<VoiceKeyEntry>()
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val secret = item.optString("secret").takeIf { it.isNotBlank() } ?: continue
                        list.add(
                            VoiceKeyEntry(
                                provider = provider,
                                id = item.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                                label = item.optString("label").ifBlank { "Key ${list.size + 1}" },
                                secret = secret,
                                meta = item.optJSONObject("meta") ?: JSONObject(),
                            ),
                        )
                    }
                    if (list.isNotEmpty()) loaded[provider] = list
                }
            }
        }
        cache = loaded
        return loaded
    }

    private fun writeLocked(map: Map<String, List<VoiceKeyEntry>>) {
        val root = JSONObject()
        val keys = JSONObject()
        for ((provider, list) in map) {
            val array = JSONArray()
            list.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("label", entry.label)
                        .put("secret", entry.secret)
                        .put("meta", entry.meta),
                )
            }
            keys.put(provider, array)
        }
        root.put("keys", keys)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8))
        val envelope = JSONObject()
            .put("v", 1)
            .put("iv", Base64.getEncoder().encodeToString(cipher.iv))
            .put("data", Base64.getEncoder().encodeToString(encrypted))
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(envelope.toString())
        if (!temp.renameTo(file)) {
            file.writeText(envelope.toString())
            temp.delete()
        }
    }

    fun add(
        provider: String,
        secret: String,
        label: String? = null,
        meta: JSONObject? = null,
    ): VoiceKeyEntry = synchronized(lock) {
        val cleanProvider = validateVoiceProviderId(provider)
        val cleanSecret = secret.trim()
        if (cleanSecret.isEmpty()) throw IllegalArgumentException("API key is required")
        if (cleanSecret.length > 512 || cleanSecret.any { it.isWhitespace() || it.isISOControl() }) {
            throw IllegalArgumentException("API key must be a single line of at most 512 characters without whitespace")
        }
        val cleanMeta = validateVoiceKeyMeta(meta)
        val map = readLocked()
        val list = map.getOrPut(cleanProvider) { ArrayList() }
        if (list.size >= VOICE_KEY_MAX_PER_PROVIDER) {
            throw IllegalArgumentException("at most $VOICE_KEY_MAX_PER_PROVIDER keys per provider")
        }
        var id: String
        do {
            id = UUID.randomUUID().toString().replace("-", "").take(8)
        } while (list.any { it.id == id })
        val cleanLabel = label?.trim().orEmpty().ifEmpty { "Key ${list.size + 1}" }.take(64)
        val entry = VoiceKeyEntry(cleanProvider, id, cleanLabel, cleanSecret, cleanMeta)
        list.add(entry)
        runCatching { writeLocked(map) }.onFailure {
            list.remove(entry)
            throw IllegalStateException("Could not store the API key securely: ${it.message ?: "keystore error"}")
        }
        entry
    }

    fun remove(provider: String, id: String): Boolean = synchronized(lock) {
        val cleanProvider = provider.trim().lowercase(Locale.ROOT)
        val map = readLocked()
        val list = map[cleanProvider] ?: return false
        val removed = list.removeAll { it.id == id }
        if (removed) {
            cooldowns.remove(cooldownKey(cleanProvider, id))
            if (list.isEmpty()) map.remove(cleanProvider)
            writeLocked(map)
        }
        removed
    }

    fun entries(provider: String): List<VoiceKeyEntry> = synchronized(lock) {
        readLocked()[provider]?.toList().orEmpty()
    }

    fun providersWithKeys(): Set<String> = synchronized(lock) {
        readLocked().filterValues { it.isNotEmpty() }.keys.toSet()
    }

    /** Providers with at least one key not currently cooling down; used to pick the fallback chain. */
    fun providersWithReadyKeys(now: Long = System.currentTimeMillis()): Set<String> = synchronized(lock) {
        readLocked().filter { (provider, list) ->
            list.any { entry -> (cooldowns[cooldownKey(provider, entry.id)] ?: 0L) <= now }
        }.keys.toSet()
    }

    /** Keys not cooling down, in insertion order; a provider with no ready key is skipped. */
    fun ordered(provider: String, now: Long = System.currentTimeMillis()): List<VoiceKeyEntry> = synchronized(lock) {
        readLocked()[provider].orEmpty().filter { entry ->
            val target = cooldowns[cooldownKey(provider, entry.id)] ?: 0L
            target <= now
        }
    }

    fun reportSuccess(provider: String, id: String) {
        cooldowns.remove(cooldownKey(provider, id))
    }

    fun reportFailure(provider: String, id: String, status: Int): Long {
        val wait = voiceKeyCooldownMs(status)
        if (wait > 0) cooldowns[cooldownKey(provider, id)] = System.currentTimeMillis() + wait
        return wait
    }

    fun maskedFor(provider: String): JSONArray = synchronized(lock) {
        val now = System.currentTimeMillis()
        val array = JSONArray()
        readLocked()[provider].orEmpty().forEach { entry ->
            val until = cooldowns[cooldownKey(provider, entry.id)] ?: 0L
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("label", entry.label)
                    .put("masked", maskVoiceSecret(entry.secret))
                    .put("meta", entry.meta)
                    .put("cooldownSec", if (until > now) (until - now + 999) / 1000 else 0),
            )
        }
        array
    }

    fun maskedJson(): JSONObject = synchronized(lock) {
        val root = JSONObject()
        readLocked().keys.sorted().forEach { provider ->
            val array = maskedFor(provider)
            if (array.length() > 0) root.put(provider, array)
        }
        root
    }
}

internal data class VoiceRequestSpec(
    val method: String = "POST",
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val bodyType: String = "template",
    val body: String? = null,
    val fields: Map<String, String> = emptyMap(),
    val fileField: String = "file",
    val fileFilename: String = "speech.wav",
    val fileContentType: String = "audio/wav",
    val responsePath: String? = null,
    val responseEncoding: String = "raw",
    val responseTextPath: String? = null,
    val responseLanguagePath: String? = null,
    val responseStatusPath: String? = null,
    val responseStatusOk: String? = null,
)

internal data class VoiceProviderSpec(
    val id: String,
    val priority: Int = 100,
    val languages: List<String> = emptyList(),
    val defaultLanguage: String? = null,
    val defaultVoice: String? = null,
    val voices: Map<String, String> = emptyMap(),
    val tts: VoiceRequestSpec? = null,
    val stt: VoiceRequestSpec? = null,
) {
    fun voiceForLanguage(languageTag: String?): String? {
        if (voices.isEmpty()) return null
        val wanted = normalizeVoiceLanguageTag(languageTag)
        if (wanted.isEmpty()) return null
        val base = wanted.substringBefore('-')
        exactVoice(wanted)?.let { return it }
        if (base != wanted) exactVoice(base)?.let { return it }
        return voices.entries.firstOrNull { (key, _) ->
            val normalized = normalizeVoiceLanguageTag(key)
            normalized.substringBefore('-') == base
        }?.value
    }

    private fun exactVoice(normalizedTag: String): String? =
        voices.entries.firstOrNull { normalizeVoiceLanguageTag(it.key) == normalizedTag }?.value
}

private fun voiceJsonPathParts(path: String): List<String> {
    val parts = path.trim().split('.').filter { it.isNotEmpty() }
    if (parts.isEmpty() || parts.size > 16 || parts.any { !VOICE_PATH_PART.matches(it) }) {
        throw IllegalArgumentException("response path must be dot-separated keys or array indexes such as results.0.alternatives.0.transcript")
    }
    return parts
}

private fun validateVoiceTemplate(template: String, field: String, allowedVars: Set<String>) {
    if (template.length > VOICE_MAX_TEMPLATE_CHARS) {
        throw IllegalArgumentException("$field must be at most $VOICE_MAX_TEMPLATE_CHARS characters")
    }
    var index = 0
    while (true) {
        val open = template.indexOf("{{", index)
        if (open < 0) break
        val close = template.indexOf("}}", open + 2)
        if (close < 0) throw IllegalArgumentException("$field has an unclosed {{ placeholder")
        val inner = template.substring(open + 2, close).trim()
        if (inner.isEmpty()) throw IllegalArgumentException("$field has an empty {{ }} placeholder")
        val parts = inner.split(':')
        val name = parts[0].trim()
        if (!VOICE_TEMPLATE_NAME.matches(name)) {
            throw IllegalArgumentException("$field placeholder '$name' is invalid")
        }
        val isMeta = name.startsWith("meta.") && name.length > "meta.".length
        if (!isMeta && name !in allowedVars) {
            val known = (allowedVars + "meta.<name>").sorted().joinToString(", ")
            throw IllegalArgumentException("$field placeholder '$name' is not one of: $known")
        }
        for (rawFilter in parts.drop(1)) {
            val filter = rawFilter.trim().lowercase(Locale.ROOT)
            if (filter !in VOICE_TEMPLATE_FILTERS) {
                throw IllegalArgumentException("$field placeholder filter '$rawFilter' must be one of $VOICE_TEMPLATE_FILTERS")
            }
        }
        index = close + 2
    }
}

private fun parseOptionalString(raw: JSONObject, key: String, max: Int, ttsField: String): String? {
    if (!raw.has(key) || raw.isNull(key)) return null
    val value = raw.opt(key)
    if (value !is String) throw IllegalArgumentException("$ttsField.$key must be a string")
    val trimmed = value.trim()
    if (trimmed.length > max) throw IllegalArgumentException("$ttsField.$key must be at most $max characters")
    return trimmed.ifEmpty { null }
}

private fun parseHeaders(raw: JSONObject, field: String, allowedVars: Set<String>): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    val seen = HashSet<String>()
    if (raw.length() > 32) throw IllegalArgumentException("$field accepts at most 32 headers")
    for (name in raw.keys()) {
        if (!VOICE_HEADER_NAME.matches(name)) throw IllegalArgumentException("$field header name '$name' is invalid")
        val folded = name.lowercase(Locale.ROOT)
        if (!seen.add(folded)) throw IllegalArgumentException("$field has duplicate header '$name'")
        val value = raw.opt(name)
        if (value !is String) throw IllegalArgumentException("$field.$name header must be a string")
        if (value.length > 4096 || value.any { it == '\r' || it == '\n' || it.isISOControl() && it != '\t' }) {
            throw IllegalArgumentException("$field.$name header must be one line of at most 4096 characters")
        }
        validateVoiceTemplate(value, "$field.$name", allowedVars)
        headers[name] = value
    }
    return headers
}

private fun parseTemplateMap(
    raw: JSONObject,
    field: String,
    maxEntries: Int,
    maxValue: Int,
    allowedVars: Set<String>,
): Map<String, String> {
    if (raw.length() > maxEntries) throw IllegalArgumentException("$field accepts at most $maxEntries entries")
    val out = LinkedHashMap<String, String>()
    for (name in raw.keys()) {
        if (!Regex("^[A-Za-z0-9_.-]{1,64}$").matches(name)) {
            throw IllegalArgumentException("$field name '$name' must use letters, digits, '.', '_' or '-'")
        }
        val value = raw.opt(name)
        if (value !is String) throw IllegalArgumentException("$field.$name must be a string")
        if (value.length > maxValue) throw IllegalArgumentException("$field.$name must be at most $maxValue characters")
        validateVoiceTemplate(value, "$field.$name", allowedVars)
        out[name] = value
    }
    return out
}

private fun rejectUnknownKeys(raw: JSONObject, allowed: Set<String>, field: String) {
    for (key in raw.keys()) {
        if (key !in allowed) throw IllegalArgumentException("$field has unknown field '$key' (allowed: ${allowed.sorted().joinToString(", ")})")
    }
}

private fun parseRequestBase(
    raw: JSONObject,
    field: String,
    allowedVars: Set<String>,
): Triple<String, String, Map<String, String>> {
    val method = raw.optString("method", "POST").trim().uppercase(Locale.ROOT)
    if (method !in setOf("GET", "POST", "PUT", "PATCH")) {
        throw IllegalArgumentException("$field.method must be GET, POST, PUT or PATCH")
    }
    val url = raw.optString("url", "").trim()
    if (url.isEmpty() || url.length > 2048) throw IllegalArgumentException("$field.url is required and must be at most 2048 characters")
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
        throw IllegalArgumentException("$field.url must start with http:// or https://")
    }
    if (url.any { it.isISOControl() || it == ' ' }) {
        throw IllegalArgumentException("$field.url must not contain spaces or control characters; use a :url filter for values")
    }
    validateVoiceTemplate(url, "$field.url", allowedVars)
    val headersRaw = if (raw.has("headers")) {
        raw.optJSONObject("headers") ?: throw IllegalArgumentException("$field.headers must be an object of header name to template")
    } else {
        JSONObject()
    }
    val headers = parseHeaders(headersRaw, "$field.headers", allowedVars)
    return Triple(method, url, headers)
}

private fun parseTtsSpec(raw: JSONObject, field: String): VoiceRequestSpec {
    rejectUnknownKeys(
        raw,
        setOf("method", "url", "headers", "body", "responsePath", "responseEncoding"),
        field,
    )
    val (method, url, headers) = parseRequestBase(raw, field, VOICE_TTS_TEMPLATE_VARS)
    val body = if (raw.has("body") && !raw.isNull("body")) {
        val value = raw.opt("body")
        if (value !is String) throw IllegalArgumentException("$field.body must be a string template")
        if (value.length > VOICE_MAX_TEMPLATE_CHARS) {
            throw IllegalArgumentException("$field.body must be at most $VOICE_MAX_TEMPLATE_CHARS characters")
        }
        validateVoiceTemplate(value, "$field.body", VOICE_TTS_TEMPLATE_VARS)
        value
    } else {
        null
    }
    if (method == "GET" && body != null) {
        throw IllegalArgumentException("$field.body cannot be used with GET")
    }
    val responsePath = parseOptionalString(raw, "responsePath", 256, field)?.also { voiceJsonPathParts(it) }
    val encodingRaw = parseOptionalString(raw, "responseEncoding", 16, field)?.lowercase(Locale.ROOT)
    val encoding = encodingRaw ?: if (responsePath != null) "base64" else "raw"
    if (encoding != "raw" && encoding != "base64") {
        throw IllegalArgumentException("$field.responseEncoding must be raw or base64")
    }
    return VoiceRequestSpec(
        method = method,
        url = url,
        headers = headers,
        bodyType = "template",
        body = body,
        responsePath = responsePath,
        responseEncoding = encoding,
    )
}

private fun parseSttSpec(raw: JSONObject, field: String): VoiceRequestSpec {
    rejectUnknownKeys(
        raw,
        setOf(
            "method", "url", "headers", "bodyType", "body", "fields", "file",
            "responseTextPath", "responseLanguagePath", "responseStatusPath", "responseStatusOk",
        ),
        field,
    )
    val (method, url, headers) = parseRequestBase(raw, field, VOICE_STT_TEMPLATE_VARS)
    val bodyType = raw.optString("bodyType", "template").trim().lowercase(Locale.ROOT)
    if (bodyType !in setOf("template", "multipart", "binary")) {
        throw IllegalArgumentException("$field.bodyType must be template, multipart or binary")
    }
    val body = if (raw.has("body") && !raw.isNull("body")) {
        val value = raw.opt("body")
        if (value !is String) throw IllegalArgumentException("$field.body must be a string template")
        if (value.length > VOICE_MAX_TEMPLATE_CHARS) {
            throw IllegalArgumentException("$field.body must be at most $VOICE_MAX_TEMPLATE_CHARS characters")
        }
        validateVoiceTemplate(value, "$field.body", VOICE_STT_TEMPLATE_VARS)
        value
    } else {
        null
    }
    if (bodyType != "template" && body != null) {
        throw IllegalArgumentException("$field.body is only used when bodyType is template")
    }
    if (bodyType == "template" && method == "GET" && !body.isNullOrEmpty()) {
        throw IllegalArgumentException("$field.body cannot be used with GET")
    }
    if (method == "GET" && bodyType != "template") {
        throw IllegalArgumentException("$field.bodyType $bodyType requires a request body method (POST, PUT or PATCH)")
    }
    val fields = if (raw.has("fields")) {
        val fieldsRaw = raw.optJSONObject("fields") ?: throw IllegalArgumentException("$field.fields must be an object of field name to template")
        if (bodyType != "multipart" && fieldsRaw.length() > 0) {
            throw IllegalArgumentException("$field.fields is only used when bodyType is multipart")
        }
        parseTemplateMap(fieldsRaw, "$field.fields", 64, 8192, VOICE_STT_TEMPLATE_VARS)
    } else {
        emptyMap()
    }
    var fileField = "file"
    var fileFilename = "speech.wav"
    var fileContentType = "audio/wav"
    if (raw.has("file") && !raw.isNull("file")) {
        if (bodyType != "multipart") throw IllegalArgumentException("$field.file is only used when bodyType is multipart")
        val fileRaw = raw.optJSONObject("file") ?: throw IllegalArgumentException("$field.file must be an object")
        rejectUnknownKeys(fileRaw, setOf("field", "filename", "contentType"), "$field.file")
        fileRaw.optString("field").trim().takeIf { it.isNotEmpty() }?.let { value ->
            if (!Regex("^[A-Za-z0-9_.-]{1,64}$").matches(value)) throw IllegalArgumentException("$field.file.field is invalid")
            fileField = value
        }
        fileRaw.optString("filename").trim().takeIf { it.isNotEmpty() }?.let { value ->
            if (!Regex("^[A-Za-z0-9_.-]{1,128}$").matches(value)) throw IllegalArgumentException("$field.file.filename is invalid")
            fileFilename = value
        }
        fileRaw.optString("contentType").trim().takeIf { it.isNotEmpty() }?.let { value ->
            if (value.length > 128 || value.contains('\r') || value.contains('\n')) {
                throw IllegalArgumentException("$field.file.contentType is invalid")
            }
            fileContentType = value
        }
    }
    val textPath = parseOptionalString(raw, "responseTextPath", 256, field)?.also { voiceJsonPathParts(it) }
    val languagePath = parseOptionalString(raw, "responseLanguagePath", 256, field)?.also { voiceJsonPathParts(it) }
    val statusPath = parseOptionalString(raw, "responseStatusPath", 256, field)?.also { voiceJsonPathParts(it) }
    val statusOk = parseOptionalString(raw, "responseStatusOk", 128, field)
    if ((statusPath == null) != (statusOk == null)) {
        throw IllegalArgumentException("$field.responseStatusPath and responseStatusOk must be set together")
    }
    return VoiceRequestSpec(
        method = method,
        url = url,
        headers = headers,
        bodyType = bodyType,
        body = body,
        fields = fields,
        fileField = fileField,
        fileFilename = fileFilename,
        fileContentType = fileContentType,
        responseTextPath = textPath,
        responseLanguagePath = languagePath,
        responseStatusPath = statusPath,
        responseStatusOk = statusOk,
    )
}

internal fun parseVoiceProviderSpec(raw: JSONObject): VoiceProviderSpec {
    rejectUnknownKeys(
        raw,
        setOf("id", "priority", "languages", "defaultLanguage", "defaultVoice", "voices", "tts", "stt"),
        "provider",
    )
    val id = validateVoiceProviderId(raw.optString("id", ""))
    val priority = if (raw.has("priority") && !raw.isNull("priority")) {
        val value = raw.opt("priority")
        if (value !is Number || value.toDouble() != value.toInt().toDouble()) {
            throw IllegalArgumentException("$id.priority must be an integer")
        }
        value.toInt().also {
            if (it !in 0..100_000) throw IllegalArgumentException("$id.priority must be 0 to 100000")
        }
    } else {
        100
    }
    val languages = ArrayList<String>()
    if (raw.has("languages") && !raw.isNull("languages")) {
        val array = raw.opt("languages")
        if (array !is JSONArray) throw IllegalArgumentException("$id.languages must be an array of language tags")
        if (array.length() > 64) throw IllegalArgumentException("$id.languages accepts at most 64 entries")
        for (index in 0 until array.length()) {
            val item = array.opt(index) as? String
                ?: throw IllegalArgumentException("$id.languages[$index] must be a string")
            val clean = item.trim()
            if (clean.isEmpty() || clean.length > 64 || !Regex("^[A-Za-z0-9_-]{2,64}$").matches(clean)) {
                throw IllegalArgumentException("$id.languages[$index] '$item' is not a language tag")
            }
            languages.add(clean)
        }
    }
    val defaultLanguage = parseOptionalString(raw, "defaultLanguage", 64, id)
    val defaultVoice = parseOptionalString(raw, "defaultVoice", 256, id)
    val voices = if (raw.has("voices") && !raw.isNull("voices")) {
        val voicesRaw = raw.optJSONObject("voices") ?: throw IllegalArgumentException("$id.voices must be an object of language tag to voice name")
        if (voicesRaw.length() > 128) throw IllegalArgumentException("$id.voices accepts at most 128 entries")
        val map = LinkedHashMap<String, String>()
        for (key in voicesRaw.keys()) {
            val value = voicesRaw.opt(key)
            if (value !is String) throw IllegalArgumentException("$id.voices.$key must be a string")
            if (value.length > 256) throw IllegalArgumentException("$id.voices.$key must be at most 256 characters")
            map[key.trim()] = value.trim()
        }
        map
    } else {
        emptyMap()
    }
    val tts = if (raw.has("tts") && !raw.isNull("tts")) {
        val ttsRaw = raw.optJSONObject("tts") ?: throw IllegalArgumentException("$id.tts must be an object")
        parseTtsSpec(ttsRaw, "$id.tts")
    } else {
        null
    }
    val stt = if (raw.has("stt") && !raw.isNull("stt")) {
        val sttRaw = raw.optJSONObject("stt") ?: throw IllegalArgumentException("$id.stt must be an object")
        parseSttSpec(sttRaw, "$id.stt")
    } else {
        null
    }
    if (tts == null && stt == null) {
        throw IllegalArgumentException("provider $id must define tts, stt or both")
    }
    return VoiceProviderSpec(id, priority, languages, defaultLanguage, defaultVoice, voices, tts, stt)
}

private fun headersJson(headers: Map<String, String>): JSONObject = JSONObject().also { obj ->
    headers.forEach { (name, value) -> obj.put(name, value) }
}

private fun ttsJson(spec: VoiceRequestSpec): JSONObject = JSONObject()
    .put("method", spec.method)
    .put("url", spec.url)
    .put("headers", headersJson(spec.headers))
    .apply { spec.body?.let { put("body", it) } }
    .apply { spec.responsePath?.let { put("responsePath", it) } }
    .put("responseEncoding", spec.responseEncoding)

private fun sttJson(spec: VoiceRequestSpec): JSONObject = JSONObject()
    .put("method", spec.method)
    .put("url", spec.url)
    .put("headers", headersJson(spec.headers))
    .put("bodyType", spec.bodyType)
    .apply { spec.body?.let { put("body", it) } }
    .apply {
        if (spec.fields.isNotEmpty()) {
            val fields = JSONObject()
            spec.fields.forEach { (name, value) -> fields.put(name, value) }
            put("fields", fields)
        }
    }
    .apply {
        if (spec.bodyType == "multipart") {
            put(
                "file",
                JSONObject()
                    .put("field", spec.fileField)
                    .put("filename", spec.fileFilename)
                    .put("contentType", spec.fileContentType),
            )
        }
    }
    .apply { spec.responseTextPath?.let { put("responseTextPath", it) } }
    .apply { spec.responseLanguagePath?.let { put("responseLanguagePath", it) } }
    .apply { spec.responseStatusPath?.let { put("responseStatusPath", it) } }
    .apply { spec.responseStatusOk?.let { put("responseStatusOk", it) } }

internal fun VoiceProviderSpec.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("priority", priority)
    .put("languages", JSONArray().also { array -> languages.forEach { array.put(it) } })
    .put("defaultLanguage", defaultLanguage ?: JSONObject.NULL)
    .put("defaultVoice", defaultVoice ?: JSONObject.NULL)
    .apply {
        if (voices.isNotEmpty()) {
            val map = JSONObject()
            voices.forEach { (key, value) -> map.put(key, value) }
            put("voices", map)
        }
    }
    .apply { tts?.let { put("tts", ttsJson(it)) } }
    .apply { stt?.let { put("stt", sttJson(it)) } }

/** Harness-written HTTP speech provider definitions; no vendor is named in the app. */
internal class VoiceProviderRegistry(context: Context) {
    private val file = File(context.applicationContext.filesDir, VOICE_PROVIDER_FILE)
    private val lock = Any()
    private var cache: MutableMap<String, VoiceProviderSpec>? = null

    private fun readLocked(): MutableMap<String, VoiceProviderSpec> {
        cache?.let { return it }
        val loaded = LinkedHashMap<String, VoiceProviderSpec>()
        if (file.isFile) {
            runCatching {
                val root = JSONObject(file.readText())
                val providers = root.optJSONObject("providers") ?: return@runCatching
                for (id in providers.keys()) {
                    val item = providers.optJSONObject(id) ?: continue
                    runCatching { parseVoiceProviderSpec(item) }.getOrNull()?.let { spec ->
                        loaded[spec.id] = spec
                    }
                }
            }
        }
        cache = loaded
        return loaded
    }

    private fun writeLocked(map: Map<String, VoiceProviderSpec>) {
        val providers = JSONObject()
        map.keys.sorted().forEach { id -> map[id]?.let { providers.put(id, it.toJson()) } }
        val root = JSONObject().put("version", 1).put("providers", providers)
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(root.toString())
        if (!temp.renameTo(file)) {
            file.writeText(root.toString())
            temp.delete()
        }
    }

    fun all(): List<VoiceProviderSpec> = synchronized(lock) {
        readLocked().values.toList().sortedWith(compareBy<VoiceProviderSpec> { it.priority }.thenBy { it.id })
    }

    fun get(id: String): VoiceProviderSpec? = synchronized(lock) {
        readLocked()[id.trim().lowercase(Locale.ROOT)]
    }

    fun upsert(raw: JSONObject): VoiceProviderSpec = synchronized(lock) {
        val spec = parseVoiceProviderSpec(raw)
        val map = readLocked()
        if (!map.containsKey(spec.id) && map.size >= VOICE_MAX_PROVIDERS) {
            throw IllegalArgumentException("at most $VOICE_MAX_PROVIDERS cloud voice providers")
        }
        map[spec.id] = spec
        writeLocked(map)
        spec
    }

    /** Validates every spec before writing once, so a bad entry never leaves an earlier one applied. */
    fun upsertAll(raws: List<JSONObject>): List<VoiceProviderSpec> = synchronized(lock) {
        val specs = raws.mapIndexed { index, raw ->
            try {
                parseVoiceProviderSpec(raw)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("providers[$index]: ${e.message}")
            }
        }
        val map = LinkedHashMap(readLocked())
        for (spec in specs) map[spec.id] = spec
        if (map.size > VOICE_MAX_PROVIDERS) {
            throw IllegalArgumentException("at most $VOICE_MAX_PROVIDERS cloud voice providers")
        }
        writeLocked(map)
        specs
    }

    fun remove(id: String): Boolean = synchronized(lock) {
        val clean = validateVoiceProviderId(id)
        val map = readLocked()
        val removed = map.remove(clean) != null
        if (removed) writeLocked(map)
        removed
    }

    /** Validates every id before removing any, so a typo leaves the others in place. */
    fun removeAll(ids: List<String>): List<String> = synchronized(lock) {
        val cleanIds = ids.map { validateVoiceProviderId(it) }.distinct()
        val map = readLocked()
        val removed = cleanIds.filter { map.remove(it) != null }
        if (removed.isNotEmpty()) writeLocked(map)
        removed
    }

    fun toJson(): JSONObject = synchronized(lock) {
        val providers = JSONObject()
        readLocked().values
            .sortedWith(compareBy<VoiceProviderSpec> { it.priority }.thenBy { it.id })
            .forEach { providers.put(it.id, it.toJson()) }
        JSONObject().put("providers", providers)
    }
}

internal fun voiceTemplateJsonEscape(text: String): String = buildString(text.length + 8) {
    for (ch in text) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch < ' ') append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else append(ch)
        }
    }
}

internal fun voiceTemplateXmlEscape(text: String): String = buildString(text.length + 8) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

private fun decodeVoiceBase64(value: String): ByteArray =
    Base64.getDecoder().decode(value.filterNot { it.isWhitespace() })

private fun applyVoiceTemplateFilter(value: String, filter: String): String = when (filter) {
    "json" -> voiceTemplateJsonEscape(value)
    "xml" -> voiceTemplateXmlEscape(value)
    "url" -> URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    "base64" -> Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    "lower" -> value.lowercase(Locale.ROOT)
    "upper" -> value.uppercase(Locale.ROOT)
    else -> throw VoiceHttpException(400, "unknown template filter '$filter'")
}

/** Renders `{{name}}` and `{{name:json|xml|url|base64|lower|upper}}` placeholders. */
internal fun renderVoiceTemplate(template: String, vars: Map<String, String>): String {
    if (!template.contains("{{")) return template
    val out = StringBuilder(template.length + 32)
    var index = 0
    while (index < template.length) {
        val open = template.indexOf("{{", index)
        if (open < 0) {
            out.append(template, index, template.length)
            break
        }
        out.append(template, index, open)
        val close = template.indexOf("}}", open + 2)
        if (close < 0) throw VoiceHttpException(400, "request template has an unclosed placeholder")
        val inner = template.substring(open + 2, close).trim()
        if (inner.isEmpty()) throw VoiceHttpException(400, "request template has an empty placeholder")
        val parts = inner.split(':')
        var value = vars[parts[0].trim()].orEmpty()
        for (rawFilter in parts.drop(1)) {
            value = applyVoiceTemplateFilter(value, rawFilter.trim().lowercase(Locale.ROOT))
        }
        out.append(value)
        index = close + 2
    }
    return out.toString()
}

internal fun voiceJsonPath(root: Any?, path: String?): Any? {
    val clean = path?.trim().orEmpty()
    if (clean.isEmpty()) return root
    var node: Any? = root
    for (part in clean.split('.')) {
        if (part.isEmpty()) return null
        val next = when (val current = node) {
            is JSONObject -> if (current.has(part) && !current.isNull(part)) current.opt(part) else null
            is JSONArray -> {
                val position = part.toIntOrNull() ?: return null
                if (position < 0 || position >= current.length()) null else current.opt(position)
            }
            else -> null
        }
        node = next ?: return null
    }
    return node?.takeUnless { it == JSONObject.NULL }
}

private fun flattenVoiceMeta(prefix: String, value: Any?, out: MutableMap<String, String>) {
    when (value) {
        is JSONObject -> for (key in value.keys()) {
            if (!Regex("^[A-Za-z0-9_.-]{1,64}$").matches(key)) continue
            val child = if (prefix.isEmpty()) key else "$prefix.$key"
            flattenVoiceMeta(child, value.opt(key), out)
        }
        is String, is Number, is Boolean -> if (prefix.isNotEmpty()) out[prefix] = value.toString()
    }
}

private fun formatVoiceNumber(value: Double): String {
    val formatted = String.format(Locale.ROOT, "%.3f", value)
    val trimmed = formatted.trimEnd('0').trimEnd('.')
    return if (trimmed == "-0" || trimmed.isEmpty()) "0" else trimmed
}

private fun signedVoicePercent(delta: Double): String {
    val pct = (delta * 100).roundToInt()
    return when {
        pct > 0 -> "+$pct%"
        pct < 0 -> "$pct%"
        else -> "0%"
    }
}

internal data class CloudSpeech(
    val provider: String,
    val keyId: String,
    val bytes: ByteArray,
)

internal data class CloudTranscript(
    val provider: String,
    val keyId: String,
    val text: String,
    val language: String?,
)

internal data class PcmAudio(val sampleRate: Int, val channels: Int, val pcm: ByteArray)

internal object WavCodec {
    fun encode(pcm: ByteArray, sampleRate: Int, channels: Int = 1): ByteArray {
        val out = ByteArray(44 + pcm.size)
        fun ascii(offset: Int, text: String) {
            for (i in text.indices) out[offset + i] = text[i].code.toByte()
        }
        fun le16(offset: Int, value: Int) {
            out[offset] = (value and 0xff).toByte()
            out[offset + 1] = ((value shr 8) and 0xff).toByte()
        }
        fun le32(offset: Int, value: Int) {
            out[offset] = (value and 0xff).toByte()
            out[offset + 1] = ((value shr 8) and 0xff).toByte()
            out[offset + 2] = ((value shr 16) and 0xff).toByte()
            out[offset + 3] = ((value shr 24) and 0xff).toByte()
        }
        val byteRate = sampleRate * channels * 2
        ascii(0, "RIFF")
        le32(4, 36 + pcm.size)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        le32(16, 16)
        le16(20, 1)
        le16(22, channels)
        le32(24, sampleRate)
        le32(28, byteRate)
        le16(32, channels * 2)
        le16(34, 16)
        ascii(36, "data")
        le32(40, pcm.size)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    fun parse(bytes: ByteArray): PcmAudio? {
        if (bytes.size < 44) return null
        fun ascii(offset: Int) = String(bytes, offset, 4, Charsets.US_ASCII)
        if (ascii(0) != "RIFF" || ascii(8) != "WAVE") return null
        fun le16(offset: Int) = (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
        fun le32(offset: Int): Long {
            val a = bytes[offset].toLong() and 0xff
            val b = (bytes[offset + 1].toLong() and 0xff) shl 8
            val c = (bytes[offset + 2].toLong() and 0xff) shl 16
            val d = (bytes[offset + 3].toLong() and 0xff) shl 24
            return a or b or c or d
        }
        var pos = 12
        var channels = 0
        var sampleRate = 0
        var bits = 0
        var format = 0
        var dataStart = -1
        var dataLength = 0
        while (pos + 8 <= bytes.size) {
            val id = ascii(pos)
            val size = le32(pos + 4)
            val body = pos + 8
            if (size < 0 || size > bytes.size.toLong()) {
                if (id == "data") {
                    dataStart = body
                    dataLength = bytes.size - body
                }
                break
            }
            if (id == "fmt " && body + 16 <= bytes.size) {
                format = le16(body)
                channels = le16(body + 2)
                sampleRate = le32(body + 4).toInt()
                bits = le16(body + 14)
            } else if (id == "data") {
                dataStart = body
                dataLength = minOf(size, (bytes.size - body).toLong()).toInt()
                break
            }
            val next = body + size.toInt() + (size.toInt() and 1)
            if (next <= pos) break
            pos = next
        }
        if (dataStart < 0 || format != 1 || bits != 16 || channels !in 1..2 || sampleRate !in 8000..96000) return null
        return PcmAudio(sampleRate, channels, bytes.copyOfRange(dataStart, dataStart + dataLength))
    }
}

internal fun chunkTextForCloudTts(text: String, maxChars: Int = VOICE_TTS_CHUNK_CHARS): List<String> {
    require(maxChars >= 2) { "maxChars must be at least 2" }
    val trimmed = text.trim()
    if (trimmed.length <= maxChars) return listOf(trimmed)
    val out = ArrayList<String>()
    var rest = trimmed
    while (rest.length > maxChars) {
        val window = rest.substring(0, maxChars)
        val boundary = window.indexOfLast {
            it == '\n' || it == '.' || it == '!' || it == '?' || it == '।' || it == ';' || it == ' '
        }
        val cut = if (boundary >= maxChars / 2) boundary + 1 else maxChars
        val piece = rest.substring(0, cut).trim()
        if (piece.isNotEmpty()) out.add(piece)
        rest = rest.substring(cut).trimStart()
    }
    if (rest.isNotEmpty()) out.add(rest)
    return out
}

/** Executes harness-defined HTTP speech providers. No vendor-specific branch lives here. */
internal object CloudVoiceClient {
    private data class HttpResult(val status: Int, val bytes: ByteArray)

    private fun errorDetail(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        val json = runCatching { JSONObject(text) }.getOrNull()
        if (json != null) {
            val error = json.optJSONObject("error")
            val message = error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optString("detail").takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
                ?: error?.optString("status")?.takeIf { it.isNotBlank() }
            if (message != null) return message.take(200)
        }
        return text.trim().replace(Regex("\\s+"), " ").take(160)
    }

    private fun checkStatus(providerId: String, result: HttpResult) {
        if (result.status in 200..299) return
        val detail = errorDetail(result.bytes)
        val suffix = if (detail.isNotEmpty()) ": $detail" else ""
        val message = when (result.status) {
            401, 403 -> "$providerId rejected the API key (${result.status})$suffix"
            402 -> "$providerId quota or billing limit reached (402)$suffix"
            429 -> "$providerId rate limit or quota reached (429)$suffix"
            else -> "$providerId returned HTTP ${result.status}$suffix"
        }
        throw VoiceHttpException(result.status, message)
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        readTimeoutMs: Int,
        cancelled: AtomicBoolean?,
        onConnection: (HttpURLConnection?) -> Unit,
    ): HttpResult {
        if (cancelled?.get() == true) throw VoiceHttpException(499, "cancelled")
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw VoiceHttpException(400, "invalid provider url")
        }
        try {
            onConnection(connection)
            connection.requestMethod = method
            connection.connectTimeout = 8_000
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null && method != "GET") {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (cancelled?.get() == true) throw VoiceHttpException(499, "cancelled")
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    if (cancelled?.get() == true) throw VoiceHttpException(499, "cancelled")
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > VOICE_HTTP_MAX_RESPONSE) {
                        throw VoiceHttpException(502, "provider response was larger than the limit")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            } ?: ByteArray(0)
            return HttpResult(status, bytes)
        } catch (e: VoiceHttpException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw VoiceHttpException(408, "request timed out")
        } catch (e: Exception) {
            if (cancelled?.get() == true) throw VoiceHttpException(499, "cancelled")
            throw VoiceHttpException(0, e.message ?: "network error")
        } finally {
            onConnection(null)
            connection.disconnect()
        }
    }

    private fun buildVars(
        provider: VoiceProviderSpec,
        key: VoiceKeyEntry,
        language: String,
    ): MutableMap<String, String> {
        val vars = LinkedHashMap<String, String>()
        vars["key"] = key.secret
        vars["language"] = language
        val meta = HashMap<String, String>()
        flattenVoiceMeta("", key.meta, meta)
        for ((name, value) in meta) vars["meta.$name"] = value
        return vars
    }

    private fun executeRequest(
        providerId: String,
        spec: VoiceRequestSpec,
        vars: Map<String, String>,
        binaryBody: ByteArray?,
        multipartWav: ByteArray?,
        readTimeoutMs: Int,
        cancelled: AtomicBoolean?,
        onConnection: (HttpURLConnection?) -> Unit,
    ): HttpResult {
        if (cancelled?.get() == true) throw VoiceHttpException(499, "cancelled")
        val url = renderVoiceTemplate(spec.url, vars).trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw VoiceHttpException(400, "$providerId url must start with http:// or https://")
        }
        if (url.length > 4096 || url.any { it.isISOControl() || it == ' ' }) {
            throw VoiceHttpException(400, "$providerId rendered url contained spaces or control characters")
        }
        val headers = LinkedHashMap<String, String>()
        for ((name, template) in spec.headers) {
            val value = renderVoiceTemplate(template, vars)
            if (value.any { it == '\r' || it == '\n' || it.isISOControl() && it != '\t' }) {
                throw VoiceHttpException(400, "$providerId header $name contained a newline or control character")
            }
            headers[name] = value
        }
        var body: ByteArray? = null
        if (multipartWav != null) {
            var boundary = "----tessera" + UUID.randomUUID().toString().replace("-", "")
            val contentTypeKey = headers.keys.firstOrNull { it.equals("Content-Type", ignoreCase = true) }
            if (contentTypeKey == null) {
                headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
            } else {
                val existing = headers.getValue(contentTypeKey)
                if (existing.isBlank()) {
                    headers[contentTypeKey] = "multipart/form-data; boundary=$boundary"
                } else {
                    val match = MULTIPART_BOUNDARY.find(existing)
                    if (match != null) {
                        val supplied = match.groupValues[1].ifEmpty { match.groupValues[2] }
                        if (!MULTIPART_BOUNDARY_TOKEN.matches(supplied)) {
                            throw VoiceHttpException(400, "$providerId multipart boundary in Content-Type is invalid")
                        }
                        boundary = supplied
                    } else if (existing.contains("boundary=", ignoreCase = true)) {
                        throw VoiceHttpException(400, "$providerId multipart boundary in Content-Type is invalid")
                    } else {
                        headers[contentTypeKey] = existing.trimEnd().trimEnd(';').trimEnd() + "; boundary=$boundary"
                    }
                }
            }
            val out = ByteArrayOutputStream()
            fun write(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
            for ((name, template) in spec.fields) {
                val value = renderVoiceTemplate(template, vars)
                write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
            }
            write(
                "--$boundary\r\nContent-Disposition: form-data; name=\"${spec.fileField}\"; " +
                    "filename=\"${spec.fileFilename}\"\r\nContent-Type: ${spec.fileContentType}\r\n\r\n",
            )
            out.write(multipartWav)
            write("\r\n--$boundary--\r\n")
            body = out.toByteArray()
        } else if (binaryBody != null) {
            body = binaryBody
        } else if (spec.method != "GET" && spec.body != null) {
            body = renderVoiceTemplate(spec.body, vars).toByteArray(Charsets.UTF_8)
        }
        return request(spec.method, url, headers, body, readTimeoutMs, cancelled, onConnection)
    }

    private fun extractAudio(providerId: String, spec: VoiceRequestSpec, response: ByteArray): ByteArray {
        val path = spec.responsePath
        if (path.isNullOrBlank()) {
            if (spec.responseEncoding != "base64") return response
            val encoded = String(response, Charsets.UTF_8).trim()
            return runCatching { decodeVoiceBase64(encoded) }
                .getOrElse { throw VoiceHttpException(502, "$providerId returned invalid base64 audio") }
        }
        val root = runCatching { JSONObject(String(response, Charsets.UTF_8)) }
            .getOrElse { throw VoiceHttpException(502, "$providerId returned malformed JSON") }
        val raw = voiceJsonPath(root, path)
        if (raw == null) throw VoiceHttpException(502, "$providerId response had no audio at $path")
        val text = when (raw) {
            is String -> raw.trim()
            is JSONArray -> raw.optString(0).trim()
            else -> raw.toString()
        }
        if (text.isEmpty()) throw VoiceHttpException(502, "$providerId response had empty audio at $path")
        if (spec.responseEncoding != "base64") return text.toByteArray(Charsets.UTF_8)
        return runCatching { decodeVoiceBase64(text) }
            .getOrElse { throw VoiceHttpException(502, "$providerId returned invalid base64 audio") }
    }

    suspend fun synthesize(
        provider: VoiceProviderSpec,
        key: VoiceKeyEntry,
        text: String,
        languageHint: String?,
        voice: String?,
        rate: Double,
        pitch: Double,
        cancelled: AtomicBoolean? = null,
        onConnection: (HttpURLConnection?) -> Unit = {},
    ): ByteArray = withContext(Dispatchers.IO) {
        try {
            val spec = provider.tts ?: throw VoiceHttpException(400, "provider ${provider.id} has no tts profile")
            val language = languageHint?.trim()?.takeIf { it.isNotEmpty() }
                ?: provider.defaultLanguage?.trim()?.takeIf { it.isNotEmpty() }
                ?: ""
            val resolvedVoice = voice?.trim()?.takeIf { it.isNotEmpty() }
                ?: provider.voiceForLanguage(language)?.takeIf { it.isNotEmpty() }
                ?: provider.defaultVoice?.trim().orEmpty()
            val vars = buildVars(provider, key, language)
            vars["text"] = text
            vars["voice"] = resolvedVoice
            vars["rate"] = formatVoiceNumber(rate)
            vars["pitch"] = formatVoiceNumber(pitch)
            vars["rateDelta"] = formatVoiceNumber(rate - 1.0)
            vars["pitchDelta"] = formatVoiceNumber(pitch - 1.0)
            vars["ratePct"] = signedVoicePercent(rate - 1.0)
            vars["pitchPct"] = signedVoicePercent(pitch - 1.0)
            val result = executeRequest(
                provider.id, spec, vars,
                binaryBody = null,
                multipartWav = null,
                readTimeoutMs = 25_000,
                cancelled = cancelled,
                onConnection = onConnection,
            )
            checkStatus(provider.id, result)
            val bytes = extractAudio(provider.id, spec, result.bytes)
            if (WavCodec.parse(bytes) == null) {
                throw VoiceHttpException(502, "${provider.id} returned audio that was not 16-bit PCM WAV")
            }
            bytes
        } catch (e: CancellationException) {
            throw e
        } catch (e: VoiceHttpException) {
            throw VoiceHttpException(e.status, redactVoiceSecret(e.message, key.secret))
        } catch (e: Exception) {
            throw VoiceHttpException(
                502,
                redactVoiceSecret("${provider.id} text-to-speech failed: ${e.message ?: "error"}", key.secret),
            )
        }
    }

    suspend fun transcribe(
        provider: VoiceProviderSpec,
        key: VoiceKeyEntry,
        wav: ByteArray,
        languageHint: String?,
        cancelled: AtomicBoolean? = null,
        onConnection: (HttpURLConnection?) -> Unit = {},
    ): CloudTranscript = withContext(Dispatchers.IO) {
        try {
            val spec = provider.stt ?: throw VoiceHttpException(400, "provider ${provider.id} has no stt profile")
            val language = languageHint?.trim()?.takeIf { it.isNotEmpty() }
                ?: provider.defaultLanguage?.trim()?.takeIf { it.isNotEmpty() }
                ?: ""
            val vars = buildVars(provider, key, language)
            vars["audioBase64"] = Base64.getEncoder().encodeToString(wav)
            vars["audioSize"] = wav.size.toString()
            val result = executeRequest(
                provider.id, spec, vars,
                binaryBody = if (spec.bodyType == "binary") wav else null,
                multipartWav = if (spec.bodyType == "multipart") wav else null,
                readTimeoutMs = 30_000,
                cancelled = cancelled,
                onConnection = onConnection,
            )
            checkStatus(provider.id, result)
            val needsJson = !spec.responseTextPath.isNullOrBlank() ||
                !spec.responseLanguagePath.isNullOrBlank() ||
                !spec.responseStatusPath.isNullOrBlank()
            val root = if (needsJson) {
                runCatching { JSONObject(String(result.bytes, Charsets.UTF_8)) }
                    .getOrElse { throw VoiceHttpException(502, "${provider.id} returned malformed JSON") }
            } else {
                null
            }
            if (spec.responseStatusPath != null && spec.responseStatusOk != null) {
                val status = voiceJsonPath(root, spec.responseStatusPath)?.toString().orEmpty()
                if (!status.equals(spec.responseStatusOk, ignoreCase = true)) {
                    throw VoiceHttpException(422, "${provider.id} recognition status: ${status.ifBlank { "failed" }}")
                }
            }
            val transcript = if (spec.responseTextPath.isNullOrBlank()) {
                String(result.bytes, Charsets.UTF_8).trim()
            } else {
                voiceJsonPath(root, spec.responseTextPath)?.toString()?.trim().orEmpty()
            }
            if (transcript.isEmpty()) throw VoiceHttpException(422, "${provider.id} heard no speech")
            val languageOut = if (spec.responseLanguagePath.isNullOrBlank()) {
                null
            } else {
                voiceJsonPath(root, spec.responseLanguagePath)?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "null" }
            }
            CloudTranscript(provider.id, key.id, transcript, languageOut)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VoiceHttpException) {
            throw VoiceHttpException(e.status, redactVoiceSecret(e.message, key.secret))
        } catch (e: Exception) {
            throw VoiceHttpException(
                502,
                redactVoiceSecret("${provider.id} speech recognition failed: ${e.message ?: "error"}", key.secret),
            )
        }
    }
}
