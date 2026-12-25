package com.vera.pinkvoice

import android.os.Bundle
import android.content.BroadcastReceiver
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.vera.pinkvoice.audio.VoiceEngine
import com.vera.pinkvoice.ui.PinkVoiceTheme
import com.vera.pinkvoice.ui.ThemeMode
import com.vera.pinkvoice.ui.PinkVoiceApp

class MainActivity : ComponentActivity() {

    private val engine = VoiceEngine()
    private var dumpReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // debug 版默认打开共振峰诊断日志（release 不打）
        val debuggable =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        com.vera.pinkvoice.audio.Diagnostics.enabled = debuggable
        if (debuggable) {
            registerDumpReceiver()
        }
        // 采集模式要在**第一次开录音器之前**就设好 ——
        // 采集源和系统效果都写在建 AudioRecord 那一刻。
        engine.captureMode = Prefs.captureMode(this, VoiceEngine.CaptureMode.RAW)
        super.onCreate(savedInstanceState)
        setContent {
            var themeMode by remember { mutableStateOf(Prefs.themeMode(this@MainActivity)) }
            val dark = when (themeMode) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            PinkVoiceTheme(darkTheme = dark) {
                PinkVoiceApp(
                    engine = engine,
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        Prefs.setThemeMode(this@MainActivity, mode)
                    },
                )
            }
        }
    }

    /** 离开前台即释放麦克风。 */
    override fun onStop() {
        super.onStop()
        engine.stop()
        // 媒体流保活也收掉 —— 后台还占着蓝牙连接就没意义了。
        engine.releaseMediaStreamAlive()
    }

    override fun onDestroy() {
        dumpReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            dumpReceiver = null
        }
        super.onDestroy()
    }

    /**
     * 注册「导出最近音频」的调试接收器。
     *
     * ## 为什么只在 debug 版注册
     *
     * 这个广播会把**最近 20 秒的麦克风音频**写到磁盘上。
     * 正式版绝不能有这条路 —— App 对用户的承诺是「音频不落盘」，
     * 正式版要是留着一个能导出麦克风音频的广播，承诺就废了。
     * 所以这里用 `FLAG_DEBUGGABLE` 把住，和 [Diagnostics.enabled] 用的是同一个判据。
     *
     * ## 为什么文件写应用内部目录
     *
     * 原来写的是 `getExternalFilesDir(null)` ——
     * 那是 `/sdcard/Android/data/<包名>/files`，
     * 在 Android 10 及以下**别的 App 拿存储权限就能读**。
     * 也就是说 debug 包上，等于把「麦克风音频」公开给同设备上的任意 App。
     *
     * 现在写 `filesDir`（`/data/data/<包名>/files`）——
     * 这是**应用私有目录**，别的 App 读不到（root 除外）。
     * debug 包要取文件用（包名按实际 flavor 替换）：
     * ```
     * adb shell run-as com.vera.pinkvoice cat <路径> > out.wav
     * adb shell run-as com.vera.pinkvoice.ai cat <路径> > out.wav   # AI 版
     * ```
     *
     * 广播 action 用 `BuildConfig.APPLICATION_ID + ".DUMP_AUDIO"`：
     * 主版和 AI 版包名不同，两个 debug 包装在同一台机器上时不会互相触发。
     *
     * ## 残余风险（已知，明确接受）
     *
     * 接收器是 `RECEIVER_EXPORTED` —— 同设备上的任意 App 都能触发导出。
     * 想用 signature 级权限挡住，就得在 manifest 里声明权限并要求发送方持有，
     * 但那样 `adb shell am broadcast` 也会被挡掉（shell 用户拿不到 signature 权限），
     * 调试流程直接断掉。权衡下来：**保留导出，但文件只落内部目录**，
     * 于是最坏情况也只是「同设备任意 App 让本 App 把音频写到自己私有目录」，
     * 文件本身别人读不到。
     */
    private fun registerDumpReceiver() {
        if (dumpReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                // 诊断目录：放应用私有目录，不放外部存储。
                val dir = java.io.File(filesDir, "diagnostics")
                val f = java.io.File(dir, "live-${System.currentTimeMillis()}.wav")
                // 分析域（11 kHz）：共振峰分析跑在这一层，
                // 对照时必须给参照工具同一段样本。
                //
                // 秒数可以用 extra 改（默认 20）：
                // 环形缓冲是滚动的，取短一点才能只拿到「刚刚那几秒」。
                val sec = i?.getIntExtra("sec", 20) ?: 20
                val dumped = engine.dumpAnalysisAudio(f, sec)
                // 打印完整路径 —— 脚本靠这行拿到文件位置。
                android.util.Log.i("PinkVoiceDiag", "DUMP ${f.absolutePath} ${dumped}s")
            }
        }
        // 用 ContextCompat 兼容 API 26–32（三参 Context.registerReceiver 在 API < 33 会抛 NoSuchMethodError）
        ContextCompat.registerReceiver(
            this,
            receiver,
            android.content.IntentFilter(BuildConfig.APPLICATION_ID + ".DUMP_AUDIO"),
            ContextCompat.RECEIVER_EXPORTED,
        )
        dumpReceiver = receiver
    }
}
