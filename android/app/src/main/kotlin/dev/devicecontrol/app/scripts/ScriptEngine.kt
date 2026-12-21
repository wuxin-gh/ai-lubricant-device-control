package dev.devicecontrol.app.scripts

import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextAction
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Scriptable

/**
 * 脚本被强杀时抛进脚本引擎的错误（[Error]，不是 Exception——Rhino 的解释器不会
 * 把它当成可捕获的脚本异常吞掉，而是直接展开执行栈）。
 */
class ScriptAbortedError(
    val reason: ScriptAbortReason,
) : Error("script aborted: ${reason.name.lowercase()}")

/** 引擎抽象：当前只有 Rhino 实现，保留接口是为了后续可以无痛换 QuickJS。 */
interface ScriptEngine {
    fun evaluate(
        source: String,
        fileName: String,
    ): Any?
}

/**
 * Rhino 解释器引擎（AutoX.js 同款引擎谱系），沙箱参数：
 *
 *  - **解释模式**（`Rhino.setOptimizationLevel(-1)`）：Android 上不能生成 JVM
 *    字节码（优化器产物无法 dex）；解释模式同时是指令观察器生效的前提。
 *  - **initSafeStandardObjects**：标准库的安全子集，没有 `Packages`/`JavaAdapter`/
 *    `getClass` 反射面。
 *  - **ClassShutter 全拒**：即使 safe 标准对象有漏网类，脚本也无法解析任何 Java 类。
 *  - **指令观察器**：每 [INSTRUCTION_OBSERVER_THRESHOLD] 条指令查一次 abort 原因
 *    （停止/超时/假死），命中即抛 [ScriptAbortedError]——这是"死循环可杀"的核心机制。
 *    阻塞型 API（sleep/events.poll/ws*）按 100ms 切片自行检查，不依赖观察器。
 *
 * **为什么不是 QuickJS**：`app.cash.quickjs:quickjs-android:0.9.2`（2021 年最后
 * 发布）的公开 API 没有指令中断钩子、没有内存上限，`evaluate` 是不可中断的 native
 * 调用——无法满足 timeout_ms 强杀与假死看门狗的硬要求；且 native 库只能跑在
 * Android 设备上，JVM 单测无法覆盖脚本语义。Rhino 是纯 Java、（在测试里）可完整
 * 执行脚本，权衡后选它。**残余风险**：Rhino 无硬内存上限，memoryLimitBytes 目前
 * 仅透传给脚本展示；防内存炸弹靠指令观察器 + 看门狗间接限制存活时间。
 */
class RhinoScriptEngine(
    private val abortReason: () -> ScriptAbortReason?,
    private val installGlobals: (Context, Scriptable) -> Unit,
) : ScriptEngine {
    private val factory: ContextFactory =
        object : ContextFactory() {
            override fun makeContext(): Context =
                super.makeContext().apply {
                    // 解释执行模式：Android 上不能生成 JVM 字节码（优化器产物无法
                    // dex），也是指令观察器生效的前提。setOptimizationLevel 要求
                    // 在 context 投入使用前调用——makeContext 正是唯一正确时机。
                    optimizationLevel = -1
                    setInstructionObserverThreshold(INSTRUCTION_OBSERVER_THRESHOLD)
                    setClassShutter(ClassShutter { false })
                }

            override fun observeInstructionCount(
                cx: Context,
                instructionCount: Int,
            ) {
                abortReason()?.let { throw ScriptAbortedError(it) }
            }
        }

    override fun evaluate(
        source: String,
        fileName: String,
    ): Any? =
        factory.call(
            ContextAction { cx ->
                val scope = cx.initSafeStandardObjects(null, false)
                installGlobals(cx, scope)
                cx.evaluateString(scope, source, fileName, 1, null)
            },
        )

    companion object {
        /** 观察器采样间隔：够密（亚毫秒级开销可忽略）又不至于每指令一次。 */
        private const val INSTRUCTION_OBSERVER_THRESHOLD = 10_000
    }
}
