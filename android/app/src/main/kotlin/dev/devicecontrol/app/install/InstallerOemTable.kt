package dev.devicecontrol.app.install

/**
 * 系统安装器/确认框的 OEM 差异表（纯数据）。
 *
 * 知识来源（逐个真机/源码核实过）：
 *  - AOSP/Google/MIUI/三星安装器包名；
 *  - MIUI 的「安装未知应用 / ADB 安装」权限框在 `com.miui.securitycenter`，
 *    ADB 安装确认的具体 Activity 是 `com.miui.permcenter.install.AdbInstallActivity`；
 *  - 按钮文案候选与排除词（「打开」永不点，「还喜欢」「官方安装」是广告位，
 *    小米/华为的安装页会混入推广按钮，同文案误点会装到别的 App）；
 *  - 华为安装页的风险勾选是 CheckBox（点击判定放宽到 CheckBox/Button 两类名）。
 *
 * 注意：ColorOS/vivo/华为的包名与文案尚无真机实测（占位），上线前按真机抓树校准。
 */
object InstallerOemTable {

    /**
     * 允许 confirmer"动手"的窗口包名白名单（安全闸：不在名单里的窗口一概不点，
     * 防止用户自己打开别的 App 时被误点）。
     */
    val INSTALLER_PACKAGES: Set<String> = setOf(
        "com.android.packageinstaller",          // AOSP
        "com.google.android.packageinstaller",   // Google（Play 版）
        "com.miui.packageinstaller",             // MIUI/HyperOS 安装器
        "com.miui.securitycenter",               // MIUI/HyperOS 权限框 + ADB 安装确认
        "com.samsung.android.packageinstaller",  // OneUI
        "com.coloros.packageinstaller",          // ColorOS/OPPO（占位）
        "com.oppo.packageinstaller",             // ColorOS 旧（占位）
        "com.vivo.packageinstaller",             // OriginOS/vivo（占位）
        "com.huawei.android.packageinstaller",   // EMUI/HarmonyOS（占位）
        "com.hihonor.android.packageinstaller",  // MagicOS（占位）
    )

    /**
     * 包名 → 允许的 Activity 子串（该包名下只有这些页面属于安装确认）。
     * MIUI 的 securitycenter 平时会弹各种权限框，必须限定 ADB 安装页，否则
     * confirmer 会去点无关的「允许」。
     */
    val ACTIVITY_ALLOW: Map<String, List<String>> = mapOf(
        "com.miui.securitycenter" to listOf("AdbInstallActivity", "permcenter.install"),
    )

    /** 阶段①：安装确认按钮（contains，大小写不敏感）。顺序即优先级。 */
    val INSTALL_CONFIRM_TEXTS: List<String> = listOf(
        "继续安装", "仍要安装", "安装应用", "安装", "继续",
        "Install anyway", "Install", "Continue", "Next", "确定", "OK",
    )

    /** 阶段②：安装成功页收尾按钮（只点完成/关闭，绝不点「打开」）。 */
    val COMPLETE_TEXTS: List<String> = listOf("完成", "关闭", "Done", "Close")

    /**
     * 硬排除：任何阶段都不点。contains 匹配即跳过该节点。
     * 「打开/Open」明确列为永不点（用户明确要求装完不自动拉起应用）；「取消/拒绝」
     * 自不必说；「还喜欢」「官方安装」是小米/华为安装页的推广位。
     */
    val EXCLUDE_TEXTS: List<String> = listOf(
        "打开", "Open", "取消", "Cancel", "拒绝", "不允许", "Don't install",
        "稍后", "以后", "下次", "放弃", "暂停安装", "还喜欢", "官方安装",
        "允许", "Allow",   // 只点「安装」语义按钮，不碰通用「允许」（RSA/权限框是另一条路）
    )

    /** 需要人工介入（点不掉）的页面特征词 → 归因 needs_user_action。 */
    val NEEDS_USER_TEXTS: List<String> = listOf(
        "密码", "验证身份", "指纹", "请输入", "纯净模式", "账号", "登录",
    )

    /** 被系统策略阻断（不是交互能解决的）→ 归因 blocked_by_policy。 */
    val BLOCKED_TEXTS: List<String> = listOf(
        "已阻止", "无法安装", "Play Protect", "风险应用", "不安全", "禁止安装",
    )

    /** 可点击控件的类名（Button/CheckBox；华为风险勾选是 CheckBox）。 */
    val CLICKABLE_CLASSES: Set<String> = setOf(
        "android.widget.Button", "android.widget.CheckBox", "android.widget.TextView",
    )
}