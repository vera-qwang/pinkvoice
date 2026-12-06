package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * `VoiceQualityAnalyzer.reset()` 的语义。
 *
 * ## 为什么要单独测
 *
 * `reset()`（全部推倒重来）和 `flushStreaming()`（只丢掉半帧）
 * 是两个语义完全不同的方法，但它们清的是同一批状态 ——
 * 少清一样，就会把上一段的声音带进新的一段。
 *
 * 最容易漏的是**连续帧计数器**：
 * - `voicedRun` 决定起音确认（要连续 2 帧才认这一段是语音）；
 * - `invalidRun` 决定「已经沉默很久」（连续 25 帧无效就清空读数）。
 *
 * 这两个计数器带着上一段的记忆进新的一段，
 * 表现是：新一段刚开口就被当成「已经沉默很久」而清空读数，
 * 或者刚开口的第一帧就被当成有效帧。
 */
class VoiceQualityAnalyzerResetTest {

    /** 200 Hz 正弦 —— 和 [FormantTraceWiringTest] 用的是同一个信号，LPC 能算出有效 F1。 */
    private fun tone(freq: Double, samples: Int, amp: Float = 0.4f): FloatArray =
        FloatArray(samples) { i ->
            (amp * sin(2.0 * PI * freq * i / 16000.0)).toFloat()
        }

    /**
     * reset() 之后第一次 process() 不能把旧样本混进结果里。
     *
     * 做法：先喂一段声音（把缓冲填满），reset()，
     * 然后只喂**一小段**——短到凑不满一帧（窗口是 550 个 11 kHz 样本，
     * 约等于 800 个 16 kHz 样本）。
     *
     * 如果缓冲里的旧样本没被清掉，旧样本会和新样本凑出一帧 →
     * 会凭空多出一帧有效结果。
     */
    @Test
    fun resetKeepsOldSamplesOutOfTheNextFrame() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true

        val old = tone(200.0, 16000)
        analyzer.process(old, old.size)
        assertTrue("第一段应该产出有效帧", analyzer.validFrames > 0)

        analyzer.reset()

        // 只给 160 个样本（16 kHz）→ 11 kHz 域才 110 个，远不够一帧。
        val short = tone(700.0, 160)
        analyzer.process(short, short.size)
        assertEquals(
            "reset() 之后第一次 process() 不该产出任何帧（旧样本被混进来了）",
            0,
            analyzer.validFrames,
        )
    }

    /**
     * reset() 之后，新一段的第一帧**不能**带着上一段的音高进来。
     *
     * 旧声音是 200 Hz，新声音是 700 Hz ——
     * 如果第一帧里混了旧样本，读数就会偏向 200 Hz。
     */
    @Test
    fun resetDropsTheOldAudioFromTheNextFrame() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true

        val old = tone(200.0, 16000)
        analyzer.process(old, old.size)

        analyzer.reset()

        // 喂够长的新声音，让它产出好几帧。
        val fresh = tone(700.0, 16000)
        analyzer.process(fresh, fresh.size)

        val f1 = analyzer.formants.f1
        assertTrue("应该重新算出读数（实际 F1=$f1）", f1 > 0f)
        assertTrue(
            "F1 不该还是旧声音的 200 Hz（实际 $f1）",
            f1 > 300f,
        )
    }

    /**
     * reset() 之后起音确认要**重新开始**。
     *
     * 起音确认要求连续 2 帧语音才认这一段（挡掉噪音里的孤立误判）。
     * 所以「同样的音频喂两遍」，第二遍的有效帧数应该和第一遍**一样** ——
     * 第一遍的第一帧同样被挡掉了。
     *
     * 如果 `voicedRun` 没被清零，第二遍的第一帧会直接被采纳，
     * 有效帧数比第一遍多一帧 → 这个用例就红了。
     */
    @Test
    fun resetRestartsTheOnsetConfirmation() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true
        val sig = tone(200.0, 16000)

        analyzer.process(sig, sig.size)
        val firstRun = analyzer.validFrames
        assertTrue("第一遍应该有有效帧", firstRun > 0)

        analyzer.reset()
        assertEquals("reset() 之后有效帧数归零", 0, analyzer.validFrames)

        analyzer.process(sig, sig.size)
        assertEquals(
            "reset() 之后起音确认要重新开始：同样的音频，有效帧数应与第一遍相同",
            firstRun,
            analyzer.validFrames,
        )
    }

    /** reset() 是「全部推倒重来」：历史、读数、有效帧数都要清。 */
    @Test
    fun resetClearsHistoryAndDisplayedValues() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true
        val sig = tone(200.0, 16000)
        analyzer.process(sig, sig.size)
        assertTrue("历史里应该有帧", analyzer.formantHistory.count > 0)
        assertTrue("应该有读数", analyzer.formants.f1 > 0f)

        analyzer.reset()

        assertEquals("共振峰历史要清空", 0, analyzer.formantHistory.count)
        assertEquals("有效帧数要归零", 0, analyzer.validFrames)
        assertEquals("读数要清空", 0f, analyzer.formants.f1, 0.001f)
    }

    /**
     * `flushStreaming()` 是「只丢掉半帧」——**不碰**历史和计数器。
     *
     * 这一条是 reset() 的对照组：两个方法的语义必须不一样，
     * 否则以后有人拿 reset() 去干 flushStreaming() 的活，
     * 界面上的轨迹会突然断掉。
     */
    @Test
    fun flushStreamingKeepsHistoryAndCounters() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true
        val sig = tone(200.0, 16000)
        analyzer.process(sig, sig.size)
        val historyBefore = analyzer.formantHistory.count
        val validBefore = analyzer.validFrames
        assertTrue("应该有历史", historyBefore > 0)

        analyzer.flushStreaming()

        assertEquals("flushStreaming 不该动历史", historyBefore, analyzer.formantHistory.count)
        assertEquals("flushStreaming 不该动有效帧数", validBefore, analyzer.validFrames)
    }
}
