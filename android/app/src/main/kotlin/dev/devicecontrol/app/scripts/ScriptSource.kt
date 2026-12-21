package dev.devicecontrol.app.scripts

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/**
 * 脚本源码获取：内联 base64 或 URL 下载，统一做 sha256 校验（可选）与体积封顶。
 *
 * 与 install_apk 的下载路径同一套约束：脚本不是 APK，2MiB 上限足够；
 * sha256 由服务端在 deploy 命令里随 URL 下发，App 只做一致性校验。
 */
object ScriptSource {
    /** 解码内联 base64。非法输入抛 [IllegalArgumentException]（wire `bad_args`）。 */
    fun decodeBase64(b64: String): ByteArray = Base64.getDecoder().decode(b64)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** [expected] 非空时校验（忽略大小写），不符抛 [IllegalArgumentException]。 */
    fun verifySha256(
        bytes: ByteArray,
        expected: String?,
    ) {
        if (expected.isNullOrBlank()) return
        val actual = sha256Hex(bytes)
        require(actual.equals(expected.trim(), ignoreCase = true)) {
            "sha256 mismatch: expected=$expected actual=$actual"
        }
    }

    fun requireSizeOk(bytes: ByteArray) {
        require(bytes.size <= ScriptManifest.MAX_SOURCE_BYTES) {
            "script source too large: ${bytes.size} > ${ScriptManifest.MAX_SOURCE_BYTES}"
        }
    }
}

class ScriptDownloader(private val client: OkHttpClient) {
    /**
     * 下载脚本源码。HTTP 非 2xx / 超上限 / 网络错误一律抛 [IOException] 或
     * [IllegalArgumentException]，由 handler 映射到 wire 错误。
     */
    fun download(
        url: String,
        sha256: String?,
        maxBytes: Int = ScriptManifest.MAX_SOURCE_BYTES,
    ): ByteArray {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("script download failed: HTTP ${response.code} for $url")
            }
            val body = response.body ?: throw IOException("script download failed: empty body for $url")
            val contentLength = body.contentLength()
            if (contentLength > maxBytes.toLong()) {
                throw IOException("script source too large: $contentLength > $maxBytes")
            }
            val initialCapacity = contentLength.takeIf { it > 0 }?.toInt()?.coerceAtMost(maxBytes) ?: 8192
            val out = java.io.ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(8192)
            body.byteStream().use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > maxBytes) {
                        throw IOException("script source too large: > $maxBytes")
                    }
                }
            }
            val bytes = out.toByteArray()
            ScriptSource.verifySha256(bytes, sha256)
            return bytes
        }
    }
}
