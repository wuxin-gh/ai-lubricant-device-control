package dev.devicecontrol.app.install

import com.sun.net.httpserver.HttpServer
import dev.devicecontrol.app.adb.AdbBinary
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** [ApkInstaller.run] 的路由策略测试：adb 成功、auto 降级、adb-only 不降级、sha 不匹配。 */
class ApkInstallerRoutingTest {

    private lateinit var server: HttpServer
    private lateinit var cache: File
    private var body = "apk-bytes".toByteArray()

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/x.apk") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        cache = Files.createTempDirectory("apk-test").toFile()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        cache.deleteRecursively()
    }

    private fun url(): String = "http://127.0.0.1:${server.address.port}/x.apk"

    @Test
    fun `adb success yields succeeded with adb evidence`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "adb")
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "",
            cacheDir = cache,
            route = "adb",
            adbInstall = ApkInstaller.AdbInstaller { AdbBinary.AdbInstallResult(true, "Success") },
            startInstallerActivity = { false },
        )
        val job = registry.get("j1")!!
        assertEquals("succeeded", job.stage)
        assertEquals("adb", job.evidence)
        assertEquals("adb", job.route)
    }

    @Test
    fun `auto falls back to installer on adb failure`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "adb")
        var armed = false
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "",
            cacheDir = cache,
            route = "auto",
            adbInstall = ApkInstaller.AdbInstaller {
                AdbBinary.AdbInstallResult(false, "Failure [INSTALL_FAILED_USER_RESTRICTED]", "user_restricted")
            },
            armConfirmer = { _, _, _ -> armed = true },
            startInstallerActivity = { true },
        )
        val job = registry.get("j1")!!
        assertTrue(armed)
        assertEquals("installer", job.route)
        assertEquals("awaiting_confirm", job.stage)
    }

    @Test
    fun `adb-only failure does not fall back`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "adb")
        var installerStarted = false
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "",
            cacheDir = cache,
            route = "adb",
            adbInstall = ApkInstaller.AdbInstaller {
                AdbBinary.AdbInstallResult(false, "timeout after 300000ms", "timeout")
            },
            startInstallerActivity = { installerStarted = true; true },
        )
        val job = registry.get("j1")!!
        assertEquals("failed", job.stage)
        assertEquals("adb_failed", job.reason)
        assertFalse(installerStarted)
    }

    @Test
    fun `sha mismatch aborts before install`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "installer")
        var adbCalled = false
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "deadbeef",
            cacheDir = cache,
            route = "auto",
            adbInstall = ApkInstaller.AdbInstaller { adbCalled = true; AdbBinary.AdbInstallResult(true, "Success") },
            startInstallerActivity = { true },
        )
        val job = registry.get("j1")!!
        assertEquals("failed", job.stage)
        assertFalse(adbCalled)
    }

    @Test
    fun `installer handoff failure is attributed installer_not_found`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "installer", confirm = true)
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "",
            cacheDir = cache,
            route = "installer",
            confirm = true,
            armConfirmer = { _, _, _ -> },
            disarmConfirmer = { },
            startInstallerActivity = { false },
        )
        val job = registry.get("j1")!!
        assertEquals("failed", job.stage)
        assertEquals("installer_not_found", job.reason)
    }

    @Test
    fun `package name resolved and reported`() = runBlocking {
        val registry = InstallJobRegistry()
        val installer = ApkInstaller(registry, OkHttpClient())
        registry.create("j1", "adb")
        installer.run(
            jobId = "j1",
            apkUrl = url(),
            sha256 = "",
            cacheDir = cache,
            route = "adb",
            resolveArchivePackage = { "com.example.app" },
            adbInstall = ApkInstaller.AdbInstaller { AdbBinary.AdbInstallResult(true, "Success") },
            startInstallerActivity = { false },
        )
        assertEquals("com.example.app", registry.get("j1")!!.packageName)
    }
}