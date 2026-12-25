package com.vera.pinkvoice.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * 钢琴参考音播放器。
 *
 * 用户在曲线上点一下左边的音名，就用这里的采样播那个音 ——
 * 听着参考音唱，是练音准最直接的办法。
 *
 * ## 为什么用 [SoundPool] 而不是 MediaPlayer
 *
 * - **延迟**：SoundPool 在加载时就把采样解码成 PCM，
 *   播的时候直接送进混音器，几十毫秒就出声。
 *   MediaPlayer 每次 `play()` 都要走一遍解码器和缓冲，首音明显慢半拍。
 * - **内存**：SoundPool 的解码结果留在内存里，
 *   57 个半音一共约 9 MB（平均 2.5 秒 × 32 kHz × 16 bit）。
 *   这是「随时点都不卡」要付的代价。
 *
 * ## 为什么是 Ogg Vorbis
 *
 * 采样包原始文件是 **Opus-in-Ogg**，而 SoundPool 内置的解码器
 * 只有 Ogg **Vorbis** / PCM / WAV / MP3 / AAC / FLAC ——
 * Opus 得走 MediaCodec（API 29+），SoundPool 用不了那条路。
 * 所以资源是转成 Ogg Vorbis 之后才进包的
 * （见 `tools/build_piano_assets.py`）。
 *
 * ## 采样从哪来
 *
 * Meta Piano 采样包（CC0 1.0 公共领域），由
 * `tools/build_piano_assets.py` 转码生成。
 *
 * ## 为什么播放时要压电平（[PLAY_GAIN]）
 *
 * 采样是**线性归一化到 −1 dBFS** 的 —— 一点余量都没有。
 * 而参考音走 `USAGE_MEDIA`（STREAM_MUSIC），这条流到耳机之前
 * 还要经过系统的一串处理：按设备分档的音量曲线，
 * 以及厂商自带的媒体音效（均衡器、响度增强 …）。
 *
 * 耳机这条路厂商音效常年开着（不少机型专门做成「插上耳机自动开 EQ」），
 * 曲线在耳机上又几乎不做衰减，
 * 一个 −1 dBFS 的采样就会被顶过 0 dBFS ——
 * **混音器一削波，听着就是「爆破音」**。
 *
 * 所以这里主动留余量（见 [PLAY_GAIN] 的注释）。
 */
class PianoPlayer private constructor(context: Context) {

    private val appContext = context.applicationContext

    private val pool: SoundPool = SoundPool.Builder()
        .setMaxStreams(MAX_STREAMS)
        .setAudioAttributes(
            AudioAttributes.Builder()
                // `USAGE_MEDIA` —— 和返听、回放走同一条音量通道
                // （STREAM_MUSIC），用户调一次音量两边一起变。
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .build()

    /** MIDI → SoundPool 句柄。 */
    private val soundIds = HashMap<Int, Int>()

    /** 已经解码完、可以播的键。 */
    private val ready = HashSet<Int>()

    /**
     * 当前正在响的 streamId。
     *
     * 参考音一次只响一个：连点格子时如果每次 `pool.play` 都叠一层，
     * 两个采样都接近满幅，混音就削波成「爆破音」。新版先 `stop`
     * 上一个 stream，再播新按的音。
     */
    private var activeStreamId = 0

    /**
     * 当前这一路的音量。
     *
     * 淡出要从**当前音量**往下压，不能按 1.0 算 ——
     * 淡入还没走完就被打断时（连点），当前音量可能只有 0.2，
     * 直接按 1.0 算的第一级就是 0.83：音量「跳」一下 = 一声咔。
     *
     * （同一时刻只有一路在响，所以一个字段就够：
     *   切音时是「先把旧音淡掉、停了，再起新音」，两段不重叠。）
     */
    private var activeGain = 0f

    /**
     * 跑包络（淡入 / 淡出）的线程。
     *
     * ## 为什么不挂主线程
     *
     * 以前用 `Handler(Looper.getMainLooper())`。但**包络是音频的事**，
     * 它的时序不能看界面忙不忙：主线程一卡（重组、滑动曲线、AI 在算），
     * 那些 5 ms 一级的音量台阶就往后拖 ——
     * 拖过采样真正结束的那一刻，音量还没归零，轨道就停了，
     * **输出留了个台阶 = 一声「啪」**。
     *
     * 换成一条自己的线程：包络的时序只取决于采样还剩多少，
     * 和界面忙不忙无关。
     */
    private val fadeThread = HandlerThread("piano-envelope").apply { start() }

    /** 连续点时用来串行化「先淡出旧音、再开新音」。 */
    private val handler = Handler(fadeThread.looper)
    private var playGeneration = 0

    /** 正在解码：句柄 → MIDI。 */
    private val decoding = HashMap<Int, Int>()

    /** 解码完要补播的键（点的时候还没加载好）。 */
    private val pendingPlay = HashSet<Int>()

    /** 记账用的锁。SoundPool 自己是线程安全的，这张表不是。 */
    private val lock = Any()

    init {
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            onLoaded(sampleId, status)
        }
        preloadAll()
    }

