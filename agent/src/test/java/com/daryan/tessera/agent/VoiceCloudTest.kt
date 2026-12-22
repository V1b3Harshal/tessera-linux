// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Pins the generic HTTP provider schema, templates, ordering, key cooldowns and WAV codec. */
class VoiceCloudTest {
    private fun ttsProvider(id: String, priority: Int, languages: List<String> = emptyList()): VoiceProviderSpec =
        VoiceProviderSpec(
            id = id,
            priority = priority,
            languages = languages,
            tts = VoiceRequestSpec(url = "https://voice.example/tts"),
        )

    private fun fullProviderJson(): JSONObject = JSONObject()
        .put("id", "voice-a")
        .put("priority", 5)
        .put("languages", JSONArray().put("hi-IN").put("en-IN"))
        .put("defaultLanguage", "hi-IN")
        .put("defaultVoice", "speaker-a")
        .put("voices", JSONObject().put("hi-IN", "speaker-a").put("en-IN", "speaker-b"))
        .put(
            "tts",
            JSONObject()
                .put("method", "POST")
                .put("url", "https://tts.example/v1/speak?lang={{language}}")
                .put(
                    "headers",
                    JSONObject()
                        .put("Authorization", "Bearer {{key}}")
                        .put("X-Region", "{{meta.region}}"),
                )
                .put(
                    "body",
                    """{"text":"{{text:json}}","language":"{{language}}","voice":"{{voice}}","rate":"{{ratePct}}","pitch":"{{pitchDelta}}"}""",
                )
                .put("responsePath", "data.audios.0")
                .put("responseEncoding", "base64"),
        )
        .put(
            "stt",
            JSONObject()
                .put("method", "POST")
                .put("url", "https://stt.example/v1/{{meta.region}}/transcribe")
                .put("headers", JSONObject().put("X-Api-Key", "{{key}}"))
                .put("bodyType", "multipart")
                .put("fields", JSONObject().put("language", "{{language}}").put("mode", "transcribe"))
                .put(
                    "file",
                    JSONObject()
                        .put("field", "audio")
                        .put("filename", "clip.wav")
                        .put("contentType", "audio/wav"),
                )
                .put("responseTextPath", "data.results.0.transcript")
                .put("responseLanguagePath", "data.results.0.language")
                .put("responseStatusPath", "data.status")
                .put("responseStatusOk", "success"),
        )

    @Test fun `provider spec parses arbitrary HTTP TTS and STT templates`() {
        val spec = parseVoiceProviderSpec(fullProviderJson())
        assertEquals("voice-a", spec.id)
        assertEquals(5, spec.priority)
        assertEquals(listOf("hi-IN", "en-IN"), spec.languages)
        assertEquals("hi-IN", spec.defaultLanguage)
        assertEquals("speaker-b", spec.voiceForLanguage("en-us"))
        assertEquals("speaker-a", spec.voiceForLanguage("hi"))
        assertNull(spec.voiceForLanguage("fr-FR"))
        val tts = spec.tts!!
        assertEquals("POST", tts.method)
        assertEquals("https://tts.example/v1/speak?lang={{language}}", tts.url)
        assertEquals("Bearer {{key}}", tts.headers["Authorization"])
        assertEquals("base64", tts.responseEncoding)
        assertEquals("data.audios.0", tts.responsePath)
        val stt = spec.stt!!
        assertEquals("multipart", stt.bodyType)
        assertEquals("audio", stt.fileField)
        assertEquals("clip.wav", stt.fileFilename)
        assertEquals("data.results.0.transcript", stt.responseTextPath)
        assertEquals("success", stt.responseStatusOk)
        val roundTrip = parseVoiceProviderSpec(spec.toJson())
        assertEquals(spec, roundTrip)
    }

