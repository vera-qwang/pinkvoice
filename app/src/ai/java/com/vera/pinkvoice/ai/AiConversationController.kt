package com.vera.pinkvoice.ai

import android.content.Context
import android.util.Log
import com.vera.pinkvoice.ai.chat.ChatEvent
import com.vera.pinkvoice.ai.chat.ChatMessage
import com.vera.pinkvoice.ai.chat.ChatPhase
import com.vera.pinkvoice.ai.chat.ChatReducer
import com.vera.pinkvoice.ai.chat.ChatRole
import com.vera.pinkvoice.ai.chat.ChatState
import com.vera.pinkvoice.ai.prompt.PitchSummary
import com.vera.pinkvoice.ai.prompt.SystemPrompt
import com.vera.pinkvoice.ai.realtime.QwenRealtimeClient
import com.vera.pinkvoice.ai.settings.AiSettings
import com.vera.pinkvoice.ai.settings.AiSettingsStore
import com.vera.pinkvoice.ai.speech.RealtimeAudioPlayer
import com.vera.pinkvoice.ai.speech.RealtimeAudioSender
import com.vera.pinkvoice.audio.EngineStatus
import com.vera.pinkvoice.audio.VoiceEngine
import com.vera.pinkvoice.ui.AiUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * AI 实时语音对话的胶水层。
 *
 * ## 一轮是怎么跑的
 *
 * ```
 * 点麦克风 → WebSocket 连上百炼 → session.update 配置会话
 *          → 麦克风音频持续上行（16 kHz PCM）
 *          → 模型实时回语音（24 kHz PCM）+ 字幕
 *          → 边回边播，用户随时可以插话（双工）
 * ```
 *
 * 上下文由**服务端**维护，所以这里不需要每轮重发历史。
 *
 * 所有公开方法都应该在主线程调用（Compose 的点击回调本身就是主线程）。
 */
