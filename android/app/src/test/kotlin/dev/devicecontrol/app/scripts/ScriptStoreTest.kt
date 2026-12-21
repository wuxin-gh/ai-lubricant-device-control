package dev.devicecontrol.app.scripts

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ScriptStoreTest {
    @TempDir
    lateinit var root: File

    private fun manifest(
        id: String = "demo.bot",
        entry: String = "entry.js",
    ): ScriptManifest = ScriptManifest(id = id, name = "demo", entry = entry)

    private val source = "dc.log('hello');"

    @Test
    fun `install is atomic and resolves`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)

        val installed = store.resolve("demo.bot")
        assertEquals("1", installed?.version)
        assertEquals(source, installed?.source)
        assertEquals("entry.js", installed?.manifest?.entry)
        assertTrue(File(root, "demo.bot/versions/1/manifest.json").isFile)
        assertTrue(File(root, "demo.bot/versions/1/entry.js").isFile)
    }

    @Test
    fun `staging is cleaned up after install`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)
        assertTrue(!File(root, "demo.bot/staging").exists() || File(root, "demo.bot/staging").list().isNullOrEmpty())
    }

    @Test
    fun `reinstalling same version replaces content`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)
        store.install("demo.bot", "1", manifest(), source + "// v2")
        assertEquals(source + "// v2", store.resolve("demo.bot")?.source)
    }

    @Test
    fun `previous version dir survives a newer deploy and rollback flips the pointer`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)
        store.install("demo.bot", "2", manifest(), source + "// v2")
        assertEquals("2", store.resolve("demo.bot")?.version)
        assertEquals(listOf("1", "2"), store.installedVersions("demo.bot"))

        store.activateVersion("demo.bot", "1")
        assertEquals("1", store.resolve("demo.bot")?.version)
    }

    @Test
    fun `activateVersion rejects unknown version`() {
        val store = ScriptStore(root)
        assertThrows(IllegalArgumentException::class.java) {
            store.activateVersion("demo.bot", "nope")
        }
    }

    @Test
    fun `state records desired and outcome`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)

        store.setDesired("demo.bot", ScriptDesired.RUNNING)
        store.recordOutcome("demo.bot", ScriptRunStatus.HUNG, "no progress", 100, 200)

        val state = store.state("demo.bot")
        assertEquals("running", state.desired)
        assertEquals("1", state.currentVersion)
        assertEquals("hung", state.lastStatus)
        assertEquals("no progress", state.lastError)
        assertEquals(100L, state.startedAtMs)
        assertEquals(200L, state.endedAtMs)
    }

    @Test
    fun `state survives a reload from disk`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "3", manifest(), source)
        store.setDesired("demo.bot", ScriptDesired.RUNNING)

        val reloaded = ScriptStore(root)
        assertEquals("running", reloaded.state("demo.bot").desired)
        assertEquals("3", reloaded.resolve("demo.bot")?.version)
    }

    @Test
    fun `listScriptIds only reports installed scripts`() {
        val store = ScriptStore(root)
        assertEquals(emptyList<String>(), store.listScriptIds())
        store.install("b", "1", manifest(id = "b"), source)
        store.install("a", "1", manifest(id = "a"), source)
        assertEquals(listOf("a", "b"), store.listScriptIds())
    }

    @Test
    fun `unsafe names are rejected`() {
        val store = ScriptStore(root)
        assertThrows(IllegalArgumentException::class.java) {
            store.install("../escape", "1", manifest(), source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.install("demo.bot", "..", manifest(), source)
        }
    }

    @Test
    fun `resolve returns null when nothing deployed`() {
        val store = ScriptStore(root)
        assertNull(store.resolve("ghost"))
        assertNull(store.loadManifest("ghost", "1"))
    }

    @Test
    fun `remove deletes everything`() {
        val store = ScriptStore(root)
        store.install("demo.bot", "1", manifest(), source)
        store.remove("demo.bot")
        assertEquals(emptyList<String>(), store.listScriptIds())
        assertTrue(!File(root, "demo.bot").exists())
    }
}
