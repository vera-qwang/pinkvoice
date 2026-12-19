package com.vera.pinkvoice.ai.settings

/**
 * 百炼的业务空间地域。
 *
 * 实时语音用的是**业务空间专属域名**，不同地域域名不同。
 */
enum class BailianRegion(val label: String, val host: String) {
    CN_BEIJING("华北2（北京）", "cn-beijing.maas.aliyuncs.com"),
    AP_SOUTHEAST_1("新加坡", "ap-southeast-1.maas.aliyuncs.com"),
}

/**
 * 交互模式（对应 `session.turn_detection.type`）。
 *
 * - [SERVER_VAD] 服务端语音活动检测：你说完并停够 [AiSettings.silenceMs]，
 *   AI 才接话。**不会抢话**（推荐）。
 * - [DUPLEX] 双工：模型边听边说，随时可以打断。听起来更自然，
 *   但它会把你的句中换气当成「说完了」，抢在你话没说完时开口。
 * - [MANUAL] 手动：点一下结束才发送这一轮。
 */
enum class TurnMode(val label: String, val description: String) {
    SERVER_VAD(
        label = "说完再接话",
        description = "你说完并停一会儿，AI 才开口。不会抢话。",
    ),
    SMART(
        label = "智能轮次",
        description = "AI 靠语义判断你说完没有，句中的停顿和「嗯」不会骗它。",
    ),
    DUPLEX(
        label = "双工（可打断）",
        description = "AI 一边听一边说，你能随时插话。但它容易抢在你话没说完时开口。",
    ),
    MANUAL(
        label = "手动（点一下结束）",
        description = "点一下结束才把这一轮发出去。",
    ),
}

/**
 * 可选的入口模型。
 *
 * **只有这两个是验证过能用的** —— 让用户从下拉里挑，
 * 而不是手打模型名（打错一个字母，服务端会拒，
 * 而报错信息看不出是模型名写错了）。
 */
data class EntryModelOption(val id: String, val label: String, val note: String)

object EntryModels {

    /** realtime 端点：按 token 计费，不会抢话。 */
    const val REALTIME_FLASH = "qwen-audio-3.1-realtime-flash"

    /** live 端点：按秒计费，能打断，但会抢话。 */
    const val LIVE = "qwen-audio-3.1-live"

    val ALL = listOf(
        EntryModelOption(
            id = REALTIME_FLASH,
            label = "Realtime Flash",
            note = "按 token 计费，便宜。AI 靠语义判断你说完没有，不会抢话。",
        ),
        EntryModelOption(
            id = LIVE,
            label = "Live",
            note = "按秒计费（0.00333 元/秒）。能随时插话，但容易抢在你话没说完时开口。",
        ),
    )

    /** 认得这个模型名吗？认不得就回默认的。 */
    fun isKnown(id: String): Boolean = ALL.any { it.id == id }

    fun labelOf(id: String): String = ALL.firstOrNull { it.id == id }?.label ?: id
}

/**
 * 可选音色。
 *
 * **两个端点的音色名完全不通用**：
 * - live（`qwen-audio-3.1-live`）用 `yunshu` / `xiaoman` 这类短名；
 * - realtime（`qwen-audio-3.1-realtime-flash`）用 `longanqian_v3.1` 这类带版本号的。
 *
 * 用错了服务端会直接回 `Unsupported voice`（连整个 session.update 都被拒）。
 */
data class VoiceOption(val id: String, val label: String)

object Voices {

    /** live 端点的音色。 */
    val LIVE = listOf(
        VoiceOption("yunshu", "云舒"),
        VoiceOption("xiaoman", "小满"),
        VoiceOption("wanfeng", "晚风"),
        VoiceOption("qingyou", "青柚"),
        VoiceOption("poxiao", "婆娑"),
        VoiceOption("maiya", "麦雅"),
        VoiceOption("wulong", "乌龙"),
        VoiceOption("xuesong", "雪松"),
    )

    /** realtime 端点的音色（服务端返回的清单节选）。 */
    val REALTIME = listOf(
        VoiceOption("longanqian_v3.1", "龙安浅"),
        VoiceOption("longanlingxin_v3.1", "龙安灵心"),
        VoiceOption("longanlufeng_v3.1", "龙安陆风"),
        VoiceOption("longanlingxi_v3.1", "龙安灵犀"),
        VoiceOption("longanxiaoxin_v3.1", "龙安晓心"),
        VoiceOption("longanfengyue_v3.1", "龙安风月"),
        VoiceOption("longanyuanfei_v3.1", "龙安远菲"),
        VoiceOption("longpaopao_v3.1", "龙安泡泡"),
        VoiceOption("longshanshan_v3.1", "龙安杉杉"),
        VoiceOption("guyunshu_v3.1", "古云舒"),
    )

