package com.vera.pinkvoice.ai.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 播放百炼下发的 AI 语音（24 kHz PCM16 单声道）。
 *
 * 和 [PcmSink] 一样是流式的：收到一块就播，不用等整段下完。
 *
 * ## 为什么要一个队列 + 专门的播放线程
 *
 * **WebSocket 的接收线程不能被播放阻塞。**
 *
 * `AudioTrack.write()` 是阻塞的（缓冲满时等，实测能等 300 ms 以上）。
 * 如果直接在接收线程里写，接收线程就被卡住了 ——
 * 后面 arriving 的音频消息只能排队等着，于是**每两块之间出现 ~480 ms
 * 的空档**，听起来就是「AI 说话一顿一顿的」。
 *
 * 所以：接收线程只负责「把音频块塞进队列」，播放由独立的线程做。
 * 队列还能吸收服务端的突发（比如它一口气生成 1 秒的音频）。
 */
class RealtimeAudioPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var sink: PcmSink? = null
    private var focusRequest: AudioFocusRequest? = null
    private var started = false

    /** 待播放的音频块。满了说明播放跟不上 —— 丢最老的。 */
    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_BLOCKS)

    /** 播放线程是否在跑。 */
    private val playing = AtomicBoolean(false)

    @Volatile
    private var playerThread: Thread? = null

    /** 播放出错时的回调（由 controller 设置，用来在界面上提示）。 */
    var onError: ((String) -> Unit)? = null

    /** 累计丢弃的音频块数（诊断用：> 0 说明播放跟不上）。 */
    @Volatile
    var droppedBlocks: Int = 0
        private set

    /** 队列最高水位（诊断用）。 */
    @Volatile
    var maxQueueDepth: Int = 0
        private set


    /** 开始播放（如果已经在播就继续用同一个 sink）。 */
    fun start() {
        if (started) return
        started = true
        requestFocus()
        val s = PcmSink(
            sampleRate = SAMPLE_RATE,
            onCompleted = { },
            onError = { message ->
                // 播放失败必须看得见 —— 之前这里是空的，
                // 结果「服务端发了音频但手机没声音」完全查不出来。
                if (com.vera.pinkvoice.BuildConfig.DEBUG) Log.w(TAG, "播放失败：$message")
                onError?.invoke(message)
            },
        )
        // 先建好再挂上去：WebSocket 线程可能立刻就来写数据了。
        s.start()
        sink = s
        queue.clear()
        droppedBlocks = 0
        playing.set(true)
        playerThread = Thread({ playLoop(s) }, "ai-audio-player").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * 写入一块 AI 语音。
     *
     * 只做入队 —— **不阻塞调用方**（调用方是 WebSocket 的接收线程）。
     */
    fun write(bytes: ByteArray, length: Int) {
        if (!started || length <= 0) return
        val copy = bytes.copyOf(length)
        val depth = queue.size + 1
        if (depth > maxQueueDepth) maxQueueDepth = depth
        if (!queue.offer(copy)) {
            // 队列满了：丢掉最老的一块，让最新的先播
            // （旧音频已经过期了，播出来反而更滞后）。
            queue.poll()
            queue.offer(copy)
            droppedBlocks++
        }
    }

    /**
     * 这一轮 AI 说完（或被打断）：停掉播放。
     *
     * **不放弃音频焦点** —— 焦点是整个会话持有一次（见 [requestFocus]）。
     * 每轮都 abandon/request 的话，中间那个空档里别的 App 就能出声，
     * 混进 AI 的话里。
     */
    fun stopAudio() {
        if (com.vera.pinkvoice.BuildConfig.DEBUG) {
            Log.i(TAG, "stopAudio 被调用 · 丢块 $droppedBlocks · 队列峰值 $maxQueueDepth")
        }
        started = false
        playing.set(false)
        playerThread?.interrupt()
        playerThread = null
        queue.clear()
        val s = sink
        sink = null
        s?.stop()
    }

    /** 彻底释放（会话结束）：停播 + 放弃音频焦点。 */
    fun release() {
        stopAudio()
        abandonFocus()
    }

    /**
     * 音频是不是真的播完了。
     *
     * 「服务端不再下发音频」≠「播完了」—— 队列里可能还压着几块，
     * AudioTrack 的缓冲里也可能还有没播的。
     *
     * 回合结束必须看这个：否则会在音频还没播完时就把这一轮收掉，
     * 本地 VAD 随之把播放器停掉、队列清空 → **句子说到一半被截断**。
     */
    fun isIdle(): Boolean {
        if (!started) return true
        if (queue.isNotEmpty()) return false
        val s = sink ?: return true
        // **正在写入也算不空闲。**
        //
        // `write()` 是阻塞的（缓冲满时等播放头腾出空间，实测 360–480 ms）。
        // 这段时间里数据已经在 AudioTrack 的缓冲里了，但还没「写完」——
        // 如果只看「队列空 + 播放头追上了已写帧数」，会在这一刻误判成空闲，
        // 于是回合结束定时器把播放器停掉，正在写的那块被截断
        // （≈400 ms ≈ 一两个音节），听感就是「说话中间突然断了」。
        if (s.busy) return false
        return s.playedFrames() >= s.writtenFrames
    }

    /** 彻底释放。 */
    /** 播放线程：取块 → 写 AudioTrack。 */
    private fun playLoop(s: PcmSink) {
        while (playing.get()) {
            val block = try {
                queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } ?: continue
            try {
                s.write(block, block.size)
            } catch (e: Exception) {
                if (com.vera.pinkvoice.BuildConfig.DEBUG) {
                    Log.w(TAG, "播放线程出错：${e.message}")
                }
                return
            }
        }
    }

    private fun requestFocus() {
        // 焦点整个会话只申请一次（stopAudio 不放弃它）。
        if (focusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        // GAIN_TRANSIENT（不是 MAY_DUCK）：MAY_DUCK 的语义是「临时插一句」，
        // 用来放一整轮对话的语音不合适。
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                // **瞬时**丢焦点（导航播报、来电提示音）不切播放 ——
                // 切了就会把 AI 的话从中间砍断。只有永久丢失才停。
                if (change == AudioManager.AUDIOFOCUS_LOSS) {
                    handler.post { stopAudio() }
                } else if (com.vera.pinkvoice.BuildConfig.DEBUG) {
                    Log.i(TAG, "音频焦点变化：$change（不打断播放）")
                }
            }
            .build()
        focusRequest = request
        runCatching { audioManager.requestAudioFocus(request) }
    }

    private fun abandonFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    private companion object {
        const val TAG = "RealtimeAudio"

        /** 百炼下行音频的采样率（官方文档：24 kHz / 16 bit / 单声道）。 */
        const val SAMPLE_RATE = 24_000

        /** 队列长度：约 10 秒音频，足够吸收服务端的突发。 */
        const val QUEUE_BLOCKS = 48
    }
}