    /**
     * 预加载全部键。
     *
     * ## 为什么不等到点了再加载
     *
     * `SoundPool.load()` 是**异步**的：它返回句柄，但要等解码完才能播。
     * 第一次点某个键时才开始加载的话，那个音会晚几十毫秒才响 ——
     * 听起来像「按下去没反应，过一下才有声音」。
     *
     * 所以启动时就把 57 个半音都挂上解码队列。
     * `load()` 立刻返回，解码在后台线程做，不挡 UI。
     */
    private fun preloadAll() {
        for (midi in PianoNotes.availableMidi()) {
            requestLoad(midi)
        }
    }

    /**
     * 加载一个键（已经加载过就什么都不做）。
     *
     * @return SoundPool 句柄；加载不了返回 0。
     */
    private fun requestLoad(midi: Int): Int {
        synchronized(lock) {
            soundIds[midi]?.let { return it }
        }
        val key = PianoNotes.assetKey(midi)
        val rawId = PianoRaws.rawId(key) ?: run {
            Log.w(TAG, "没有这个键的采样：$key")
            return 0
        }
        val sampleId = pool.load(appContext, rawId, 1)
        if (sampleId == 0) {
            Log.w(TAG, "加载失败：$key")
            return 0
        }
        synchronized(lock) {
            soundIds[midi] = sampleId
            decoding[sampleId] = midi
        }
        return sampleId
    }

    /** 解码完成（成功或失败）。 */
    private fun onLoaded(sampleId: Int, status: Int) {
        val midi: Int
        val shouldPlay: Boolean
        synchronized(lock) {
            midi = decoding.remove(sampleId) ?: return
            if (status == 0) {
                ready.add(midi)
            } else {
                Log.w(TAG, "解码失败：MIDI $midi（status=$status）")
                soundIds.remove(midi)
            }
            shouldPlay = pendingPlay.remove(midi)
        }
        if (shouldPlay && status == 0) {
            playNow(midi, PianoRaws.durationMs(PianoNotes.assetKey(midi)) ?: 0)
        }
    }

    /**
     * 播一个键。
     *
     * @param midi 要播的键（MIDI 号）。
     * @return 这个音的时长（毫秒）；没有采样时返回 0。
     *   调用方用它来决定「什么时候恢复音高分析」。
     */
    fun play(midi: Int): Int {
        if (!PianoNotes.isAvailable(midi)) return 0
        val key = PianoNotes.assetKey(midi)
        val durationMs = PianoRaws.durationMs(key) ?: return 0

        val sampleId = requestLoad(midi)
        if (sampleId == 0) return 0

        val readyNow = synchronized(lock) { ready.contains(midi) }
        if (readyNow) {
            playNow(midi, durationMs)
        } else {
            // 还没解码完：记下来，解码完成时补播。
            synchronized(lock) { pendingPlay.add(midi) }
        }
        return durationMs
    }

