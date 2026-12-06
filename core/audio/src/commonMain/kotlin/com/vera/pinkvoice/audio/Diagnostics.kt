package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 共振峰分析的诊断开关。
 *
 * 打开后每 16 帧（约 256 ms）往日志打一行：
 *
 * - Android：`adb logcat -s PinkVoiceDiag`
 * - iOS：Xcode console（tag `PinkVoiceDiag`）
 *
 * 内容是**原始的根列表和 LPC 包络** ——
 * 这样才能判断「界面上的 F1 是真的 F1，还是 F2 顶替的」。
 * 只对着两个数字永远判断不出来。
 *
 * 默认关闭：正常使用不该刷日志。
 *
 * ## 为什么日志要走 [DspLog]
 *
 * 这一层是共享核心（commonMain），里面**不能**出现 `android.util.Log` ——
 * 那是 Android 专有的。日志出口抽象成一个 expect，各平台各给一份实现：
 * Android 落到 logcat，iOS 落到系统日志。
 *
 * 注意 [VoiceQualityAnalyzer] 直接依赖本对象，而它自己并没有 import 任何
 * android 包 —— 这是个**隐藏的**平台依赖，不留意就会在移植时炸出来。
 */
object Diagnostics {
    @Volatile
    var enabled: Boolean = false

    fun log(msg: String) {
        DspLog.d(TAG, msg)
    }

    private const val TAG = "PinkVoiceDiag"
}

/**
 * 共享核心的日志出口。
 *
 * 只留 [d]（debug）一级：核心里的日志全是诊断用途，不需要 info/warn/error 分级，
 * 也不需要按级别过滤 —— 真正需要分级的东西都留在各平台的胶水层。
 */
expect object DspLog {
    fun d(tag: String, msg: String)
}
