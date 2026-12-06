package com.vera.pinkvoice.ai.settings

import android.content.Context
import android.content.SharedPreferences

/**
 * 设置存储用到的最小键值接口。
 *
 * 为什么要这层：持久化落在 `SharedPreferences` 里，那是 Android 的东西 ——
 * JVM 单测里 `android.jar` 只有桩方法，读不回写进去的值。抽成接口之后，
 * 「新增设置项有没有同步持久化 key」就能在单测里守住
 * （这种漏改只有真机才看得出来：改了代码，重装后设置又变回默认值）。
 */
interface AiPrefs {

    /** 读一个字符串（没有就是 null）。 */
    fun getString(key: String): String?

    /** 读一个布尔值（没有就是 [default]）。 */
    fun getBoolean(key: String, default: Boolean): Boolean

    /** 一批写入（对应 `SharedPreferences` 的一次 `edit`）。 */
    fun edit(block: Editor.() -> Unit)

    interface Editor {
        fun putString(key: String, value: String?)

        fun putBoolean(key: String, value: Boolean)

        fun remove(key: String)
    }
}

/**
 * AI 设置的持久化。
 *
 * 单独一个 SharedPreferences 文件，AI 版清单里 `allowBackup=false`，
 * 所以这个文件（含 API Key）不会被云备份带走。Key 以明文存在应用私有
 * 目录里 —— root 过的设备仍可能读到，这一点在设置页向用户说明。
 *
 * 聊天记录**不落盘**：只在内存里，App 退出即消失。
 */
class AiSettingsStore(private val prefs: AiPrefs) {

    constructor(context: Context) : this(
        SharedPreferencesPrefs(
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
        ),
    )

    fun load(): AiSettings {
        val default = AiSettings.DEFAULT
        val region = prefs.getString(KEY_REGION)?.let { name ->
            BailianRegion.entries.firstOrNull { it.name == name }
        } ?: default.region
        val language = prefs.getString(KEY_LANGUAGE)?.let { name ->
            AiLanguage.entries.firstOrNull { it.name == name }
        } ?: default.language
        val turnMode = prefs.getString(KEY_TURN_MODE)?.let { name ->
            TurnMode.entries.firstOrNull { it.name == name }
        } ?: default.turnMode
        val silenceWait = prefs.getString(KEY_SILENCE_WAIT)?.let { name ->
            SilenceWait.entries.firstOrNull { it.name == name }
        } ?: default.silenceWait
        val micWhileAiSpeaks = prefs.getString(KEY_MIC_WHILE_AI)?.let { name ->
            MicWhileAiSpeaks.entries.firstOrNull { it.name == name }
        } ?: default.micWhileAiSpeaks
        val entryModel = prefs.getString(KEY_ENTRY_MODEL) ?: default.entryModel
        val savedVoice = prefs.getString(KEY_VOICE) ?: default.voice
        // 两个端点的音色名不通用。用户从 live 换成 realtime 后，
        // 原来的 yunshu 服务端不认（会拒掉整个 session.update）。
        // 这里悄悄换成新端点的默认音色。
        val voice = if (Voices.forEntry(entryModel).any { it.id == savedVoice }) {
            savedVoice
        } else {
            Voices.defaultFor(entryModel)
        }
        return AiSettings(
            workspaceId = prefs.getString(KEY_WORKSPACE_ID) ?: default.workspaceId,
            region = region,
            apiKey = prefs.getString(KEY_API_KEY) ?: default.apiKey,
            customEndpoint = prefs.getString(KEY_CUSTOM_ENDPOINT) ?: default.customEndpoint,
            entryModel = entryModel,
            frontModel = prefs.getString(KEY_FRONT_MODEL) ?: default.frontModel,
            voice = voice,
            turnMode = turnMode,
            silenceWait = silenceWait,
            micWhileAiSpeaks = micWhileAiSpeaks,
            includePitch = prefs.getBoolean(KEY_INCLUDE_PITCH, default.includePitch),
            language = language,
            greetingEnabled = prefs.getBoolean(KEY_GREETING_ENABLED, default.greetingEnabled),
            setupCompleted = prefs.getBoolean(KEY_SETUP_COMPLETED, false),
        )
    }

    fun save(settings: AiSettings) {
        prefs.edit {
            putString(KEY_WORKSPACE_ID, settings.workspaceId)
            putString(KEY_REGION, settings.region.name)
            putString(KEY_API_KEY, settings.apiKey)
            putString(KEY_CUSTOM_ENDPOINT, settings.customEndpoint)
            putString(KEY_ENTRY_MODEL, settings.entryModel)
            putString(KEY_FRONT_MODEL, settings.frontModel)
            putString(KEY_VOICE, settings.voice)
            putString(KEY_TURN_MODE, settings.turnMode.name)
            putString(KEY_SILENCE_WAIT, settings.silenceWait.name)
            putString(KEY_MIC_WHILE_AI, settings.micWhileAiSpeaks.name)
            putBoolean(KEY_INCLUDE_PITCH, settings.includePitch)
            putString(KEY_LANGUAGE, settings.language.name)
            putBoolean(KEY_GREETING_ENABLED, settings.greetingEnabled)
            putBoolean(KEY_SETUP_COMPLETED, settings.setupCompleted)
        }
    }

    fun clearApiKey() {
        prefs.edit { remove(KEY_API_KEY) }
    }

    private companion object {
        const val FILE = "pinkvoice_ai_prefs"
        const val KEY_WORKSPACE_ID = "workspace_id"
        const val KEY_REGION = "region"
        const val KEY_API_KEY = "api_key"
        const val KEY_CUSTOM_ENDPOINT = "custom_endpoint"
        const val KEY_ENTRY_MODEL = "entry_model"
        const val KEY_FRONT_MODEL = "front_model"
        const val KEY_VOICE = "voice"
        const val KEY_TURN_MODE = "turn_mode"
        const val KEY_SILENCE_WAIT = "silence_wait"
        const val KEY_MIC_WHILE_AI = "mic_while_ai"
        const val KEY_INCLUDE_PITCH = "include_pitch"
        const val KEY_LANGUAGE = "language"
        const val KEY_GREETING_ENABLED = "greeting_enabled"
        const val KEY_SETUP_COMPLETED = "setup_completed"
    }
}

/** [AiPrefs] 的 `SharedPreferences` 实现。 */
private class SharedPreferencesPrefs(
    private val prefs: SharedPreferences,
) : AiPrefs {

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun getBoolean(key: String, default: Boolean): Boolean =
        prefs.getBoolean(key, default)

    override fun edit(block: AiPrefs.Editor.() -> Unit) {
        val editor = prefs.edit()
        val wrapper = object : AiPrefs.Editor {
            override fun putString(key: String, value: String?) {
                if (value == null) editor.remove(key) else editor.putString(key, value)
            }

            override fun putBoolean(key: String, value: Boolean) {
                editor.putBoolean(key, value)
            }

            override fun remove(key: String) {
                editor.remove(key)
            }
        }
        wrapper.block()
        editor.apply()
    }
}
