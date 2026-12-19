package com.vera.pinkvoice

import android.content.Context
import com.vera.pinkvoice.audio.VoiceEngine
import com.vera.pinkvoice.ui.ThemeMode

/**
 * 轻量偏好存储。
 *
 * 目前只有"外观模式"和"回放窗口"两项，用 SharedPreferences 就够，
 * 没必要为它引入 DataStore 依赖。
 */
object Prefs {
    private const val FILE = "pinkvoice_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_REPLAY_WINDOW = "replay_window_seconds"
    private const val KEY_VOICE_ENHANCE = "voice_enhance_level"
    private const val KEY_CAPTURE_MODE = "capture_mode"

    fun themeMode(context: Context): ThemeMode {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, null))
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.storageKey)
            .apply()
    }

    /**
     * 回放窗口长度（秒）。
     *
     * 用户明确选过的选项，不该每次开 App 都退回默认值。
     *
     * @param fallback 存的值不合法时用这个。
     */
    fun replayWindowSeconds(context: Context, fallback: Int): Int {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = prefs.getInt(KEY_REPLAY_WINDOW, fallback)
        // 存的值可能被旧版本写坏过，越界就退回默认
        return if (v in 1..300) v else fallback
    }

    fun setReplayWindowSeconds(context: Context, seconds: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_REPLAY_WINDOW, seconds)
            .apply()
    }

    /**
     * 人声增强强度（0..1）。
     *
     * 存下来是因为它是**耳朵里的手感**：用户调过一次，
     * 下次开 App 不该又变回默认。
     *
     * @param fallback 存的值不合法时用这个。
     */
    fun voiceEnhanceLevel(context: Context, fallback: Float): Float {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = prefs.getFloat(KEY_VOICE_ENHANCE, fallback)
        // 存的值可能被旧版本写坏过，越界就退回默认
        return if (v.isFinite() && v in 0f..1f) v else fallback
    }

    fun setVoiceEnhanceLevel(context: Context, level: Float) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_VOICE_ENHANCE, level.coerceIn(0f, 1f))
            .apply()
    }

    /**
     * 采集模式（见 `VoiceEngine.CaptureMode`）。
     *
     * 存下来是因为它**改变信号本身** ——
     * 下次开 App 不该又悄悄退回另一种（用户会以为 App 变了）。
     *
     * @param fallback 存的值不合法时用这个。
     */
    fun captureMode(context: Context, fallback: VoiceEngine.CaptureMode): VoiceEngine.CaptureMode {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val key = prefs.getString(KEY_CAPTURE_MODE, null) ?: return fallback
        // 存的值可能来自旧版本（那时还没这个设置）——
        // 对不上就退回默认，别崩。
        return VoiceEngine.CaptureMode.entries.firstOrNull { it.name == key } ?: fallback
    }

    fun setCaptureMode(context: Context, mode: VoiceEngine.CaptureMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CAPTURE_MODE, mode.name)
            .apply()
    }
}
