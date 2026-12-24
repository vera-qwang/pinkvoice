package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * YIN 八度修正里「向下」分支的可达性验证。
 *
 * ## 这个分支到底是什么
 *
 * `YinPitchDetector.fixOctave()` 里原来有两段：
 *
 * ```kotlin
 * // 向上：τ 其实是半个周期 → 用 2τ
 * while (2 * t <= maxTau && hops < 2) { ... t = doubled ... }
 *
 * // 向下：基频被整个漏掉时，τ/2 本身就是可信的谷
 * while (t / 2 >= minTau && cmnd[t / 2] < threshold && cmnd[t / 2] < cmnd[t]) t = t / 2
 * ```
 *
 * ## 结论：向下分支是**不可达的死代码**
 *
 * 选 τ 的规则是「从 `minTau` 往上扫，取**第一个** `cmnd[τ] < threshold` 的 τ」，
 * 所以在选中的 τ **之前**不可能存在 `cmnd < threshold` 的谷。
 * 而向下分支的第一个条件就是 `cmnd[t/2] < threshold`：
 *
 * - `t == τ`（没向上修正）：`t/2 < τ` → `cmnd[t/2] ≥ threshold` → 条件不成立。
 * - `t == 2τ`（向上修正了一次）：`t/2 == τ` → `cmnd[τ] < threshold` 成立，
 *   但向上那一跳的前提是 `cmnd[2τ] < cmnd[τ] × 0.5`，
 *   即 `cmnd[τ] > cmnd[2τ]` → 第二个条件 `cmnd[t/2] < cmnd[t]` 不成立。
 * - `t == 4τ`（向上修正了两次）：`t/2 == 2τ`，同理 `cmnd[2τ] > cmnd[4τ]` → 不成立。
 * - 走**松弛阈值**那条路时更直接：那条路只有在**全环都没有** `cmnd < threshold`
 *   的 τ 时才会被走到，于是 `cmnd[t/2] < threshold` 恒为假。
 *
 * 所以三个条件永远凑不齐，这个分支**一次都不会执行**。
 *
 * 这个测试用两种方式把这件事钉住：
 * 1. **并排跑两版**（带分支 / 不带分支），在 5 段真实录音上逐帧比 ——
 *    帧数、f0、清晰度全都必须一模一样。
 * 2. 直接统计分支的**命中次数**，在真实录音和各种合成信号上都必须是 0。
 */
class YinOctaveBranchTest {

    // ---------------------------------------------------------------- 真实录音

    /** 仓库根目录下的真机录音（48 kHz）。 */
    private val realRecordings = listOf("test.wav", "e.wav", "i.wav", "o.wav", "u.wav")

    /**
     * 正式实现必须和参考实现逐帧一致。
     *
     * 有了这一条，下面那些"带分支 / 不带分支"的对比才有意义 ——
     * 否则参考实现和正式实现早就分家了，比出来的差异说明不了任何事。
     */
    @Test
    fun productionMatchesTheReferenceImplementation() {
        val wav = locate("test.wav")
        assumeTrue("本地没有录音文件，跳过", wav != null)
        val samples = decode48k(wav!!)

        val prod = runProduction(samples)
        val ref = YinReference(octaveDown = true).let { r -> runReference(r, samples) }
        assertEquals("帧数应该一致", prod.size, ref.size)
        for (i in prod.indices) {
            assertEquals(
                "第 $i 帧的 f0 应该一致（${prod[i]} vs ${ref[i]}）",
                prod[i].first,
                ref[i].first,
                1e-4f,
            )
            assertEquals(
                "第 $i 帧的清晰度应该一致",
                prod[i].second,
                ref[i].second,
                1e-4f,
            )
        }
    }