class AiConversationController(
    context: Context,
    private val engine: VoiceEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val appContext = context.applicationContext
    private val settingsStore = AiSettingsStore(appContext)
    private val audioPlayer = RealtimeAudioPlayer(appContext).apply {
        // 播放失败要看得见，但不能只写日志。
        // 用 notice（灰色提示）而不是 error（红色错误条）：播放问题多半是
        // 「切页/插话时播放器被释放」这种内部竞态，不是用户的错。
        onError = { message -> update(ChatEvent.SetNotice(message)) }
    }

    private val _state = MutableStateFlow(ChatState(settings = settingsStore.load()))
    val state: StateFlow<ChatState> = _state.asStateFlow()

    /**
     * 监测页用的派生状态（flavor 无关）。
     *
     * 主版的控件栏在 `src/main`，它得知道「要不要画 AI 按钮」、
     * 「按钮现在是什么状态」，但**不该**看见 [ChatState] ——
     * 那个类型只存在于 `src/ai`。所以在这里转一道。
     */
    val uiState: StateFlow<AiUiState> = _state
        .map { aiUiState(it.phase, it.aiSpeaking) }
        .stateIn(scope, SharingStarted.Eagerly, aiUiState(ChatPhase.Idle, false))

    /** 引擎是否在采集（AI 页也要能看/能停，因为这一页隐藏了全局 ControlBar）。 */
    val monitoring: StateFlow<Boolean> = engine.status
        .map { it is EngineStatus.Running }
        .stateIn(scope, SharingStarted.Eagerly, engine.status.value is EngineStatus.Running)

    private val welcome = ChatMessage(
        role = ChatRole.ASSISTANT,
        content = "你好，我是 PinkVoice 的对话伙伴。点下面的麦克风，像平常一样说话就行。",
        local = true,
    )

    private var client: QwenRealtimeClient? = null
    private var sender: RealtimeAudioSender? = null

    /**
     * 轮次 id 自增器。
     *
     * 轮次是「用户一句 + AI 一句」。服务端的事件靠它配对回正确的轮次 ——
     * realtime 端点的完整转写会晚一两秒才到，**顺序只能由轮次决定**，
     * 靠事件到达顺序决定就一定乱。
     */
    private var turnSeq = 0

    /** 服务端的发言 id → 轮次 id（realtime 端点的 `item_id`）。 */
    private val turnByItemId = HashMap<String, String>()

    /** 服务端的回复 id → 轮次 id（realtime 的 `response_id`）。 */
    private val turnByResponseId = HashMap<String, String>()

    /** 当前这一轮的轮次 id。 */
    private var currentTurnId: String? = null

    /**
     * 当前这一轮对用户输入关闭了吗（live 路径用）。
     *
     * AI 一开口就关闭 —— 用户下一句话属于新的一轮。
     */
    private var turnClosedForUser = false

    /** 本地检测到的「用户开始说话」时刻（用于算这一轮音高）。 */
    private var utteranceStartNs = 0L

    /**
     * AI 开口的时间戳（纳秒，0 = 这一轮 AI 还没开口）。
     *
     * 用来**截断音高测量窗口**：AI 说话时麦克风里混着它的声音（回声），
     * 那部分的音高不是用户��。所以窗口只取「用户说话」那一段。
     */
    private var aiSpeechStartNs = 0L

    /** 上一轮算出来的音高摘要，下一轮开始时带给模型。 */
    private var lastPitch: PitchSummary? = null

    private var localSpeaking = false

    /**
     * AI 正在出声（本地状态）。
     *
     * 用途是**压回声**：AI 说话时把上行增益调低（见 [RealtimeAudioSender.inputGain]），
     * 不然模型会听见自己，不停打断自己（表现为「响应断断续续」）。
     */
    private var aiSpeaking = false

    /**
     * 最近一次收到 AI 输出（音频**或**字幕）的时间。
     *
     * 字幕和音频是两条独立的流，它们之间可能有超过 1.2 秒的空档
     * （模型在组织下一句）。判断「AI 说完了」必须看**两条流** ——
     * 只看字幕的话，会在 AI 说话中途误判成「说完了」，于是：
     * 回声增益被恢复 → 回声涌进麦克风 → 本地 VAD 误判用户开口
     * → 播放器被停掉 → **正在播的那两个字被丢掉**（语音断流）。
     */
    private var lastAiOutputAtMs = 0L

    /** AI 说完之后的收尾任务（用于判断「这一轮结束了」）。 */
    private var turnEndJob: Job? = null

    /**
     * 服务端说这一轮说完了吗（`response.done` 到了）。
     *
     * **为什么不能用「静音超时」判断**：AI 一句话里本来就有停顿
     * （实测服务端两次下发音频之间能隔 1 秒以上）。用 1.2 秒的静音
     * 去猜「说完了」，会把**一次连续回复切成好几段** ——
     * 每段重建一个 AudioTrack，每段开头都要重新把缓冲填满，
     * 听感上就是「一顿一顿」。
     *
     * 所以：回合的结束由服务端的 `response.done` 决定，
     * 静音超时只作为兜底（服务端没发 done 的异常情况）。
     */
    private var aiTurnFinished = false

    /** 距离上次「整体听感」评价过去了多少轮。 */
    private var voiceCommentTurns = 0

    /** 这一轮的音高摘要已经发过了吗（每轮只发一次）。 */
    private var pitchSentThisTurn = false

    /**
     * 到这个时刻之前的错误都当噪音忽略。
     *
     * 用来盖住「发音高摘要」引发的回执错误 —— 那不是用户的错，
     * 不该弹错误条。用时间窗而不是标志位：标志位在成功时不复位，
     * 会把后面真正的错误也一起吞掉。
     */
    private var suppressErrorsUntil = 0L

    private var destroyed = false

    init {
        _state.update { st ->
            if (st.localMessages.isEmpty()) st.copy(localMessages = listOf(welcome)) else st
        }
    }

    // ------------------------------------------------------------ 设置

    fun saveSettings(newSettings: AiSettings) {
        settingsStore.save(newSettings)
        update(ChatEvent.SetSettings(newSettings))
    }

    /**
     * 测试连接：临时连一次，收到 `session.updated` 就算通。
     *
     * 走的是和正式会话完全一样的路径（同样的地址、鉴权和协议），
     * 所以能真的验证 Key、业务空间 ID 和模型名对不对。
     */
    fun testConnection(settings: AiSettings, onResult: (String) -> Unit) {
        val endpoint = settings.endpoint
        if (endpoint == null) {
            onResult("业务空间 ID 不能为空。")
            return
        }
        if (settings.trimmedKey.isEmpty()) {
            onResult("API Key 不能为空。")
            return
        }
        var finished = false
        val holder = arrayOfNulls<QwenRealtimeClient>(1)
        val client = QwenRealtimeClient(
            endpoint = endpoint,
            apiKey = settings.trimmedKey,
            listener = object : QwenRealtimeClient.Listener {
                override fun onOpen() = Unit

                override fun onSessionReady() {
                    if (finished) return
                    finished = true
                    holder[0]?.close()
                    onResult("连接成功：会话已建立（${settings.trimmedEntryModel}）。")
                }

                override fun onInputTranscript(
                    text: String,
                    replace: Boolean,
                    itemId: String?,
                    final: Boolean,
                ) = Unit

                override fun onOutputAudioDone() = Unit
                override fun onResponseCreated(responseId: String) = Unit
                override fun onResponseDone(responseId: String?) = Unit
                override fun onOutputTranscript(delta: String) = Unit
                override fun onOutputAudio(bytes: ByteArray) = Unit
                override fun onSpeechStarted() = Unit
                override fun onSpeechStopped() = Unit
                override fun onUsage(seconds: Double) = Unit

                override fun onClosed(reason: String) {
                    if (finished) return
                    finished = true
                    onResult("连接被关闭：$reason")
                }

                override fun onError(message: String) {
                    if (finished) return
                    finished = true
                    holder[0]?.close()
                    onResult("连接失败：$message")
                }
            },
        )
        holder[0] = client
        scope.launch {
            client.connect()
            // 10 秒还没建立会话就当失败，别让用户干等。
            kotlinx.coroutines.delay(10_000)
            if (!finished) {
                finished = true
                client.close()
                onResult("连接超时。请检查网络和地址。")
            }
        }
    }

    fun clearApiKey() {
        settingsStore.clearApiKey()
        val cleared = _state.value.settings.copy(apiKey = "")
        settingsStore.save(cleared)
        update(ChatEvent.SetSettings(cleared))
    }

    // ------------------------------------------------------------ 会话

    /**
     * 开始（或结束）实时会话。
     *
     * 麦克风按钮就是这一个动作：没连就连，连着就断。
     */
    fun toggleSession() {
        when (_state.value.phase) {
            ChatPhase.Connecting -> Unit
            ChatPhase.Live -> stopSession("已结束。")
            ChatPhase.Idle -> startSession()
        }
    }

    private fun startSession() {
        if (destroyed) return
        val settings = _state.value.settings
        if (!settings.isConfigured) {
            update(ChatEvent.SetNotice("先到「AI 设置」里填好业务空间 ID 和 API Key。"))
            return
        }
        val endpoint = settings.endpoint
        if (endpoint == null) {
            update(ChatEvent.SetNotice("业务空间 ID 不对，请到「AI 设置」检查。"))
            return
        }
        if (!hasMicPermission()) {
            update(ChatEvent.SetError("需要麦克风权限才能说话。请先允许麦克风。"))
            return
        }

        update(ChatEvent.SetError(null))
        update(ChatEvent.SetNotice(null))
        update(ChatEvent.SetPhase(ChatPhase.Connecting))

        // 播放中的回放要停掉，不然麦克风会把它录回去。
        if (engine.replaying.value) engine.toggleReplay()
        if (engine.status.value !is EngineStatus.Running) {
            val ok = try {
                engine.start()
            } catch (_: SecurityException) {
                false
            }
            if (!ok) {
                val reason = (engine.status.value as? EngineStatus.Error)?.message
                    ?: "麦克风启动失败"
                failAndIdle("音高监测启动失败：$reason")
                return
            }
        }
        // 回声消除（AEC）只在**确实需要**时开。
        //
        // 默认「暂停上传」时回声根本到不了服务端，不需要 AEC。
        // 而 AEC 会轻微改动信号 —— F0 / 共振峰测量要的是原始信号
        // （这是主版一直守着的原则，见 docs/technical-notes.md）。
        // 所以只有选了「继续上传」（会插话、可能漏回声）时才开 AEC。
        engine.echoCancellationEnabled =
            settings.micWhileAiSpeaks == com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks.KEEP

        val newClient = QwenRealtimeClient(
            endpoint = endpoint,
            apiKey = settings.trimmedKey,
            listener = realtimeListener(),
        )
        client = newClient
        sender = RealtimeAudioSender(newClient)
        newClient.connect()
    }

    private fun stopSession(notice: String?) {
        turnEndJob?.cancel()
        turnEndJob = null
        aiSpeaking = false
        // 会话结束 → 曲线恢复（别让监测页永远冻着）。
        engine.analysisSuspended = false
        // 未完成的轮次映射不能带到下一次会话。
        turnByItemId.clear()
        turnByResponseId.clear()
        currentTurnId = null
        engine.monitorMuted = false
        sender?.stop()
        sender = null
        client?.close()
        client = null
        audioPlayer.stopAudio()
        engine.echoCancellationEnabled = false
        finishCurrentTurn()
        update(ChatEvent.SetPhase(ChatPhase.Idle))
        if (notice != null) update(ChatEvent.SetNotice(notice))
    }

    /**
     * 开新一轮，返回轮次 id。
     *
     * 开轮次的时候会：
     * - 把上一轮 AI 的话标记为说完了；
     * - 复位这一轮的状态（音高窗口、音高摘要是否发过）。
     */
    private fun beginTurn(itemId: String?): String {
        val id = "t${turnSeq++}"
        update(ChatEvent.BeginTurn(id, itemId))
        currentTurnId = id
        turnClosedForUser = false
        if (itemId != null) {
            turnByItemId[itemId] = id
        }
        // 上一轮 AI 的话收尾。
        currentTurnId?.let { update(ChatEvent.AssistantDone(it)) }
        pitchSentThisTurn = false
        aiSpeechStartNs = 0L
        aiTurnFinished = false
        return id
    }

    private fun realtimeListener() = object : QwenRealtimeClient.Listener {
        override fun onOpen() {
            // **必须在这里发 session.update**：
            // 服务端只有在收到 session.update 之后才会回 session.updated。
            // 如果等 session.updated 再发，就会永远等下去（死锁）。
            val settings = _state.value.settings
            sendSessionUpdate(settings)
        }

        override fun onSessionReady() {
            // 配置生效了，这时才能开始往上传音频。
            update(ChatEvent.SetPhase(ChatPhase.Live))
            // AI 先开口：要在**开始上传音频之前**发。
            // 顺序有讲究 —— 先发问候，等模型开始说话时麦克风还没在传，
            // 用户被问候吸引过去的那一下不会被算进「AI 说话时」的回声窗口。
            sendGreeting()
            val s = sender
            if (s != null) {
                val error = s.start(engine)
                if (error != null) {
                    update(ChatEvent.SetError(error))
                }
            }
        }

        override fun onInputTranscript(
            text: String,
            replace: Boolean,
            itemId: String?,
            final: Boolean,
        ) {
            if (itemId != null) {
                handleRealtimeTranscript(text, itemId, final)
                return
            }
            handleLiveTranscript(text, replace)
        }

        /**
         * realtime 端点的转写：按发言 id 分桶。
         *
         * - 第一次看到某个 id → 记下这一轮该插的位置（AI 的回复还没画）；
         * - `final`（`...transcription.completed`）→ 文本完整了，落成消息。
         */
        private fun handleRealtimeTranscript(text: String, itemId: String, final: Boolean) {
            // 按发言 id 找这一轮。**必须分桶** —— 上一段话的完整转写
            // 可能晚两三秒才到（用户可能已经开口说下一段了），
            // 共用一个缓冲区的话会被后一段冲掉。
            var turnId = turnByItemId[itemId]
            if (turnId == null) {
                turnId = beginTurn(itemId)
            }
            currentTurnId = turnId
            if (text.isNotEmpty()) {
                update(ChatEvent.UserPartial(turnId, text))
            }
            if (!final) return
            // 最终文本 —— **只改内容，不动位置**。晚到两秒也没关系，
            // 因为气泡的位置由轮次决定，不由事件到达顺序决定。
            turnByItemId.remove(itemId)
            update(ChatEvent.UserFinal(turnId, text))
        }

        /**
         * live 端点的转写。
         *
         * live 没有 `item_id`，靠「AI 是否已经开口」来分轮：
         * AI 一开口，这一轮对用户输入就**关闭**了 —— 用户下一句话属于
         * 新的一轮。
         *
         * `replace` 表示这是完整文本（`session.input_transcript.done`），
         * 要定稿。
         */
        private fun handleLiveTranscript(text: String, replace: Boolean) {
            var turnId = currentTurnId
            if (turnId == null || turnClosedForUser) {
                turnId = beginTurn(null)
                turnClosedForUser = false
            }
            if (replace) {
                update(ChatEvent.UserFinal(turnId, text))
            } else {
                update(ChatEvent.UserPartial(turnId, text))
            }
        }

        override fun onOutputTranscript(delta: String) {
            // AI 的字幕往**当前轮**里追加。
            // 轮次决定了这条气泡在列表里的位置 —— 不需要「插到哪」这种
            // 会过期的信息。
            val turnId = currentTurnId ?: beginTurn(null)
            update(ChatEvent.AssistantDelta(turnId, delta))
            // AI 开口了 —— 这一轮对用户输入关闭。用户下一句话是新的一轮。
            turnClosedForUser = true
            aiSpeaking = true
            if (aiSpeechStartNs == 0L) aiSpeechStartNs = engine.history.latestTimeNs
            update(ChatEvent.SetAiSpeaking(true))
            sender?.inputGain = uplinkGainWhileAiSpeaks()
            engine.monitorMuted = true
            // AI 说话时**暂停 F0 曲线**。
            //
            // 外放时 AI 的声音会被麦克风收回去，那段回声会画到曲线上，
            // 跟用户自己的声音混在一起。暂停分析 → 曲线冻结在 AI 开口的
            // 那一刻（曲线的时间基准是 history.latestTimeNs，
            // 不写数据它就不动），AI 说完恢复，中间那段是干净的空档。
            engine.analysisSuspended = true
            // **每条字幕都要重置回合计时器**（不只是 aiSpeaking 翻转时）。
            lastAiOutputAtMs = android.os.SystemClock.elapsedRealtime()
            scheduleTurnEnd()
        }

        override fun onOutputAudio(bytes: ByteArray) {
            // **先置 aiSpeaking，再写音频**。
            // 写入是阻塞的（缓冲满时最多等 300 ms+），期间主线程的本地 VAD
            // 会跑；如果那时 aiSpeaking 还是 false，VAD 会把播放器切掉，
            // 正在写的那一大块就丢了（听感：说话中间断两个字）。
            if (!aiSpeaking) {
                aiSpeaking = true
                if (aiSpeechStartNs == 0L) aiSpeechStartNs = engine.history.latestTimeNs
                update(ChatEvent.SetAiSpeaking(true))
                sender?.inputGain = uplinkGainWhileAiSpeaks()
                // AI 说话时把返听通道静音：否则耳机里会听到
                // 「自己的返听 + AI 的声音」叠在一起，麦克风里也就混进了
                // 返听声，本地 VAD 更容易误判成「用户开口」。
                engine.monitorMuted = true
                engine.analysisSuspended = true
                scheduleTurnEnd()
            }
            // **每块音频都要重置回合计时器**。只靠字幕重置是不够的 ——
            // 字幕和音频是两条流，只看字幕会在音频还在来的时候
            // 误判成「这一轮说完了」。
            lastAiOutputAtMs = android.os.SystemClock.elapsedRealtime()
            scheduleTurnEnd()
            audioPlayer.start()
            audioPlayer.write(bytes, bytes.size)
        }

        override fun onResponseCreated(responseId: String) {
            // 把这次回复绑定到当前轮 —— 靠它把 AI 的话配对回用户的那一轮。
            val turnId = currentTurnId ?: return
            turnByResponseId[responseId] = turnId
        }

        override fun onResponseDone(responseId: String?) {
            // 一次回复彻底结束 —— 这一轮 AI 说完了。
            val turnId = responseId?.let { turnByResponseId.remove(it) } ?: currentTurnId
            turnId?.let { update(ChatEvent.AssistantDone(it)) }
            // 服务端说完了 —— 但**本地可能还压着音频没播完**。
            // 立刻开始排空，不要等静音超时。
            aiTurnFinished = true
            scheduleTurnEnd()
        }

        override fun onOutputAudioDone() {
            // 服务端说这一段音频发完了。但**本地可能还压着几块**没播 ——
            // 增益要等真的播完再恢复（由回合结束统一处理），
            // 否则回声会在 AI 还在说话时涌进来。
        }

        override fun onSpeechStarted() {
            // 服务端说「用户开始说话」了。
            //
            // 但外放时 AI 的声音也会被麦克风收回去，服务端可能把**回声**
            // 当成用户开口 —— 那样在这里切掉本地播放，正在写的那几个字节
            // 会直接丢掉（实测丢 87ms ≈ 两个字，听起来就是「中间断了一下」）。
            //
            // 所以这里不动播放器和增益：真的被打断时，服务端自己会取消
            // 这一轮回复，不再下发音频，播放自然就结束了。
            if (!aiSpeaking) {
                update(ChatEvent.SetAiSpeaking(false))
            }
        }

        override fun onSpeechStopped() = Unit

        override fun onUsage(seconds: Double) {
            update(ChatEvent.SetUsageSeconds(seconds))
        }

        override fun onClosed(reason: String) {
            if (_state.value.phase != ChatPhase.Idle) {
                stopSession(null)
                update(ChatEvent.SetNotice("会话已结束：$reason"))
            }
        }

        override fun onError(message: String) {
            // 刚发过音高摘要 —— 这时的服务端错误不是用户的错，静默处理。
            // 之前把它当致命错误显示出来，用户会以为整个连接断了。
            if (android.os.SystemClock.elapsedRealtime() < suppressErrorsUntil) {
                Log.w(TAG, "忽略一条服务端错误：${message.take(120)}")
                return
            }
            update(ChatEvent.SetError(friendlyError(message)))
            if (_state.value.phase == ChatPhase.Connecting) {
                update(ChatEvent.SetPhase(ChatPhase.Idle))
            }
        }
    }

    /**
     * 会话刚建立时让 AI 先开口打招呼。
     *
     * 送的是 `role=system` 的**元指令**（不是伪造用户说的话），
     * 所以界面上不会多出一个用户气泡 —— 问候只会变成一条 AI 气泡。
     *
     * 设置里关掉「AI 先开口」时，这里什么都不发，
     * 行为回到「等用户先说话」。
     */
    private fun sendGreeting() {
        val settings = _state.value.settings
        if (!settings.greetingEnabled) return
        val c = client ?: return
        if (!c.sessionReady) return
        c.requestGreeting(SystemPrompt.buildGreetingInstruction())
        update(ChatEvent.SetGreetingPending(true))
    }

    /**
     * 更新会话配置（系统提示词）。
     *
     * 每轮用户开口前发一次：把上一轮的音高摘要带进去，
     * 模型回复时就能顺带提一句。
     */
    private fun sendSessionUpdate(settings: AiSettings) {
        val c = client ?: return
        val instructions = SystemPrompt.build(
            pitch = lastPitch,
            includePitch = settings.includePitch,
            languageHint = settings.language.promptHint,
        )
        c.updateSession(
            frontModel = settings.trimmedFrontModel,
            voice = settings.trimmedVoice,
            instructions = instructions,
            turnDetection = settings.turnDetection,
        )
    }

    /**
     * 安排「这一轮结束」的收尾。
     *
     * AI 说完后等一小段时间（没有新音频/字幕了）才算结束。
     * 收尾做三件事：
     * 1. 把 AI 的消息标记完成；
     * 2. 恢复上行增益（AI 不说话了，麦克风该恢复正常）；
     * 3. **趁会话空闲时**更新一次 `session.update`，把这一轮的音高摘要带进去。
     *
     * 为什么第 3 步要等到空闲时：会话进行中改配置，服务端可能不认
     * （实测会回「The request parameter is invalid」），把整个对话搞挂。
     */
    private fun scheduleTurnEnd() {
        turnEndJob?.cancel()
        turnEndJob = scope.launch {
            // 检查周期短一点 —— 服务端说了 done 之后不用干等 1.2 秒。
            // 「多久没音频算说完了」那个阈值仍然是 TURN_END_IDLE_MS。
            delay(TURN_END_CHECK_MS)
            // 两种结束方式：
            //
            // 1. **服务端说了 done**（`response.done`）—— 这是正常路径。
            //    但服务端说完时，本地可能还压着音频，得等它播完。
            // 2. **超时兜底** —— 服务端没发 done 的异常情况。
            //    这时要用「多久没收到音频」来判断。
            //
            // 注意：两条路都要求 `audioPlayer.isIdle()` ——
            // 「服务端说完了」≠「本地播完了」。不等就会在音频还压着的时候
            // 收尾：播放器被停掉、队列清空 → **句子说到一半被截断**。
            if (!aiTurnFinished) {
                val idle = android.os.SystemClock.elapsedRealtime() - lastAiOutputAtMs
                if (idle < TURN_END_IDLE_MS) {
                    // 先把 turnEndJob 置空：直接递归调用会把当前协程 cancel 掉。
                    turnEndJob = null
                    scheduleTurnEnd()
                    return@launch
                }
            }
            if (!audioPlayer.isIdle()) {
                // 还在播 —— 等它播完。
                turnEndJob = null
                scheduleTurnEnd()
                return@launch
            }
            if (!aiSpeaking) return@launch
            aiSpeaking = false
            update(ChatEvent.SetAiSpeaking(false))
            sender?.inputGain = 1.0f
            engine.monitorMuted = false
            // AI 说完 → 曲线恢复。
            engine.analysisSuspended = false
            aiSpeechStartNs = 0L
            // 释放播放器。
            //
            // 此刻它一定是**空闲**的（上面已经等过 `isIdle()`）——
            // 队列空、缓冲里没有积压，所以 flush/release 不会丢掉任何
            // 已经生成好的音频。
            //
            // 之前是本地 VAD 顺带做这件事的：外放时 AI 的声音被麦克风收回去，
            // 音高跟踪器报 voiced → 播放器被切 → 正在播的那一大块丢掉。
            // 现在打断交给服务端，这里只在「确实说完了」时收尾。
            audioPlayer.stopAudio()
            finishCurrentTurn()
            updateSessionWithPitch()
        }
    }

    /**
     * 把最新的音高摘要交给模型。
     *
     * 走 `session.commentary.append`（旁注）而不是改 `session.instructions`：
     * 会话建立之后再发 `session.update` 会被服务端拒绝
     * （实测回「The request parameter is invalid」），而旁注既能补充上下文，
     * 又不会打断模型正在说的话。
     *
     * 失败不打扰用户 —— 音高参考只是个增强，不该让整个对话报错。
     */
    private fun updateSessionWithPitch() {
        val settings = _state.value.settings
        if (!settings.includePitch) return
        val pitch = lastPitch ?: return
        val c = client ?: return
        if (!c.sessionReady) return
        // 每轮只发一次：AI 的字幕和音频是分片来的，
        // 不加这个限制一轮会发好几次。
        if (pitchSentThisTurn) return
        pitchSentThisTurn = true
        // 接下来几秒内的服务端错误先记下来，别弹给用户 ——
        // 音高参考只是个增强，不该让整个对话报错。
        suppressErrorsUntil = android.os.SystemClock.elapsedRealtime() + 3_000L
        c.appendCommentary(
            SystemPrompt.buildPitchCommentary(
                pitch = pitch,
                allowVoiceComment = shouldCommentVoice(),
            ),
        )
    }

    /**
     * 这一轮要不要**额外允许**模型给「整体听感」的评价。
     *
     * 「偶尔」这件事不能只靠提示词 —— 模型很容易每轮都点评，
     * 聊天就变成了打分。所以频率在 App 侧控制：
     * 每 [VOICE_COMMENT_INTERVAL] 轮才允许一次。
     *
     * 注意这只是「许可」，不是「要求」：模型在别的时候也会顺带评价
     * （比如聊到声音本身时），那是正常的对话，不受这里限制。
     * 这里限制的是**我们主动索要**评价的频率。
     */
    /**
     * AI 说话期间，上行音频的增益。
     *
     * - [MicWhileAiSpeaks.PAUSE]：0 —— 完全不传。服务端绝对收不到回声，
     *   不会把 AI 的话转写成用户的话，也不会模型自听。
     * - [MicWhileAiSpeaks.KEEP]：压到很低。用户在 AI 说话时插话仍能打断它，
     *   但外放时回声可能漏过去。
     */
    private fun uplinkGainWhileAiSpeaks(): Float =
        when (_state.value.settings.micWhileAiSpeaks) {
            com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks.PAUSE -> 0f
            com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks.KEEP -> ECHO_GAIN
        }

    private fun shouldCommentVoice(): Boolean {
        if (!_state.value.settings.includePitch) return false
        voiceCommentTurns++
        if (voiceCommentTurns < VOICE_COMMENT_INTERVAL) return false
        voiceCommentTurns = 0
        return true
    }

    /** 结束当前这一轮：算出音高摘要、收尾 AI 的消息。 */
    private fun finishCurrentTurn() {
        if (utteranceStartNs > 0L) {
            // 窗口只到「AI 开口那一刻」为止 —— 再往后是 AI 自己的回声，
            // 那段音高不是用户的。
            val endNs = if (aiSpeechStartNs > 0L) {
                minOf(aiSpeechStartNs, engine.history.latestTimeNs)
            } else {
                engine.history.latestTimeNs
            }
            if (endNs > utteranceStartNs) {
                lastPitch = PitchSummary.summarize(engine.history, utteranceStartNs, endNs)
                update(ChatEvent.SetPitch(lastPitch))
            }
            utteranceStartNs = 0L
            aiSpeechStartNs = 0L
        }
        // 这一轮 AI 说完了（文本在轮次里，这里只标记完成）。
        currentTurnId?.let { update(ChatEvent.AssistantDone(it)) }
        aiSpeaking = false
        update(ChatEvent.SetAiSpeaking(false))
    }

    /** 手动清掉提示（UI 上 4 秒后自动清）。 */
    fun clearNotice() {
        update(ChatEvent.SetNotice(null))
    }

    // ------------------------------------------------------------ 文字兜底

    /** 用文字说一句话（键盘兜底）。 */
    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val c = client
        if (c == null || _state.value.phase != ChatPhase.Live) {
            update(ChatEvent.SetNotice("先点麦克风连上会话。"))
            return
        }
        c.sendText(trimmed)
    }

    // ------------------------------------------------------------ 实时状态

    /**
     * 正在听时给界面用的实时音高（最近 2 秒）。
     *
     * 只用于顶部读数；发给 AI 的是整轮说完后算出来的摘要
     * （另外，模型本身就直接听到了声音）。
     */
    fun livePitch(): PitchSummary? {
        val end = engine.history.latestTimeNs
        if (end <= 0L) return null
        // 这里每 100 ms 被 UI 调一次，不能走 summarize()（它要分配几个
        // 4096 长的数组）。用 sampleAt + statsIn，够 UI 显示当前/平均音高。
        val sample = engine.history.sampleAt(end) ?: return null
        val stats = engine.history.statsIn(end - 2_000_000_000L, end)
        val voiced = sample.hz > 0f && sample.clarity >= 0.3f
        return PitchSummary(
            avgHz = stats.avgHz,
            minHz = null,
            maxHz = null,
            currentHz = if (voiced) sample.hz else null,
            voicedRatio = stats.voicedRatio,
            sampleCount = 1,
            durationSec = 2f,
        )
    }

    /**
     * 本地「用户开始说话」的检测（UI 每 100 ms 调一次）。
     *
     * 用途有两个：
     * - 记住这一轮从哪开始，好算音高摘要；
     * - 用户开口时把 AI 的播放停下来（双工的打断）。
     */
    fun tickLocalVad() {
        val end = engine.history.latestTimeNs
        if (end <= 0L) return
        val sample = engine.history.sampleAt(end) ?: return
        val voiced = sample.hz > 0f && sample.clarity >= 0.3f
        if (voiced && !localSpeaking) {
            localSpeaking = true
            utteranceStartNs = end
            // **这里不再停播放器。**
            //
            // 本地 VAD 分不清「用户在说话」和「AI 的声音被麦克风收了回去」——
            // 外放时后者也会让音高跟踪器报 voiced。一旦据此停掉播放器，
            // 正在播的那一大块（实测 16 KB ≈ 340 ms ≈ 一两个音节）就被丢掉，
            // 听感就是「AI 说话说到一半突然断了」。
            //
            // 真正的打断交给服务端：它检测到用户插话会取消这一轮回复，
            // 不再下发音频，播放自然就结束了。
            if (!aiSpeaking) {
                update(ChatEvent.SetAiSpeaking(false))
            }
        } else if (!voiced && localSpeaking) {
            localSpeaking = false
        }
    }

    /** 把麦克风监测整个停掉（AI 页隐藏了 ControlBar，需要自己的入口）。 */
    fun stopMonitoring() {
        stopSession(null)
        engine.monitorMuted = false
        engine.stop()
    }

    // ------------------------------------------------------------ 清空 / 生命周期

    fun clearConversation() {
        stopSession(null)
        update(ChatEvent.ClearMessages)
        // 欢迎语是本地的，不属于任何一轮 —— 单独放回去。
        _state.update { it.copy(localMessages = listOf(welcome), phase = ChatPhase.Idle) }
        lastPitch = null
        turnSeq = 0
        turnByItemId.clear()
        turnByResponseId.clear()
        currentTurnId = null
    }

    /** 进入/离开对话页。离开时断开会话（实时会话一直挂着会一直计费）。 */
    fun setChatVisible(visible: Boolean) {
        if (!visible && _state.value.phase != ChatPhase.Idle) {
            stopSession(null)
        }
    }

    /** App 退到后台：断开会话、停一切音频。 */
    fun onAppStopped() {
        stopSession(null)
        engine.monitorMuted = false
    }

    fun close() {
        destroyed = true
        stopSession(null)
        audioPlayer.release()
        scope.cancel()
    }

    // ------------------------------------------------------------ 内部

    private fun update(event: ChatEvent) {
        _state.update { ChatReducer.reduce(it, event) }
    }

    private fun failAndIdle(message: String) {
        update(ChatEvent.SetPhase(ChatPhase.Idle))
        update(ChatEvent.SetError(message))
    }

    /**
     * 把 WebSocket 的原始报错翻成人话。
     *
     * 握手失败时库只给一句「Invalid status code received: 401 …」，
     * 里面其实带着最有用���信息 —— 状态码。翻译一下省得用户去猜。
     */
    private fun friendlyError(raw: String): String {
        val text = raw.trim()
        return when {
            text.contains("401") ->
                "API Key 无效或没有权限。请到「AI 设置」检查 Key（地域要选华北2/北京）。"
            text.contains("403") ->
                "这个 API Key 没有权限访问该模型。"
            text.contains("404") ->
                "接口地址或模型不存在。请检查「服务入口模型」的名字。"
            text.contains("400") ->
                "请求被服务拒绝：请检查模型名，以及 Key 的地域和业务空间是否一致。"
            text.contains("UnknownHost") || text.contains("nodename") ->
                "域名解析失败。请检查网络连接。"
            text.contains("timeout") || text.contains("Timeout") ->
                "连接超时。请检查网络后重试。"
            text.contains("SSL") || text.contains("certificate") ->
                "HTTPS 证书校验失败。当前版本不支持自签名证书。"
            text.isEmpty() -> "连接失败。"
            else -> "连接失败：$text"
        }
    }

    private fun hasMicPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private companion object {
        const val MAX_LISTEN_MS = 30_000L
        const val WAV_HEADER_SIZE = 44

        /**
         * AI 说话时上行音频的增益（压回声）。
         *
         * 外放时 AI 的声音会被麦克风收回去。后果有两个：
         * 1. 服务端把回声当成「用户插话」，AI 反复打断自己（响应断断续续）；
         * 2. 服务端把回声**转写**出来，用户自己的话被混进 AI 的话里。
         *
         * 压到 0.05（约 -26 dB）之后回声基本听不见，而用户自己的声音
         * 更近更响，剩��的量依然够 ASR 听清 —— 插话照样能打断 AI。
         */
        const val ECHO_GAIN = 0.05f

        /** AI 说完多久算这一轮结束（毫秒）。 */
        /** 多久没收到音频算「服务端说完了」（兜底判据）。 */
        const val TURN_END_IDLE_MS = 1_200L

        /** 回合结束检查周期。 */
        const val TURN_END_CHECK_MS = 250L

        /** 每隔几轮才允许一次「整体听感」的评价。 */
        const val VOICE_COMMENT_INTERVAL = 6

        const val TAG = "AiController"
    }
}
