package com.vera.pinkvoice.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log

/**
 * 媒体流保活：一条只写静音的 [AudioTrack]。
 *
 * ## 为什么需要它
 *
 * 用户实测：**没在监听**时弹参考音，**琴声一停就「啪」**；
 * 监听的时候不会。
 *
 * 原因在蓝牙这一侧：参考音是当时**唯一**在播的东西，它一停，
 * 媒体流就断了 —— 耳机的模拟输出级（codec / DAC）随之断电，
 * 放电那一下就是「啪」。监听时返听一直在播，流不会断，所以听不到。
 *
 * 所以：用过参考音之后，让媒体流一直保持活跃，
 * 直到 App 离开前台。
 *
 * ## 为什么是静音，而不是把返听打开
 *
 * 没在监听就是没在监听 —— 不能为了保活偷偷打开麦克风返听。
 * 这条通道只写零，不碰麦克风，扬声器那边也不会有回授。
 *
 * ## 代价
 *
 * 蓝牙 A2DP 连接会一直占着电（App 在前台、且用过参考音时）。
 * 这是为耳朵里那一声「啪」付的账。
 */
class MediaStreamKeepAlive {

    private val lock = Any()

    /** 正在播静音的通道。 */
    private var track: AudioTrack? = null

    /** 写静音的线程。 */
    private var thread: Thread? = null

    /** 起一条保活通道（已经有了就什么都不做）。 */
    fun start() {
        synchronized(lock) {
            if (track != null) return

            val t = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            // 和参考音同一条流：用户调一次媒体音量，两边一起变。
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(BUFFER_BYTES)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "保活通道创建失败：${e.message}")
                return
            }
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "保活通道没初始化成功（state=${t.state}）")
                runCatching { t.release() }
                return
            }
            runCatching { t.play() }

            track = t
            thread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val silence = ByteArray(BLOCK_BYTES)
                var blocks = 0L
                while (!Thread.currentThread().isInterrupted) {
                    val w = try {
                        t.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
                    } catch (e: IllegalStateException) {
                        // 通道被释放了 —— 正常退出。
                        break
                    }
                    if (w <= 0) break
                    blocks++
                    // 每 50 块（约 1 秒）报一次状态 —— 诊断用：
                    // state 不是 PLAYING 说明通道没在播（媒体流会断）；
                    // underrunCount > 0 说明喂得不够快。
                    if (blocks % 50 == 0L) {
                        Log.i(
                            TAG,
                            "alive state=${t.state} underruns=${t.underrunCount} " +
                                "blocks=$blocks",
                        )
                    }
                }
                Log.i(TAG, "alive 线程退出，blocks=$blocks")
            }, "media-keep-alive").also { it.start() }
            Log.i(TAG, "保活通道已开：state=${t.state}")
        }
    }

    /**
     * 收掉保活通道。
     *
     * ## 顺序很重要
     *
     * 通道正在被写的时候释放它 → native 断言（这个坑本仓库踩过）。
     * 所以先让线程退出、**确认它真的死了**才释放。
     * 万一它没死（卡在 write() 里），宁可**泄漏**一个通道 ——
     * 泄漏一个通道比崩掉好得多。
     */
    fun stop() {
        val t: AudioTrack?
        val th: Thread?
        synchronized(lock) {
            t = track
            th = thread
            track = null
            thread = null
        }
        th?.interrupt()
        // 线程一直在写，缓冲永远有空位，write() 几十毫秒就返回一次，
        // 中断标志下一轮就被看见 —— 所以这里等得到。
        runCatching { th?.join(500) }
        if (th != null && th.isAlive) {
            Log.w(TAG, "保活线程还没退出，通道先留着（宁可泄漏也别崩）")
            return
        }
        Log.i(TAG, "收掉保活通道")
        runCatching { t?.stop() }
        runCatching { t?.release() }
    }

    companion object {
        private const val TAG = "MediaKeepAlive"

        /** 采样率：跟系统混音器对齐最省事。 */
        private const val RATE = 48000

        /** 一次写多少字节（20 ms）。 */
        private const val BLOCK_BYTES = RATE / 50 * 2

        /** 缓冲大小。 */
        private const val BUFFER_BYTES = BLOCK_BYTES * 8
    }
}
