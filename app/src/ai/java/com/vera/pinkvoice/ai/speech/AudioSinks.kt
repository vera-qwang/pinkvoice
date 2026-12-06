package com.vera.pinkvoice.ai.speech

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「往播放设备里灌字节」的抽象。
 *
 * 现在只有 [PcmSink] 一种：百炼下发的就是裸 PCM16，
 * **边下边播**（收到的字节直接进 AudioTrack），不用等整段下完。
 */
interface AudioSink {
    /** 准备播放（可能异步）。 */
    fun start()

    /** 写入音频数据。 */
    fun write(bytes: ByteArray, length: Int)

    /** 数据发完了。 */
    fun finish()

    /** 立刻停止并释放。 */
    fun stop()
}

private const val TAG = "PcmSink"

/**
 * PCM16 单声道播放。
 *
 * 用 AudioTrack 的 `MODE_STREAM`：write() 在缓冲满时会阻塞，
 * 天然形成背压 —— 网络慢下来时不会撑爆内存，也不会丢音频。
 *
 * 「播完了」靠 playback marker：写完所有字节后打一个标记，
 * AudioTrack 播到那个位置时回调 `onMarkerReached`。
 *
 * ## 线程安全
 *
 * 实时对话里 [write]（WebSocket 线程）和 [stop]（主线程）**必然并发**：
 * 每轮切换、用户插话、断开会话都会在网络线程还在推数据时释放播放器。
 * 如果不管，就会出现
 * `IllegalStateException: Unable to retrieve AudioTrack pointer for write()`
 * —— 往一个已经 release 的 AudioTrack 上写。
 *
 * 所以这里用两个手段：
 * 1. [released] 标志：停掉之后写入直接返回，不算错误；
 * 2. 释放前先 `stop()`（不是 `release()`）—— `stop()` 会让**阻塞中的**
 *    `write()` 立刻返回，这样网络线程不会被卡住。
 */
