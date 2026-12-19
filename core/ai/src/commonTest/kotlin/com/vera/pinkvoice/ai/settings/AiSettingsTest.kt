package com.vera.pinkvoice.ai.settings

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

class AiSettingsTest {

    @Test
    fun defaultIsNotConfiguredUntilSetupSaved() {
        assertFalse(AiSettings.DEFAULT.isConfigured)
        val configured = AiSettings.DEFAULT.copy(
            setupCompleted = true,
            workspaceId = "ws-123",
            apiKey = "sk-x",
        )
        assertTrue(configured.isConfigured)
    }

    @Test
    fun missingWorkspaceIdOrKeyIsNotConfigured() {
        val configured = AiSettings.DEFAULT.copy(setupCompleted = true)
        assertFalse(configured.isConfigured)
        assertFalse(configured.copy(workspaceId = "ws-1").isConfigured)
        assertFalse(configured.copy(workspaceId = "ws-1", apiKey = "").isConfigured)
    }

    @Test
    fun buildsLiveEndpointFromWorkspaceAndRegion() {
        val s = AiSettings.DEFAULT.copy(
            workspaceId = "ws-abc",
            region = BailianRegion.CN_BEIJING,
            entryModel = "qwen-audio-3.1-live",
        )
        assertEquals(
            "wss://ws-abc.cn-beijing.maas.aliyuncs.com/api-ws/v1/live?model=qwen-audio-3.1-live",
            s.endpoint,
        )
    }

    @Test
    fun buildsRealtimeEndpointForRealtimeModels() {
        val s = AiSettings.DEFAULT.copy(
            workspaceId = "ws-abc",
            region = BailianRegion.AP_SOUTHEAST_1,
            entryModel = "qwen-audio-3.1-realtime-flash",
        )
        assertEquals(
            "wss://ws-abc.ap-southeast-1.maas.aliyuncs.com/api-ws/v1/realtime" +
                "?model=qwen-audio-3.1-realtime-flash",
            s.endpoint,
        )
    }

    @Test
    fun endpointIsNullWithoutWorkspaceId() {
        assertNull(AiSettings.DEFAULT.endpoint)
    }

    /**
     * 前台语音模型由入口模型推出来。
     *
     * 以前这是**用户填的第二个输入框** —— 但 realtime 端点根本不发这个字段，
     * 填了是白填；而且把入口模型切成 live 时它不会跟着变，
     * 于是给 live 端点发了个它不认的模型名。
     */
    @Test
    fun frontModelFollowsEntryModel() {
        // realtime：模型名就在 URL 里，前台模型就是它自己。
        val realtime = AiSettings.DEFAULT.copy(entryModel = "qwen-audio-3.1-realtime-flash")
        assertEquals("qwen-audio-3.1-realtime-flash", realtime.frontModel)

        // live：必须是另一个家族的前台模型。
        val live = AiSettings.DEFAULT.copy(entryModel = "qwen-audio-3.1-live")
        assertEquals("qwen-audio-4.0-realtime-preview", live.frontModel)
    }

    /** 前台模型不该因为入口模型变了就失效 —— 它是推出来的。 */
    @Test
    fun frontModelIsNeverBlank() {
        assertTrue(AiSettings.DEFAULT.frontModel.isNotBlank())
        assertTrue(AiSettings.DEFAULT.copy(entryModel = "qwen-audio-3.1-live").frontModel.isNotBlank())
    }

    @Test
    fun serverVadCarriesSilenceThreshold() {
        // 防抢话的关键：服务端要等够这么长的静音才认为你说完了。
        val detection = AiSettings.DEFAULT.copy(
            turnMode = TurnMode.SERVER_VAD,
            silenceWait = SilenceWait.NORMAL,
        ).turnDetection
        assertNotNull(detection)
        assertNotNull(detection)
        assertEquals("server_vad", detection!!["type"])
        assertEquals(1200, detection["silence_duration_ms"])
    }

    @Test
    fun silenceWaitChangesTheThreshold() {
        val patient = AiSettings.DEFAULT.copy(
            turnMode = TurnMode.SERVER_VAD,
            silenceWait = SilenceWait.PATIENT,
        ).turnDetection
        val fast = AiSettings.DEFAULT.copy(
            turnMode = TurnMode.SERVER_VAD,
            silenceWait = SilenceWait.FAST,
        ).turnDetection
        assertEquals(1800, patient!!["silence_duration_ms"])
        assertEquals(800, fast!!["silence_duration_ms"])
    }

    @Test
    fun duplexHasNoSilenceParameters() {
        val detection = AiSettings.DEFAULT.copy(turnMode = TurnMode.DUPLEX).turnDetection
        assertEquals("duplex", detection!!["type"])
        assertNull(detection["silence_duration_ms"])
    }

    @Test
    fun smartTurnUsesSemanticBoundaryDetection() {
        val detection = AiSettings.DEFAULT.copy(turnMode = TurnMode.SMART).turnDetection
        assertEquals("smart_turn_v2", detection!!["type"])
    }

    @Test
    fun defaultEntryModelSupportsSmartTurn() {
        // live 端点只认 duplex（实测 server_vad / smart_turn_v2 都被拒），
        // duplex 会抢用户的话，所以默认必须用 realtime 家族。
        assertTrue(AiSettings.DEFAULT.entryModel.contains("realtime"))
        assertEquals(TurnMode.SMART, AiSettings.DEFAULT.turnMode)
    }

    @Test
    fun liveAndRealtimeUseDifferentVoiceNames() {
        val live = Voices.forEntry("qwen-audio-3.1-live")
        val realtime = Voices.forEntry("qwen-audio-3.1-realtime-flash")
        assertTrue(live.any { it.id == "yunshu" })
        assertTrue(realtime.any { it.id == "longanqian_v3.1" })
        // 两边不能有交集 —— 用错了服务端会拒掉整个 session.update。
        val overlap = live.map { it.id }.toSet() intersect realtime.map { it.id }.toSet()
        assertTrue(overlap.isEmpty())
    }

    @Test
    fun micIsPausedWhileAiSpeaksByDefault() {
        // 默认暂停上传：外放时 AI 的声音会被麦克风收回去，
        // 服务端会把它转写成「用户说的话」，模型也会顺着回声自己接话。
        assertEquals(MicWhileAiSpeaks.PAUSE, AiSettings.DEFAULT.micWhileAiSpeaks)
    }

    @Test
    fun defaultVoiceBelongsToDefaultEntryModel() {
        val options = Voices.forEntry(AiSettings.DEFAULT.entryModel)
        assertTrue(options.any { it.id == AiSettings.DEFAULT.voice })
    }

    @Test
    fun manualModeOmitsTurnDetection() {
        // 手动模式在协议里是「不配 turn_detection」。
        assertNull(AiSettings.DEFAULT.copy(turnMode = TurnMode.MANUAL).turnDetection)
    }

    @Test
    fun serverVadIsNotTheDefaultBecauseLiveRejectsIt() {
        // live 端点实测不认 server_vad（只有 duplex 能过）。
        // 默认走 realtime + smart_turn_v2。
        assertEquals(TurnMode.SMART, AiSettings.DEFAULT.turnMode)
    }

    @Test
    fun aiGreetsFirstByDefault() {
        // 接通后一片安静会让人以为没接通 —— 默认让 AI 先打个招呼。
        assertTrue(AiSettings.DEFAULT.greetingEnabled)
    }

    @Test
    fun greetingCanBeTurnedOff() {
        val off = AiSettings.DEFAULT.copy(greetingEnabled = false)
        assertFalse(off.greetingEnabled)
    }
}
