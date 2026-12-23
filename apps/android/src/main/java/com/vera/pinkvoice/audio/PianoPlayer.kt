package com.vera.pinkvoice.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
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
 *   29 个键一共约 7 MB（每个 4 秒 × 32 kHz × 16 bit）。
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
     * 所以启动时就把 29 个键都挂上解码队列。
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
            playNow(midi)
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
            playNow(midi)
        } else {
            // 还没解码完：记下来，解码完成时补播。
            synchronized(lock) { pendingPlay.add(midi) }
        }
        return durationMs
    }

    /** 真的播出去（前提：已经解码完）。 */
    private fun playNow(midi: Int) {
        val sampleId = synchronized(lock) { soundIds[midi] } ?: return
        pool.play(sampleId, 1f, 1f, 1, 0, 1f)
    }

    /** 释放（进程结束时；正常情况下不用调）。 */
    fun release() {
        pool.release()
    }

    companion object {
        private const val TAG = "PianoPlayer"

        /**
         * 同时能播几个音。
         *
         * 4 个足够：用户连点四下就该都听见，而不是互相打断。
         */
        private const val MAX_STREAMS = 4

        @Volatile
        private var instance: PianoPlayer? = null

        /**
         * 全局一份。
         *
         * ## 为什么不跟着界面走
         *
         * 采样解码完要占 7 MB 内存。
         * 跟着界面创建/销毁的话，切一次页（Android 的 F0 ↔ F1/F2）
         * 就得重新解码一遍 —— 用户切回来再点音名，又得等几十毫秒。
         *
         * 进程内一直留着，代价就是那 7 MB。
         */
        fun shared(context: Context): PianoPlayer =
            instance ?: synchronized(this) {
                instance ?: PianoPlayer(context).also { instance = it }
            }
    }
}
