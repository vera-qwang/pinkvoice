package com.vera.pinkvoice.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import kotlin.math.min
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

sealed interface EngineStatus {
    data object Idle : EngineStatus
    data object Running : EngineStatus
    data class Error(val message: String) : EngineStatus
}

data class LatencyInfo(
    /** 麦克风采样 -> 应用拿到数据的延迟。 */
    val inputMs: Float = 0f,
    /**
     * 应用写入 -> 声卡输出的延迟。
     *
     * **蓝牙栈的延迟算在里面** —— 这个值是用 `AudioTrack.getTimestamp()`
     * 量到的「帧真正被播放」的时刻，蓝牙 A2DP 那 378–410 ms 就体现在这里
     * （真机实测：Note 20 Ultra + Galaxy Buds Pro）。
     * 视觉对齐量 = 本值 − 分析延迟，蓝牙也因此自动对齐上了。
     */
    val outputMs: Float = 0f,
    /** 输入 + 输出（蓝牙时含 A2DP 缓冲，见 [outputMs]）。 */
    val totalMs: Float = 0f,
    /** 分析链路固有的滞后（FIR + YIN 窗口）。 */
    val analysisMs: Float = 0f,
)

/**
 * 实时音频引擎：麦克风采集 ->（A）直通返听  （B）音高分析。
 *
 * 两条路径完全独立：
 * - 返听走原始 PCM，不做任何滤波，因此监听延迟最低；
 * - 分析支路先 FIR 降采样到约 16 kHz 再做 YIN，避免高次谐波混叠造成倍频误判。
 *
 * 返听写在独立线程上（环形缓冲解耦），保证蓝牙等大缓冲输出设备不会反压
 * 住采集线程——采集一旦阻塞，麦克风缓冲溢出，音高曲线就会出现跳变。
 */
/** 原始逐帧读数导出的最大帧数。 */
private const val RAW_FRAME_DUMP_CAPACITY = 2048

/**
 * 分析域（16 kHz）PCM 的旁路回调。
 *
 * AI 版把这份数据转成 PCM16 喂给系统语音识别器，同时继续做音高分析 ——
 * 这样只占用一次麦克风，实时音高不会因为「识别器也要开麦克风」被掐掉。
 *
 * **回调在采集线程上执行**，必须立即返回：
 * - `samples` 是复用的缓冲区，只在本次调用期间有效，需要就自己复制；
 * - 不能阻塞、不能做重活；入队/丢帧是调用方的事。
 */
fun interface AnalysisTap {
    fun onSamples(samples: FloatArray, count: Int)
}