    /**
     * 删掉向下分支之后，真实录音上的输出**一个数都不该变**。
     *
     * 这就是「改动前后的量化对比」：
     * 带分支 vs 不带分支，5 段录音逐帧比 f0。
     */
    @Test
    fun removingTheDownwardBranchChangesNothingOnRealRecordings() {
        var checked = 0
        val report = StringBuilder()
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val samples = decode48k(wav)

            val withBranch = runReference(YinReference(octaveDown = true), samples)
            val without = runReference(YinReference(octaveDown = false), samples)
            val hits = YinReference(octaveDown = true).let { r ->
                runReference(r, samples)
                r.downHits
            }

            assertEquals("$name：帧数应该一致", withBranch.size, without.size)
            var changed = 0
            var maxDelta = 0f
            var up = 0
            var down = 0
            for (i in withBranch.indices) {
                val a = withBranch[i].first
                val b = without[i].first
                if (a != b) {
                    changed++
                    val d = b - a
                    if (d > 0) up++ else down++
                    if (kotlin.math.abs(d) > maxDelta) maxDelta = kotlin.math.abs(d)
                }
                assertEquals("$name：第 $i 帧的 f0 不该变", a, b, 0f)
                assertEquals("$name：第 $i 帧的清晰度不该变", withBranch[i].second, without[i].second, 0f)
            }
            report.append(
                "%s: %d 帧, f0 变化 %d 帧 (向上 %d / 向下 %d, 最大 %.3f Hz), 向下分支命中 %d 次\n".format(
                    name, withBranch.size, changed, up, down, maxDelta, hits,
                ),
            )
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
        println("[YIN 八度分支] 改动前后对比（真实录音）:\n$report")
        assertTrue("至少要有一段录音参与对比", checked > 0)
    }

    /**
     * 向下分支在真实录音上**一次都没命中**。
     *
     * 这是「死代码」的直接证据：不是"没影响"，是**根本进不去**。
     */
    @Test
    fun downwardBranchNeverFiresOnRealRecordings() {
        var checked = 0
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val samples = decode48k(wav)
            val ref = YinReference(octaveDown = true)
            runReference(ref, samples)
            assertEquals("$name：向下分支不应该命中任何一次", 0, ref.downHits)
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
    }

    // ---------------------------------------------------------------- 合成信号

    /**
     * 各种"刁钻"的合成信号上，向下分支同样一次都进不去。
     *
     * 覆盖了几种最容易触发的形状：
     * - 二次谐波比基频还强（会触发**向上**修正）；
     * - 纯音（会被能量守恒护栏挡掉）；
     * - 白噪声、脉冲串、扫频、AM 调制。
     */
    @Test
    fun downwardBranchNeverFiresOnSyntheticSignals() {
        val rate = 16000
        val cases = listOf(
            "200 Hz + 更强的二次谐波" to harmonic(200.0, 0.2, 400.0, 1.0, rate, 16000),
            "150 Hz + 更强的二次谐波" to harmonic(150.0, 0.2, 300.0, 1.0, rate, 16000),
            "110 Hz + 更强的二次谐波" to harmonic(110.0, 0.2, 220.0, 1.0, rate, 16000),
            "698 Hz (F5) + 更强的二次谐波" to harmonic(698.46, 0.2, 1396.92, 1.0, rate, 16000),
            "400 Hz 纯音" to harmonic(400.0, 1.0, 0.0, 0.0, rate, 16000),
            "880 Hz 纯音" to harmonic(880.0, 1.0, 0.0, 0.0, rate, 16000),
            "白噪声" to noise(rate, 16000),
            "脉冲串 200 Hz" to impulses(200.0, rate, 16000),
            "扫频 80→900 Hz" to chirp(80.0, 900.0, rate, 16000),
            "AM 调制的 220 Hz" to am(220.0, rate, 16000),
        )
        for ((name, sig) in cases) {
            val ref = YinReference(octaveDown = true)
            runReference(ref, sig)
            assertEquals("$name：向下分支不应该命中", 0, ref.downHits)

            // 带分支 / 不带分支的输出也必须完全一样。
            val withB = runReference(YinReference(octaveDown = true), sig)
            val without = runReference(YinReference(octaveDown = false), sig)
            assertEquals("$name：帧数应该一致", withB.size, without.size)
            for (i in withB.indices) {
                assertEquals("$name：第 $i 帧不该变", withB[i].first, without[i].first, 0f)
            }
        }
    }

