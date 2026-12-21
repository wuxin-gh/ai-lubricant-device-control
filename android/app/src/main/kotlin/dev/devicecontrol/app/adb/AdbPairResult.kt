package dev.devicecontrol.app.adb

/** adb pair 的结果（UI 配对表单消费）。 */
sealed class AdbPairResult {
    data class Success(val ipPort: String) : AdbPairResult()
    data class Failure(val message: String) : AdbPairResult()
}
