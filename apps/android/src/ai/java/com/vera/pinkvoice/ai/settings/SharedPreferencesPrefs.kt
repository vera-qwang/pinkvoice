package com.vera.pinkvoice.ai.settings

import android.content.Context
import android.content.SharedPreferences

/**
 * Android 侧的 [AiPrefs] 实现（`SharedPreferences`）。
 *
 * **存储的为什么在共享核心**：
 * 「新增设置项有没有同步持久化 key」这种漏改，只有真机才看得出来
 * （改了代码，重装后设置又变回默认值）。
 * 所以「哪些 key 要持久化」在共享核心里守住，
 * 「怎么存」各平台自己实现 ——
 * Android 用 `SharedPreferences`，iOS 用 Keychain + UserDefaults。
 *
 * 单独一个 SharedPreferences 文件，AI 版清单里 `allowBackup=false`，
 * 所以这个文件（含 API Key）不会被云备份带走。Key 以明文存在应用私有
 * 目录里 —— root 过的设备仍可能读到，这一点在设置页向用户说明。
 */
class SharedPreferencesPrefs(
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

/** 用 `Context` 构造 [AiSettingsStore] 的便捷入口。 */
fun aiSettingsStore(context: Context): AiSettingsStore = AiSettingsStore(
    SharedPreferencesPrefs(
        context.applicationContext.getSharedPreferences(
            AiSettingsStore.FILE,
            Context.MODE_PRIVATE,
        ),
    ),
)