    /** 真的播出去（前提：已经解码完）。 */
    private fun playNow(midi: Int, durationMs: Int) {
        val sampleId = synchronized(lock) { soundIds[midi] } ?: return
        val generation: Int
        val previous: Int
        synchronized(lock) {
            playGeneration += 1
            generation = playGeneration
            previous = activeStreamId
            if (previous == 0) {
                activeStreamId = startStream(sampleId, generation, durationMs)
                return
            }
        }

        // SoundPool 没有内置淡出。直接 stop 一个正响的音会把波形截成
        // 一个台阶 —— 那就是连点时听到的「爆破音」。用 6 步 × 5 ms
        // 把上一路音量压到 0，再停掉、开新音；这 32 ms 的间隔已经
        // 比人耳能分辨的点击延迟短得多。
        //
        // **从当前音量往下压**，不能按 1.0 算 ——
        // 淡入还没走完就被打断时（连点），当前音量可能只有 0.2，
        // 直接按 1.0 算的第一级就是 0.83：音量「跳」一下 = 一声咔。
        val from = synchronized(lock) { activeGain }
        val steps = 6
        val stepMs = 5L
        for (step in 1..steps) {
            handler.postDelayed({
                synchronized(lock) {
                    if (playGeneration == generation) {
                        val v = from * (steps - step) / steps.toFloat()
                        activeGain = v
                        pool.setVolume(previous, v, v)
                    }
                }
            }, step * stepMs)
        }
        handler.postDelayed({
            synchronized(lock) {
                if (playGeneration == generation) {
                    pool.stop(previous)
                    activeStreamId = startStream(sampleId, generation, durationMs)
                }
            }
        }, steps * stepMs + 2)
    }

    /**
     * 起播一路：开头淡入，**结尾淡出**。
     *
     * ## 为什么从 0 起（淡入）
     *
     * 采样文件里虽然有 5 ms 的淡入，但那是**离线**做的 ——
     * 解码器（Vorbis 有预跳过）吐出来的第一个样点未必正好是 0，
     * 满电平起播就是一声「咔」。
     *
     * 播放侧再淡一次，等于不管解码器怎么歪，起音都是斜坡上去的。
     *
     * ## 为什么要在结尾淡出（关键）
     *
     * 用户反馈的是「**音结束那一下「啪」**」，而且**只有蓝牙耳机会**。
     *
     * 原因在蓝牙这一侧：A2DP 流一停，耳机的模拟输出级（codec / DAC）
     * 会被断电 —— 放电的那一下就是「啪」。这跟采样本身无关，
     * 是耳机硬件的行为。
     *
     * 应用能控制的是**别让输出在流结束时还留着一个台阶**：
     * 采样播完，`SoundPool` 的静态轨道直接停掉，
     * 最后一个样点到零之间是个**不连续**（重采样器的尾巴也不干净）。
     * 在蓝牙上，这个台阶跟耳机的断电叠在一起，听着格外响。
     *
     * 所以在采样**结束之前**就把音量压到 0 ——
     * 输出是平滑地落到零的，轨道再怎么停都不会有台阶。
     *
     * ## 淡入和淡出治的是两个不同的咔
     *
     * 淡出治「切音时上一个音被腰斩」，
     * 淡入治「新音起播的那一下」—— 两个都要治。
     *
     * @param generation 本次播放的代号；中途来了新的点击就作废。
     * @param durationMs 这个音的总时长（含容器余量），用来算淡出的起点。
     * @return 新一路的 streamId（0 = 没起来）。
     */
    private fun startStream(sampleId: Int, generation: Int, durationMs: Int): Int {
        // 起播就是 0 音量 —— 下面再爬上去。
        val streamId = pool.play(sampleId, 0f, 0f, 1, 0, 1f)
        if (streamId == 0) return 0
        for (step in 1..FADE_IN_STEPS) {
            handler.postDelayed({
                synchronized(lock) {
                    if (playGeneration == generation && activeStreamId == streamId) {
                        val v = PLAY_GAIN * step / FADE_IN_STEPS.toFloat()
                        activeGain = v
                        pool.setVolume(streamId, v, v)
                    }
                }
            }, step * FADE_IN_STEP_MS)
        }

        // 结尾淡出：在采样结束前把音量压到 0。
        //
        // `durationMs` 里含 100 ms 的容器余量（Ogg 的预跳过 / 解码延迟），
        // 采样本身比它短那么多 —— 淡出要卡在**采样真正结束**之前。
        val fadeOutStart = (durationMs - CONTAINER_MARGIN_MS - TAIL_FADE_MS)
            .coerceAtLeast(FADE_IN_MS.toLong())
        for (step in 1..TAIL_FADE_STEPS) {
            handler.postDelayed({
                synchronized(lock) {
                    if (playGeneration == generation && activeStreamId == streamId) {
                        val v =
                            PLAY_GAIN * (TAIL_FADE_STEPS - step) / TAIL_FADE_STEPS.toFloat()
                        activeGain = v
                        pool.setVolume(streamId, v, v)
                    }
                }
            }, fadeOutStart + step * TAIL_FADE_STEP_MS)
        }
        return streamId
    }