class PcmSink(
    private val sampleRate: Int,
    private val onCompleted: () -> Unit,
    private val onError: (String) -> Unit,
) : AudioSink {

    private val handler = Handler(Looper.getMainLooper())

    /** 播放器。读写都要经过 [lock]。 */
    @Volatile
    private var track: AudioTrack? = null

    /** 已经停掉了：之后的写入直接丢弃。 */
    @Volatile
    private var released = false

    /** 只用来保护 [track] 的读写和释放。 */
    private val lock = Any()

    /**
     * 写入和释放之间的互斥锁。
     *
     * 写音频是**阻塞**的（缓冲满时等）。如果这时候另一个线程把播放器
     * release 掉，阻塞中的 write() 会返回 ERROR_INVALID_OPERATION，
     * 正在播的那一大块（实测 16 KB ≈ 340 ms）就被整段丢掉 ——
     * 听感就是「AI 说话中间突然断了两个字」。
     *
     * 所以：写入期间持有这把锁，释放要先拿到它。
     */
    private val writeLock = Any()

    /** 播放器开播了吗（第一块数据写进去之后才播）。 */
    private var playing = false

    private var totalFrames = 0
    private var markerSet = false

    /** 已经写进播放器的帧数。 */
    @Volatile
    var writtenFrames: Int = 0
        private set

    /**
     * 正在写入吗？
     *
     * `write()` 是阻塞的（缓冲满时要等播放头腾出空间，实测 360–480 ms）。
     * 在这段时间里，数据已经**进了 AudioTrack 的缓冲**，但
     * [writtenFrames] 如果只在整个块写完才更新，外部就会误判成「空闲」。
     *
     * 那个误判的代价很实在：回合结束定时器一看「空闲」，就把播放器停了 ——
     * 正在写的那块被截断（≈400 ms ≈ 一两个音节），听感就是「中间断了」。
     */
    @Volatile
    var busy: Boolean = false
        private set

    /** 已经播出去的帧数（AudioTrack 自己报的位置）。 */
    fun playedFrames(): Int {
        val t = track ?: return writtenFrames
        return try {
            t.playbackHeadPosition
        } catch (_: Throwable) {
            writtenFrames
        }
    }

    // 诊断用（见 write 里的注释）。
    private var chunks = 0
    private var lastWriteAtMs = 0L
    private var maxGapMs = 0L
    private var slowChunks = 0
    private var gaps = 0L
    private var gapCount = 0
    private var totalGapMs = 0L
    private val finished = AtomicBoolean(false)

    override fun start() {
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (com.vera.pinkvoice.BuildConfig.DEBUG) {
            Log.i(TAG, "AudioTrack 启动：采样率=$sampleRate 最小缓冲=$minBytes")
        }
        if (minBytes <= 0) {
            onError("设备不支持 $sampleRate Hz 单声道 PCM 输出。")
            return
        }
        // 缓冲给 4 倍最小值：网络抖动时不至于立刻卡顿。
        val bufferBytes = (minBytes * 4).coerceAtLeast(8192)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            onError("无法创建音频播放器：${e.message}")
            return
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { t.release() }
            onError("无法创建音频播放器（state=${t.state}）。")
            return
        }
        if (com.vera.pinkvoice.BuildConfig.DEBUG) {
            Log.i(TAG, "AudioTrack 已创建：state=${t.state} 缓冲=$bufferBytes")
        }
        try {
            t.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(tracker: AudioTrack?) {
                        if (finished.compareAndSet(false, true)) onCompleted()
                    }

                    override fun onPeriodicNotification(tracker: AudioTrack?) = Unit
                },
            )
            // **不在这里 play()** —— 但也不等到写完才 play（见 [writeBlocking]）。
            // 在空缓冲上 play，每轮开头必然先播一段静音（数据还没到），
            // 还会白白触发一次欠载。
            //
            // 但**绝不能等到写完才 play**：没开播的 track 不消费数据，
            // 第一笔写入会把缓冲填满（15488 字节），紧接着的 `write()`
            // 就返回 0 —— 于是「填满 → 返回 0 → 中断 → 永远轮不到 play()」，
            // 整个播放器一声不吭。实测踩过这个坑。
        } catch (e: Exception) {
            onError("开始播放失败：${e.message}")
            return
        }
        synchronized(lock) {
            released = false
            track = t
        }
    }

    override fun write(bytes: ByteArray, length: Int) {
        if (length <= 0) return
        val t = track ?: return
        if (released) return
        // 写入期间持有这把锁：stop() 要等它结束才能释放播放器。
        // 不这样的话，正在阻塞的 write() 会拿到
        // ERROR_INVALID_OPERATION，**正在播的那一大块被丢掉** ——
        // 听感就是「说话中间突然断了两个字」。
        busy = true
        try {
            synchronized(writeLock) {
                if (released) return
                writeBlocking(t, bytes, length)
            }
        } finally {
            busy = false
        }
    }

    private fun writeBlocking(t: AudioTrack, bytes: ByteArray, length: Int) {
        // 诊断：音频块之间的间隔。间隔太大 = 服务端生成得慢，
        // AudioTrack 缓冲被抽干就是「说话断断续续」的原因。
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastWriteAtMs > 0) {
            val gap = now - lastWriteAtMs
            if (gap > maxGapMs) maxGapMs = gap
            if (gap > 120) slowChunks++
            gaps += gap
            gapCount++
            totalGapMs += gap
        }
        lastWriteAtMs = now
        chunks++
        if (!playing) {
            // **先开播，再写。**
            //
            // 没开播的 track 不消费数据：缓冲会被填满，紧接着的 write()
            // 返回 0，音频就整块丢了（而且再也轮不到 play()）。
            // 先开播就没这个问题 —— 代价只是开播瞬间可能有一点静音，
            // 比整段没声音好得多。
            playing = true
            runCatching { t.play() }
        }
        var offset = 0
        val callStart = android.os.SystemClock.elapsedRealtime()
        var calls = 0
        while (offset < length) {
            calls++
            val n = try {
                t.write(bytes, offset, length - offset)
            } catch (e: Exception) {
                // 停播和写入撞上了 —— 这是实时对话的常态（每轮切换都会发生），
                // 不是错误。只有「没停播却写失败」才真有问题。
                if (released) {
                    if (com.vera.pinkvoice.BuildConfig.DEBUG) {
                        Log.i(TAG, "播放已停止，丢弃剩余音频：${e.message}")
                    }
                    return
                }
                if (com.vera.pinkvoice.BuildConfig.DEBUG) {
                    Log.w(TAG, "AudioTrack 写入失败：${e.message}")
                }
                onError("播放出错：${e.message}")
                return
            }
            if (n <= 0) {
                if (com.vera.pinkvoice.BuildConfig.DEBUG) {
                    Log.w(TAG, "AudioTrack 写入返回 $n（offset=$offset length=$length）")
                }
                return
            }
            offset += n
            // 按**实际写入**的量累加，不是按整块。
            //
            // 差这一点会导致「播放头 >= 已写帧数」提前成立，
            // 外部以为播完了，其实还有数据在缓冲里。
            writtenFrames += n / 2
        }
        totalFrames += length / 2
        if (com.vera.pinkvoice.BuildConfig.DEBUG) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - callStart
            // 只在**阻塞得异常久**时才打。
            //
            // 正常情况：缓冲满时 write() 会等播放头腾出空间，阻塞几百毫秒
            // 是正常的（那不是卡住，是在等实时播放）。
            // 异常情况：写入返回 0（缓冲填满却没开播）—— 那才是真丢音频。
            if (elapsed > 1_000) {
                val head = try {
                    t.playbackHeadPosition
                } catch (_: Throwable) {
                    -1
                }
                Log.w(
                    TAG,
                    "写入 $length 字节阻塞了 ${elapsed}ms（$calls 次 write），播放头=$head",
                )
            }
        }
    }

    override fun finish() {
        val t = track ?: return
        if (released) return
        if (!markerSet && totalFrames > 0) {
            markerSet = true
            try {
                t.setNotificationMarkerPosition(totalFrames)
            } catch (_: Exception) {
                // 极短音频可能打不上标记：退化成「写完就算完」。
                if (finished.compareAndSet(false, true)) onCompleted()
            }
        } else if (totalFrames == 0 && finished.compareAndSet(false, true)) {
            onCompleted()
        }
    }

    override fun stop() {
        // 先标记：新来的写入直接跳过。
        released = true
        if (com.vera.pinkvoice.BuildConfig.DEBUG) {
            // 这一轮的播放小结。
            //
            // 注意：**不用 `AudioTrack.getUnderrunCount()`** —— 在
            // Android 12/13 + AudioTrack.Builder 这条路径上它数的是
            // AudioFlinger「取缓冲失败」的粗粒度事件，查不到 track 时直接
            // 返回 0，不可信。改用**播放头位置**自己算：
            //   写了多少帧 − 播了多少帧 = 还压在缓冲里多少
            // 播放头长时间不动 = 真的在播静音（听感上的断流）。
            val played = try {
                track?.playbackHeadPosition ?: writtenFrames
            } catch (_: Throwable) {
                writtenFrames
            }
            val avg = if (gapCount > 0) totalGapMs / gapCount else 0L
            Log.i(
                TAG,
                "本轮 $chunks 块 · 块间平均间隔 ${avg}ms（最大 ${maxGapMs}ms）· " +
                    "超 120ms 的空档 $slowChunks 次 · 已写 $writtenFrames 帧 / 已播 $played 帧",
            )
        }
        // 真正的释放放到后台线程：它要先拿到 writeLock，
        // 等正在进行的那个写入**自己写完**。
        // 直接在当前线程 release() 的话，阻塞中的 write() 会失败，
        // 正在播的那一大块音频就被截断了。
        Thread({
            val t: AudioTrack?
            synchronized(writeLock) {
                t = track
                track = null
                if (t != null) {
                    runCatching { t.stop() }
                    runCatching { t.flush() }
                    runCatching { t.release() }
                }
            }
            finished.set(true)
        }, "pcm-sink-stop").start()
    }
}
