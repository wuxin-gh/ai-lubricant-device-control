package dev.devicecontrol.app.scripts

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ScriptManifestTest {
    @Test
    fun `parses with defaults and ignores unknown keys`() {
        val manifest = ScriptManifest.parse(
            buildJsonObject {
                put("id", "demo.bot")
                put("future_field", "whatever")
            },
        )
        assertEquals("demo.bot", manifest.id)
        assertEquals(ScriptManifest.DEFAULT_ENTRY, manifest.entry)
        assertEquals(0, manifest.timeoutMs)
        assertEquals(ScriptManifest.DEFAULT_HEARTBEAT_MS, manifest.heartbeatMs)
        assertFalse(manifest.autostart)
        assertTrue(manifest.permissions.isEmpty())
    }

    @Test
    fun `validate accepts a well-formed manifest`() {
        val manifest = ScriptManifest.parse(
            buildJsonObject {
                put("id", "demo.bot")
                put("entry", "main.js")
                put("timeout_ms", 60_000)
                put("heartbeat_ms", 2_000)
                put("permissions", kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive("log"), kotlinx.serialization.json.JsonPrimitive("screen")),
                ))
            },
        )
        manifest.validate(expectId = "demo.bot")
        assertTrue(manifest.hasPermission(ScriptPermissions.SCREEN))
        assertFalse(manifest.hasPermission(ScriptPermissions.NET))
    }

    @Test
    fun `validate rejects id mismatch`() {
        val manifest = ScriptManifest.parse(buildJsonObject { put("id", "a.b") })
        val thrown = assertThrows<IllegalArgumentException> { manifest.validate(expectId = "c.d") }
        assertTrue("does not match script_id" in thrown.message.orEmpty())
    }

    @Test
    fun `validate rejects unsafe id`() {
        val manifest = ScriptManifest.parse(buildJsonObject { put("id", "../evil") })
        assertThrows<IllegalArgumentException> { manifest.validate() }
    }

    @Test
    fun `validate rejects path traversal entry`() {
        val manifest = ScriptManifest.parse(
            buildJsonObject {
                put("id", "a.b")
                put("entry", "../../secret.js")
            },
        )
        assertThrows<IllegalArgumentException> { manifest.validate() }
    }

    @Test
    fun `validate rejects unknown permission domain`() {
        val manifest = ScriptManifest.parse(
            buildJsonObject {
                put("id", "a.b")
                put("permissions", kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive("filesystem")),
                ))
            },
        )
        val thrown = assertThrows<IllegalArgumentException> { manifest.validate() }
        assertTrue("unknown permissions" in thrown.message.orEmpty())
    }

    @Test
    fun `validate rejects out-of-range heartbeat and negative timeout`() {
        val badHeartbeat = ScriptManifest.parse(
            buildJsonObject {
                put("id", "a.b")
                put("heartbeat_ms", 10)
            },
        )
        assertThrows<IllegalArgumentException> { badHeartbeat.validate() }

        val negativeTimeout = ScriptManifest.parse(
            buildJsonObject {
                put("id", "a.b")
                put("timeout_ms", -1)
            },
        )
        assertThrows<IllegalArgumentException> { negativeTimeout.validate() }
    }

    @Test
    fun `missing id fails to parse`() {
        assertThrows<IllegalArgumentException> {
            ScriptManifest.parse(buildJsonObject { put("name", "no id") })
        }
    }
}