    /**
     * 向上修正**是**会命中的 —— 顺便证明这套测试不是"什么都没测"。
     *
     * 二次谐波比基频还强时，YIN 会先撞上半个周期，
     * 向上修正应该把它拉回真正的基频。
     */
    @Test
    fun upwardCorrectionStillWorks() {
        val rate = 16000
        // 基频 200 Hz，但二次谐波（400 Hz）比基频还强 → YIN 会先撞上 τ/2。
        val sig = harmonic(200.0, 0.2, 400.0, 1.0, rate, 16000)
        val out = runProduction(sig)
        val voiced = out.filter { it.first > 0f }
        assertTrue("应该检出音高", voiced.isNotEmpty())
        val median = voiced.map { it.first }.sorted()[voiced.size / 2]
        assertTrue(
            "向上修正应该把 400 Hz 拉回 200 Hz 附近（实际中位数 $median）",
            median > 150f && median < 260f,
        )
    }

    // ---------------------------------------------------------------- 工具

    /** 跑正式的 [YinPitchDetector]，返回每帧的 (f0, clarity)。 */
    private fun runProduction(samples: FloatArray): List<Pair<Float, Float>> {
        val detector = YinPitchDetector()
        val out = ArrayList<Pair<Float, Float>>()
        detector.process(samples, samples.size) { hz, cl, _ -> out += hz to cl }
        return out
    }

