package com.vera.pinkvoice.ai.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置的持久化往返。
 *
 * 用内存版的 [AiPrefs] 而不是 `SharedPreferences` ——
 * 后者在 JVM 单测里只是 `android.jar` 的桩，读不回写进去的值。
 */
class AiSettingsStoreTest {

    @Test
    fun freshInstallHasDefaults() {
        val store = AiSettingsStore(FakePrefs())
        val loaded = store.load()
        assertEquals(AiSettings.DEFAULT, loaded)
    }

    @Test
    fun greetingIsOnByDefault() {
        // 默认开：接通后 AI 先打个招呼。
        val store = AiSettingsStore(FakePrefs())
        assertTrue(store.load().greetingEnabled)
    }

    @Test
    fun greetingSurvivesSaveAndLoad() {
        // 改了设置项但忘了加持久化 key，只有真机才看得出来（重装就变回默认）。
        val prefs = FakePrefs()
        val store = AiSettingsStore(prefs)
        val settings = store.load().copy(greetingEnabled = false)
        store.save(settings)
        assertFalse(store.load().greetingEnabled)
        // 再存一次别的设置，别把这一项冲掉。
        store.save(store.load().copy(includePitch = false))
        assertFalse(store.load().greetingEnabled)
    }

    @Test
    fun greetingCanBeTurnedBackOn() {
        val store = AiSettingsStore(FakePrefs())
        store.save(store.load().copy(greetingEnabled = false))
        store.save(store.load().copy(greetingEnabled = true))
        assertTrue(store.load().greetingEnabled)
    }

    @Test
    fun otherSettingsSurviveSaveAndLoad() {
        val store = AiSettingsStore(FakePrefs())
        val settings = AiSettings.DEFAULT.copy(
            workspaceId = "ws-abc",
            apiKey = "sk-test",
            entryModel = "qwen-audio-3.1-realtime-flash",
            turnMode = TurnMode.SERVER_VAD,
            silenceWait = SilenceWait.PATIENT,
            micWhileAiSpeaks = MicWhileAiSpeaks.KEEP,
            includePitch = false,
            language = AiLanguage.CHINESE,
            setupCompleted = true,
        )
        store.save(settings)
        val loaded = store.load()
        assertEquals("ws-abc", loaded.workspaceId)
        assertEquals("sk-test", loaded.apiKey)
        assertEquals(TurnMode.SERVER_VAD, loaded.turnMode)
        assertEquals(SilenceWait.PATIENT, loaded.silenceWait)
        assertEquals(MicWhileAiSpeaks.KEEP, loaded.micWhileAiSpeaks)
        assertFalse(loaded.includePitch)
        assertEquals(AiLanguage.CHINESE, loaded.language)
        assertTrue(loaded.setupCompleted)
        assertTrue(loaded.greetingEnabled)
    }

    @Test
    fun clearingApiKeyKeepsTheGreetingSetting() {
        val store = AiSettingsStore(FakePrefs())
        store.save(store.load().copy(apiKey = "sk-test", greetingEnabled = false))
        store.clearApiKey()
        val loaded = store.load()
        assertEquals("", loaded.apiKey)
        assertFalse(loaded.greetingEnabled)
    }

    /** 内存版的键值存储（等价于 SharedPreferences 的一小部分）。 */
    private class FakePrefs : AiPrefs {
        private val values = mutableMapOf<String, Any?>()

        override fun getString(key: String): String? = values[key] as? String

        override fun getBoolean(key: String, default: Boolean): Boolean =
            values[key] as? Boolean ?: default

        override fun edit(block: AiPrefs.Editor.() -> Unit) {
            val editor = object : AiPrefs.Editor {
                override fun putString(key: String, value: String?) {
                    if (value == null) values.remove(key) else values[key] = value
                }

                override fun putBoolean(key: String, value: Boolean) {
                    values[key] = value
                }

                override fun remove(key: String) {
                    values.remove(key)
                }
            }
            editor.block()
        }
    }
}
