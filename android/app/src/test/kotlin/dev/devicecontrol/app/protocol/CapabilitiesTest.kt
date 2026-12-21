package dev.devicecontrol.app.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pins platform-dependent capability negotiation separately from the static command vocabulary. */
class CapabilitiesTest {
    @Test
    fun `API 33 and newer advertise all implemented commands`() {
        // a11y 命令全量 + install/uninstall（恒声明，走系统 UI 不依赖 adb）+ script 命令。
        val expected = Capabilities.ALL + Capabilities.INSTALL_COMMANDS +
            Capabilities.UNINSTALL_COMMANDS + Capabilities.SCRIPT_COMMANDS
        assertEquals(expected, Capabilities.forApiLevel(33))
        assertEquals(expected, Capabilities.forApiLevel(34))
    }

    @Test
    fun `API 31 and 32 omit only the API 33 accessibility IME command`() {
        val expected = (Capabilities.ALL - "type_text") + Capabilities.INSTALL_COMMANDS +
            Capabilities.UNINSTALL_COMMANDS + Capabilities.SCRIPT_COMMANDS
        assertEquals(expected, Capabilities.forApiLevel(31))
        assertEquals(expected, Capabilities.forApiLevel(32))
        assertFalse("type_text" in Capabilities.forApiLevel(31))
    }

    @Test
    fun `script commands are always declared`() {
        for (caps in listOf(
            Capabilities.forApiLevel(31),
            Capabilities.forApiLevel(33),
        )) {
            for (cmd in Capabilities.SCRIPT_COMMANDS) {
                assertTrue(cmd in caps, "$cmd must be declared")
            }
        }
    }

    @Test
    fun `API 31 retains non-IME key and navigation capabilities`() {
        val actual = Capabilities.forApiLevel(31)
        assertTrue("press_key" in actual)
        assertTrue("press_back" in actual)
        assertTrue("press_home" in actual)
        assertTrue("press_recents" in actual)
        assertTrue("set_text" in actual)
    }

    @Test
    fun `install and uninstall commands are always declared`() {
        // install_apk 下载后交给系统安装器、uninstall_app 走 ACTION_DELETE，均不依赖 adb 通道。
        for (caps in listOf(Capabilities.forApiLevel(31), Capabilities.forApiLevel(33))) {
            assertTrue("install_apk" in caps)
            assertTrue("install_status" in caps)
            assertTrue("uninstall_app" in caps)
        }
    }

    @Test
    fun `adb exclusive commands are no longer declared`() {
        // 自连 adb 通道的命令面已删除：能力声明里不得再出现这些命令。
        val caps = Capabilities.forApiLevel(33)
        for (cmd in listOf("shell", "set_device_setting", "grant_permission", "push_file")) {
            assertFalse(cmd in caps, "$cmd must not be declared")
        }
    }

    @Test
    fun `ALL contains the complete vocabulary exactly once`() {
        // 16 v0 commands + the two non-privileged extensions (get_foreground_app,
        // open_url) — kept in lockstep with ios/internal/caps/caps_test.go.
        val expected = setOf(
            "get_screen_state", "tap", "long_press", "double_tap", "swipe", "scroll",
            "scroll_to_node", "type_text", "set_text", "press_key", "dismiss_keyboard",
            "press_back", "press_home", "press_recents", "open_app", "list_apps",
            "get_foreground_app", "open_url",
        )
        assertEquals(expected, Capabilities.ALL.toSet())
        assertEquals(expected.size, Capabilities.ALL.size)
    }
}

class CapabilitiesAdbTest {
    @Test
    fun `adb commands only declared when channel ready`() {
        val without = Capabilities.forApiLevel(33, adbReady = false)
        for (cmd in Capabilities.ADB_COMMANDS + Capabilities.RECORD_COMMANDS) {
            assertFalse(cmd in without, "$cmd must NOT be declared when adb is not ready")
        }
        val with = Capabilities.forApiLevel(33, adbReady = true)
        for (cmd in Capabilities.ADB_COMMANDS + Capabilities.RECORD_COMMANDS) {
            assertTrue(cmd in with, "$cmd must be declared when adb is ready")
        }
    }

    @Test
    fun `default overload keeps legacy behaviour (no adb commands)`() {
        val caps = Capabilities.forApiLevel(33)
        for (cmd in Capabilities.ADB_COMMANDS + Capabilities.RECORD_COMMANDS) {
            assertFalse(cmd in caps)
        }
    }
}