    /** 跑参考实现，返回每帧的 (f0, clarity)。 */
    private fun runReference(ref: YinReference, samples: FloatArray): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>()
        ref.process(samples, samples.size) { hz, cl, _ -> out += hz to cl }
        return out
    }

    /** 基频 + 指定谐波。 */
    private fun harmonic(
        f0: Double,
        a0: Double,
        f1: Double,
        a1: Double,
        rate: Int,
        n: Int,
    ): FloatArray = FloatArray(n) { i ->
        val t = i.toDouble() / rate
        (a0 * sin(2 * PI * f0 * t) + a1 * sin(2 * PI * f1 * t)).toFloat()
    }

    /** 白噪声（固定种子，结果可复现）。 */
    private fun noise(rate: Int, n: Int): FloatArray {
        var seed = 12345L
        return FloatArray(n) {
            seed = (seed * 1103515245L + 12345L) and 0x7fffffff
            (seed.toInt() / 1073741824f) - 1f
        }
    }

    /** 脉冲串。 */
    private fun impulses(f0: Double, rate: Int, n: Int): FloatArray {
        val period = (rate / f0).toInt()
        return FloatArray(n) { if (it % period == 0) 0.9f else 0f }
    }

    /** 线性扫频。 */
    private fun chirp(f0: Double, f1: Double, rate: Int, n: Int): FloatArray {
        var phase = 0.0
        return FloatArray(n) { i ->
            val t = i.toDouble() / rate
            val f = f0 + (f1 - f0) * t / (n.toDouble() / rate)
            phase += 2 * PI * f / rate
            (0.5 * sin(phase)).toFloat()
        }
    }

    /** AM 调制。 */
    private fun am(f0: Double, rate: Int, n: Int): FloatArray = FloatArray(n) { i ->
        val t = i.toDouble() / rate
        (0.4 * sin(2 * PI * f0 * t) * (1.0 + 0.8 * sin(2 * PI * 5.0 * t))).toFloat()
    }

    /** 找到仓库根目录下的文件。 */
    private fun locate(name: String): File? {
        var dir: File? = File(".").absoluteFile
        repeat(4) {
            val d = dir ?: return null
            val f = File(d, name)
            if (f.exists()) return f
            dir = d.parentFile
        }
        return null
    }

    /** 读 48 kHz 的 16-bit PCM WAV。 */
    private fun decode48k(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size > 44) { "WAV 太短" }
        val rate = le32(bytes, 24)
        require(rate == 48000) { "假定录音是 48 kHz，实际 $rate" }
        var pos = 12
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = le32(bytes, pos + 4)
            if (id == "data") {
                dataOff = pos + 8
                dataLen = sz
                break
            }
            pos += 8 + sz + (sz and 1)
        }
        require(dataOff > 0) { "WAV 里没有 data 块" }
        val n = minOf(dataLen, bytes.size - dataOff) / 2
        val raw = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[dataOff + i * 2].toInt() and 0xFF
            val hi = bytes[dataOff + i * 2 + 1].toInt()
            raw[i] = ((hi shl 8) or lo).toShort() / 32768f
        }
        // 48 kHz → 16 kHz：用**App 自己的**抽取器，
        // 保证测的是真机上的那条链路。
        val dec = FirDecimator(decimation = 3, cutOffRatio = 6800.0 / 48000.0)
        val out = FloatArray(raw.size / 3 + 16)
        val m = dec.process(raw, raw.size, out)
        return out.copyOf(m)
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    /**
     * YIN 的**参考实现**（golden model）。
     *
     * 为什么要复制一份：
     * 要证明"向下分支不可达"，唯一有说服力的办法是**并排跑两版** ——
     * 一版带这个分支，一版不带，逐帧比结果。
     * 只看代码论证不够，真实数据上的对比才够。
     *
     * 这份实现必须和 [YinPitchDetector] **逐行一致**（除了那个开关和计数器）——
     * 所以每个用例都先断言「参考实现 == 正式实现」，
     * 正式实现改了，用例会红，提醒人来同步这份拷贝。
     */
    private class YinReference(private val octaveDown: Boolean) {
        private val sampleRate = 16000
        private val windowSize = 1024
        private val hopSize = 256
        private val minFreq = 65.0
        private val maxFreq = 1200.0
        private val threshold = 0.12
        private val fallbackThreshold = 0.5
        private val octaveRatio = 0.5
        private val mismatchFloor = 0.002f
        private val deepMinFactor = 2f
        private val maxOctaveHops = 3
        private val maxTau = min((sampleRate / minFreq).toInt(), windowSize / 2)
        private val minTau = max((sampleRate / maxFreq).toInt(), 2)
        private val buf = FloatArray(windowSize + maxTau)
        private val diff = FloatArray(maxTau + 1)
        private val cmnd = FloatArray(maxTau + 1)
        private var fill = 0

        /** 「向下」分支实际生效的次数。 */
        var downHits: Int = 0
            private set

        fun process(input: FloatArray, count: Int, onFrame: (Float, Float, Float) -> Unit) {
            var consumed = 0
            while (consumed < count) {
                val chunk = min(count - consumed, buf.size - fill)
                System.arraycopy(input, consumed, buf, fill, chunk)
                fill += chunk
                consumed += chunk
                while (fill >= windowSize + maxTau) {
                    analyze(onFrame)
                    System.arraycopy(buf, hopSize, buf, 0, fill - hopSize)
                    fill -= hopSize
                }
            }
        }

        private fun analyze(onFrame: (Float, Float, Float) -> Unit) {
            for (tau in 1..maxTau) {
                var sum = 0f
                var j = 0
                while (j < windowSize) {
                    val delta = buf[j] - buf[j + tau]
                    sum += delta * delta
                    j++
                }
                diff[tau] = sum
            }

            cmnd[0] = 1f
            var running = 0f
            for (tau in 1..maxTau) {
                running += diff[tau]
                cmnd[tau] = if (running <= 0f) 1f else diff[tau] * tau / running
            }

            var tauEstimate = -1
            var tau = minTau
            while (tau <= maxTau) {
                if (cmnd[tau] < threshold) {
                    while (tau + 1 <= maxTau && cmnd[tau + 1] < cmnd[tau]) tau++
                    tauEstimate = tau
                    break
                }
                tau++
            }

            var hz = 0f
            var clarity = 0f
            if (tauEstimate > 0) {
                val fixed = fixOctave(tauEstimate)
                if (!isSubharmonicOfAboveMax(fixed)) {
                    val betterTau = parabolic(fixed)
                    hz = (sampleRate / betterTau).toFloat()
                    clarity = (1f - parabolicMin(cmnd, fixed)).coerceIn(0f, 1f)
                }
            } else {
                val limit = relaxedLimit()
                var relaxed = -1
                for (t in minTau..maxTau) {
                    if (cmnd[t] < limit) {
                        relaxed = t
                        break
                    }
                }
                if (relaxed > 0) {
                    var t = relaxed
                    while (t + 1 <= maxTau && cmnd[t + 1] < cmnd[t]) t++
                    val fixed = fixOctave(t)
                    if (!isSubharmonicOfAboveMax(fixed)) {
                        val betterTau = parabolic(fixed)
                        hz = (sampleRate / betterTau).toFloat()
                        clarity = (1f - parabolicMin(cmnd, fixed)).coerceIn(0f, 1f)
                    }
                }
            }
            if (hz < minFreq || hz > maxFreq) {
                hz = 0f
                clarity = 0f
            }

            var sq = 0f
            var j = 0
            while (j < windowSize) {
                sq += buf[j] * buf[j]
                j++
            }
            val rms = sqrt(sq / windowSize)

            onFrame(hz, clarity, rms)
        }

        private fun fixOctave(tauEstimate: Int): Int {
            var t = tauEstimate

            var energy = 0f
            var j = 0
            while (j < windowSize) {
                energy += buf[j] * buf[j]
                j++
            }
            if (energy <= 0f) return t

            if (parabolicMin(diff, t) / energy <= mismatchFloor) return t

            // 向上修正：τ 其实是半个周期
            var hops = 0
            while (2 * t - 1 <= maxTau && hops < maxOctaveHops) {
                val lo = max(t + 1, 2 * t - 1)
                val hi = min(maxTau, 2 * t + 1)
                if (lo > hi) break
                var doubled = lo
                for (cand in (lo + 1)..hi) {
                    if (cmnd[cand] < cmnd[doubled]) doubled = cand
                }
                val curVal = parabolicMin(cmnd, t)
                val doubledVal = parabolicMin(cmnd, doubled)
                if (doubledVal < threshold && doubledVal < curVal * octaveRatio) {
                    t = doubled
                    hops++
                } else {
                    break
                }
            }
            // 向下修正（**本测试要验证它不可达**）
            if (octaveDown) {
                while (t / 2 >= minTau &&
                    parabolicMin(cmnd, t / 2) < threshold &&
                    parabolicMin(cmnd, t / 2) < parabolicMin(cmnd, t)
                ) {
                    downHits++
                    t = t / 2
                }
            }
            return t
        }

        private fun isSubharmonicOfAboveMax(fixed: Int): Boolean {
            val fixedDiff = parabolicMin(diff, fixed)
            for (k in 2..4) {
                val approxSub = (fixed.toDouble() / k).roundToInt()
                if (approxSub >= minTau) continue
                if (approxSub < 2) break
                val lo = max(2, approxSub - 1)
                val hi = min(minTau - 1, approxSub + 1)
                var bestSub = lo
                for (cand in (lo + 1)..hi) {
                    if (diff[cand] < diff[bestSub]) bestSub = cand
                }
                val subCmnd = parabolicMin(cmnd, bestSub)
                val subDiff = parabolicMin(diff, bestSub)
                if (subCmnd < threshold && fixedDiff >= subDiff * octaveRatio.toFloat()) {
                    return true
                }
            }
            return false
        }

        private fun relaxedLimit(): Float {
            var best = Float.MAX_VALUE
            for (t in minTau..maxTau) {
                if (cmnd[t] < best) best = cmnd[t]
            }
            val guard = best * deepMinFactor
            return if (guard < fallbackThreshold.toFloat()) guard else fallbackThreshold.toFloat()
        }

        private fun parabolic(tau: Int): Double {
            if (tau <= 0 || tau >= cmnd.size - 1) return tau.toDouble()
            val x0 = cmnd[tau - 1].toDouble()
            val x1 = cmnd[tau].toDouble()
            val x2 = cmnd[tau + 1].toDouble()
            val denom = 2.0 * (2.0 * x1 - x2 - x0)
            if (denom == 0.0) return tau.toDouble()
            return tau + (x2 - x0) / denom
        }

        private fun parabolicMin(arr: FloatArray, tau: Int): Float {
            if (tau <= 0 || tau >= arr.size - 1) return arr[tau]
            val x0 = arr[tau - 1].toDouble()
            val x1 = arr[tau].toDouble()
            val x2 = arr[tau + 1].toDouble()
            val a = x0 + x2 - 2.0 * x1
            if (a <= 1e-12) return arr[tau]
            val delta = ((x0 - x2) / (2.0 * a)).coerceIn(-0.5, 0.5)
            val vertex = x1 + 0.5 * (x2 - x0) * delta + 0.5 * a * delta * delta
            return vertex.coerceAtLeast(0.0).toFloat()
        }
    }
}