    /** 按端点家族取音色表。 */
    fun forEntry(entryModel: String): List<VoiceOption> =
        if (entryModel.contains("live")) LIVE else REALTIME

    /** 该端点的默认音色。 */
    fun defaultFor(entryModel: String): String =
        forEntry(entryModel).first().id
}

/**
 * AI 说话的时候，麦克风要不要继续往上传。
 *
 * 外放时 AI 的声音会被麦克风收回去。哪怕把音量压得很低，
 * 服务端仍可能把它**转写成用户说的话** —— 不只是界面上多一条气泡，
 * 模型那边也会以为是你说的，会顺着回声自己接话。
 *
 * 所以默认是「暂停上传」：AI 说话时麦克风不往上传，
 * 服务端绝对收不到回声。代价是 AI 说话时你插话它听不见。
 */
enum class MicWhileAiSpeaks(val label: String, val description: String) {
    PAUSE(
        label = "暂停上传",
        description = "AI 说话时不把麦克风传上去。不会串台；代价是它说话时你插话它听不见。",
    ),
    KEEP(
        label = "继续上传",
        description = "AI 说话时照常上传，你能插话打断它。外放时可能把 AI 的声音当成你的话。",
    ),
}

/**
 * 「等多久算你说完了」的档位。
 *
 * 中文说话句子里本来就有几百毫秒的换气，服务端如果按 500ms 静音就判定
 * 你说完了，就会抢话。宁可等久一点 —— 多等半秒不会难受，抢话很烦。
 */
enum class SilenceWait(val label: String, val millis: Int) {
    FAST("灵敏（0.8 秒）", 800),
    NORMAL("正常（1.2 秒）", 1200),
    PATIENT("耐心（1.8 秒）", 1800),
}

/** 对话语言。跟着提示词告诉模型，用户用哪种语言说话。 */
enum class AiLanguage(val label: String, val promptHint: String) {
    SYSTEM("跟随系统", "用户可能会用中文或英文说话，请用他使用的语言回复。"),
    CHINESE("中文", "用户用中文说话，请用中文回复。"),
    ENGLISH("English", "The user speaks English; reply in English."),
}

