// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the pure `voice.*` argument rules and error-code names. */
class AgentVoiceToolsTest {
    @Test fun `speak defaults are english-neutral rate, pitch and wait`() {
        val parsed = parseVoiceSpeak(JSONObject().put("text", "Hello there"))
        assertEquals("Hello there", parsed.text)
        assertNull(parsed.language)
        assertEquals(1.0, parsed.rate, 0.0001)
        assertEquals(1.0, parsed.pitch, 0.0001)
        assertTrue(parsed.wait)
        assertEquals(60_000L, parsed.timeoutMs)
    }

    @Test fun `speak accepts a language, rate, pitch and timeout`() {
        val parsed = parseVoiceSpeak(
            JSONObject()
                .put("text", "नमस्ते")
                .put("language", "hi-in")
                .put("rate", 1.25)
                .put("pitch", 0.8)
                .put("wait", false)
                .put("timeoutSec", 10),
        )
        assertEquals("hi-IN", parsed.language)
        assertEquals(1.25, parsed.rate, 0.0001)
        assertEquals(0.8, parsed.pitch, 0.0001)
        assertFalse(parsed.wait)
        assertEquals(10_000L, parsed.timeoutMs)
    }

    @Test fun `speak rejects blank or oversized text and out-of-range values`() {
        assertThrows(IllegalArgumentException::class.java) { parseVoiceSpeak(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) { parseVoiceSpeak(JSONObject().put("text", "   ")) }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "x".repeat(VOICE_MAX_TEXT + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "hi").put("rate", 0.4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "hi").put("pitch", 2.1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "hi").put("rate", "fast"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "hi").put("timeoutSec", 4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceSpeak(JSONObject().put("text", "hi").put("timeoutSec", 181))
        }
        assertEquals(VOICE_MAX_TEXT, parseVoiceSpeak(JSONObject().put("text", "x".repeat(VOICE_MAX_TEXT))).text.length)
    }

    @Test fun `listen defaults to fifteen seconds and accepts language and offline`() {
        val defaults = parseVoiceListen(JSONObject())
        assertNull(defaults.language)
        assertFalse(defaults.preferOffline)
        assertEquals(15_000L, defaults.timeoutMs)
        val custom = parseVoiceListen(
            JSONObject().put("language", "en-GB").put("preferOffline", true).put("timeoutSec", 3),
        )
        assertEquals("en-GB", custom.language)
        assertTrue(custom.preferOffline)
        assertEquals(3_000L, custom.timeoutMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceListen(JSONObject().put("timeoutSec", 2))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVoiceListen(JSONObject().put("timeoutSec", 61))
        }
    }

    @Test fun `language tags are normalized and malformed ones rejected`() {
        assertEquals("en-US", parseVoiceLanguage("en-us"))
        assertEquals("cmn-Hans-CN", parseVoiceLanguage("cmn-Hans-CN"))
        assertEquals("es-419", parseVoiceLanguage("es-419"))
        assertNull(parseVoiceLanguage(null))
        assertNull(parseVoiceLanguage("  "))
        assertThrows(IllegalArgumentException::class.java) { parseVoiceLanguage("not a tag") }
        assertThrows(IllegalArgumentException::class.java) { parseVoiceLanguage("en_US") }
        assertThrows(IllegalArgumentException::class.java) { parseVoiceLanguage("x") }
        assertThrows(IllegalArgumentException::class.java) { parseVoiceLanguage("en-".repeat(20)) }
    }

    @Test fun `speech error codes map to stable names`() {
        assertEquals("no_match", speechErrorReason(SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals("speech_timeout", speechErrorReason(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertEquals("insufficient_permissions", speechErrorReason(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        assertEquals("recognizer_busy", speechErrorReason(SpeechRecognizer.ERROR_RECOGNIZER_BUSY))
        assertEquals("network", speechErrorReason(SpeechRecognizer.ERROR_NETWORK))
        assertEquals("network_timeout", speechErrorReason(SpeechRecognizer.ERROR_NETWORK_TIMEOUT))
        assertEquals("audio", speechErrorReason(SpeechRecognizer.ERROR_AUDIO))
        assertEquals("server", speechErrorReason(SpeechRecognizer.ERROR_SERVER))
        assertEquals("client", speechErrorReason(SpeechRecognizer.ERROR_CLIENT))
        assertEquals("language_not_supported", speechErrorReason(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
        assertEquals("language_unavailable", speechErrorReason(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertEquals("too_many_requests", speechErrorReason(SpeechRecognizer.ERROR_TOO_MANY_REQUESTS))
        assertEquals("error_999", speechErrorReason(999))
    }

    @Test fun `tts language and utterance errors map to reasons`() {
        assertNull(ttsLanguageProblem(TextToSpeech.LANG_AVAILABLE))
        assertNull(ttsLanguageProblem(TextToSpeech.LANG_COUNTRY_AVAILABLE))
        assertNull(ttsLanguageProblem(TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE))
        assertEquals("missing_data", ttsLanguageProblem(TextToSpeech.LANG_MISSING_DATA))
        assertEquals("not_supported", ttsLanguageProblem(TextToSpeech.LANG_NOT_SUPPORTED))
        assertEquals("synthesis", ttsErrorReason(TextToSpeech.ERROR_SYNTHESIS))
        assertEquals("service", ttsErrorReason(TextToSpeech.ERROR_SERVICE))
        assertEquals("output", ttsErrorReason(TextToSpeech.ERROR_OUTPUT))
        assertEquals("network", ttsErrorReason(TextToSpeech.ERROR_NETWORK))
        assertEquals("error_-42", ttsErrorReason(-42))
    }
}