    /** 释放（进程结束时；正常情况下不用调）。 */
    fun release() {
        pool.release()
        // 包络线程也得收掉 —— 它只是等延时，跑完最后一个台阶就没事了。
        fadeThread.quitSafely()
    }

    companion object {
        private const val TAG = "PianoPlayer"

        /**
         * 同时能播几个音。
         *
         * 参考音是单音的：后一个把前一个停掉，正常用 1 路就够。
         * （之前是 4 路，连点会叠在一起削波成爆破音。）
         *
         * 这里留 **2 路**当保险：`SoundPool.play()` 在池子满了的时候
         * 会**直接抢掉最老的一路**（硬切，没有淡出）。
         * 淡出上一个音的那 30 ms 里如果又来了一次点击，
         * 1 路就可能被抢 —— 腰斩的淡出又是一声「咔」。
         * 多一路放着，就永远抢不到正在淡出的那一路。
         */
        internal const val MAX_STREAMS = 2

        /**
         * 参考音的播放电平。
         *
         * ## 为什么不直接用 1.0
         *
         * 采样峰值是 −1 dBFS（`tools/build_piano_assets.py` 归一化的），
         * 也就是**一点余量都没有**。而这条流（STREAM_MUSIC）到耳机
         * 还要过系统音量曲线 + 厂商媒体音效（均衡器 / 响度增强）。
         * 耳机上厂商音效常年开着，曲线在耳机上也几乎不衰减，
         * 满电平的采样一进这条链就被顶过 0 dBFS —— 削波，听着就是爆破音。
         *
         * 这里压 **6 dB**：采样峰值变成 −7 dBFS，
         * 系统再给 +6 dB（均衡器常见的提升量）也还在线性范围内。
         *
         * ## 代价
         *
         * 参考音比用户的嗓音小一点。它是「参照」不是「伴奏」——
         * 唱的时候主角是自己的声音，参照音小一点反而合适。
         *
         * ## 想调
         *
         * 觉得太小声就往 1.0 调（每 +1 dB 少一点余量），
         * 还是爆就往下调。真要根治得换一套留了余量的采样
         * （`tools/build_piano_assets.py` 里的 `PEAK_DBFS`），
         * 但那会同时把 iOS 的参考音也变小。
         */
        internal const val PLAY_GAIN = 0.5f

        /** 起音淡入：几级台阶。 */
        internal const val FADE_IN_STEPS = 4

        /** 起音淡入：每级多少毫秒（总时长 = 台阶数 × 这个）。 */
        private const val FADE_IN_STEP_MS = 5L

        /** 起音淡入的总时长（毫秒）。 */
        internal const val FADE_IN_MS = FADE_IN_STEPS * FADE_IN_STEP_MS

        /**
         * 容器余量（毫秒）。
         *
         * `PianoRaws.durationMs` 给的是「采样时长 + 100 ms」——
         * 那 100 ms 是留给容器自己的（Ogg 的预跳过 / 解码延迟），
         * 采样本身比它短。淡出要卡在**采样真正结束**之前，
         * 所以算起点时要把这 100 ms 减掉。
         */
        internal const val CONTAINER_MARGIN_MS = 100L

        /** 结尾淡出：总时长（毫秒）。 */
        internal const val TAIL_FADE_MS = 150L

        /** 结尾淡出：几级台阶。 */
        internal const val TAIL_FADE_STEPS = 10

        /** 结尾淡出：每级多少毫秒（总时长 = 台阶数 × 这个）。 */
        private const val TAIL_FADE_STEP_MS = 15L

        @Volatile
        private var instance: PianoPlayer? = null

        /**
         * 全局一份。
         *
         * ## 为什么不跟着界面走
         *
         * 采样解码完要占约 9 MB 内存。
         * 跟着界面创建/销毁的话，切一次页（Android 的 F0 ↔ F1/F2）
         * 就得重新解码一遍 —— 用户切回来再点音名，又得等几十毫秒。
         *
         * 进程内一直留着，代价就是那约 9 MB。
         */
        fun shared(context: Context): PianoPlayer =
            instance ?: synchronized(this) {
                instance ?: PianoPlayer(context).also { instance = it }
            }
    }
}