    @Test fun `provider spec defaults and raw TTS response`() {
        val spec = parseVoiceProviderSpec(
            JSONObject()
                .put("id", "Raw.Voice")
                .put("tts", JSONObject().put("url", "https://voice.example/raw")),
        )
        assertEquals("raw.voice", spec.id)
        assertEquals(100, spec.priority)
        assertTrue(spec.languages.isEmpty())
        val tts = spec.tts!!
        assertEquals("raw", tts.responseEncoding)
        assertNull(tts.responsePath)
        assertNull(spec.stt)
        assertEquals("system", validateVoiceProviderSetting(JSONObject.NULL, "x"))
        assertEquals("system", validateVoiceProviderSetting("  ", "x"))
        assertEquals("custom-1", validateVoiceProviderSetting("Custom-1", "x"))
        assertThrows(IllegalArgumentException::class.java) { validateVoiceProviderId("system") }
        assertThrows(IllegalArgumentException::class.java) { validateVoiceProviderId("1bad") }
        assertThrows(IllegalArgumentException::class.java) { validateVoiceProviderId("bad id") }
        assertThrows(IllegalArgumentException::class.java) { validateVoiceProviderId("a".repeat(49)) }
    }

    @Test fun `provider spec rejects malformed templates, variables and paths`() {
        fun withTts(block: JSONObject.() -> Unit): JSONObject = JSONObject()
            .put("id", "p")
            .put("tts", JSONObject().put("url", "https://voice.example/tts").apply(block))

        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("body", "{\"text\":\"{{unknown}}\"}") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("body", "{{audioBase64}}") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("body", "{{text:html}}") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("body", "{{text") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("body", "{{meta.}}") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("responsePath", "data[0]") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("responseEncoding", "mp3") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(withTts { put("url", "file:///etc/passwd") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(JSONObject().put("id", "p"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(JSONObject().put("id", "system").put("tts", JSONObject().put("url", "https://x.example")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "p")
                    .put("tts", JSONObject().put("url", "https://x.example"))
                    .put("unknown", true),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "p")
                    .put("priority", -1)
                    .put("tts", JSONObject().put("url", "https://x.example")),
            )
        }
        val badStt = JSONObject()
            .put("id", "p")
            .put(
                "stt",
                JSONObject()
                    .put("url", "https://stt.example")
                    .put("bodyType", "template")
                    .put("body", "{\"audio\":\"{{audioBase64}}\"}")
                    .put("responseTextPath", "text")
                    .put("responseStatusPath", "status"),
            )
        assertThrows(IllegalArgumentException::class.java) { parseVoiceProviderSpec(badStt) }
        val textInStt = JSONObject()
            .put("id", "p")
            .put(
                "stt",
                JSONObject()
                    .put("url", "https://stt.example")
                    .put("bodyType", "template")
                    .put("body", "{\"text\":\"{{text}}\"}")
                    .put("responseTextPath", "text"),
            )
        assertThrows(IllegalArgumentException::class.java) { parseVoiceProviderSpec(textInStt) }
        val fieldsOutsideMultipart = JSONObject()
            .put("id", "p")
            .put(
                "stt",
                JSONObject()
                    .put("url", "https://stt.example")
                    .put("bodyType", "binary")
                    .put("fields", JSONObject().put("language", "{{language}}"))
                    .put("responseTextPath", "text"),
            )
        assertThrows(IllegalArgumentException::class.java) { parseVoiceProviderSpec(fieldsOutsideMultipart) }
    }

    @Test fun `template rendering applies filters and escapes text`() {
        val vars = mapOf(
            "key" to "sk-test",
            "language" to "hi-in",
            "meta.region" to "central",
            "text" to "he said \"hi\"\n<&> 'x'",
            "rate" to "1.25",
            "ratePct" to "+25%",
            "rateDelta" to "0.25",
            "voice" to "speaker-a",
        )
        assertEquals(
            "he said \\\"hi\\\"\\n<&> 'x'",
            renderVoiceTemplate("{{text:json}}", vars),
        )
        assertEquals(
            "he said &quot;hi&quot;\n&lt;&amp;&gt; &apos;x&apos;",
            renderVoiceTemplate("{{text:xml}}", vars),
        )
        assertEquals("a%20b%26c", renderVoiceTemplate("{{text:url}}", mapOf("text" to "a b&c")))
        assertEquals("aGk=", renderVoiceTemplate("{{text:base64}}", mapOf("text" to "hi")))
        assertEquals("HELLO%20WORLD", renderVoiceTemplate("{{text:upper:url}}", mapOf("text" to "hello world")))
        assertEquals(
            "Bearer sk-test|hi-in|central|speaker-a|1.25|+25%|0.25",
            renderVoiceTemplate(
                "Bearer {{key}}|{{language}}|{{meta.region}}|{{voice}}|{{rate}}|{{ratePct}}|{{rateDelta}}",
                vars,
            ),
        )
        assertEquals("plain", renderVoiceTemplate("plain", vars))
        assertThrows(VoiceHttpException::class.java) {
            renderVoiceTemplate("{{text:nope}}", vars)
        }
        assertThrows(VoiceHttpException::class.java) {
            renderVoiceTemplate("{{text", vars)
        }
    }

    @Test fun `json path walks objects and array indexes`() {
        val root = JSONObject()
            .put("results", JSONArray().put(JSONObject().put("alternatives", JSONArray().put(JSONObject().put("transcript", "नमस्ते")))))
            .put("empty", JSONObject.NULL)
        assertEquals("नमस्ते", voiceJsonPath(root, "results.0.alternatives.0.transcript"))
        assertNull(voiceJsonPath(root, "results.1.alternatives.0.transcript"))
        assertNull(voiceJsonPath(root, "results.0.missing"))
        assertNull(voiceJsonPath(root, "empty"))
        assertNull(voiceJsonPath(root, "results.-1"))
        assertEquals(root, voiceJsonPath(root, null))
        val array = JSONArray().put("first")
        assertEquals("first", voiceJsonPath(array, "0"))
        assertNull(voiceJsonPath(array, "9"))
    }

    @Test fun `provider order puts the preferred capable provider first then priority`() {
        val specs = listOf(
            ttsProvider("alpha", 20, listOf("en-IN")),
            ttsProvider("beta", 50, listOf("hi-IN")),
            ttsProvider("gamma", 10, listOf("en-IN", "hi-IN")),
            VoiceProviderSpec(id = "stt-only", priority = 1, stt = VoiceRequestSpec(url = "https://stt.example")),
        )
        val available = setOf("alpha", "beta", "gamma", "stt-only")
        val ttsOnly = { spec: VoiceProviderSpec -> spec.tts != null }
        assertEquals(
            listOf("beta", "gamma", "alpha"),
            voiceProviderOrder("beta", specs, available, ttsOnly).map { it.id },
        )
        assertEquals(
            listOf("gamma", "alpha", "beta"),
            voiceProviderOrder("unknown", specs, available, ttsOnly).map { it.id },
        )
        assertEquals(
            listOf("gamma", "alpha"),
            voiceProviderOrder("beta", specs, setOf("alpha", "gamma"), ttsOnly).map { it.id },
        )
        assertTrue(voiceProviderOrder("system", specs, available, ttsOnly).isEmpty())
        assertTrue(voiceProviderOrder("", specs, available, ttsOnly).isEmpty())
        assertEquals(
            listOf("beta", "gamma"),
            voiceProviderOrder("beta", specs, available) { spec ->
                spec.tts != null && voiceProviderSupportsLanguage(spec, "hi-IN")
            }.map { it.id },
        )
        assertEquals(
            listOf("gamma", "alpha", "beta"),
            voiceProviderOrder("gamma", specs, available) { spec ->
                spec.tts != null && voiceProviderSupportsLanguage(spec, null)
            }.map { it.id },
        )
    }

    @Test fun `language support matches empty lists, base tags and auto`() {
        val provider = ttsProvider("p", 1, listOf("hi-IN", "en"))
        assertTrue(voiceProviderSupportsLanguage(provider, "hi-in"))
        assertTrue(voiceProviderSupportsLanguage(provider, "hi"))
        assertTrue(voiceProviderSupportsLanguage(provider, "en-US"))
        assertTrue(voiceProviderSupportsLanguage(provider, "und"))
        assertTrue(voiceProviderSupportsLanguage(provider, null))
        assertFalse(voiceProviderSupportsLanguage(provider, "ta-IN"))
        assertTrue(voiceProviderSupportsLanguage(ttsProvider("any", 1), "ta-IN"))
        assertEquals("hi-in", normalizeVoiceLanguageTag(" HI_in "))
    }

    @Test fun `key cooldowns distinguish auth, quota, rate limit and network failures`() {
        assertEquals(60_000L, voiceKeyCooldownMs(429))
        assertEquals(3_600_000L, voiceKeyCooldownMs(402))
        assertEquals(300_000L, voiceKeyCooldownMs(401))
        assertEquals(300_000L, voiceKeyCooldownMs(403))
        for (status in listOf(0, 408, 500, 501, 502, 503, 504, 599)) {
            assertEquals(20_000L, voiceKeyCooldownMs(status))
        }
        assertEquals(0L, voiceKeyCooldownMs(400))
        assertEquals(0L, voiceKeyCooldownMs(422))
        assertEquals(0L, voiceKeyCooldownMs(404))
        assertEquals("••••", maskVoiceSecret("abcd"))
        assertEquals("••••wxyz", maskVoiceSecret("secret-wxyz"))
    }

    @Test fun `redactVoiceSecret scrubs raw, encoded and base64 forms`() {
        val secret = "sk-very-secret-1234"
        val encoded = java.net.URLEncoder.encode(secret + "/+&", "UTF-8")
        val base64 = Base64.getEncoder().encodeToString(secret.toByteArray(Charsets.UTF_8))
        val urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(secret.toByteArray(Charsets.UTF_8))
        val message = "failed $secret $encoded $base64 $urlSafe trailing"
        val clean = redactVoiceSecret(message, secret)
        assertFalse(clean.contains(secret))
        assertFalse(clean.contains(encoded))
        assertFalse(clean.contains(base64))
        assertFalse(clean.contains(urlSafe))
        assertTrue(clean.contains("••••1234"))
        assertTrue(clean.contains("trailing"))
        assertEquals("plain error", redactVoiceSecret("plain error", "abcd"))
        assertEquals("failed", redactVoiceSecret(null, "abcd"))
    }

    @Test fun `wav codec round trips pcms and rejects other formats`() {
        val pcm = byteArrayOf(1, 0, 0xff.toByte(), 0x7f, 0, 0x80.toByte(), 0, 0)
        val encoded = WavCodec.encode(pcm, 16000, 1)
        assertEquals(44 + pcm.size, encoded.size)
        val parsed = WavCodec.parse(encoded)!!
        assertEquals(16000, parsed.sampleRate)
        assertEquals(1, parsed.channels)
        assertArrayEquals(pcm, parsed.pcm)

        val stereo = WavCodec.parse(WavCodec.encode(pcm, 24000, 2))!!
        assertEquals(24000, stereo.sampleRate)
        assertEquals(2, stereo.channels)
        assertArrayEquals(pcm, stereo.pcm)

        assertNull(WavCodec.parse(ByteArray(0)))
        assertNull(WavCodec.parse("not a wav file at all, definitely not audio data".toByteArray()))
        val floatWav = encoded.copyOf().also { it[20] = 3 }
        assertNull(WavCodec.parse(floatWav))
        val adpcm = encoded.copyOf().also { it[34] = 4 }
        assertNull(WavCodec.parse(adpcm))
        val truncatedSize = encoded.copyOf().also { bytes ->
            bytes[40] = 0xe8.toByte()
            bytes[41] = 0x03
            bytes[42] = 0
            bytes[43] = 0
        }
        assertArrayEquals(pcm, WavCodec.parse(truncatedSize)!!.pcm)
    }

    @Test fun `cloud client synthesizes through arbitrary template and extracts base64 wav`() {
        val wav = WavCodec.encode(byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0), 24000, 1)
        var captured: CapturedRequest? = null
        FakeHttpServer { request ->
            captured = request
            val body = JSONObject(String(request.body, Charsets.UTF_8))
            assertEquals("नमस्ते \"dost\"", body.getString("text"))
            assertEquals("hi-IN", body.getString("lang"))
            assertEquals("voice-hi", body.getString("voice"))
            assertEquals("1.25", body.getString("rate"))
            assertEquals("+10%", body.getString("pitchPct"))
            val response = JSONObject().put(
                "audio",
                JSONObject().put("clips", JSONArray().put(Base64.getEncoder().encodeToString(wav))),
            )
            Response(200, response.toString().toByteArray())
        }.use { server ->
            val provider = parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "smoke-tts")
                    .put("languages", JSONArray().put("hi-IN"))
                    .put("defaultVoice", "voice-default")
                    .put("voices", JSONObject().put("hi-IN", "voice-hi"))
                    .put(
                        "tts",
                        JSONObject()
                            .put("url", "http://127.0.0.1:${server.port}/tts")
                            .put(
                                "headers",
                                JSONObject()
                                    .put("Content-Type", "application/json")
                                    .put("X-Key", "{{key}}")
                                    .put("X-Region", "{{meta.region}}"),
                            )
                            .put(
                                "body",
                                """{"text":"{{text:json}}","lang":"{{language}}","voice":"{{voice}}","rate":"{{rate}}","pitchPct":"{{pitchPct}}"}""",
                            )
                            .put("responsePath", "audio.clips.0")
                            .put("responseEncoding", "base64"),
                    ),
            )
            val key = VoiceKeyEntry(
                "smoke-tts", "key1", "Key 1", "top-secret-key", JSONObject().put("region", "mumbai"),
            )
            val bytes = runBlocking {
                CloudVoiceClient.synthesize(provider, key, "नमस्ते \"dost\"", "hi-IN", null, 1.25, 1.1)
            }
            assertArrayEquals(wav, bytes)
            val request = captured!!
            assertEquals("POST", request.method)
            assertEquals("/tts", request.path)
            assertEquals("top-secret-key", request.headers["x-key"])
            assertEquals("mumbai", request.headers["x-region"])
            assertTrue(request.headers["content-type"]!!.startsWith("application/json"))
        }
    }

    @Test fun `cloud client returns raw wav and supports GET query templates`() {
        val wav = WavCodec.encode(byteArrayOf(9, 0, 8, 0), 16000, 1)
        var captured: CapturedRequest? = null
        FakeHttpServer { request ->
            captured = request
            Response(200, wav)
        }.use { server ->
            val provider = parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "raw-tts")
                    .put(
                        "tts",
                        JSONObject()
                            .put("method", "GET")
                            .put("url", "http://127.0.0.1:${server.port}/raw/{{key:upper}}?lang={{language:lower}}"),
                    ),
            )
            val key = VoiceKeyEntry("raw-tts", "k", "Key 1", "abc")
            val bytes = runBlocking {
                CloudVoiceClient.synthesize(provider, key, "hello", "HI-IN", "voice-1", 1.0, 1.0)
            }
            assertArrayEquals(wav, bytes)
            val request = captured!!
            assertEquals("GET", request.method)
            assertEquals("/raw/ABC?lang=hi-in", request.path)
            assertTrue(request.body.isEmpty())
        }
    }

    @Test fun `cloud client transcribes multipart audio and extracts transcript and language`() {
        val wav = WavCodec.encode(byteArrayOf(5, 0, 6, 0, 7, 0, 8, 0), 16000, 1)
        var captured: CapturedRequest? = null
        FakeHttpServer { request ->
            captured = request
            val response = JSONObject()
                .put("ok", true)
                .put(
                    "data",
                    JSONObject().put(
                        "results",
                        JSONArray().put(
                            JSONObject().put("text", "नमस्ते दोस्त").put("lang", "hi-IN"),
                        ),
                    ),
                )
            Response(200, response.toString().toByteArray())
        }.use { server ->
            val provider = parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "smoke-stt")
                    .put("defaultLanguage", "unknown")
                    .put(
                        "stt",
                        JSONObject()
                            .put("url", "http://127.0.0.1:${server.port}/stt/{{meta.region}}")
                            .put("headers", JSONObject().put("X-Api-Key", "{{key}}"))
                            .put("bodyType", "multipart")
                            .put(
                                "fields",
                                JSONObject().put("language_code", "{{language}}").put("mode", "transcribe"),
                            )
                            .put(
                                "file",
                                JSONObject()
                                    .put("field", "audio")
                                    .put("filename", "clip.wav")
                                    .put("contentType", "audio/wav"),
                            )
                            .put("responseTextPath", "data.results.0.text")
                            .put("responseLanguagePath", "data.results.0.lang")
                            .put("responseStatusPath", "ok")
                            .put("responseStatusOk", "true"),
                    ),
            )
            val key = VoiceKeyEntry(
                "smoke-stt", "key1", "Key 1", "stt-secret", JSONObject().put("region", "central"),
            )
            val transcript = runBlocking {
                CloudVoiceClient.transcribe(provider, key, wav, "unknown")
            }
            assertEquals("नमस्ते दोस्त", transcript.text)
            assertEquals("hi-IN", transcript.language)
            assertEquals("smoke-stt", transcript.provider)
            assertEquals("key1", transcript.keyId)
            val request = captured!!
            assertEquals("/stt/central", request.path)
            assertEquals("stt-secret", request.headers["x-api-key"])
            val contentType = request.headers["content-type"]!!
            assertTrue(contentType.startsWith("multipart/form-data; boundary="))
            val boundary = contentType.substringAfter("boundary=")
            val bodyText = String(request.body, Charsets.ISO_8859_1)
            assertTrue(bodyText.contains("--$boundary\r\nContent-Disposition: form-data; name=\"language_code\"\r\n\r\nunknown\r\n"))
            assertTrue(bodyText.contains("--$boundary\r\nContent-Disposition: form-data; name=\"mode\"\r\n\r\ntranscribe\r\n"))
            assertTrue(bodyText.contains("name=\"audio\"; filename=\"clip.wav\"\r\nContent-Type: audio/wav\r\n\r\n"))
            val marker = "Content-Type: audio/wav\r\n\r\n"
            val start = bodyText.indexOf(marker) + marker.length
            assertArrayEquals(wav, request.body.copyOfRange(start, start + wav.size))
            assertTrue(bodyText.endsWith("\r\n--$boundary--\r\n"))
        }
    }

    @Test fun `cloud client reports http errors and recognition status failures`() {
        val key = VoiceKeyEntry("err-tts", "k1", "Key 1", "secret")
        var mode = "quota"
        FakeHttpServer { request ->
            when (mode) {
                "quota" -> Response(429, "{\"error\":{\"message\":\"quota exceeded\"}}".toByteArray())
                "status" -> Response(
                    200,
                    JSONObject()
                        .put("ok", false)
                        .put("data", JSONObject().put("text", ""))
                        .toString()
                        .toByteArray(),
                )
                else -> Response(200, byteArrayOf(1, 2, 3, 4))
            }
        }.use { server ->
            val ttsProvider = parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "err-tts")
                    .put("tts", JSONObject().put("url", "http://127.0.0.1:${server.port}/tts")),
            )
            val failure = assertThrows(VoiceHttpException::class.java) {
                runBlocking { CloudVoiceClient.synthesize(ttsProvider, key, "hi", null, null, 1.0, 1.0) }
            }
            assertEquals(429, failure.status)
            assertTrue(failure.message!!.contains("quota"))
            assertFalse(failure.message!!.contains("secret"))

            val sttProvider = parseVoiceProviderSpec(
                JSONObject()
                    .put("id", "err-stt")
                    .put(
                        "stt",
                        JSONObject()
                            .put("url", "http://127.0.0.1:${server.port}/stt")
                            .put("bodyType", "binary")
                            .put("responseTextPath", "data.text")
                            .put("responseStatusPath", "ok")
                            .put("responseStatusOk", "true"),
                    ),
            )
            mode = "status"
            val mismatch = assertThrows(VoiceHttpException::class.java) {
                runBlocking {
                    CloudVoiceClient.transcribe(
                        sttProvider,
                        VoiceKeyEntry("err-stt", "k1", "Key 1", "secret"),
                        WavCodec.encode(byteArrayOf(1, 0), 16000, 1),
                        "hi-IN",
                    )
                }
            }
            assertEquals(422, mismatch.status)

            mode = "bad-wav"
            val badAudio = assertThrows(VoiceHttpException::class.java) {
                runBlocking { CloudVoiceClient.synthesize(ttsProvider, key, "hi", null, null, 1.0, 1.0) }
            }
            assertEquals(502, badAudio.status)
            val cancelled = assertThrows(VoiceHttpException::class.java) {
                runBlocking {
                    CloudVoiceClient.synthesize(
                        ttsProvider, key, "hi", null, null, 1.0, 1.0, cancelled = AtomicBoolean(true),
                    )
                }
            }
            assertEquals(499, cancelled.status)
        }
    }

    @Test fun `cloud text chunker bounds chunk length and preserves words`() {
        assertEquals(listOf("Hello."), chunkTextForCloudTts("  Hello.  "))
        val sentence = "The quick brown fox jumps over the lazy dog. "
        val long = sentence.repeat(80)
        val chunks = chunkTextForCloudTts(long)
        assertTrue(chunks.size > 1)
        for (chunk in chunks) {
            assertTrue(chunk.isNotEmpty())
            assertTrue(chunk.length <= 2400)
        }
        assertEquals(long.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }, chunks.joinToString(" ").split(Regex("\\s+")).filter { it.isNotEmpty() })

        val odia = "ଏହା ଏକ ବାକ୍ୟ। ".repeat(200)
        val odiaChunks = chunkTextForCloudTts(odia)
        assertTrue(odiaChunks.size > 1)
        assertTrue(odiaChunks.all { it.length <= 2400 })
        assertEquals(odia.trim().replace(" ", ""), odiaChunks.joinToString("").replace(" ", ""))

        val short = chunkTextForCloudTts("abc def ghi jkl mno pqr", maxChars = 20)
        assertTrue(short.all { it.length <= 20 })
        assertEquals("abc def ghi jkl mno pqr", short.joinToString(" "))
    }
}

