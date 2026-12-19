package com.vera.pinkvoice.audio

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * **采集配置对照实验**（诊断用，AI 版专属）。
 *
 * ## 要回答的问题
 *
 * 「Android 能不能像 iOS 那样走系统的语音处理，从而不要自己做降噪和人声增强？」
 *
 * ## 为什么用「手机自己播、麦克风录」
 *
 * 直接对着手机说话有个致命问题：**三段录到的不是同一个声音**，
 * 换个字、元音变了，共振峰当然不一样，比出来的差异说明不了任何事。
 *
 * 所以改成受控声源：手机**扬声器循环播放**仓库里那段真人元音（`e.wav`），
 * 同时麦克风把它录下来。三次的声源、距离、角度全都一样，
 * 唯一的差别就是**采集配置** ——
 * 差出来的就是系统处理造成的影响。
 *
 * 参照物就是 `e.wav` 本身（Praat 直接量它）。
 *
 * ## 三种配置
 *
 * | | 采集源 | 系统降噪 | 说明 |
 * |---|---|---|---|
 * | **A** | `VOICE_RECOGNITION` | 关 | **Android 现状**（基线） |
 * | **E** | `VOICE_RECOGNITION` | 开 | 只加系统降噪，不换采集源 |
 * | **D** | `VOICE_COMMUNICATION` | 开 | **iOS 式**（`.voiceChat` 的对应物） |
 *
 * ## 一个进程只能录一次
 *
 * 实测：同一个进程里开第二个 `AudioRecord`，录回来是**全零**。
 * 所以每种配置必须**单独跑一次进程**（外面会 force-stop 再重启）。
 *
 * ## 怎么用
 *
 * ```
 * adb shell am start -n com.vera.pinkvoice.ai/com.vera.pinkvoice.audio.ProbeActivity --es cfg A
 * adb logcat -s CaptureProbe
 * ```
 */
class ProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = intent.getStringExtra("cfg") ?: "A"
        Log.i(TAG, "=== 采集对照实验：配置 $cfg ===")
        Thread({
            try {
                run(cfg)
            } catch (e: Throwable) {
                Log.e(TAG, "实验失败", e)
            }
        }, "capture-probe").start()
        finish()
    }

    private fun run(cfg: String) {
        val source: Int
        val ns: Boolean
        // 播放音量（1.0 = 满）。真实人声比扬声器外放轻得多，
        // 系统降噪在安静信号上会「更用力」—— 所以要测低电平的情形。
        val vol: Double
        // 声源要不要放（测环境底噪时不放）。
        val play: Boolean
        when (cfg) {
            "A" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = false; vol = 1.0; play = true }
            "E" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = true; vol = 1.0; play = true }
            "D" -> { source = MediaRecorder.AudioSource.VOICE_COMMUNICATION; ns = true; vol = 1.0; play = true }
            "C" -> { source = MediaRecorder.AudioSource.CAMCORDER; ns = true; vol = 1.0; play = true }
            "F" -> { source = MediaRecorder.AudioSource.DEFAULT; ns = true; vol = 1.0; play = true }
            // 低电平（像真人说话那么轻）
            "P" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = false; vol = 0.12; play = true }
            "Q" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = true; vol = 0.12; play = true }
            // 只录环境底噪（不放声源）
            "N" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = false; vol = 0.0; play = false }
            "O" -> { source = MediaRecorder.AudioSource.VOICE_RECOGNITION; ns = true; vol = 0.0; play = false }
            else -> {
                Log.e(TAG, "未知配置 $cfg")
                return
            }
        }

        var player: AudioTrack? = null
        if (play) {
            val wav = loadWav("probe_vowel.wav")
            Log.i(TAG, "声源：${wav.size / 2} 样本 @${RATE}Hz，音量 ${(vol * 100).toInt()}%")
            player = startPlayback(wav, vol)
            Thread.sleep(700)
        } else {
            Log.i(TAG, "不放声源 —— 只录环境底噪")
        }

        val pcm = capture(source, ns)
        runCatching { player?.stop() }
        runCatching { player?.release() }

        saveWav("probe_$cfg.wav", pcm)

        var sum = 0.0
        for (x in pcm) sum += x * x
        val rms = kotlin.math.sqrt(sum / pcm.size.coerceAtLeast(1))
        var peak = 0f
        for (x in pcm) {
            val a = kotlin.math.abs(x)
            if (a > peak) peak = a
        }
        var nz = 0
        for (x in pcm) if (x != 0f) nz++
        Log.i(
            TAG,
            "$cfg 结果：峰值=${peak}  RMS=${if (rms > 0) 20 * kotlin.math.ln(rms) / kotlin.math.ln(10.0) else -120.0} dB  " +
                "非零=${nz}/${pcm.size}",
        )
        Log.i(TAG, "=== $cfg 结束 ===")
    }

    // ------------------------------------------------------------ 采集

    private fun capture(source: Int, useNs: Boolean): FloatArray {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // **明确用普通模式**：切到 MODE_IN_COMMUNICATION 会把声音路由到听筒，
        // 扬声器就放不出声源了。
        am.mode = AudioManager.MODE_NORMAL

        val minRec = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minRec * 2, CHUNK * 8)
        val rec = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .build()

        val sessionId = rec.audioSessionId
        val agc = runCatching { AutomaticGainControl.create(sessionId) }.getOrNull()
        val nsf = runCatching { NoiseSuppressor.create(sessionId) }.getOrNull()
        runCatching { agc?.setEnabled(false) }
        runCatching { nsf?.setEnabled(useNs) }
        Log.i(
            TAG,
            "source=$source NS=$useNs  可用: AGC=${AutomaticGainControl.isAvailable()} " +
                "NS=${NoiseSuppressor.isAvailable()}  创建: agc=${agc != null} ns=${nsf != null}",
        )

        rec.startRecording()
        val total = RATE * SECONDS
        val out = FloatArray(total)
        val raw = ShortArray(CHUNK)
        var got = 0
        while (got < total) {
            val n = rec.read(raw, 0, minOf(CHUNK, total - got))
            if (n <= 0) break
            for (i in 0 until n) out[got + i] = raw[i] / 32768f
            got += n
        }
        rec.stop()
        rec.release()
        runCatching { agc?.release() }
        runCatching { nsf?.release() }
        Log.i(TAG, "录到 $got / $total 个样本")
        return if (got == total) out else out.copyOf(got)
    }

    // ------------------------------------------------------------ 播放

    /** 循环播放 WAV（当声源）。 */
    private fun startPlayback(wav: FloatArray, volume: Double): AudioTrack {
        val pcm = ShortArray(wav.size) { (wav[it] * 32767f).toInt().toShort() }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.setLoopPoints(0, pcm.size, -1)
        track.setVolume(volume.toFloat())
        track.play()
        Log.i(TAG, "声源开始播放（循环）")
        return track
    }

    // ------------------------------------------------------------ 存文件

    private fun saveWav(name: String, pcm: FloatArray) {
        try {
            val file = File(filesDir, name)
            FileOutputStream(file).use { out ->
                val dataLen = pcm.size * 2
                out.write("RIFF".toByteArray())
                out.write(intLe(36 + dataLen))
                out.write("WAVEfmt ".toByteArray())
                out.write(intLe(16))
                out.write(shortLe(1))
                out.write(shortLe(1))
                out.write(intLe(RATE))
                out.write(intLe(RATE * 2))
                out.write(shortLe(2))
                out.write(shortLe(16))
                out.write("data".toByteArray())
                out.write(intLe(dataLen))
                for (x in pcm) {
                    val s = (x.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    out.write(byteArrayOf((s.toInt() and 0xFF).toByte(), ((s.toInt() shr 8) and 0xFF).toByte()))
                }
            }
            Log.i(TAG, "已存 ${file.absolutePath}（${file.length()} 字节）")
        } catch (e: Throwable) {
            Log.e(TAG, "存 $name 失败", e)
        }
    }

    private fun intLe(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

    private fun shortLe(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    /** 读 WAV（48 kHz / 单声道 / 16 bit PCM）。 */
    private fun loadWav(name: String): FloatArray {
        val bytes = assets.open(name).use { it.readBytes() }
        var pos = 12
        var dataOffset = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readIntLe(bytes, pos + 4)
            if (id == "data") {
                dataOffset = pos + 8
                dataLen = size
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(dataOffset >= 0) { "WAV 里没有 data 块" }
        val out = FloatArray(dataLen / 2)
        for (i in out.indices) {
            val lo = bytes[dataOffset + i * 2].toInt() and 0xFF
            val hi = bytes[dataOffset + i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort() / 32768f
        }
        return out
    }

    private fun readIntLe(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    companion object {
        private const val TAG = "CaptureProbe"

        /** 采集速率（Hz）。和 App 一样。 */
        private const val RATE = 48000

        /** 每段录多久（秒）。 */
        private const val SECONDS = 6

        /** 每次读的块大小。 */
        private const val CHUNK = 2048
    }
}