class VoiceEngine(
    private val preferredRate: Int = 48000,
    private val preferredAnalysisRate: Int = 16000,
) {
    /**
     * 是否启用返听（把麦克风声音播回去）。
     *
     * **没有外接耳机时必须关掉**：用手机内置扬声器返听，麦克风会拾取
     * 自己的监听声形成正反馈啸叫，而且分析到的也是被延迟污染的声音。
     * 与其限幅到 35% 还留着这个坑，不如直接不返听——只做音高监测。
     *
     * 引擎侧的表现是完全不创建 AudioTrack、不起返听线程，
     * 连环形缓冲都不写。分析支路完全不受影响。
     */
    @Volatile
    var monitoringEnabled: Boolean = true

    /**
     * 临时静音返听。
     *
     * AI 朗读回复时打开：否则耳机里会听到「自己的声音 + 被麦克风拾取后
     * 又延迟播回来的 TTS」，形成明显的回声。只有 monitor 线程会改
     * AudioTrack 的音量，避免和正在进行的 write() 撞上。
     */
    @Volatile
    var monitorMuted: Boolean = false

    /**
     * 是否开启系统回声消除（AcousticEchoCanceler）。
     *
     * 只有实时语音对话（模型会实时回话）需要：否则模型会听见自己。
     * 普通音高监测必须保持关闭 —— AEC 会改动信号，测 F0 会失真。
     */
    @Volatile
    var echoCancellationEnabled: Boolean = false

    private var echoCanceler: AcousticEchoCanceler? = null

    /**
     * 采集模式（见 [CaptureMode]）。
     *
     * 决定用哪个 [MediaRecorder.AudioSource] 录，以及开不开系统的
     * 降噪（[NoiseSuppressor]）。
     *
     * **改了要重启引擎** —— 采集源和系统效果都是在建 `AudioRecord`
     * 那一刻定下来的，运行中改不了。见 [restart]。
     */
    @Volatile
    var captureMode: CaptureMode = CaptureMode.RAW

    /**
     * 换采集模式并重启引擎。
     *
     * 采集源写死在 `AudioRecord` 的构造里，系统效果也挂在
     * `audioSessionId` 上 —— 所以换模式只能重建整个录音器。
     *
     * @param mode 新模式。
     * @return 重启后引擎是否在跑（原来没在跑的话不启动它）。
     */
    fun restartWithMode(mode: CaptureMode): Boolean {
        val wasRunning = running
        captureMode = mode
        if (!wasRunning) return true
        stop()
        return start()
    }

    /**
     * 分析域 PCM 的旁路（见 [AnalysisTap]）。
     *
     * 默认 null —— 主版和普通使用完全不受影响。AI 版只在「正在听用户说话」
     * 期间设置它，说完就清空。
     */
    @Volatile
    var analysisTap: AnalysisTap? = null

    /**
     * 暂停音高分析（AI 版用）。
     *
     * ## 为什么需要
     *
     * 外放时 AI 说话的声音会被麦克风收回去。开着「继续上传」的话，
     * 那段回声会同时污染两样东西：
     * - 服务端听到自己的声音 → 模型不停打断自己；
     * - **本地的 F0 曲线** → 曲线上出现 AI 的音高轨迹，
     *   跟用户自己的声音混在一起，看不出哪段是自己的。
     *
     * AI 说话期间把分析停掉，曲线就**冻结**在 AI 开口的那一刻：
     * - 画面不会滚（曲线的时间基准是 `history.latestTimeNs`，
     *   不写数据它就不动）；
     * - AI 说完恢复分析，曲线继续，中间那段是干净的空档。
     *
     * **只停分析，不停采集** —— 麦克风还得开着给 AI 上传音频
     * （[analysisTap] 照常回调）。
     */
    @Volatile
    var analysisSuspended: Boolean = false

    /**
     * 正在播钢琴参考音（用户点了曲线左边的音名）。
     *
     * ## 为什么单独一个标志，而不是复用 [analysisSuspended]
     *
     * [analysisSuspended] 是 AI 版在说话时用的，
     * 两边**同时**为真的情况是有的（AI 说话时用户又点了个音）。
     * 共用一个标志的话，谁最后写谁说了算 ——
     * AI 说完了把它写成 false，钢琴还在响，曲线就又开始跳了。
     *
     * 分成两个标志，引擎取「或」，谁也不覆盖谁。
     *
     * ## 为什么播放参考音时要停分析
     *
     * 扬声器放出来的钢琴声会被麦克风收回去 ——
     * 曲线上会出现钢琴的音高轨迹，和用户自己的声音混在一起。
     * 更糟的是钢琴的基频很弱、泛音比基频响（见 `technical-notes`），
     * 检测器可能报出**高八度**的音 —— 曲线上冒出一个根本不存在的音。
     *
     * 所以弹的时候停掉分析：画面冻结在弹之前那一帧，
     * 弹完自动恢复（中间那段是干净的空档）。
     *
     * **只停分析，不停采集** —— 麦克风照常开着，
     * 录下的声音里本来就该有这段钢琴声。
     */
    @Volatile
    var referenceNotePlaying: Boolean = false

    companion object {
        private const val TAG = "VoiceEngine"
        private const val IN_CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val OUT_CHANNEL = AudioFormat.CHANNEL_OUT_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val RING_BYTES = 256 * 1024
        private const val BLOCK_FRAMES = 1024

        /**
         * 回放馈送通道的容量（字节）。
         *
         * 要装得下 AudioTrack 的缓冲（最多 ~200 ms）加上分析线程的调度延迟，
         * 256 KB（约 5.3 秒 @ 48 kHz）足够。
         */
        private const val REPLAY_FEED_BYTES = 256 * 1024

        /**
         * 录音缓冲的最大长度（秒）。
         *
         * 48 kHz 单声道 PCM16 = 96 KB/s，30 秒约 2.9 MB。
         * 全程只在堆内存里，不落盘、不上传。
         */
        private const val MAX_RECORD_SECONDS = 30

        /** 回放窗口的默认值（秒）。 */
        const val DEFAULT_REPLAY_SECONDS = 10

        /**
         * 人声增强的默认强度（0..1）。
         *
         * 0.5 = 中等：清晰度 EQ 抬 +3 dB，自动增益最多补 +9 dB。
         *
         * 为什么不是 0：真机反馈里最常见的一条是「返听的声音太小」——
         * 手机麦克风的电平本来就保守，不主动补的话，
         * 用户永远得自己把手机凑到嘴边才能听见。
         *
         * 为什么不是 1：太强的自动增益在停顿里容易抽动，
         * 而且会盖掉用户自己对音量的判断。0.5 是个「明显听得出来、但不折腾」的起点，
         * 用户可以在设置里往两边调。
         */
        const val DEFAULT_VOICE_ENHANCE_LEVEL = 0.5f

        /** 回放窗口的下限（秒）。太短了听不出什么。 */
        const val MIN_REPLAY_SECONDS = 3

        /** 回放时「还没录到声音」的提示。 */
        const val REPLAY_EMPTY_MESSAGE = "还没录到声音，稍等一下再试"

        /** 回放时「通道建不起来」的提示。 */
        const val REPLAY_TRACK_FAILED_MESSAGE = "播放通道打不开，请检查音频输出"

        /** 运行时开启返听失败的提示（非致命，采集和分析还在跑）。 */
        const val MONITOR_ENABLE_FAILED_MESSAGE = "返听线程没能启动（上一个线程还没退出），已保持关闭"

        /** 延迟 / 丢样的发布间隔（纳秒）。 */
        private const val PUBLISH_INTERVAL_NS = 125_000_000L

        /**
         * 采集速率候选。
         *
         * **只放能整除到 16 kHz 的**。
         *
         * 分析支路固定 16 kHz —— LPC 的参数（阶数、预加重、窗长）
         * 全是在 16 kHz 下标定的，换速率会整体失准。
         *
         * 之前 44100 也在列表里，`rate / (rate / 16000)` 的整数除法
         * 算出 44100/2 = 22050，分析支路变成了 22.05 kHz，
         * 但分析器仍按 16 kHz 换算 —— 所有共振峰乘 16000/22050 = 0.726。
         * 48 kHz 机型碰不到，44.1 kHz 机型（部分设备只支持这个）
         * 会整条链路错掉。
         */
        private val RATE_CANDIDATES = intArrayOf(48000, 16000)
    }

    /**
     * 采集模式：录进来的信号是「原样」还是「系统处理过」。
     *
     * ## 为什么要做这个开关
     *
     * iOS 走的是 `AVAudioSession.Mode.voiceChat` —— 系统自动做降噪、AGC、
     * 回声消除。所以 iOS 那边的「人声增强/降噪」滑块被去掉了，
     * 理由是「系统已经做了」。
     *
     * Android 对应的是 `MediaRecorder.AudioSource.VOICE_COMMUNICATION`
     * 配合系统的 `NoiseSuppressor` / `AcousticEchoCanceler`。
     *
     * ## 但不能照搬 —— 真机量过了
     *
     * 在 Samsung（SM-N9860）上实测（详见 `docs/capture-modes.md`）：
     *
     * - **`VOICE_COMMUNICATION` 不能用**：它的回声消除会把**手机自己扬声器
     *   的声音从麦克风里消掉**（实测整段低 26 dB）——
     *   本 App 的「返听」和「回放」靠扬声器出声，一用这个模式就哑了。
     *   所以这里**不提供**这一档。
     * - **`CAMCORDER` / `DEFAULT`**：系统增益会改频谱倾斜
     *   （实测高频被压 7 dB / 整体抬 18 dB），共振峰会漂，也不提供。
     * - **系统降噪挂在现有采集源上**（[SYSTEM_NS]）：频谱是**中性**的
     *   （斜率只差 0.03 dB/oct），但逐帧读数会**抖 3~4 倍**。
     *
     * 所以默认是 [RAW]（读数最稳），[SYSTEM_NS] 留给
     * 「更在意底噪、不在意读数稳不稳」的用户。
     *
     * @see VoiceEngine.captureMode
     */
    enum class CaptureMode(
        /** 设置面板里显示的名字。 */
        val label: String,
        /** 用哪个采集源。 */
        val source: Int,
        /** 开不开系统的降噪。 */
        val systemNoiseSuppressor: Boolean,
        /** 说明文字（设置面板里那一行小字）。 */
        val note: String,
    ) {
        /**
         * 原始采集（现状、默认）。
         *
         * `VOICE_RECOGNITION` + 关掉系统的 AGC/NS ——
         * 拿到的信号最干净，测量最准。
         *
         * 这个采集源自带 ~80–100 Hz 高通，所以没有 iOS 那个
         * 「句首闪 G2」的环境工频问题（iOS 靠共享核心的 100 Hz 陷波兜底）。
         */
        RAW(
            label = "原始",
            source = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            systemNoiseSuppressor = false,
            note = "现在的做法：拿最干净的信号，曲线和读数最稳。",
        ),

        /**
         * 系统降噪（不换采集源）。
         *
         * `VOICE_RECOGNITION` + 开系统的 [NoiseSuppressor]。
         *
         * 频谱不受影响（实测斜率差 0.03 dB/oct），但逐帧读数会抖 3~4 倍 ——
         * 界面上 F1/F2 的指针会明显晃。
         */
        SYSTEM_NS(
            label = "系统降噪",
            source = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            systemNoiseSuppressor = true,
            note = "让系统降噪处理录进来的声音。读数会更晃一点。",
        ),
    }

    private val _status = MutableStateFlow<EngineStatus>(EngineStatus.Idle)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _latency = MutableStateFlow(LatencyInfo())

    /**
     * 视觉对齐量（输出延迟 − 分析延迟），单独发布。
     *
     * 主界面只需要这一个数，而完整延迟明细只在设置面板里看。
     * 分开发布是为了让主界面不必为一个数字订阅整份延迟对象——
     * 否则每次延迟更新都会重组整屏（真机实测这是 CPU 大头）。
     */
    private val _autoOffsetMs = MutableStateFlow(0f)
    val autoOffsetMs: StateFlow<Float> = _autoOffsetMs
    val latency: StateFlow<LatencyInfo> = _latency.asStateFlow()

    private val _droppedBytes = MutableStateFlow(0L)
    val droppedBytes: StateFlow<Long> = _droppedBytes.asStateFlow()

    /**
     * 回放窗口长度（秒）：按下回放时播放"最近这么多秒"。
     */
    @Volatile
    var replayWindowSeconds: Int = DEFAULT_REPLAY_SECONDS
        set(value) {
            field = value.coerceIn(MIN_REPLAY_SECONDS, MAX_RECORD_SECONDS)
        }

    private val _replaying = MutableStateFlow(false)

    /** 当前是否正在回放。 */
    val replaying: StateFlow<Boolean> = _replaying.asStateFlow()

    /**
     * 回放时冻结曲线的时间轴终点（纳秒）。
     *
     * 回放不再把播放的音频喂给分析器；曲线保留按下回放前算出的历史，
     * 这个值就是那一刻曲线显示的右边界（已经扣掉当时的 autoOffsetMs）。
     */
    @Volatile
    private var replayFrozenCurveEndNs: Long = 0L

    /** 回放快照的总帧数（用于算游标进度）。 */
    @Volatile
    private var replayTotalFrames: Long = 0L

    /** 这轮回放快照对应的窗口长度（秒）；游标要按实际录音所占比例画。 */
    @Volatile
    private var replaySnapshotWindowSeconds: Int = 0

    /** 游标在绘图区里的起点（0...1）：实际录音在窗口中的起点。 */
    @Volatile
    private var replayCursorStartValue: Float = 0f

    /** 已播放帧数 / 总帧数（0...1）；按 AudioTrack 已呈现位置算。 */
    @Volatile
    private var replayProgressValue: Float = 0f

    /**
     * 回放期间暂停显示时间轴后累计的平移量（纳秒）。
     *
     * 回放结束后实时分析恢复，但实际墙钟已经过去了回放的时长；
     * 直接用它打时间戳，曲线会瞬间跳到新的窗口。这里把新帧的时间戳
     * 减去这个平移量，让画面从冻结处接着走。
     */
    @Volatile
    private var curveLiveShiftNs: Long = 0L

    /** 回放结束后，等第一条实时分析帧到了再算暂停时长；<0 = 不用算。 */
    @Volatile
    private var pendingCurveShiftSourceNs: Long = -1L

    /**
     * 回放结束后暂时不让 [updateLatency] 改 [autoOffsetMs]。
     *
     * 首次回放会创建输出通道，回放结束后才首次测到输出延迟（例如从 0 到 30ms）。
     * 如果立刻改偏移，刚恢复的曲线会跟着轻轻左移一下。保持回放前用的偏移，
     * 到下一次 start()/stop() 重新开会话时再正常测量。
     */
    @Volatile
    private var holdAutoOffsetAfterReplay: Boolean = false

    /** 回放时曲线应该冻结在哪个时刻；不在回放时返回 null。 */
    fun replayCurveEndNs(): Long? =
        if (_replaying.value) replayFrozenCurveEndNs else null

    /** 当前回放进度（0...1）；不在回放时返回 null。 */
    fun replayProgressFraction(): Float? =
        if (_replaying.value) replayProgressValue else null

    /**
     * 游标在整个绘图区里的横向位置（0...1）。
     *
     * 配置窗口 10 秒但实际只录到 9.13 秒时，冻结曲线只占窗口右边
     * 9.13/10；游标必须从这条曲线的起点开始，而不是整条轴的最左边。
     */
    fun replayCursorFraction(): Float? {
        if (!_replaying.value) return null
        val total = replayTotalFrames
        if (total <= 0L) return null
        val start = replayCursorStartValue.coerceIn(0f, 1f).toDouble()
        val progress = replayProgressValue.coerceIn(0f, 1f).toDouble()
        return (start + (1.0 - start) * progress).toFloat()
    }

    /** 供 UI 绘制的音高历史（引擎线程写，UI 线程读）。 */
    val history = PitchHistory(capacity = 4096)

    /**
     * 上一轮回放用的曲线快照。
     *
     * 回放结束后会恢复实时分析，`history` 的时间窗会继续向前走；只留下
     * 录音环里的音频是不够的——再次回放就会只有声音、没有曲线。
     */
    val replayCurveHistory = PitchHistory(capacity = 4096)

    /** 抓取曲线快照时，实时 history 的最新时间戳。 */
    private var replayCurveSourceLatestNs: Long = 0L

    /** 快照对应的窗口长度（秒）；窗口设置变了要重新抓一份。 */
    private var replayCurveWindowSeconds: Int = 0

    /**
     * 频谱图历史。
     *
     * 每列频谱带着**同一时刻**的 F1/F2（原始逐帧值），
     * 所以界面上的点能严丝合缝地落在谱上。
     */
    val spectrogramHistory: SpectrogramHistory
        get() = quality?.spectrogramHistory ?: emptySpectrogramHistory

    /** 质量分析还没建起来时的占位。 */
    private val emptySpectrogramHistory = SpectrogramHistory()

    private val ring = PcmRingBuffer(RING_BYTES)

    /**
     * 内存录音缓冲——**只活在 RAM 里**，App 一停就消失。
     *
     * 采集线程写，UI 线程在按下"回放"时取快照。
     */
    private val audioRecorder = AudioMemoryRecorder(MAX_RECORD_SECONDS * 48_000 * 2)

    /**
     * 诊断专用的**原始**录音环形缓冲。
     *
     * [audioRecorder] 存的是**降噪之后**的信号 —— 那是为了让回放听起来
     * 和实时返听一致。但诊断要拿音频去和参照工具对照，
     * 而**分析器用的是原始信号**（门控只作用于返听通路）。
     * 两边不一致的话，对照的是两回事。
     *
     * 实际踩过的坑：环境安静时麦克风电平只有 rms 0.0017，
     * 低于降噪门限（-50 dB = 0.00316），整段被滤成静音 ——
     * dump 出来一片零，什么都对照不了。
     *
     * 所以另开一个环，只在诊断模式开着时写（正式版不占内存）。
     */
    private val rawRecorder: AudioMemoryRecorder? =
        if (Diagnostics.enabled) {
            AudioMemoryRecorder(MAX_RECORD_SECONDS * 48_000 * 2)
        } else {
            null
        }

    /**
     * 回放缓冲：持有当前正在播放的快照。
     *
     * 状态机（挂快照 → 播 → 结束）全在 [ReplayBuffer] 里，
     * 这样竞态最容易出错的那段可以用单元测试覆盖。
     */
    private val replay = ReplayBuffer(MAX_RECORD_SECONDS * 48_000 * 2)

    /** 保护回放状态机的切换。 */
    private val replayLock = Any()

    /**
     * 监听线程专用的降噪器。
     *
     * 和采集线程那个是**两个实例** —— 门限器有内部状态（包络、增益），
     * 两个线程共用一个会互相踩。
     */
    private var monitorGate: NoiseGate? = null

    /**
     * 返听线程的生命周期状态机 —— **唯一的策略实现**。
     *
     * 它管三件事（每一条都有单元测试直接盯着，见 `MonitorLifecycleTest`）：
     *
     * 1. **同一时刻只有一个返听线程** —— [MonitorLifecycle.tryAcquire]
     *    拿不到许可就不给开。
     * 2. **线程没真退出就不释放通道** —— [MonitorLifecycle.onThreadExited]
     *    在线程还活着时返回 false（释放一个正被 `write()` 用的 AudioTrack
     *    会 native 崩溃：SIGABRT / SIGSEGV，Java 层抓不住）。
     * 3. **旧线程还活着就不许开新的** —— 同 1。
     *
     * ## 每个线程一份退出标志
     *
     * 以前退出标志是**引擎级的一个全局变量**，
     * 而 [startMonitorThread] 每次开线程都会把它重置成 false。
     * 上一个线程 join 超时还活着的话，它读到的标志又变回 false ——
     * **旧线程被"复活"**，而新线程也开了 → 两个线程写同一个 AudioTrack →
     * 缓冲账目被写坏 → native 崩溃
     * （`releaseBuffer: mUnreleased out of range` → SIGABRT，v0.1.4 修过一次）。
     *
     * 现在标志在 [MonitorLifecycle.Session] 里，**每个线程一份**，
     * "让这个线程退出"就只影响这个线程。
     */
    private val monitorLifecycle = MonitorLifecycle()

    /**
     * 回放准备的状态机（纯逻辑，可单测）。
     *
     * 管两件事：
     * - **同一时刻只有一次准备**（连点两下不会准备两次）；
     * - **用户中途取消 → 在途的快照要丢掉**（不能又自己开起来）。
     */
    private val replayPreparation = ReplayPreparation()

    /** 在后台线程做回放准备（拷快照）。 */
    private val replayPreparer = ReplayPreparer()

    /**
     * 回放出错的提示（给 UI 显示一行小字）。
     *
     * 回放改成异步之后，「失败」不再发生在按钮回调里 ——
     * 它发生在后台线程上，只能用状态流告诉 UI。
     */
    private val _replayError = MutableStateFlow<String?>(null)
    val replayError: StateFlow<String?> = _replayError.asStateFlow()

    /**
     * 返听通道启用失败的提示（**非致命**）。
     *
     * ## 为什么不能把整个引擎置成 Error
     *
     * 那一刻采集和分析**还在正常跑**，只有返听通道没起来。
     * 但 UI 的控制条用 `status is EngineStatus.Running` 判断「停止监听」按钮 ——
     * 状态一变 Error，按钮会**变回「开始监听」**，
     * 于是用户在一个仍在运行的引擎上看到「开始监听」，
     * 再点就会撞上「上一次采集线程还没退出」的闸门，报一个莫名其妙的错。
     *
     * 所以：非致命的问题走这个提示通道，**不动 [_status]**。
     */
    private val _monitorWarning = MutableStateFlow<String?>(null)
    val monitorWarning: StateFlow<String?> = _monitorWarning.asStateFlow()

    /**
     * 回放音频 → 分析支路的交接带。
     *
     * 播放线程写、采集线程读。详见 [ReplayAnalysisFeed]。
     */
    private val replayFeed = ReplayAnalysisFeed(REPLAY_FEED_BYTES)

    /**
     * 回放的时间基准：回放开始的那一刻（纳秒）。
     *
     * 分析支路用它给回放里的每一帧打时间戳，
     * 也用它算「现在应该听到第几帧」。
     */
    @Volatile
    private var replayStartNs = 0L

    /**
     * 回放的时间轴：把「已呈现帧位置」换算成「该消费到第几帧」。
     *
     * ## 对齐契约
     *
     * > **回放期间写入历史的帧，其时间戳是「这一帧被听到的墙钟时间」**，
     * > 而不是「这一帧被写进 AudioTrack 的时间」。
     *
     * 于是频谱图的右边缘（最新一列）= 此刻正在听到的那一帧 ——
     * 频谱图**不需要**额外的偏移补偿；
     * F0 曲线沿用现有的 `- offsetMs` 逻辑，但**回放期间 `autoOffsetMs` 必须是 0**
     * （否则会重复补偿）。详见 [ReplayTimeline] 的类文档。
     */
    private val replayTimeline = ReplayTimeline(preferredRate)

    /**
     * 回放流第 0 帧在通道里的位置（写位置）。
     *
     * 由**回放线程**在写出第一个回放块之前记下来 ——
     * 只有它知道真正的起点（引擎 `startReplay()` 那一刻，
     * 通道里可能还压着实时返听的尾巴）。
     *
     * −1 = 还没有回放帧写进通道。
     */
    private val replayOriginPosition = AtomicLong(-1L)

    /** 回放里已经消费掉的样本数（分析到哪儿了）。 */
    @Volatile
    private var replayConsumed = 0L

    /** 诊断用：回放支路最近一次的分析结果。 */
    @Volatile
    private var replayLastHz = 0f
    @Volatile
    private var replayLastClarity = 0f
    @Volatile
    private var replayLastRms = 0.0

    /** 返听线程的"有新活干"信号。 */
    private val monitorSignal = MonitorSignal()

    private val framesWritten = AtomicLong(0)
    private val timestampProbe = TimestampProbe()

    private var activeRate = preferredRate
    private var activeAnalysisRate = preferredAnalysisRate
    /**
     * 音高分析流水线（**与 iOS 共用同一份实现**）。
     *
     * 抽取、YIN 检测、音高历史全在里面 ——
     * 两端必须走同一条链路，否则读数会不一样。
     * 详见 `core/audio` 的 `PitchPipeline`。
     */
    private var pipeline: PitchPipeline? = null
    private var analysisDelayInputSamples = 0

    private var recorder: AudioRecord? = null

    @Volatile
    private var player: AudioTrack? = null

    /**
     * 媒体流保活（蓝牙耳机的「啪」靠它）。
     *
     * 见 [ensureMediaStreamAlive]。
     */
    private val mediaKeepAlive = MediaStreamKeepAlive()

    /**
     * 播放通道当前是不是在做**实时返听**。
     *
     * false = 这个 AudioTrack 只是为"回放"临时建的（扬声器模式：
     * 没有耳机，不做实时返听避免啸叫，但回放还是要能出声）。
     *
     * 区分这个是为了回放结束后的收尾：
     * - true  → 回到实时返听，线程继续跑
     * - false → 没有实时返听可恢复，线程退出
     */
    @Volatile
    private var liveMonitorOn = false

    /**
     * 嗓音质量分析器（共振峰 + 频谱）。
     *
     * **默认不跑** —— F0 页只需要音高曲线，LPC 是额外的 CPU 开销。
     * F1/F2 页打开时才启用。
     *
     * （元音识别 / 目标区 / 稳态度 / 音色轴这些「评判」类的东西
     *   2026-11-28 已从 App 里移除，理由见 `docs/vowel-training.md` §10。）
     */
    private var quality: VoiceQualityAnalyzer? = null

    /** 质量分析当前是否启用。 */
    @Volatile
    var qualityAnalysisEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                quality = VoiceQualityAnalyzer(sampleRate = preferredAnalysisRate)
            } else {
                quality = null
                _qualityState.value = QualityState.EMPTY
            }
        }

    /** 质量分析的结果（给 UI 订阅）。 */
    private val _qualityState = MutableStateFlow(QualityState.EMPTY)
    val qualityState: StateFlow<QualityState> = _qualityState.asStateFlow()

    /** 返听降噪器（噪声门 + 高通）。 */
    private var noiseGate: NoiseGate? = null

    /**
     * 人声增强器（清晰度 EQ + 自动增益 + 软限幅）——**实时返听**用。
     *
     * 跑在**采集线程**上：采集线程算出来的 `floatsMonitor`
     * 就是返听要播出去的那一份。
     */
    private var voiceEnhancer: VoiceEnhancer? = null

    /**
     * 人声增强器——**回放播放**用。
     *
     * 和 [voiceEnhancer] 分开是因为它们跑在**不同的线程**上
     * （实时返听在采集线程，回放在返听线程），
     * 而增强器里有滤波器状态和增益状态，一个实例只能给一个线程用。
     */
    private var monitorEnhancer: VoiceEnhancer? = null

    private var captureThread: Thread? = null

    @Volatile
    private var running = false

    /**
     * 返听音量，0..2（0%–200%）。
     *
     * Android 的 [AudioTrack.setVolume] 上限是 1.0，所以超过 100% 的部分
     * 没法靠硬件音量——得在**监听通路**上做软件增益。
     *
     * 注意软件增益只加在**送到扬声器/耳机**的那一路：
     * 录音（供回放用）保持原样，否则回放出来的是被放大过的、
     * 可能已经削波失真的声音。
     */
    @Volatile
    var monitorGain: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 2f)
            // 硬件音量只能到 1.0，多出来的交给软件增益
            player?.setVolume(min(field, 1f))
        }

    /**
     * 返听降噪强度，0..1。
     *
     * **只作用于返听通路**——分析支路保持原样：门限一刀切下去会把
     * 轻声唱也切掉，曲线会断成一段段。曲线和读数永远反映真实的声音。
     */
    @Volatile
    var noiseReductionLevel: Float = 0.0f
        set(value) {
            val c = value.coerceIn(0f, 1f)
            if (c != field) {
                field = c
                noiseGate?.level = c
                // **两个门限器都要更新。**
                //
                // `noiseGate` 是采集线程那个（实时返听），
                // `monitorGate` 是返听线程那个（**回放播放**）。
                // 以前只更新了前者，于是 `monitorGate.level` 一直停在**启动时**的值：
                // 开始监听之后才把降噪拉起来 → 实时返听有降噪、回放没有；
                // 把降噪关掉 → 回放里反而还在降噪。
                monitorGate?.level = c
            }
        }

    /**
     * 人声增强强度，0..1。
     *
     * 0 = 关闭（完全透明），1 = 最强。
     *
     * 解决的是「返听里声音太小、听着发闷」：
     * 自动把人声提到舒服的音量，再补一点清晰度。
     *
     * **只作用于返听通路**——分析支路保持原样：
     * 曲线和读数永远反映真实的声音，增强只影响"耳朵里听到什么"。
     */
    @Volatile
    var voiceEnhanceLevel: Float = 0f
        set(value) {
            val c = value.coerceIn(0f, 1f)
            if (c != field) {
                field = c
                voiceEnhancer?.strength = c
                // **两个增强器都要更新**（理由同 [noiseReductionLevel]）：
                // 实时返听在采集线程上，回放在返听线程上，
                // 只更新一个的话，回放里就没有增强。
                monitorEnhancer?.strength = c
            }
        }

    /** 当前实际使用的采样率（回退后可能不是首选值）。 */
    val sampleRate: Int get() = activeRate

    /**
     * 分析支路的采样率（AI 版把它当 ASR 管道的采样率）。
     *
     * 目前固定 16000；AI 侧用之前会再断言一次 —— 万一以后改了，
     * 宁可回退文字，也不能把错误采样率的 PCM 当成 16 kHz 喂给识别器。
     */
    val analysisSampleRate: Int get() = activeAnalysisRate

    val analysisLatencyMs: Float
        get() = analysisDelayInputSamples * 1000f / activeRate

    // ---------------------------------------------------------------- 生命周期

    fun start(): Boolean {
        if (running) return true
        var lastError = "录音器初始化失败"
        for (rate in RATE_CANDIDATES) {
            val err = tryStart(rate)
            if (err == null) return true
            lastError = err
        }
        fail(lastError)
        return false
    }

    /** @return null 表示成功，否则返回错误描述。 */
    private fun tryStart(rate: Int): String? {
        // ---- 上一次没收干净的检查 ----
        //
        // 上一次采集线程还活着 → **不能开新的**：
        // 两个线程读同一个 AudioRecord，缓冲账目会乱；
        // 而且 [stop] 只会 join 其中一个，另一个会一直活着。
        if (!CaptureLifecycle.canStartCapture(captureThread?.isAlive == true)) {
            return CaptureLifecycle.CAPTURE_BUSY_MESSAGE
        }
        // 线程已经死了、但录音器还留着（异常中断时没释放干净的）：
        // 这时候释放是安全的 —— 已经没有线程在用它了。
        // 不释放的话，每重新开始一次就漏一个 AudioRecord。
        releaseLeftoverRecorder()
        // 播放通道同理：异常中断后通道还留着，
        // 重新开始时不能直接覆盖引用（那会把旧通道漏掉）。
        releaseLeftoverPlayer()

        // 分析支路固定 16 kHz。不整除的速率直接跳过 ——
        // 硬算的话会得到 22050 这种非预期速率，
        // 而分析器仍按 16 kHz 换算，结果整体偏。
        if (rate < preferredAnalysisRate || rate % preferredAnalysisRate != 0) {
            return "设备不支持 ${rate}Hz（无法整除到 ${preferredAnalysisRate}Hz）"
        }
        val analysisRate = preferredAnalysisRate
        val decimation = (rate / analysisRate).coerceAtLeast(1)

        val minRec = AudioRecord.getMinBufferSize(rate, IN_CHANNEL, ENCODING)
        if (minRec <= 0) return "设备不支持 ${rate}Hz 单声道录音"
        val recBuf = maxOf(minRec * 2, BLOCK_FRAMES * 8)

        // 采集源由 [captureMode] 决定。
        //
        // 默认 RAW：VOICE_RECOGNITION —— 该源不做通话链路的后期处理，
        // 分析链路拿到的信号最干净（AEC 已移除）。
        //
        // VOICE_CHAT：VOICE_COMMUNICATION —— 走系统语音处理
        // （降噪 / AGC / 回声消除），和 iOS 的 `.voiceChat` 最接近。
        // 但这个源在部分设备上会录不到声音（拿回来全是零），
        // 所以做成可切换，出问题能一键换回来。
        val mode = captureMode
        val source = mode.source

        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(ENCODING)
                        .setSampleRate(rate)
                        .setChannelMask(IN_CHANNEL)
                        .build()
                )
                .setBufferSizeInBytes(recBuf)
                .build()
        } catch (e: Exception) {
            return "录音器创建失败：${e.message}"
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return "${rate}Hz 录音器初始化失败"
        }

        // 系统效果（AGC / NS）。
        //
        // **分析支路默认必须关掉它们**：AGC 和 NS 会改写幅度与谐波，
        // 直接毁掉 F0 与共振峰 —— 而本 App 的主业就是量这两个。
        //
        // 唯一的例外是 [CaptureMode.SYSTEM_NS] / [CaptureMode.VOICE_CHAT]：
        // 那两个模式**就是**要试「让系统处理」的效果，
        // 所以按模式决定开不开。
        //
        // 注意：AudioRecord.getAudioId() 是隐藏 API，公开可用的入口是 audioSessionId
        val sessionId = rec.audioSessionId
        runCatching { AutomaticGainControl.create(sessionId)?.setEnabled(false) }
        runCatching {
            NoiseSuppressor.create(sessionId)?.setEnabled(mode.systemNoiseSuppressor)
        }

        // 回声消除（AEC）只在实时语音对话时开。
        //
        // 场景：AI 说话的声音被麦克风收回去，模型会以为是你在说（自听），
        // 于是它不停打断自己。AEC 专门去掉这个「扬声器→麦克风」的回声。
        //
        // 为什么默认关：AEC 会轻微改动信号，而本 App 的主业是量 F0 和共振峰，
        // 测量时必须用原始信号。只有「要跟模型对话」的时候才需要它。
        echoCanceler?.release()
        echoCanceler = null
        if (echoCancellationEnabled) {
            runCatching {
                val canceler = AcousticEchoCanceler.create(sessionId)
                // setEnabled 返回错误码，0 表示成功。
                if (canceler != null && canceler.setEnabled(true) == 0) {
                    echoCanceler = canceler
                }
            }
        }

        // 返听通道：只在允许返听时才创建。
        // 没有外接设备时完全不创建 AudioTrack——省内存、省 CPU，
        // 也从根本上杜绝了"内置扬声器拾取自己"的正反馈。
        noiseGate = NoiseGate(rate).also { it.level = noiseReductionLevel }
        monitorGate = NoiseGate(rate).also { it.level = noiseReductionLevel }
        // 两个增强器分属两条线程（采集线程 / 返听线程），状态不能共用。
        voiceEnhancer = VoiceEnhancer(rate).also { it.strength = voiceEnhanceLevel }
        monitorEnhancer = VoiceEnhancer(rate).also { it.strength = voiceEnhanceLevel }
        val track = if (monitoringEnabled) createTrack(rate) else null
        if (monitoringEnabled && track == null) {
            rec.release()
            return "播放通道创建失败"
        }

        // ---- 全部就绪，正式开跑 ----
        activeRate = rate
        activeAnalysisRate = analysisRate
        pipeline = PitchPipeline(
            captureRate = rate,
            analysisRate = analysisRate,
            history = history,
        )
        analysisDelayInputSamples = pipeline!!.analysisDelayInputSamples

        recorder = rec
        player = track
        liveMonitorOn = track != null
        ring.clear()
        replayCurveHistory.clear()
        replayCurveSourceLatestNs = 0L
        replayCurveWindowSeconds = 0
        replayFrozenCurveEndNs = 0L
        noiseGate?.reset()
        monitorGate?.reset()
        voiceEnhancer?.reset()
        monitorEnhancer?.reset()
        pipeline!!.reset()
        history.clear()
        curveLiveShiftNs = 0L
        pendingCurveShiftSourceNs = -1L
        holdAutoOffsetAfterReplay = false
        framesWritten.set(0)
        // 新会话从「不静音」开始；AI 朗读时会自己再置 true。
        monitorMuted = false
        track?.setVolume(min(monitorGain, 1f))
        track?.play()
        rec.startRecording()

        running = true
        _status.value = EngineStatus.Running
        Log.i(
            TAG,
            "start rate=$activeRate analysis=$activeAnalysisRate " +
                "recBuf=${rec.bufferSizeInFrames} " +
                "trackBuf=${track?.bufferSizeInFrames ?: 0} " +
                "monitor=${if (track != null) "on" else "off"}",
        )
        captureThread = Thread({ captureLoop(rec, rate, pipeline!!) }, "voice-capture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        if (track != null) {
            // 走统一的入口：会话（退出标志）只能在那儿创建，
            // 这里自己 new 一个线程的话就没有会话，退出标志无处安放。
            startMonitorThread(track)
        }
        return null
    }

    /**
     * 释放上一次没释放干净的录音器。
     *
     * 只有在**采集线程确实已经死了**的时候才释放 ——
     * 线程还活着的话，释放正在被 read() 用的录音器会 native 崩溃。
     * （和通道那边的策略一样：宁可泄漏，也不能崩。）
     */
    private fun releaseLeftoverRecorder() {
        if (recorder == null) return
        if (captureThread?.isAlive == true) return
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        captureThread = null
    }

    /**
     * 释放上一次没释放干净的播放通道。
     *
     * 只有在**返听线程确实已经死了**的时候才释放 ——
     * 线程还活着的话，释放正在被 write() 用的通道会 native 崩溃
     * （`releaseBuffer: mUnreleased out of range` → SIGABRT）。
     */
    private fun releaseLeftoverPlayer() {
        val track = player ?: return
        if (monitorLifecycle.hasLiveThread) return
        runCatching { track.stop() }
        runCatching { track.release() }
        player = null
    }

    /**
     * 回放最近 [replayWindowSeconds] 秒。
     *
     * 走的是**同一个 AudioTrack**——回放期间把喂给它的数据源从
     * "实时环形缓冲"换成"回放快照"，实时返听自然就停了。
     *
     * 另开一个 AudioTrack 的话，蓝牙耳机下会出现两个流抢输出设备，
     * 切换延迟、音量打架都是麻烦。
     *
     * ## 为什么是异步的
     *
     * 取快照要拷最多 **2.9 MB**（30 秒 @ 48 kHz PCM16）。
     * 在**主线程**上做这件事，最坏接近 1 秒的界面卡死 ——
     * 用户看到的是「点了没反应」。
     *
     * 现在：拷贝在**后台线程**（[ReplayPreparer]），
     * 主线程只发一个指令就返回。
     *
     * 「还没录到声音」是**同步**判断的（不用等后台），
     * 所以 UI 那条提示还是即时的。
     *
     * @return 是否**开始**了准备（还没开始播）。
     *   没在监听 / 没录到声音 / 已经有一个准备在进行时返回 false。
     */
    fun startReplay(): Boolean {
        if (!running) return false

        // 还没录到声音 → 立刻失败（同步判断，UI 可以马上提示）。
        //
        // 也省得白占一个 AudioTrack。
        val bytesPerSecond = activeRate * 2
        val windowBytes = replayWindowSeconds * bytesPerSecond
        if (audioRecorder.availableBytes() <= 0) return false

        // 「同一时刻只有一次准备」由状态机保证（连点两下不会准备两次）。
        val ticket = replayPreparation.begin()
        if (ticket == 0L) return false

        // 回放不重新分析音频：冻结当前屏幕上这个窗口的曲线。
        captureReplayCurveSnapshotIfNeeded()
        replayProgressValue = 0f
        _replaying.value = true
        // 上一次的失败提示清掉（不然会一直挂着）。
        _replayError.value = null
        replayPreparer.prepare(
            work = {
                // 完整窗口：录音不足一个窗口时前面补静音，游标从 0% 起。
                val available = audioRecorder.availableBytes().coerceAtMost(windowBytes)
                val data = ByteArray(windowBytes)
                val got = audioRecorder.snapshotRecent(
                    data,
                    windowBytes - available,
                    available,
                )
                if (got <= 0) null else data
            },
            onDone = { result -> onReplaySnapshotReady(ticket, result) },
        )
        return true
    }

    /**
     * 抓取这一轮回放显示的冻结曲线：**每次都抓当前实时窗口**。
     *
     * 不再复用旧快照再把它平移回当前窗口——那样点回放时画面会跳一下。
     * 当前窗口里原本就还留着刚才那段曲线（实时显示的时间轴已经扣掉过回放
     * 暂停的时长），抓它下来画面不动；音频也按同一个窗口取，继续对得上。
     */
    private fun captureReplayCurveSnapshotIfNeeded(): Boolean {
        val latest = history.latestTimeNs
        val endNs = latest - (_autoOffsetMs.value * 1_000_000f).toLong()
        val startNs = endNs - replayWindowSeconds * 1_000_000_000L
        val times = LongArray(4096)
        val hz = FloatArray(4096)
        val clarity = FloatArray(4096)
        val rms = FloatArray(4096)
        val n = history.copyRange(startNs, endNs, times, hz, clarity, rms)
        replayCurveHistory.clear()
        for (i in 0 until n) {
            replayCurveHistory.addRaw(times[i], hz[i], clarity[i], rms[i])
        }
        replayCurveSourceLatestNs = latest
        replayCurveWindowSeconds = replayWindowSeconds
        replayFrozenCurveEndNs = endNs
        return true
    }

    /**
     * 后台快照取回来了。
     *
     * **跑在后台线程上** —— 所以动引擎状态要拿锁。
     */
    private fun onReplaySnapshotReady(ticket: Long, result: ReplayPreparationResult) {
        when (result) {
            is ReplayPreparationResult.Ready -> {
                if (!replayPreparation.complete(ticket)) {
                    // 用户已经取消了 → 快照丢掉（不能又自己开起来）。
                    Log.i(TAG, "REPLAY 准备完成但已取消，丢弃快照")
                    _replaying.value = false
                    return
                }
                beginReplay(result.snapshot)
            }

            is ReplayPreparationResult.Empty -> {
                _replaying.value = false
                if (replayPreparation.fail(ticket, REPLAY_EMPTY_MESSAGE)) {
                    _replayError.value = REPLAY_EMPTY_MESSAGE
                }
                Log.i(TAG, "REPLAY 没有可播的内容")
            }

            is ReplayPreparationResult.Failed -> {
                _replaying.value = false
                if (replayPreparation.fail(ticket, result.message)) {
                    _replayError.value = result.message
                }
                Log.w(TAG, "REPLAY 准备失败：${result.message}")
            }
        }
    }

    /**
     * 取消正在进行的回放准备。
     *
     * 状态机把**代号**作废 → 后台准备完了回来一看代号不对，
     * 快照直接丢掉（见 [ReplayPreparation.complete]）。
     */
    private fun cancelReplayPreparation() {
        if (!replayPreparation.isPreparing) return
        replayPreparation.cancel()
        _replaying.value = false
    }

    /**
     * 快照好了，开始播。
     *
     * **跑在后台线程上**（回放准备是异步的）。
     */
    private fun beginReplay(data: ByteArray) {
        // 通道：耳机模式下它已经在做实时返听（直接复用），
        // 扬声器模式下它是新建的、只为回放而存在。
        //
        // 建通道放在**后台线程**上：它只要几毫秒，
        // 但在主线程上会顶掉一帧。
        val track = ensureTrack()
        if (track == null) {
            _replaying.value = false
            _replayError.value = REPLAY_TRACK_FAILED_MESSAGE
            Log.w(TAG, "REPLAY 通道创建失败")
            return
        }

        // **先把快照挂上，再拉线程。**
        //
        // 顺序反了会出事：扬声器模式下返听线程看到"没有快照且没有实时返听"
        // 就会认为没数据可喂、直接退出——如果线程比快照先就位，
        // 回放会静默地什么都不响。
        //
        // "检查是否已在回放"和"挂上快照"必须原子：
        // 连点两下的话，两个调用都通过了检查，后一个把前一个的快照盖掉，
        // 播放位置归零——听感上是"刚播的又从头来了一遍"。
        synchronized(replayLock) {
            if (replay.active) {
                _replaying.value = false
                return
            }

            // 回放状态必须在**挂上快照的同一把锁里**重置。
            //
            // 顺序反了会出竞态：采集线程看到 replay.active 已经为真，
            // 却读到上一段回放的时间基准 —— 算出来的「该听到第几帧」
            // 会是个巨大的数，于是把馈送里的数据一口气吃光。
            //
            // 时间基准：分析支路用它给回放里的每一帧打时间戳，
            // 也用它算「现在应该听到第几帧」。
            //
            // 用回放自己的进度，而不是麦克风的采集时刻 ——
            // 回放的内容是**几秒前**录的，用麦克风的时间戳会整体错位。
            replayStartNs = System.nanoTime()
            replayConsumed = 0L
            // 上一段回放可能留了数据在馈送里
            replayFeed.clear()
            // 回放的音频和实时音频是两段不相干的声音，
            // 拼在一帧里算出来的共振峰是个怪值。
            quality?.flushStreaming()
            // 新的回放 → 时间轴要重新锚定（起点由回放线程记，见 monitorLoop）。
            resetReplayTimeline()

            replay.begin(data)
            replayTotalFrames = (data.size / 2).toLong()
            replaySnapshotWindowSeconds = replayWindowSeconds
            val durationNs = replayTotalFrames.toDouble() / activeRate.coerceAtLeast(1) * 1_000_000_000.0
            val windowNs = replaySnapshotWindowSeconds.coerceAtLeast(1) * 1_000_000_000.0
            val startFraction = (1.0 - durationNs / windowNs)
                .coerceIn(0.0, 1.0)
            replayCursorStartValue = startFraction.toFloat()
            replayProgressValue = 0f
            _replaying.value = true
            // 回放期间**立刻**把自动对齐偏移清零（不等下一次节流发布）——
            // F0 曲线和频谱图必须显示的是**同一个瞬间**。
            // 理由见 [publishReplayState]。
            _autoOffsetMs.value = 0f
        }

        syncMonitorThread()
        // 用 Long 算：数据最多 288 万字节，×1000 就超过 Int 上限了
        // （30 秒窗口时 got*1000 = 28.8 亿 > 21.47 亿，会溢出成负数）。
        val ms = data.size.toLong() * 1000L / (activeRate.toLong() * 2L)
        Log.i(TAG, "REPLAY start ms=$ms avail=${audioRecorder.availableBytes()}")
    }

    /**
     * 开始 / 停止回放，由引擎自己判断当前状态。
     *
     * UI 按钮**不能**根据自己看到的 [replaying] 来决定做什么——
     * 那个状态是从 StateFlow 来的，可能比引擎的实际状态滞后一帧。
     * 滞后的时候用户点"停止"，代码却按"还没在回放"去 start，
     * 结果点了没反应。
     *
     * 这里在引擎内部原子地判断，UI 只管发指令。
     *
     * @return 这次操作的结果。UI 靠它决定要不要提示。
     */
    fun toggleReplay(): ReplayAction {
        // 正在**准备**（后台在拷快照）→ 这次点击是「取消」。
        //
        // 不这么做的话，用户在「准备中」按停止，
        // 后台准备完了又自己开起来 —— 用户明明停了，声音又响了。
        if (replayPreparation.isPreparing) {
            cancelReplayPreparation()
            Log.i(TAG, "REPLAY cancel (preparing)")
            return ReplayAction.STOPPED
        }
        synchronized(replayLock) {
            if (replay.active) {
                replay.finish()
                _replaying.value = false
                armCurveTimelineResume()
                ring.clear()
                resetReplayTimeline()
                restoreAutoOffset()
                holdAutoOffsetAfterReplay = true
                syncMonitorThread()
                Log.i(TAG, "REPLAY stop")
                return ReplayAction.STOPPED
            }
        }
        return if (startReplay()) ReplayAction.STARTED else ReplayAction.FAILED
    }

    /**
     * 回放结束的收尾：清掉快照、恢复状态。
     *
     * 实时环形缓冲也清掉——不然回放结束后会接着播 2.7 秒前的旧声音，
     * 听起来像"延迟了一下才恢复"。
     */
    private fun finishReplay() {
        synchronized(replayLock) {
            replay.finish()
            _replaying.value = false
            armCurveTimelineResume()
            // 回放结束 → 回到实时音频。
            // 把半帧丢掉：回放的尾音和实时的新音拼在一起是怪值。
            quality?.flushStreaming()
            replayFeed.clear()
            ring.clear()
            resetReplayTimeline()
            restoreAutoOffset()
            holdAutoOffsetAfterReplay = true
        }
    }

    /** 回放结束/取消：清掉时间轴的锚点（下一段回放要重新锚）。 */
    private fun resetReplayTimeline() {
        replayTimeline.reset()
        replayOriginPosition.set(-1L)
        replayTotalFrames = 0L
        replaySnapshotWindowSeconds = 0
        replayProgressValue = 0f
    }

    /** 回放结束：等采集线程继续跑时，把暂停的回放时长从显示时间轴里扣掉。 */
    private fun armCurveTimelineResume() {
        if (replayCurveSourceLatestNs > 0L) {
            pendingCurveShiftSourceNs = replayCurveSourceLatestNs
        }
    }

    /**
     * 回放结束后把 **autoOffsetMs 恢复**成回放前的值。
     *
     * 回放期间它是 0（见 [publishReplayState]）——
     * 回到实时模式后必须恢复，否则实时返听又不对齐了。
     */
    private fun restoreAutoOffset() {
        val last = _latency.value
        _autoOffsetMs.value = (last.outputMs - analysisLatencyMs).coerceAtLeast(0f)
    }

    /**
     * 运行时切换返听。
     *
     * 蓝牙耳机被拔掉时必须**立刻**关掉返听——否则声音会从手机扬声器播出来，
     * 麦克风再拾取自己的声音形成啸叫。这个开关不能只在启动时生效，
     * 得能在运行中改。
     */
    fun applyMonitoringEnabled(enabled: Boolean) {
        if (monitoringEnabled == enabled) return
        monitoringEnabled = enabled
        if (!running) return

        if (enabled) {
            // 复用已有的通道——扬声器模式下回放建的通道在这儿接上，
            // 不能再建一个：两个 AudioTrack 会抢输出设备，而且原来的会泄漏。
            val track = ensureTrack()
            if (track == null) {
                monitoringEnabled = false
                Log.w(TAG, "运行时开启返听失败，保持关闭")
                return
            }
            track.setVolume(if (monitorMuted) 0f else min(monitorGain, 1f))
            liveMonitorOn = true
            if (!syncMonitorThread()) {
                // 线程没开起来（比如上一个返听线程还没退出）——
                // 不能把"正在返听"这个标记留在那儿：
                // 界面显示在返听，实际上一颗音频都没出去（静默失效）。
                // 回滚 + 提示，让用户知道返听没起来。
                liveMonitorOn = false
                Log.w(TAG, "运行时开启返听失败：返听线程没能启动，保持关闭")
                // **不要动 [_status]** ——
                // 那一刻采集和分析**还在正常跑**，只有返听通道没起来。
                //
                // 把整个引擎置成 Error 的话，UI 的控制条
                // （用 `status is EngineStatus.Running` 判断「停止监听」按钮）
                // 会变回「开始监听」—— 用户在一个仍在运行的引擎上
                // 看到「开始监听」，再点就会撞上
                // 「上一次采集线程还没退出」的闸门，报一个莫名其妙的错。
                //
                // 所以走**非致命**的提示通道，状态保持 Running。
                _monitorWarning.value = MONITOR_ENABLE_FAILED_MESSAGE
                return
            }
            _monitorWarning.value = null
            Log.i(TAG, "monitoring enabled at runtime")
        } else {
            liveMonitorOn = false
            if (replay.active) {
                // 回放还在进行，通道得留着（线程继续把快照播完）
                syncMonitorThread()
            } else {
                stopMonitorThread()
                releasePlayer()
            }
            Log.i(TAG, "monitoring disabled at runtime")
        }
    }

    /**
     * 拿到播放通道，没有就建一个。
     *
     * **始终只有一个 AudioTrack**——耳机模式下它做实时返听，
     * 扬声器模式下它做回放，同一个通道在不同时间干不同的事。
     *
     * 加锁的原因：回放的准备是**异步**的（后台线程建通道），
     * 而 `applyMonitoringEnabled` 可能在主线程上同时建 ——
     * 两个线程各建一个通道的话，一个会被白白丢掉（泄漏），
     * 而且两个通道会抢输出设备。
     */
    private fun ensureTrack(): AudioTrack? = synchronized(replayLock) {
        player?.let { return it }
        val track = createTrack(activeRate) ?: return null
        player = track
        track
    }

    /**
     * 安全地释放播放通道。
     *
     * **通道正在被监听线程用的时候绝不能释放。**
     *
     * 释放一个正被使用的 AudioTrack：
     * - 线程还在 native write() 里 → 缓冲账目被踩坏 →
     *   `releaseBuffer: mUnreleased out of range` → native SIGABRT（抓不住）
     * - 或者 native 对象被释放后 write 还在跑 → SIGSEGV
     *
     * 所以：先让线程退出，**确认它真的死了**才释放。
     * 万一它没死（卡在 write() 里），宁可**泄漏**一个通道 ——
     * 泄漏一个通道比崩掉好得多。
     */
    private fun releasePlayer() {
        val track = player
        if (track == null) return
        // 线程先退出 —— 它可能正拿着这个通道。
        val dead = stopMonitorThread()
        if (!dead) {
            Log.w(TAG, "返听线程还没退出，通道先不释放（宁可泄漏也不能崩）")
            return
        }
        runCatching { track.stop() }
        runCatching { track.release() }
        player = null
    }

    /**
     * 让媒体流保持活跃（蓝牙耳机的「啪」要靠它）。
     *
     * 用户实测：**没在监听**时弹参考音，琴声一停就「啪」——
     * 因为参考音是当时唯一在播的东西，它一停媒体流就断了，
     * 耳机的 codec 随之断电。监听时返听一直在播，流不断，所以不爆。
     *
     * 详见 [MediaStreamKeepAlive]。
     */
    fun ensureMediaStreamAlive() {
        mediaKeepAlive.start()
    }

    /** 收掉媒体流保活（App 离开前台时调）。 */
    fun releaseMediaStreamAlive() {
        mediaKeepAlive.stop()
    }

    /**
     * 让返听线程和播放通道的状态对上。
     *
     * 线程存在的条件：通道在，而且**要么**在实时返听**要么**在回放。
     * 两者都没有 → 线程退出、通道暂停（但不释放，
     * 下次回放还能复用，也避免和"建新通道"抢同一个对象）。
     *
     * @return 返听线程是否**真的**在跑（本来就在跑，或这次成功开起来了）。
     *   false = 此刻没人返听 —— 调用方要据此回滚"正在返听"的标记，
     *   不然界面显示在返听、实际上一颗音频都没出去（静默失效）。
     */
    private fun syncMonitorThread(): Boolean {
        val track = player
        val need = track != null && (liveMonitorOn || replay.active)

        // 「有活线程」由状态机说了算（不许开第二个）。
        var alive = monitorLifecycle.hasLiveThread
        // 已经被判了死刑的线程（[stopMonitorThread] 置过 shouldExit）不能复用：
        // 它一醒来就退出。先等它真的死掉。
        val condemned = alive && monitorLifecycle.exitRequested
        if (condemned) {
            monitorLifecycle.joinCurrent(500)
            alive = monitorLifecycle.hasLiveThread
        }
        // 线程确实死了才把状态清掉 ——
        // 忘掉一个还活着的线程，下一次就会开出第二个线程写同一个通道。
        if (!alive) {
            monitorLifecycle.onThreadExited()
        }

        if (!need) {
            // 现在没活干：线程留着（它自己会暂停通道并等着），
            // 由 [stopMonitorThread] / [releasePlayer] 收尾。
            if (alive) signalMonitor()
            return false
        }

        if (alive) {
            if (condemned) {
                // 旧线程正在退，等它退干净再说 —— 不能开第二个。
                Log.w(TAG, "上一个返听线程还没退出，先不重开")
                return false
            }
            // 线程活着：叫醒它，让它自己判断有没有活干。
            // 没活干的话它会自己暂停通道并等着（见 [monitorLoop]）。
            signalMonitor()
            return true
        }

        // **不要在这里 play/pause 通道。**
        //
        // 通道状态只能由**监听线程自己**改 ——
        // 别的线程在监听线程正阻塞在 write() 里的时候改状态，
        // 会踩到 AudioTrack 的断言：
        // `releaseBuffer: mUnreleased out of range` → native SIGABRT。
        // （Java 层抓不住，只能崩。）
        //
        // 上一个线程还没退干净就**不能开新的** ——
        // 两个线程写同一个通道，缓冲账目会被写坏，同样 native 崩溃。
        if (monitorLifecycle.hasLiveThread) {
            monitorLifecycle.joinCurrent(500)
            if (monitorLifecycle.hasLiveThread) {
                Log.w(TAG, "上一个返听线程还没退出，先不重开")
                return false
            }
            monitorLifecycle.onThreadExited()
        }
        startMonitorThread(track!!)
        return monitorLifecycle.hasLiveThread
    }

    /**
     * 叫醒可能正在等待的返听线程。
     *
     * 代号必须在**锁里面**加——等待方也是在锁里面比对代号，
     * 这样"检查条件"和"进入等待"之间不会插进别人。
     */
    private fun signalMonitor() {
        monitorSignal.signal()
    }

    /** 创建返听播放通道。失败返回 null。 */
    private fun createTrack(rate: Int): AudioTrack? {
        val minTrack = AudioTrack.getMinBufferSize(rate, OUT_CHANNEL, ENCODING)
        if (minTrack <= 0) return null
        val trackBuf = maxOf(minTrack * 2, BLOCK_FRAMES * 8)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(ENCODING)
                        .setSampleRate(rate)
                        .setChannelMask(OUT_CHANNEL)
                        .build()
                )
                .setBufferSizeInBytes(trackBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "播放通道创建失败：${e.message}")
            return null
        }
        // **新通道 → 帧位置计数归零。**
        //
        // `framesWritten`（已写进通道的帧数）和 AudioTrack 自己的
        // 「已呈现帧位置」必须**同一个起点** ——
        // 回放的对齐就是靠这两个数相减算出来的。
        //
        // 不归零的话：换了一个通道之后，`framesWritten` 还留着上一个通道的
        // 累计值，算出来的「已听到第几帧」会是个巨大的负数 ——
        // 回放会**一个字都不消费**（静默无声）。
        //
        // 顺带把 [updateLatency] 里那个 `written - framePosition` 的
        // 起点假设也修对了（它同样要求同一个起点）。
        framesWritten.set(0L)
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        return track
    }

    /**
     * 开一个返听线程。
     *
     * ## 拿不到许可就不开
     *
     * [MonitorLifecycle.tryAcquire] 是唯一的「能不能开线程」判据 ——
     * 已经有活线程时它返回 null，**绝不开第二个**
     * （两个线程写同一个 AudioTrack → 缓冲账目被写坏 → native SIGABRT）。
     */
    private fun startMonitorThread(track: AudioTrack) {
        // 每个返听线程一份退出标志（见 [MonitorLifecycle.Session]）：
        // 引擎级的全局标志会被这里重置，旧线程就"复活"了。
        val session = monitorLifecycle.tryAcquire()
        if (session == null) {
            Log.w(TAG, "上一个返听线程还没退出，不开新的")
            return
        }
        val t = Thread({ monitorLoop(track, session) }, "voice-monitor")
        // 先登记再启动 —— 登记和启动之间的窗口里，
        // 状态机看到的是「有活线程」（保守但安全）。
        monitorLifecycle.attach(ThreadWorkerHandle(t))
        t.priority = Thread.MAX_PRIORITY
        t.start()
    }

    /**
     * 让返听线程退出，并等它**真的**退出来。
     *
     * @return 是否真的退出了（false = 还活着，不能释放通道）。
     */
    private fun stopMonitorThread(): Boolean {
        // 置的是**这个线程自己的**会话标志：
        // 引擎级的全局标志会被下一次 [startMonitorThread] 重置成 false，
        // 旧线程读到 false 就"复活"了 —— 两个线程写同一个通道 → native 崩溃。
        monitorLifecycle.requestExit()
        // 先叫醒它：线程空闲时在 monitorSignal 上等（最长 200 ms），
        // 不叫醒的话 join 要白等那么久——这是在 UI 线程上等的。
        monitorSignal.signal()
        monitorLifecycle.joinCurrent(500)
        // 只有**真的**退出了才算 dead ——
        // 还活着就不能释放通道（native 崩溃）。
        // 「宁可泄漏一个通道，也不能崩掉」。
        val exited = monitorLifecycle.onThreadExited()
        val dead = exited || !monitorLifecycle.hasLiveThread
        return dead
    }

    fun stop() {
        if (!running && recorder == null) return
        running = false
        // 旁路回调可能还持有 AI 侧的对象；会话结束后不再回调。
        analysisTap = null
        // 挂起分析的两个标志都要清掉 ——
        // 否则停止监听后分析还冻着，下次开始监听时曲线不动。
        analysisSuspended = false
        referenceNotePlaying = false
        monitorMuted = false
        echoCanceler?.release()
        echoCanceler = null
        echoCancellationEnabled = false
        // 正在准备的回放也要作废 —— 不然后台准备完了会自己开起来。
        cancelReplayPreparation()
        replay.finish()
        _replaying.value = false
        resetReplayTimeline()
        // 叫醒可能在等的返听线程，别让 stop() 白等 200 ms
        monitorSignal.signal()
        captureThread?.join(500)
        // 采集线程还没死 → **不能**释放 AudioRecord：
        // 它可能正卡在 native read() 里，释放正在被读着的录音器 → native 崩溃。
        //
        // 和通道那边同一个策略（见 [releasePlayer]）：
        // 宁可**泄漏**一个录音器，也不能崩。
        // 引用也留着（recorder / captureThread 都不置空），
        // 下一次 stop() 会再 join 一次，那时线程大概已经死了。
        if (captureThread?.isAlive == true) {
            Log.w(TAG, "采集线程还没退出，录音器先不释放（宁可泄漏也不能崩）")
        } else {
            captureThread = null
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
        }
        // 分析器整体重新开始 —— 缓冲、计数器、历史全部推倒重来。
        //
        // 「停止监听 → 重新开始」正是"全部推倒重来"的语义：
        // 不清的话，上一次残留的半帧样本会混进下一次的第一帧。
        //
        // `reset()` 和采集线程的 `process()` 共用同一把锁，所以这里不会和
        // 还在跑的采集线程撞上。
        quality?.reset()
        // 通道最后释放 —— 走 [releasePlayer]，它会先确认返听线程真的退出了。
        //
        // 直接 `player?.release()` 的话，线程要是还卡在 write() 里，
        // 释放正在被使用的通道会 native 崩溃（SIGABRT / SIGSEGV，Java 抓不住）。
        releasePlayer()
        _status.value = EngineStatus.Idle
        // 保留最后一次测得的延迟，只把分析耗时刷新（停止后读数归零会让人误以为出错）
        val last = _latency.value
        _latency.value = last.copy(analysisMs = analysisLatencyMs)
        _autoOffsetMs.value = (last.outputMs - analysisLatencyMs).coerceAtLeast(0f)
    }

    private fun fail(message: String) {
        _status.value = EngineStatus.Error(message)
    }

    // ---------------------------------------------------------------- 采集 / 分析

    private fun captureLoop(
        rec: AudioRecord,
        rate: Int,
        pipe: PitchPipeline,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val pcm = ShortArray(BLOCK_FRAMES)

        // 诊断环用的字节缓冲（原始 PCM 的字节序）
        val rawBytes = ByteArray(BLOCK_FRAMES * 2)
        val bytes = ByteArray(BLOCK_FRAMES * 2)
        val floatsFull = FloatArray(BLOCK_FRAMES)
        val floatsMonitor = FloatArray(BLOCK_FRAMES)

        // 回放期间用的缓冲（分析的数据源换成正在播放的音频）
        val replayBytes = ByteArray(BLOCK_FRAMES * 4)
        val replayFloats = FloatArray(BLOCK_FRAMES * 2)

        var totalRead = 0L
        var tsFrame = 0L
        var tsNs = 0L
        var sinceAnchor = 0
        var frameCount = 0
        var replayBlocks = 0

        // 上一块是不是「挂起」（冻结曲线）状态。
        //
        // 用来发现「刚恢复」的那一刻 —— 见下面的时间轴接续。
        var lastAnalysisSuspended = false

        while (running) {
            val n = rec.read(pcm, 0, BLOCK_FRAMES)
            if (n <= 0) {
                if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                    // 麦克风被别的应用抢走（ERROR_DEAD_OBJECT）或录音器失效：
                    // read() 不会再有数据了，采集线程只能退出。
                    //
                    // 状态得在这里收好 —— 不然界面还显示"正在监听"，
                    // 曲线冻住，用户完全不知道出了什么事。
                    handleCaptureInterruption(n)
                    break
                }
                continue
            }
            totalRead += n

            // ---- 回放：只播录音，不喂分析器 ----
            //
            // 曲线保留按“回放”之前的分析历史并冻结，只画一个播放游标。
            // 麦克风照常读（不读的话 AudioRecord 的缓冲会溢出，
            // 恢复监听时会读到一截过期数据），但这一块数据不分析。
            if (replay.active) {
                // 时间戳锚点照常更新（延迟测量要用）
                if (++sinceAnchor >= 8) {
                    sinceAnchor = 0
                    val ts = AudioTimestamp()
                    if (timestampProbe.read(rec, ts)) {
                        tsFrame = ts.framePosition
                        tsNs = ts.nanoTime
                    }
                }
                // 游标跟着 AudioTrack 的**已呈现帧位置**走，而不是墙钟或
                // 已经写进缓冲的位置：设备延迟（蓝牙可到 ~390 ms）因此
                // 自动算进去，线走到哪儿就是耳朵正听到哪儿。
                sampleReplayPresentedPosition()
                val origin = replayOriginPosition.get()
                if (origin >= 0L) {
                    replayTimeline.sampleRate = activeRate
                    if (!replayTimeline.isAnchored) {
                        replayTimeline.begin(origin, replayStartNs)
                    }
                }
                val total = replayTotalFrames
                replayProgressValue = if (total > 0L) {
                    (replayTimeline.framesHeard().toDouble() / total.toDouble())
                        .coerceIn(0.0, 1.0).toFloat()
                } else {
                    0f
                }
                continue
            }

            // 浮点化——返听和分析共用这一份，省一次转换
            for (i in 0 until n) floatsFull[i] = pcm[i] / 32768f

            // --- A. 降噪 + 增强 + 转字节 ---
            // 返听和录音共用这一份：录的是**降噪之后**的信号，
            // 回放时听到的应该和当时实时返听里听到的一致，
            // 否则"回放"没法拿来对比。
            val gate = noiseGate
            if (gate != null && noiseReductionLevel > 0f) {
                gate.process(floatsFull, n, floatsMonitor)
            } else {
                System.arraycopy(floatsFull, 0, floatsMonitor, 0, n)
            }
            // 人声增强（自动增益 + 清晰度 EQ + 软限幅）。
            //
            // 放在降噪**之后**：先去掉环境底噪，剩下的才是人声，
            // 自动增益才不会把房间的嗡嗡声也一起抬起来。
            //
            // **只作用于返听**：`floatsFull` 才是分析支路用的那份，
            // 这里改的是 `floatsMonitor`（环形缓冲 → 返听线程 → 耳机）。
            val enhancer = voiceEnhancer
            if (enhancer != null && voiceEnhanceLevel > 0f) {
                enhancer.process(floatsMonitor, n, floatsMonitor)
            }
            for (i in 0 until n) {
                val v = (floatsMonitor[i] * 32768f).toInt().coerceIn(-32768, 32767)
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }

            // --- B. 录音（内存，供"回放"用） ---
            //
            // 回放期间**不录**：扬声器模式下播放的声音会被麦克风收进去，
            // 录下来就是自己的回声。而且回放时用户多半在听，不唱。
            // 诊断环存**原始** PCM —— 和分析器看到的是同一份信号。
            //
            // 采集拿到的是 ShortArray（每样本 16 bit），
            // 内存录音器要的是字节序，所以逐样本拆成高低字节。
            for (i in 0 until n) {
                val v = pcm[i].toInt()
                rawBytes[i * 2] = (v and 0xFF).toByte()
                rawBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            rawRecorder?.let { rec2 -> rec2.write(rawBytes, 0, n * 2) }

            if (!replay.active) {
                // 录**原始**麦克风信号，不是降噪后的。
                //
                // 回放时分析的就是这份录音，而实时分析用的是原始信号 ——
                // 两边必须一致，否则回放里显示的共振峰和当时实时看到的不一样。
                //
                // （之前录的是降噪后的：静音段被门限整段清零，
                //   回放时 YIN 在大段静音里找不到周期，读数变成「—」。）
                //
                // 降噪放到**播放时**做 —— 回放听到的仍然是干净的音频。
                audioRecorder.write(rawBytes, 0, n * 2)
            }

            // --- C. 实时返听 ---
            // 只有耳机在当输出设备时才做（扬声器会啸叫）。
            //
            // 回放期间**不写**：这时候喂给通道的是回放快照，
            // 环形缓冲没人读。继续写只会把它写满——既白费力气，
            // 又把"丢样"计数刷成一个假的巨大数字（真机实测：
            // 一次 10 秒回放能让计数涨到 60 万字节）。
            if (liveMonitorOn && !replay.active) {
                ring.write(bytes, 0, n * 2)
            }

            // --- B. 分析支路 ---
            val m = pipe.decimate(floatsFull, n)
            if (m > 0) {
                // AI 版的 ASR 旁路。
                //
                // 放在采集线程上是为了让识别器拿到和音高分析**同一份**
                // 16 kHz 数据；代价是这里必须极快（只入队，不写管道）。
                // 回调异常绝不能冒到采集线程外面 —— 否则整条音频链路就断了。
                analysisTap?.let { tap ->
                    try {
                        tap.onSamples(pipe.analysis, m)
                    } catch (_: Exception) {
                        // 丢一块音频比杀掉采集线程好；识别侧会自己超时/回退。
                    }
                }
                if (++sinceAnchor >= 8) {
                    sinceAnchor = 0
                    val ts = AudioTimestamp()
                    if (timestampProbe.read(rec, ts)) {
                        tsFrame = ts.framePosition
                        tsNs = ts.nanoTime
                    }
                }
                val analysedFrame = totalRead - analysisDelayInputSamples
                var captureNs = tsNs + (analysedFrame - tsFrame) * 1_000_000_000L / rate

                // ---- 挂起 → 恢复：把显示时间轴接回冻结点 ----
                //
                // 挂起期间不写历史 → `history.latestTimeNs` 停在冻结那一刻，
                // 画面冻住 ✓。但**墙钟还在走**：恢复后的新帧如果直接拿真实
                // 采集时刻打戳，就比冻结点晚了整整一段（弹参考音是 0.7 s），
                // 曲线会「跳」到右边再接着画 —— 中间留一段空白，
                // 看着像「没从停住的地方继续」。
                //
                // 回放结束那里已经有同一招（[armCurveTimelineResume]）：
                // 把挂起这段时间从显示时间轴里扣掉，曲线从冻结处接着滚。
                // 「弹参考音 / AI 说话」也用同一招。
                val suspended = analysisSuspended || referenceNotePlaying
                if (suspended != lastAnalysisSuspended) {
                    lastAnalysisSuspended = suspended
                    if (!suspended) {
                        // 冻结点的显示时刻 = 最后一条写进历史的帧的时刻。
                        val frozenAt = history.latestTimeNs
                        if (frozenAt > 0L) pendingCurveShiftSourceNs = frozenAt
                    }
                }

                // 回放结束后的第一帧实时分析：把回放期间墙钟流逝的那段
                // 从显示时间轴里扣掉，曲线从冻结处接着滚，而不是整段左跳。
                val shiftSource = pendingCurveShiftSourceNs
                if (shiftSource >= 0L) {
                    if (captureNs > shiftSource) {
                        // shiftSource 已经是显示时间坐标，不能用“累加”：
                        // 直接按绝对墙钟重新求这次要减掉的总平移量。
                        curveLiveShiftNs =
                            CurveTimeline.resumeShiftNs(captureNs, shiftSource)
                    }
                    pendingCurveShiftSourceNs = -1L
                }
                captureNs -= curveLiveShiftNs
                // 质量分析：和 YIN 共用同一份 16 kHz 数据，
                // 但各自维护自己的滑动窗口（窗口/跳帧相同）。
                // 诊断模式（debug 版）下强制启用质量分析 ——
            // 否则只有在 F1/F2 页才跑 LPC，抓不到诊断数据。
            if (Diagnostics.enabled && quality == null) {
                quality = VoiceQualityAnalyzer(sampleRate = activeAnalysisRate)
            }

                // 质量分析放在 detector 之后：门控用的是**本块**的判定，
                // 不是上一块的。
                //
                // captureNs 是本块最后一个样本的采集时刻 ——
                // 共振峰历史用它给每一帧打时间戳（从块末尾倒推）。
                //
                // 门控的阈值 0.5：实测语音段 clarity 中位 0.73–0.85（p10 ≥ 0.58），
                // 环境噪音段是 0.00。中间余量很大。
                // 不是语音帧就根本不跑 LPC，否则环境噪音会被拟合成
                // 「看起来很合理」的共振峰，界面在没人说话时乱跳。
                //
                // 挂起（[analysisSuspended] / [referenceNotePlaying]）时：
                // 检测器照跑，但**不写历史**
                // → 曲线的「最新时刻」不动 → 画面冻结；恢复时不会有滞后。
                //
                // 两个标志取「或」：AI 在说话时用户也可能正好在弹参考音，
                // 两个原因都得停。
                pipe.onFrame = { hz, clarity, rms ->
                    quality?.voiced = hz > 0f && clarity >= 0.5f
                    if (++frameCount % 32 == 0) {
                        // 诊断日志：原始检测值 vs 跟踪器输出，便于现场调参
                        val stable = history.sampleAt(captureNs)?.hz ?: 0f
                        Log.d(
                            TAG,
                            "pitch raw=%.1f stable=%.1f clarity=%.2f rms=%.4f".format(
                                hz, stable, clarity, rms,
                            ),
                        )
                    }
                }
                pipe.detect(m, captureNs, suspended)
                pipe.onFrame = null

                // 放在 detector 之后：门控用的是**本块**的判定，不是上一块的。
                quality?.process(pipe.analysis, m, captureNs)
            }

            if (n == BLOCK_FRAMES) updateLatency(rec, rate, totalRead)
        }
    }

    /**
     * 采集线程意外中断时的收尾。
     *
     * 采集循环 break 出来有两条路：
     * - **正常停止**：用户按了停止，[stop] 先把 running 置成 false，
     *   循环下一轮就退出 —— 这时候不该报错（用户自己知道停了）。
     * - **意外中断**：麦克风被别的应用抢走（ERROR_DEAD_OBJECT）
     *   或录音器失效（ERROR_INVALID_OPERATION），
     *   没有任何人叫停，`running` 还是 true —— 这时候**必须**把状态改成错误，
     *   不然界面还显示"正在监听"，曲线冻住，用户完全不知道出了什么事。
     *
     * ## 绝不能在这里调用 [stop]
     *
     * stop() 会 join 采集线程，而当前线程**就是**采集线程 → join 自己 → 死锁。
     * 所以这里只做两件事：把状态改成错误、让返听线程退出。
     * 录音器的释放留给下一次 [stop]（那时采集线程已经死了）。
     */
    private fun handleCaptureInterruption(readError: Int) {
        val message = CaptureLifecycle.errorMessage(running, readError) ?: return
        Log.w(TAG, "采集线程意外中断：$message")
        // 先把 running 置 false：返听线程的循环条件带着它，
        // 不置的话它会拿着陈旧的音频继续播下去。
        running = false
        // 让返听线程退出（它可能正阻塞在 write() 里，
        // 但标志 + 信号能让它在下一轮循环就退出）。
        stopMonitorThread()
        // 状态：用户要看到"出事了"，而不是界面冻在"正在监听"。
        fail(message)
    }

    /**
     * 把内存里最近录到的音频写成 WAV 文件（debug 诊断用）。
     *
     * ## 为什么需要
     *
     * 要查「App 现场测的 F1 和离线算的不一样」这件事，
     * 必须拿到**App 现场录的那份原始音频** ——
     * 同一段数据，一份给 Praat、一份给 App，才能分清是
     * 「音频不一样」还是「分析不一样」。
     *
     * 导出的必须是**原始** PCM —— 分析器看的就是原始信号，
     * 两边不一致的话对照的是两回事。
     * 所以另有一个诊断专用的环（[rawRecorder]），
     * 正式版的回放缓冲存的是降噪后的信号，不拿来做对照。
     *
     * @param file 目标文件
     * @param seconds 取最近多少秒
     * @return 实际写出的秒数（0 表示没录到东西）
     */
    fun dumpRecentAudio(file: File, seconds: Int = 20): Float {
        if (!running) return 0f
        // 优先用诊断专用的**原始**环；没有它才退回回放缓冲（降噪后的）
        val src = rawRecorder ?: audioRecorder
        val bytesPerSecond = activeRate * 2
        val want = (seconds * bytesPerSecond).coerceAtMost(src.availableBytes())
        if (want <= 0) return 0f
        val data = ByteArray(want)
        val got = src.snapshotRecent(data, 0, want)
        if (got <= 0) return 0f

        file.parentFile?.mkdirs()
        file.outputStream().use { out ->
            out.write(wavHeader(activeRate, got / 2))
            out.write(data, 0, got)
        }
        return got.toFloat() / (activeRate * 2)
    }

    /**
     * 导出**分析域（11 kHz）**的音频。
     *
     * 共振峰分析跑在 11 kHz 域，所以要跟参照工具对照，
     * 得把**同一段 11 kHz 样本**给它 ——
     * 一边 48 kHz 一边 11 kHz 的话，比的是两回事。
     *
     * @param file 目标文件
     * @param seconds 取最近多少秒
     * @return 实际写出的秒数（0 表示没录到东西）
     */
    fun dumpAnalysisAudio(file: File, seconds: Int = 20): Float {
        val q = quality ?: return 0f
        val rate = q.analysisRate
        val want = seconds * rate
        val buf = FloatArray(want.coerceAtMost(q.analysisAvailable))
        // 起始位置和数据**一起**取（见 snapshotAnalysis 的说明）：
        // 分两次读的话，采集线程流过去的样本就丢了，起点会被算偏。
        val audioStart = q.snapshotAnalysis(buf)
        if (audioStart < 0L) return 0f
        val got = buf.size

        file.parentFile?.mkdirs()
        file.outputStream().use { out ->
            out.write(wavHeader(rate, got))
            val pcm = ByteArray(got * 2)
            for (i in 0 until got) {
                val v = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                pcm[i * 2] = (v.toInt() and 0xFF).toByte()
                pcm[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
            }
            out.write(pcm)
        }

        // 原始逐帧读数另存一个 CSV。
        //
        // 带**样本位置**，对照时按样本对齐 —— 不用靠墙钟时间猜滞后量。
        val pos = LongArray(RAW_FRAME_DUMP_CAPACITY)
        val f1 = FloatArray(RAW_FRAME_DUMP_CAPACITY)
        val f2 = FloatArray(RAW_FRAME_DUMP_CAPACITY)
        val f3 = FloatArray(RAW_FRAME_DUMP_CAPACITY)
        val head = IntArray(RAW_FRAME_DUMP_CAPACITY * 4)
        val n = q.copyRawFrames(pos, f1, f2, f3, head)
        if (n > 0) {
            val csv = File(file.parentFile, file.nameWithoutExtension + "-frames.csv")
            csv.writeText(buildString {
                appendLine("# rate=$rate audioStart=$audioStart count=$n")
                appendLine("# pos,f1,f2,f3   （pos = 该帧在 11 kHz 流里的起始样本位置）")
                for (k in 0 until n) {
                    val h = (0 until 4).joinToString(",") {
                        head[k * 4 + it].toString()
                    }
                    appendLine("${pos[k]},${f1[k]},${f2[k]},${f3[k]},$h")
                }
            })
        }
        return got.toFloat() / rate
    }

    /** 生成 16-bit 单声道 WAV 头。 */
    private fun wavHeader(rate: Int, frames: Int): ByteArray {
        val h = ByteArray(44)
        fun putStr(off: Int, s: String) {
            for (i in s.indices) h[off + i] = s[i].code.toByte()
        }
        fun put32(off: Int, v: Int) {
            h[off] = (v and 0xFF).toByte()
            h[off + 1] = ((v shr 8) and 0xFF).toByte()
            h[off + 2] = ((v shr 16) and 0xFF).toByte()
            h[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun put16(off: Int, v: Int) {
            h[off] = (v and 0xFF).toByte()
            h[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val byteRate = rate * 2
        putStr(0, "RIFF")
        put32(4, 36 + frames * 2)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        put32(16, 16)
        put16(20, 1)          // PCM
        put16(22, 1)          // 单声道
        put32(24, rate)
        put32(28, byteRate)
        put16(32, 2)          // 块对齐
        put16(34, 16)         // 位深
        putStr(36, "data")
        put32(40, frames * 2)
        return h
    }

    /**
     * 采样 AudioTrack 的「已呈现帧位置」。
     *
     * ## 三级降级
     *
     * 1. [AudioTimestamp]（`AudioTrack.getTimestamp(AudioTimestamp)`，since API 19）——
     *    最准：既给帧位置，也给那个位置对应的墙钟时间。
     *    注意它返回的是 **boolean**（有没有拿到时间戳），
     *    和 `AudioRecord.getTimestamp(AudioTimestamp, int)` 的 **int 状态码** 语义不同。
     * 2. `getPlaybackHeadPosition()` —— 也是已呈现帧数，
     *    但**没有**配套的墙钟时间（用采样时刻近似），而且 32 位**会回绕**。
     * 3. 都没有 → 回放时间轴退回墙钟（已知会超前，只是兜底）。
     */
    private fun sampleReplayPresentedPosition() {
        val track = player ?: return
        val ts = AudioTimestamp()
        // 单参版本（since API 19）。
        //
        // **没有**带 timebase 的重载可调 —— `AudioTrack` 只有单参版本，
        // （`AudioRecord` 才有 `getTimestamp(AudioTimestamp, int)`，since=24）。
        // 所以这里既不需要版本分支，也不需要反射。
        if (track.getTimestamp(ts)) {
            replayTimeline.onSample(ts.framePosition.toLong(), ts.nanoTime)
            return
        }
        // 退化到播放头位置（32 位，无符号，会回绕）。
        val head = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        replayTimeline.onSample(head, System.nanoTime())
    }

    /** 用 AudioTimestamp 估算输入/输出延迟。 */
    private fun updateLatency(rec: AudioRecord, rate: Int, totalRead: Long) {
        val recTs = AudioTimestamp()
        val trackTs = AudioTimestamp()
        val track = player
        if (!timestampProbe.read(rec, recTs)) return
        // 没有返听通道时（A2DP 之外的场景、或未连耳机）测不了输出延迟，
        // 但采集与分析延迟照样要测——设置面板里要能看到。
        if (track != null && !track.getTimestamp(trackTs)) return

        val now = System.nanoTime()

        // 输入：recTs.nanoTime 时刻采集到的是第 recTs.framePosition 帧
        val capturedNs = recTs.nanoTime +
            (totalRead - recTs.framePosition) * 1_000_000_000L / rate
        val inputMs = (now - capturedNs) / 1_000_000f

        // 输出：刚刚写入的最后一帧会在 playPos + queued 之后被播放
        val outputMs = if (track == null) {
            // 不返听 → 没有输出延迟
            0f
        } else {
            val written = framesWritten.get()
            val presentedNs = trackTs.nanoTime +
                (written - trackTs.framePosition) * 1_000_000_000L / rate
            // 取整后发布。启动瞬间的估计值可能是负的（AudioTimestamp 的帧位置
            // 偶尔会跑在写入位置前面），负延迟没有物理意义，一律按 0 处理。
            ((presentedNs - now) / 1_000_000f).coerceAtLeast(0f)
        }

        // 测量本身每个音频块（21 ms）做一次，但**发布**要节流。
        //
        // 延迟与丢样是诊断值：主界面只显示一个"对齐 X ms"，设置面板里的
        // 丢样计数更是要按按钮才看得到。原先按 47 Hz 发布，而这两个
        // StateFlow 是在界面顶层被 collect 的，等于让整屏每秒重组 47 次——
        // 真机实测这是 CPU 占用的大头（主线程 80%）。
        if (now - lastPublishNs >= PUBLISH_INTERVAL_NS) {
            lastPublishNs = now
            if (!holdAutoOffsetAfterReplay) {
                _autoOffsetMs.value = (outputMs - analysisLatencyMs).coerceAtLeast(0f)
            }
            _latency.value = LatencyInfo(
                inputMs = inputMs.coerceAtLeast(0f),
                outputMs = outputMs,
                totalMs = (inputMs + outputMs).coerceAtLeast(0f),
                analysisMs = analysisLatencyMs,
            )
            _droppedBytes.value = ring.droppedBytes
            publishQuality()
        }
        if (now - lastLogNs > 2_000_000_000L) {
            lastLogNs = now
            Log.d(
                TAG,
                "latency in=${inputMs.toInt()}ms out=${outputMs.toInt()}ms " +
                    "analysis=${analysisLatencyMs.toInt()}ms dropped=${ring.droppedBytes}",
            )
        }
    }

    /** 上一次发布时有没有有效信号（只用来打 CLEAR 日志）。 */
    private var wasValid = false

    /** 把质量分析的结果发布出去（节流）。 */
    /** 一段信号的均方根（诊断用）。 */
    private fun rmsOf(x: FloatArray, n: Int): Double {
        if (n <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val v = x[i].toDouble()
            sum += v * v
        }
        return Math.sqrt(sum / n)
    }

    /**
     * 回放期间发布状态。
     *
     * 回放分支走的是 `continue`，**不会**经过采集循环末尾的
     * `updateLatency()` —— 那里面才有 `publishQuality()`。
     * 不补这一下，界面上的 F1/F2/F3 读数就一直停在回放开始前的那一刻
     * （甚至因为 valid=false 显示成「—」），只有轨迹图在动
     * （轨迹走的是时间戳历史，不经过发布）。
     *
     * ## 回放期间 `autoOffsetMs` 必须是 0
     *
     * F0 曲线用 `endNs = history.latestTimeNs - offsetMs` 做视觉对齐。
     * 回放时帧的时间戳已经是「**被听到的时刻**」了，
     * 再减一次输出延迟就等于**重复补偿** —— 曲线会又超前一次。
     *
     * 而回放分支走 `continue`，从来不经过 [updateLatency]，
     * 所以 `_autoOffsetMs` 一直保持着**回放前**的旧值
     * （蓝牙下 ≈ 390 ms）——
     * 不清零的话，F0 曲线和频谱图显示的就不是同一个瞬间。
     *
     * 只发布质量状态：延迟测量对回放没有意义（麦克风的数据这时没在分析），
     * 所以延迟和丢样计数保持回放前的值。
     */
    private fun publishReplayState() {
        val now = System.nanoTime()
        if (now - lastPublishNs < PUBLISH_INTERVAL_NS) return
        lastPublishNs = now
        // 回放期间不做输出延迟补偿（理由见上面的注释）。
        _autoOffsetMs.value = 0f
        publishQuality()
    }

    private fun publishQuality() {
        val q = quality ?: return
        if (Diagnostics.enabled && q.validFrames == 0 && wasValid) {
            // 只在「从有信号变成没信号」时打一行 ——
            // 说话中间的换气也会触发，值得看见。
            Diagnostics.log("CLEAR f1=0 f2=0")
        }
        wasValid = q.validFrames > 0
        _qualityState.value = QualityState(
            formants = q.formants,
            // 「当前有没有有效读数」—— 直接看 F1。
            //
            // 原来用 `validFrames > 4`（**连续**有效帧数），
            // 判据是「连续稳定了 5 帧」。但 validFrames 在状态被清空时
            // 归零、恢复后从 1 重新数 —— 刚恢复的那几帧会被判成
            // 「没声音」。
            //
            // 真机实测：说话中间换气 130 ms 就会清空一次，
            // 于是界面反复显示「还没听到声音」，
            // 而轨迹图上明明还有曲线 —— **自相矛盾**。
            //
            // 现在：状态清空时 f1 就是 0，所以直接看 f1 > 0 就行。
            valid = q.formants.f1 > 0f,
        )
    }

    private var lastLogNs = 0L

    /** 诊断值发布间隔：8 Hz。 */
    private var lastPublishNs = 0L

    // ---------------------------------------------------------------- 返听

    private fun monitorLoop(track: AudioTrack, session: MonitorLifecycle.Session) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ByteArray(BLOCK_FRAMES * 4)

        // 通道当前是不是在播。
        //
        // **通道状态只由本线程改** —— 见 [syncMonitorThread] 的说明：
        // 别的线程在 write() 飞行中改状态会触发 AudioTrack 的 native 断言。
        var trackPlaying = false

        // 上一次应用的静音状态。TTS 朗读期间要把返听音量压到 0，
        // 避免耳机里听到 TTS 被麦克风拾取后又延迟播回来的回声。
        var appliedMuted = false

        // 回放用的降噪：录音存的是原始信号（分析要用原始信号），
        // 播放时再降噪 —— 回放听到的仍然是干净的音频，
        // 和当时实时返听里听到的一致。
        val playBuf = ByteArray(BLOCK_FRAMES * 4)
        val playFloats = FloatArray(BLOCK_FRAMES * 2)
        val gate = monitorGate

        // 退出标志：别的线程让它退出时（通道要释放了），
        // 这里要能看到 —— 它是 @Volatile，写线程立刻能读到。
        //
        // 读的是**本线程自己的**会话标志（不是引擎级的全局标志）：
        // 全局标志会被下一次开线程重置，旧线程就"复活"了。
        while (running && !session.shouldExit) {
            // 没有实时返听、也没有快照 → 暂时没事干。
            //
            // 这里**不能直接退出线程**：退出和"UI 线程要重建线程"之间有竞态——
            // UI 线程看到 isAlive 还是 true 就不重建，然后本线程退出了，
            // 结果一个线程都没有，回放静默地什么都不响。
            //
            // 改成"等着"，由 UI 线程用 [signalMonitor] 叫醒。
            if (!replay.active && !liveMonitorOn) {
                // 没东西可放 → 把通道暂停。
                //
                // 在**本线程**里暂停 —— 此刻本线程不在 write() 里，
                // 所以不会出现「状态变更撞上飞行中的 write」。
                if (trackPlaying) {
                    runCatching { track.pause() }
                    trackPlaying = false
                }
                // 等着。醒来后重新检查条件（signal 那边可能派了新活）。
                if (!monitorSignal.awaitWork(false)) return
                continue
            }

            // 要写了 → 恢复通道。
            // 暂停过的通道不 play() 的话，write() 会一直阻塞（暂停的通道不消费缓冲）。
            if (!trackPlaying) {
                appliedMuted = monitorMuted
                runCatching {
                    track.setVolume(if (appliedMuted) 0f else min(monitorGain, 1f))
                }
                runCatching { track.play() }
                trackPlaying = true
            }
            // 朗读开始/结束时音量跟着变。只在本线程改 —— 和 write() 同一个线程。
            val muted = monitorMuted
            if (muted != appliedMuted) {
                appliedMuted = muted
                runCatching {
                    track.setVolume(if (muted) 0f else min(monitorGain, 1f))
                }
            }
            val n = if (replay.active) {
                // 回放中：喂快照，不再喂实时环形缓冲——实时返听自然就停了。
                //
                // **回放流第 0 帧在通道里的位置**记在这儿 ——
                // 只有回放线程知道真正的起点：引擎准备回放的那一刻，
                // 通道里可能还压着实时返听的尾巴（那部分不属于回放流）。
                //
                // `framesWritten` 是「已经写进通道的帧数」，
                // 写之前取就是这一块第一帧的位置。
                if (replayOriginPosition.get() < 0L) {
                    replayOriginPosition.set(framesWritten.get())
                }
                val got = replay.read(buf)
                if (got == 0) {
                    // 快照播完 → 回到实时返听（扬声器模式下会在循环开头退出线程）
                    finishReplay()
                    Log.i(TAG, "REPLAY end")
                    0
                } else {
                    // 播放的那一份降噪（和实时返听用同一个门限）。
                    val frames = got / 2
                    if (gate != null && noiseReductionLevel > 0f) {
                        for (i in 0 until frames) {
                            val lo = buf[i * 2].toInt() and 0xFF
                            val hi = buf[i * 2 + 1].toInt()
                            playFloats[i] = ((hi shl 8) or lo).toShort() / 32768f
                        }
                        gate.process(playFloats, frames, playFloats)
                        for (i in 0 until frames) {
                            val v = (playFloats[i] * 32768f).toInt().coerceIn(-32768, 32767)
                            playBuf[i * 2] = (v and 0xFF).toByte()
                            playBuf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                        }
                        System.arraycopy(playBuf, 0, buf, 0, got)
                    }
                    // 人声增强 —— 和实时返听用**同一套参数**，
                    // 这样「回放里听到的」和「当时实时听到的」是同一个声音。
                    //
                    // （增强器是另一个实例：它跑在返听线程上，
                    //   而实时那个跑在采集线程上 —— 状态不能共用。
                    //   参数（强度）由 [voiceEnhanceLevel] 同步给两边。）
                    val enhancer = monitorEnhancer
                    if (enhancer != null && voiceEnhanceLevel > 0f) {
                        for (i in 0 until frames) {
                            val lo = buf[i * 2].toInt() and 0xFF
                            val hi = buf[i * 2 + 1].toInt()
                            playFloats[i] = ((hi shl 8) or lo).toShort() / 32768f
                        }
                        enhancer.process(playFloats, frames, playFloats)
                        for (i in 0 until frames) {
                            val v = (playFloats[i] * 32768f).toInt().coerceIn(-32768, 32767)
                            playBuf[i * 2] = (v and 0xFF).toByte()
                            playBuf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                        }
                        System.arraycopy(playBuf, 0, buf, 0, got)
                    }
                    got
                }
            } else {
                ring.read(buf, 0, buf.size)
            }
            if (n <= 0) {
                // 环形缓冲空了 —— **喂一段静音**，别让通道的缓冲见底。
                //
                // 见底 = 欠载（underrun）：混音器把这一段补成静音，
                // 在蓝牙上就是一个「码流空档」，耳机里听着一声咔。
                // 喂静音至少是连续的采样，输出是平滑的。
                //
                // 什么时候会空：采集线程慢了一拍（它要跑 YIN + LPC），
                // 而这时**界面上正在发生别的事** —— 比如用户点了一下格子，
                // SoundPool 起播、界面重组。采集线程被挤一下，
                // 返听通道就空一格。
                //
                // （顺便：`framesWritten` 也补上了 —— 通道照样在消耗缓冲，
                //   时间轴是在往前走的，不记它就越欠越多。）
                java.util.Arrays.fill(buf, 0, buf.size, 0.toByte())
                val sw = writeAll(track, buf, buf.size)
                if (sw < 0) return
                framesWritten.addAndGet((sw / 2).toLong())
                continue
            }
            // 通道可能已经被释放了（stop() 和本线程有竞争）：
            // WRITE_BLOCKING 卡在满缓冲上时，stop() 的 join 会超时，
            // 然后通道被 release，这时 write 会抛 IllegalStateException。
            // 捕获它、干净地退出线程，别让异常冒到线程外面。
            // 超过 100% 的部分用软件增益补（硬件音量到 1.0 就封顶了）。
            //
            // 放在这里而不是采集线程：这里写出去的才是"要出声的东西"，
            // 采集线程那条录音通路保持原样，回放才不会被放大失真。
            val g = monitorGain
            if (g > 1.001f) applyPcm16Gain(buf, n, g)

            val w = writeAll(track, buf, n)
            if (w < 0) return
            framesWritten.addAndGet((w / 2).toLong())
        }
    }

    /**
     * 把 [n] 字节**全部**写进通道，返回写进去的字节数。
     *
     * ## 为什么要循环
     *
     * `AudioTrack.write()` **可能只写进去一部分** —— 通道被 stop/flush、
     * 或者底层缓冲临时放不下，都会让它提前返回。
     *
     * 原来只写一次就完事，剩下的尾巴**直接丢了** ——
     * 输出流里凭空少一截采样，接上的地方就是一个台阶，
     * 在耳机里就是一声「咔」。
     *
     * `WRITE_BLOCKING` 大多数时候会一次写完，但「大多数时候」不够。
     *
     * @return 写进去的字节数；**-1 表示通道已经被释放**（调用方要退出线程）。
     */
    private fun writeAll(track: AudioTrack, buf: ByteArray, n: Int): Int {
        var written = 0
        while (written < n) {
            val w = try {
                track.write(buf, written, n - written, AudioTrack.WRITE_BLOCKING)
            } catch (e: IllegalStateException) {
                // 通道可能已经被释放了（stop() 和本线程有竞争）：
                // WRITE_BLOCKING 卡在满缓冲上时，stop() 的 join 会超时，
                // 然后通道被 release，这时 write 会抛 IllegalStateException。
                // 捕获它、干净地退出线程，别让异常冒到线程外面。
                Log.w(TAG, "播放通道已释放，返听线程退出：${e.message}")
                return -1
            }
            if (w <= 0) break
            written += w
        }
        return written
    }
}

/** 回放操作的结果。 */
enum class ReplayAction {
    /** 开始回放成功。 */
    STARTED,

    /** 停止回放成功。 */
    STOPPED,

    /** 没开始成（还没录到声音之类）。 */
    FAILED,
}

/**
 * 采集线程的生命周期规则。
 *
 * ## 为什么抽出来
 *
 * `AudioRecord` 是 Android 的类，单元测试里造不出来，
 * 但「什么情况算异常中断、报什么文案」「上一次线程没死能不能开新的」
 * 恰恰是最容易写错、最需要钉住的地方 ——
 * 所以抽成纯逻辑，让单元测试能直接覆盖。
 */
object CaptureLifecycle {

    /**
     * 采集循环意外中断时的错误文案。
     *
     * @param running 出错时引擎的 running 标志。
     *   false = 用户已经按了停止（[VoiceEngine.stop] 先置 false 再 join），
     *   采集线程看到 false 退出是**正常停止**，不该报错。
     *   true = 没有任何人叫停，是麦克风自己出问题了。
     * @param readError `AudioRecord.read()` 的返回值。
     * @return 面向用户的中文文案；null 表示不用管（继续循环）。
     */
    fun errorMessage(running: Boolean, readError: Int): String? {
        if (!running) return null
        return when (readError) {
            AudioRecord.ERROR_DEAD_OBJECT ->
                "麦克风被其他应用占用，已停止监听（请关闭占用麦克风的应用后重试）"
            AudioRecord.ERROR_INVALID_OPERATION ->
                "录音器已失效，已停止监听（请重新开始监听）"
            else -> null
        }
    }

    /**
     * 上一次采集线程还活着的时候，能不能开新的。
     *
     * 不能：两个线程读同一个 AudioRecord，缓冲账目会乱，
     * 而且 [VoiceEngine.stop] 只会 join 其中一个 —— 另一个会一直活着。
     */
    fun canStartCapture(previousThreadAlive: Boolean): Boolean = !previousThreadAlive

    /** 不能开新的采集线程时，给用户的中文提示。 */
    const val CAPTURE_BUSY_MESSAGE = "上一次采集线程还没退出，请先停止监听再重新开始"
}

/** 读取当前默认音频输出设备类型（蓝牙 / 有线 / 内置扬声器）。 */
object AudioOutputInfo {
    enum class Kind { WIRED, BLUETOOTH, SPEAKER, OTHER }

    data class Device(val kind: Kind, val name: String)

    fun current(audioManager: AudioManager): Device {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        // 只认**当前连着**的输出设备。
        //
        // getDevices(GET_DEVICES_OUTPUTS) 返回的是系统当前的输出设备集合：
        // 蓝牙耳机连上且接管音频时会出现，拔掉后就没了（已真机验证）。
        // 配对但没连上的耳机不会出现在这个列表里。
        // ## 名单要全，而且要跟 iOS 的口径对齐
        //
        // 之前只认 A2DP / SCO / 有线 / USB _HEADSET_ 这五种。
        // **BLE 耳机（`TYPE_BLE_HEADSET`，API 31+）和助听器
        // （`TYPE_HEARING_AID`）不在名单里** ——
        // 于是它们会一路走到 `TYPE_BUILTIN_SPEAKER` 分支，
        // 被判成「仅监测」，用户戴着头戴式耳机却听不到返听。
        //
        // iOS 那边 `OutputKind` 把 `.bluetoothLE` 算进蓝牙，
        // 所以同一个耳机在 iOS 能返听、在 Android 不能 —— 不应该。
        val headsetTypes = buildSet {
            add(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(android.media.AudioDeviceInfo.TYPE_USB_HEADSET)
            add(android.media.AudioDeviceInfo.TYPE_USB_DEVICE)
            add(android.media.AudioDeviceInfo.TYPE_LINE_ANALOG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(android.media.AudioDeviceInfo.TYPE_HEARING_AID)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }

        val preferred = devices.firstOrNull { it.type in headsetTypes }
            ?: devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: return Device(Kind.OTHER, "未知设备")

        val kind = when (preferred.type) {
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> Kind.BLUETOOTH

            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_LINE_ANALOG -> Kind.WIRED

            android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.SPEAKER

            else -> if (preferred.type in headsetTypes) Kind.BLUETOOTH else Kind.OTHER
        }
        return Device(kind, preferred.productName?.toString() ?: "未知设备")
    }
}