private data class CapturedRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray,
)

private data class Response(val status: Int, val body: ByteArray)

/** Minimal one-thread HTTP/1.1 server so provider template tests exercise a real socket. */
private class FakeHttpServer(private val respond: (CapturedRequest) -> Response) : AutoCloseable {
    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    private val thread = Thread {
        try {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use { socket ->
                    socket.soTimeout = 5_000
                    val input = BufferedInputStream(socket.getInputStream())
                    val requestLine = readHttpLine(input) ?: return@use
                    val parts = requestLine.split(' ')
                    val method = parts[0]
                    val path = parts.getOrElse(1) { "/" }
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = readHttpLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] =
                                line.substring(colon + 1).trim()
                        }
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val count = input.read(body, read, length - read)
                        if (count < 0) break
                        read += count
                    }
                    val request = CapturedRequest(method, path, headers, body.copyOf(read))
                    val response = respond(request)
                    val socketOut = socket.getOutputStream()
                    val head = "HTTP/1.1 ${response.status} STATUS\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${response.body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    socketOut.write(head.toByteArray(Charsets.US_ASCII))
                    socketOut.write(response.body)
                    socketOut.flush()
                }
            }
        } catch (_: Exception) {
        }
    }.apply {
        isDaemon = true
        start()
    }

    override fun close() {
        runCatching { server.close() }
        thread.join(2_000)
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val out = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (out.isEmpty()) null else out.toString()
            if (byte == '\n'.code) return out.toString().trimEnd('\r')
            out.append(byte.toChar())
        }
    }
}
