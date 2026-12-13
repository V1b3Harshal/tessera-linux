package com.daryan.tessera.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class JsonSmokeTest {
    @Test fun `org json is the real implementation in unit tests`() {
        assertEquals("x", JSONObject("""{"a":"x"}""").getString("a"))
    }
}
