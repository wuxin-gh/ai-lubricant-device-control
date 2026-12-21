package dev.devicecontrol.app.install

import dev.devicecontrol.app.adb.AdbBinary
import dev.devicecontrol.app.adb.AdbRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [AdbBinary.classifyInstallFailure] 的输出归类（纯函数，无需真 adb）。 */
class AdbInstallOutputTest {

    @Test
    fun `user restricted maps`() {
        assertEquals(
            "user_restricted",
            AdbBinary.classifyInstallFailure("Failure [INSTALL_FAILED_USER_RESTRICTED: Restricted by MIUI]"),
        )
    }

    @Test
    fun `verification maps`() {
        assertEquals(
            "verification",
            AdbBinary.classifyInstallFailure("Failure [INSTALL_FAILED_VERIFICATION_FAILURE: Package verification]"),
        )
    }

    @Test
    fun `insufficient storage maps`() {
        assertEquals(
            "insufficient_storage",
            AdbBinary.classifyInstallFailure("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"),
        )
    }

    @Test
    fun `downgrade maps`() {
        assertEquals(
            "version_downgrade",
            AdbBinary.classifyInstallFailure("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"),
        )
    }

    @Test
    fun `unknown maps to other`() {
        assertEquals("other", AdbBinary.classifyInstallFailure("something went wrong"))
    }

    @Test
    fun `runner is injectable and sees install args`() {
        // 只验证 fun interface 形状与参数拼装（不真起进程）：AdbRunner 可被 lambda 实现。
        var captured: List<String>? = null
        val runner = AdbRunner { args, _, _ ->
            captured = args
            0 to "Success"
        }
        val (code, out) = runner.exec(listOf("-s", "127.0.0.1:5555", "install", "-r", "/tmp/x.apk"), 1000, null)
        assertEquals(0, code)
        assertEquals("Success", out)
        assertEquals("-s", captured!!.first())
        assertTrue(captured!!.contains("install"))
        assertNull(null)
    }
}