data class AiSettings(
    /** 业务空间 ID（百炼控制台里能看到，形如 `ws-xxxx`）。 */
    val workspaceId: String = "",
    val region: BailianRegion = BailianRegion.CN_BEIJING,
    /** 百炼 API Key。 */
    val apiKey: String = "",

    /**
     * 自定义接入地址（留空 = 按业务空间自动拼）。
     *
     * 什么时候需要：
     * - 走公司网关 / 代理；
     * - 连本地自建的服务做调试。
     *
     * ⚠️ 用 `ws://`（而不是 `wss://`）时，API Key 是**明文**过网的，
     * 只在本地调试时用。
     */
    val customEndpoint: String = "",

    /**
     * 服务入口模型（URL 里的 `model=`）。
     *
     * - `qwen-audio-3.1-realtime-flash`：**默认**。按 token 计费，
     *   而且支持 `smart_turn_v2` —— 模型靠语义判断你说完没有，
     *   句中的停顿和「嗯、啊」骗不了它，所以不会抢话。
     * - `qwen-audio-3.1-live`：按秒计费（0.00333 元/秒，最少 3 秒）。
     *   但它的 `turn_detection` **只认 `duplex`**（实测 `server_vad`
     *   和 `smart_turn_v2` 都会被拒），双工会把句中换气当成「说完了」，
     *   于是抢在你话没说完时开口。
     */
    val entryModel: String = "qwen-audio-3.1-realtime-flash",

    /**
     * 音色 ID。
     *
     * live 和 realtime 的音色名不通用，见 [Voices]。
     */
    val voice: String = "longanqian_v3.1",

    val turnMode: TurnMode = TurnMode.SMART,

    /** 「等多久算你说完了」。只在 [TurnMode.SERVER_VAD] 下有意义。 */
    val silenceWait: SilenceWait = SilenceWait.NORMAL,

    /** AI 说话时麦克风要不要继续上传（防回声串台）。 */
    val micWhileAiSpeaks: MicWhileAiSpeaks = MicWhileAiSpeaks.PAUSE,

    /** 对话时把本轮音高摘要附在系统提示词里。 */
    val includePitch: Boolean = true,
    val language: AiLanguage = AiLanguage.SYSTEM,

    /**
     * 接通会话后 AI 是不是先开口打招呼。
     *
     * 默认**开**：刚点下麦克风就一片安静，很容易以为没接通；而「先打个招呼」
     * 顺便也把「可以说话了」这件事说清楚了。
     *
     * 关掉之后是「等用户先开口」的老行为 —— 适合已经习惯直接说话的场合。
     */
    val greetingEnabled: Boolean = true,
    /**
     * 用户至少保存过一次设置。
     *
     * 默认值只是**预填**，不等于用户已经配置好；没有这个标记的话，
     * 第一次进 AI 页会直接显示聊天页（但没有 Key），
     * 用户点麦克风才吃到 401。首次进入必须先看到设置/隐私说明。
     */
    val setupCompleted: Boolean = false,
) {
    /**
     * 前台语音模型（`session.model`）。
     *
     * **由 [entryModel] 推出来，不是用户填的。**
     *
     * 以前这里是第二个输入框，但两个端点家族的行为不一样：
     *
     * - **realtime**（默认）：模型名就在 URL 的 `?model=` 里，
     *   `session.update` **根本不发** `model` 字段（见 `QwenSession`）——
     *   用户填什么都是白填。
     * - **live**：`session.update` 要带 `model`，而且**必须是**
     *   `qwen-audio-4.0-realtime-preview`（另一个模型家族）。
     *
     * 所以留一个输入框就够了 —— 之前留两个还有个坑：
     * 用户把入口模型切成 live，前台模型**不会跟着变**，
     * 于是给 live 端点发了个它不认的模型名。
     */
    val frontModel: String
        get() = if (entryModel.contains("live")) LIVE_FRONT_MODEL else entryModel

    /** 业务空间 ID 和 Key 都填了才算配置完成。 */
    val isConfigured: Boolean
        get() = setupCompleted &&
            workspaceId.isNotBlank() &&
            apiKey.isNotBlank() &&
            entryModel.isNotBlank()

    /**
     * `session.turn_detection` 的实际内容。
     *
     * `null` = 手动（点一下结束才发送）。
     *
     * 注意：`turn_detection` **只能在发送第一个音频之前**改
     * （服务端要求 IDLE 状态），所以这段配置必须在连接刚建立时发一次，
     * 之后就不能再动了。
     */
    val turnDetection: Map<String, Any?>?
        get() = when (turnMode) {
            TurnMode.SERVER_VAD -> mapOf(
                "type" to "server_vad",
                // 语音活动阈值：调低 = 更容易判定为「在说话」。
                "threshold" to 0.5,
                // 判定开始说话前多留一点音频，避免吃掉第一个字。
                "prefix_padding_ms" to 300,
                // 判定说完需要的静音时长 —— 防抢话的关键参数。
                "silence_duration_ms" to silenceWait.millis,
            )
            TurnMode.SMART -> mapOf("type" to "smart_turn_v2")
            TurnMode.DUPLEX -> mapOf("type" to "duplex")
            TurnMode.MANUAL -> null
        }

    /** 实时语音的 WebSocket 地址。 */
    val endpoint: String?
        get() {
            val custom = customEndpoint.trim()
            if (custom.isNotEmpty()) return custom
            val id = workspaceId.trim()
            if (id.isEmpty()) return null
            val path = if (entryModel.contains("live")) "live" else "realtime"
            return "wss://$id.${region.host}/api-ws/v1/$path?model=$entryModel"
        }

    val trimmedKey: String get() = apiKey.trim()
    val trimmedVoice: String get() = voice.trim()
    val trimmedEntryModel: String get() = entryModel.trim()

    /**
     * 前台语音模型（trim 过的）。
     *
     * 由 [entryModel] 推出来，见 [frontModel]。
     */
    val trimmedFrontModel: String get() = frontModel.trim()

    companion object {
        val DEFAULT = AiSettings()

        /**
         * live 端点的前台语音模型。
         *
         * live 的 `session.update` 必须带这个模型名 —— 它和入口模型
         * （`qwen-audio-3.1-live`）**不是同一个家族**。
         */
        const val LIVE_FRONT_MODEL = "qwen-audio-4.0-realtime-preview"
    }
}
