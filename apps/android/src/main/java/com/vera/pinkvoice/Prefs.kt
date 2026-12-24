package com.vera.pinkvoice

import android.content.Context
import com.vera.pinkvoice.audio.VoiceEngine
import com.vera.pinkvoice.ui.FrequencyRange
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
    private const val KEY_RANGE_MIN = "frequency_range_min_hz"
    private const val KEY_RANGE_MAX = "frequency_range_max_hz"
    private const val KEY_MONITOR_GAIN = "monitor_gain"
    private const val KEY_NOISE_LEVEL = "noise_reduction_level"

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
            .putInt(KEY_REPLAY_WINDOW, seconds.coerceIn(1, 300))
            .apply()
    }

    /**
     * 频率轴可见范围（Hz），对齐 iOS `Prefs.frequencyRange`：
     * 高音域用户调到 90–550 Hz 等范围后，重启 App 或旋转屏幕不会退回默认 90–300 Hz。
     */
    fun frequencyRange(
        context: Context,
        defaultMin: Float = FrequencyRange.DEFAULT_MIN_HZ,
        defaultMax: Float = FrequencyRange.DEFAULT_MAX_HZ,
    ): Pair<Float, Float> {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_RANGE_MIN) && !prefs.contains(KEY_RANGE_MAX)) {
            return defaultMin to defaultMax
        }
        val lo = prefs.getFloat(KEY_RANGE_MIN, defaultMin)
        val hi = prefs.getFloat(KEY_RANGE_MAX, defaultMax)
        val fixed = sanitizeFrequencyRange(lo, hi, defaultMin, defaultMax)
        if (fixed.first != lo || fixed.second != hi) {
            setFrequencyRange(context, fixed.first, fixed.second)
        }
        return fixed
    }

    fun setFrequencyRange(context: Context, minHz: Float, maxHz: Float) {
        val fixed = sanitizeFrequencyRange(
            minHz,
            maxHz,
            FrequencyRange.DEFAULT_MIN_HZ,
            FrequencyRange.DEFAULT_MAX_HZ,
        )
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_RANGE_MIN, fixed.first)
            .putFloat(KEY_RANGE_MAX, fixed.second)
            .apply()
    }

    internal fun sanitizeFrequencyRange(
        lower: Float,
        upper: Float,
        defaultMin: Float = FrequencyRange.DEFAULT_MIN_HZ,
        defaultMax: Float = FrequencyRange.DEFAULT_MAX_HZ,
    ): Pair<Float, Float> {
        var lo = if (lower.isFinite()) lower else defaultMin
        var hi = if (upper.isFinite()) upper else defaultMax
        if (lo < FrequencyRange.MIN_HZ) lo = FrequencyRange.MIN_HZ
        if (hi > FrequencyRange.MAX_HZ) hi = FrequencyRange.MAX_HZ
        if (hi - lo < FrequencyRange.MIN_GAP_HZ) {
            hi = minOf(FrequencyRange.MAX_HZ, lo + FrequencyRange.MIN_GAP_HZ)
            lo = minOf(lo, hi - FrequencyRange.MIN_GAP_HZ)
        }
        return lo to hi
    }

    /** 返听音量（0..2，对应 0%–200%）。 */
    fun monitorGain(context: Context, fallback: Float): Float {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = prefs.getFloat(KEY_MONITOR_GAIN, fallback)
        return if (v.isFinite() && v in 0f..2f) v else fallback
    }

    fun setMonitorGain(context: Context, gain: Float) {
        if (!gain.isFinite()) return
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_MONITOR_GAIN, gain.coerceIn(0f, 2f))
            .apply()
    }

    /** 返听降噪强度（0..1）。 */
    fun noiseReductionLevel(context: Context, fallback: Float): Float {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = prefs.getFloat(KEY_NOISE_LEVEL, fallback)
        return if (v.isFinite() && v in 0f..1f) v else fallback
    }

    fun setNoiseReductionLevel(context: Context, level: Float) {
        if (!level.isFinite()) return
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_NOISE_LEVEL, level.coerceIn(0f, 1f))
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
        if (!level.isFinite()) return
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
