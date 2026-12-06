package com.vera.pinkvoice.ai.speech

import com.vera.pinkvoice.ai.audio.Pcm16
import com.vera.pinkvoice.ai.realtime.QwenRealtimeClient
import com.vera.pinkvoice.audio.AnalysisTap
import com.vera.pinkvoice.audio.VoiceEngine
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 把麦克风音频喂给百炼实时会话。
 *
 * ## 采样率
 *
 * 百炼上行要 **16 kHz / 16 bit / 单声道 PCM** —— 正好是 [VoiceEngine] 分析域
 * 的格式（48 kHz 采集 → 抽取到 16 kHz）。所以不用再转一次采样率，
 * 也不用开第二路麦克风。
 *
 * ## 线程
 *
 * 分析回调跑在**采集线程**上，不能被网络阻塞。所以这里：
 * - 回调只做「转 PCM16 + 入队」；
 * - 单独一个发送线程从队列取帧、发到 WebSocket。
 *
 * ## 帧长：为什么攒到 100 ms 再发
 *
 * 采集线程每个分析块只有 ~21 ms（1024 个 48 kHz 样本抽稀到 16 kHz）。
 * 直接一块一块发，就是**每秒 47 条** WebSocket 文本帧，每条约 1 KB
 * （base64 之后）。
 *
 * 百炼官方示例是**每 100 ms 一帧**。而且服务端的下行输出节奏很可能跟
 * 上行的提交粒度绑定 —— 碎片式的输入最容易被服务端按自己的节奏重新切分，
 * 实测下行会出现固定 ~480 ms 的空档（听感上「一顿一顿」）。
 *
 * 所以这里先在**发送线程**里攒够 100 ms（1600 个 16 kHz 样本）再发，
 * 把上行降到每秒 10 条，和官方示例一致。
 */
class RealtimeAudioSender(
    private val client: QwenRealtimeClient,
) {

    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_FRAMES)
    private var tap: AnalysisTap? = null
    private var engine: VoiceEngine? = null
    private var sender: Thread? = null

    @Volatile
    private var running = false

    /** 已经发送的帧数（诊断用）。 */
    @Volatile
    var sentFrames: Int = 0
        private set

    /**
     * 丢掉的采集块数（诊断用）。
     *
     * 队列满了就丢 —— 宁可丢音频，也不能阻塞采集线程。
     * 但**必须能看见**：丢帧意味着服务端收到的是有洞的输入。
     */
    @Volatile
    var droppedFrames: Int = 0
        private set

    /**
     * 上行增益。
     *
     * AI 说话时把它调小（见 `AiConversationController`），压住「AI 的声音被
     * 麦克风收回去」这个回声 —— 不然模型会听见自己，不停打断自己，
     * 而且那段回声还会被当成用户说的话。
     */
    @Volatile
    var inputGain: Float = 1.0f

    /**
     * 开始采集并发送。
     *
     * @return null 表示成功，否则是给用户看的原因。
     */
    fun start(engine: VoiceEngine): String? {
        if (running) return "已经在发送音频了。"
        if (engine.analysisSampleRate != EXPECTED_RATE) {
            return "当前分析采样率不是 $EXPECTED_RATE Hz，无法上传语音。"
        }
        this.engine = engine
        running = true
        inputGain = 1.0f
        droppedFrames = 0
        queue.clear()
        val newTap = AnalysisTap { samples, count ->
            if (!running) return@AnalysisTap
            val pcm = Pcm16.fromFloats(samples, count, inputGain)
            if (pcm.isEmpty()) return@AnalysisTap
            // 队列满了就丢这一帧：宁可丢音频，也不能阻塞采集线程。
            if (!queue.offer(pcm)) {
                droppedFrames++
            }
        }
        tap = newTap
        engine.analysisTap = newTap
        sender = Thread({ senderLoop() }, "ai-audio-up").apply { start() }
        return null
    }

    /** 停止采集（会话还在，只是不再上传音频）。 */
    fun stop() {
        running = false
        val t = tap
        val e = engine
        if (t != null && e != null && e.analysisTap === t) {
            e.analysisTap = null
        }
        tap = null
        engine = null
        sender?.interrupt()
        sender = null
        queue.clear()
    }

    private fun senderLoop() {
        // 攒帧缓冲：凑够 100 ms 才发一条。
        val pending = ByteArray(FRAME_BYTES)
        var filled = 0
        while (running) {
            val block = try {
                queue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } ?: continue
            if (block.isEmpty()) continue
            var offset = 0
            while (offset < block.size && running) {
                val take = minOf(block.size - offset, pending.size - filled)
                System.arraycopy(block, offset, pending, filled, take)
                offset += take
                filled += take
                if (filled == pending.size) {
                    if (!sendBlock(pending)) return
                    sentFrames++
                    filled = 0
                }
            }
        }
        // 会话结束前把剩下的零头也发出去，别让最后半句丢掉。
        if (filled > 0 && running) {
            sendBlock(pending.copyOf(filled))
            sentFrames++
        }
    }

    private fun sendBlock(bytes: ByteArray): Boolean {
        return try {
            client.appendInputAudio(bytes)
            true
        } catch (e: Exception) {
            // 网络断了：这一轮就到这里，等 controller 重连。
            false
        }
    }

    private companion object {
        const val EXPECTED_RATE = 16_000

        /** 采集块队列：32 块 × 21 ms ≈ 680 ms 的缓冲。 */
        const val QUEUE_FRAMES = 32

        /** 一帧 100 ms 的 16 kHz / 16 bit PCM = 3200 字节。 */
        const val FRAME_BYTES = 3_200
    }
}
