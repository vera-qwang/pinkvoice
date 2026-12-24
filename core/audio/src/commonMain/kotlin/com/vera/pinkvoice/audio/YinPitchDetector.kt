package com.vera.pinkvoice.audio

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * YIN 基频检测（de Cheveigné & Kawahara, 2002），实时单声道。
 *
 * 工作在 16 kHz 分析域：窗口 1024 (64 ms)、跳帧 256 (16 ms)，
 * 因此可以稳定覆盖 **65 Hz（C2）– 1200 Hz（约 D6）**，
 * 64 ms 窗口足以容纳 65 Hz 的 4.2 个周期，同时完整覆盖假声/头声高音滑音与女高音 High C（C6 = 1046.5 Hz）。
 *
 * ## 下限为什么是 65 Hz
 *
 * 原来是 75 Hz —— 理由是"75 Hz 差不多是女性/儿童音域下限"。
 * 但真机用下来发现，**D2（73.42 Hz）已经在下限之外**：
 *
 * | 输入 | 原来（minFreq=75）报成 | 误差 |
 * |---|---|---|
 * | D2 = 73.42 Hz | 75 Hz | +67 cent（半个半音） |
 * | C2 = 65.41 Hz | 检不出 | —— |
 *
 * 原因在 [maxTau]：周期必须落在搜索范围里，
 * 73.42 Hz 的周期是 218 个采样点，而 `16000 / 75 = 213` —— **差 5 个点**。
 * 于是检测器只能在范围的边缘（τ=213）上凑合着找，曲线就钉在 75 Hz 不动了。
 *
 * 真机录音验证（把仓库里的真实人声按比例降速，模拟低音区）：
 * 降 1.9 倍（期望 72 Hz）原来偏 67 cent，降 2.1 倍（期望 65 Hz）
 * 原来偏 240 cent；改成 65 Hz 之后误差回到 0–1 cent，
 * 而 84 Hz 以上**一个数都没变**。
 *
 * ## 上限为什么从 500 Hz 提到 1200 Hz
 *
 * 界面频率轴允许调到 **1000 Hz**（`FrequencyRange.MAX_HZ`），但检测器早先写死
 * `maxFreq = 500.0`（`minTau = 32`，约 B4 = 493.88 Hz）。
 * 当用户做高音滑音越过 500 Hz（例如从 C#4 一路滑到 G5/A5）时，真基频周期
 * `T < 32` 落在 `[minTau, maxTau]` 搜索起点之外被跳过；而周期为 `T` 的信号在
 * **`2T`（即 `f0 / 2`，低八度）** 处同样完美重复（`cmnd[2T] < threshold`），
 * 检测器便锁到 `2T` 上，把 520–900 Hz 全部报成 260–450 Hz ——
 * 屏幕上同一条上升滑音在 500 Hz 处突然断开、跌落八度后继续平行上升（「截成两段」）。
 *
 * ## 高频段非整数周期的采样网格量化消除（[parabolicMin]）
 *
 * 高频段周期采样数较少（例如 C5 = 523.25 Hz 对应 `T = 30.58`，330 Hz 对应 `T = 48.485`）。
 * 当真周期 `T` 恰好落在两个整数采样点正中间（`|T - round(T)| ≈ 0.5`）时：
 * - 整数点 `diff[t] / energy` 可达 `π² / T² ≈ 0.01~0.04`，超过 `MISMATCH_FLOOR = 0.002`；
 * - 而倍周期 `2T` 可能恰好贴近整数采样点（例如 `2 × 48.485 = 96.97 ≈ 97`），
 *   其整数点 `cmnd` 比 `t` 小几十倍，若直接比整数采样点会把纯音误判成低八度。
 * 因此能量守恒护栏和八度/次谐波比较统一使用**抛物线插值后的连续谷底值** [parabolicMin]。
 *
 * 输出：基频 Hz（0 表示未检出）、清晰度 clarity（0..1，1 - cmnd 最小值）、
 * 窗口 RMS。
 */
class YinPitchDetector(
    private val sampleRate: Int = 16000,
    private val windowSize: Int = 1024,
    private val hopSize: Int = 256,
    private val minFreq: Double = 65.0,
    private val maxFreq: Double = 1200.0,
    private val threshold: Double = 0.12,
    /**
     * 没找到低于 [threshold] 的 τ 时是否仍接受结果，以及接受门槛。
     *
     * 真机实测的教训：这一档管得太紧（0.35）会让真实但信噪比不高的声音
     * （比如手机扬声器放出的自检音被麦克风远距离拾取）大量帧被判成无声，
     * 曲线断成一段段；管得太松（0.6）又会把底噪画成尖刺。
     * 取 0.5 —— 单帧离群点交给 [PitchTracker] 处理，这里只保证不丢帧。
     */
    private val fallbackThreshold: Double = 0.5,
    /**
     * 八度修正的判定比值：cmnd[2τ] 必须小于 cmnd[τ] 的这个倍数才认为 τ 是半个周期。
     * 纯音的比值接近 1，0.5 留了足够余量。
     */
    private val octaveRatio: Double = 0.5,
) {
    companion object {
        /**
         * 失配能量占比下限：低于此值说明候选 τ 处已经几乎完美重复
         * （真正的基频，或纯音的浮点噪声），不允许再做八度修正。
         */
        private const val MISMATCH_FLOOR = 0.002f

        /**
         * 松弛路径里，「深谷」的余量倍数。
         *
         * 浅谷的 cmnd 必须 ≤ 全局最小 × 这个倍数，否则不算数。
         * 详见 [relaxedLimit]。
         */
        private const val DEEP_MIN_FACTOR = 2f

        /** 向上八度修正的最大翻倍跳数（τ → 2τ → 4τ → 8τ，覆盖 1200 Hz 四次谐波拉回 150 Hz）。 */
        private const val MAX_OCTAVE_HOPS = 3
    }
    private val maxTau = min((sampleRate / minFreq).toInt(), windowSize / 2)
    private val minTau = max((sampleRate / maxFreq).toInt(), 2)

    private val buf = FloatArray(windowSize + maxTau)
    private val diff = FloatArray(maxTau + 1)
    private val cmnd = FloatArray(maxTau + 1)
    private var fill = 0

    /** 分析帧中心相对"最新样本"的滞后（16 kHz 采样点）。 */
    val analysisLagSamples: Int = maxTau + windowSize / 2

    /** 每秒输出帧数。 */
    val framesPerSecond: Int = sampleRate / hopSize

    /**
     * 相邻两帧的时间间隔（纳秒）。
     *
     * = `hopSize / sampleRate` = 256 / 16000 = **16 ms**。
     *
     * 上层给一帧一帧打时间戳时要用它 ——
     * **不能**用「块时长 ÷ 本块帧数」：块是 21.3 ms、出 2 帧的话
     * 那个算法会得出 10.7 ms，把两帧挤到一起去（时间轴呈锯齿）。
     */
    val frameStepNs: Long = hopSize.toLong() * 1_000_000_000L / sampleRate

    fun reset() {
        fill = 0
    }

    /**
     * 追加分析域样本。每累积 hop 个样本做一次检测。
     * @param onFrame 回调 (hz, clarity, rms)
     */
    fun process(
        input: FloatArray,
        count: Int,
        onFrame: (hz: Float, clarity: Float, rms: Float) -> Unit,
    ) {
        var consumed = 0
        while (consumed < count) {
            val chunk = min(count - consumed, buf.size - fill)
            copyArray(input, consumed, buf, fill, chunk)
            fill += chunk
            consumed += chunk
            while (fill >= windowSize + maxTau) {
                analyze(onFrame)
                copyArray(buf, hopSize, buf, 0, fill - hopSize)
                fill -= hopSize
            }
        }
    }

    private fun analyze(onFrame: (Float, Float, Float) -> Unit) {
        // 1. 差分函数 d(tau)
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

        // 2. 累积均值归一化差分
        cmnd[0] = 1f
        var running = 0f
        for (tau in 1..maxTau) {
            running += diff[tau]
            cmnd[tau] = if (running <= 0f) 1f else diff[tau] * tau / running
        }

        // 3. 绝对阈值 + 下降沿局部极小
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
            // 没过严格阈值：退而求其次。
            //
            // ## 取「第一个」满足松弛阈值的 τ，而不是全局最小
            //
            // 真机实测的原因：手机扬声器 + 房间反射会形成梳状滤波，
            // 梳状周期（≈7ms）常常比真实基频周期有更深的谷。
            // 取全局最小就会锁到梳状周期上，曲线出现整段的下探毛刺；
            // 取「第一个满足松弛阈值的 τ」则优先落在真实基频上。
            //
            // ## 但「第一个」有个坑：浅谷会抢在真基频前面
            //
            // 钢琴音的基频常常很弱（泛音比基频还响），严格阈值过不去，
            // 就落到这条路径上。而信号里除了真正的基频周期，
            // 还会有**干涉产生的浅谷** ——
            // 比如 196 Hz 的泛音和 98 Hz 的基频打架，在两者之间
            // 拉出一个 cmnd ≈ 0.49 的浅谷。
            //
            // 它只比阈值低一点点，却在扫描顺序上**排在前面**，
            // 于是「取第一个」就选中了它 → 报出 215 Hz，曲线直接跳上去。
            // （真机实测：钢琴 G2，麦克风里只有 G2 的泛音，
            //   检测器却在 215 / 220 / 297 Hz 之间乱跳。）
            //
            // ## 护栏：浅谷不算数，除非信号里没有更深的谷
            //
            // 如果信号里明明有一个**深得多**的谷（cmnd ≤ 2× 全局最小），
            // 那前面的浅谷就是干涉的产物，不该选。
            //
            // 梳状滤波那种「梳状周期比真基频还深」的情况**不受影响** ——
            // 那时全局最小就在梳状周期上，2 倍的余量照样够用，
            // 行为和以前一样。
            val limit = relaxedLimit(cmnd)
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

        // 4. 窗口 RMS
        var sq = 0f
        var j = 0
        while (j < windowSize) {
            sq += buf[j] * buf[j]
            j++
        }
        val rms = sqrt(sq / windowSize)

        onFrame(hz, clarity, rms)
    }

    /**
     * 八度修正：把"检到高八度"的候选拉回真正的基频。
     *
     * YIN 的"取第一个低于阈值的 τ"有个经典副作用：当二次谐波比基频还强时
     * （手机扬声器削顶失真就是这种情况），信号在**半个周期**处同样呈现周期性，
     * 扫描会先撞上 τ/2，于是把 f0 报成高八度——真机实测 220 Hz 被报成 433 Hz。
     *
     * 判据是比较候选 τ 与 2τ 的 cmnd：
     * · τ 确实是基频时，周期信号在 2τ 处同样重复，cmnd[2τ] ≈ cmnd[τ]（比值≈1）；
     * · τ 只是半个周期时，真正的周期 2τ 处 cmnd 会显著更低（比值远小于 1）。
     *
     * 但纯音会让这个比值失去意义：400 Hz 纯音在 16 kHz 下正好 40 采样点一个周期，
     * d[τ] 与 d[2τ] 都是浮点噪声级别的 1e-30，比值纯看运气。因此先加一道
     * **能量守恒**护栏：如果候选 τ 处的失配能量已经小到只是浮点噪声
     * （说明 τ 就是货真价实的周期），一律不动。
     *
     * ## 覆盖边界（别把这里看错）
     *
     * 修正只会把 τ **翻倍**（最多两跳：τ → 2τ → 4τ），
     * 而且每一跳都要满足 `2t ≤ maxTau`。
     * `maxTau = min(16000 / 65, 1024 / 2) = 246`，于是：
     *
     * - 修正**只可能**发生在"报出来的频率 ≥ 16000 / 123 ≈ 130 Hz"时
     *   （翻倍前 τ ≤ 123，翻倍后周期 ≤ 246）；
     * - 修正后的**真基频下限**是 16000 / 245 ≈ **65.3 Hz**，
     *   正好贴着检测器的下界 `minFreq = 65`。
     *
     * 也就是说：**除 65–65.3 Hz 这一条极窄的缝隙外，往低八度的覆盖是完整的**。
     * 缝隙的另一头：报出来的频率低于 130 Hz 时，τ 已经超过 123，
     * 半个周期落在搜索范围之外 —— 那种情况宁可不修正，也不去猜。
     */
    private fun fixOctave(tauEstimate: Int): Int {
        var t = tauEstimate

        // 窗口能量，用来判断"周期性"是真有还是浮点噪声
        var energy = 0f
        var j = 0
        while (j < windowSize) {
            energy += buf[j] * buf[j]
            j++
        }
        if (energy <= 0f) return t

        // 失配占比：候选 τ 处有多少能量没能重复（用抛物线谷底消除半采样点量化残差）。
        //   τ 真是基频  -> 只剩浮点噪声，比值 < 1e-3
        //   τ 只是半周期 -> 差的是基频那部分能量，比值可达 0.1 以上
        if (parabolicMin(diff, t) / energy <= MISMATCH_FLOOR) return t

        // ---- 向上修正：τ 其实是半个周期（在 [2t-1, 2t+1] 取局部极小，兼容非整数半周期）----
        var hops = 0
        while (2 * t - 1 <= maxTau && hops < MAX_OCTAVE_HOPS) {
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
        // ---- 向下修正（已删除）----
        //
        // 原来这里有一段"基频被整个漏掉时，τ/2 本身就是可信的谷"的逻辑。
        // 它**永远进不去** —— 三个条件凑不齐：
        //
        // 选 τ 的规则是「从 `minTau` 往上扫，取**第一个** `cmnd[τ] < threshold` 的 τ」，
        // 所以选中的 τ **之前**不可能存在 `cmnd < threshold` 的谷：
        //
        // · `t == τ`（没向上修正）：`t/2 < τ` → `cmnd[t/2] ≥ threshold` → 第一个条件不成立；
        // · `t == 2τ`（向上修正了一跳）：那一跳的前提是
        //   `cmnd[2τ] < cmnd[τ] × 0.5`，即 `cmnd[τ] > cmnd[2τ]`
        //   → 第二个条件（`cmnd[t/2] < cmnd[t]`）不成立；
        // · `t == 4τ`（向上修正了两跳）：同理 `cmnd[2τ] > cmnd[4τ]` → 不成立；
        // · 走**松弛阈值**那条路时更直接：那条路只有在**全环都没有**
        //   `cmnd < threshold` 的 τ 时才会被走到，
        //   于是 `cmnd[t/2] < threshold` 恒为假。
        //
        // 当初为什么以为它有用：直觉是"基频被整个漏掉时，
        // 检到的 τ 是基频的两倍，τ/2 可能才是真基频"。
        // 但 YIN 的选点规则决定了这一点不成立 —— 真基频如果存在，
        // 它自己就会先被选中（它的 cmnd 更低），轮不到 τ/2。
        //
        // 真机数据上逐帧验证过：5 段真实录音 + 8 种合成信号，
        // 这个分支的**命中次数恒为 0**，删掉它输出一个数都不变。
        // 见 `YinOctaveBranchTest`。
        return t
    }

    /**
     * 松弛路径的门槛。
     *
     * = `min(松弛阈值, 全局最小 × 2)`。
     *
     * ## 为什么要有「全局最小 × 2」这一项
     *
     * 浅谷（干涉产生的）只比阈值低一点点，却常常排在扫描顺序的最前面。
     * 如果信号里有一个**深得多**的谷，那浅谷就该被忽略 ——
     * 否则钢琴音的基频会被 196 Hz 泛音和基频之间的干涉浅谷顶掉，
     * 报出 215 Hz，曲线直接跳到八度外。
     *
     * 乘 2 而不是取等号，是为了保住「梳状滤波时梳状周期比真基频还深」
     * 那个场景：那时全局最小就在梳状周期上，2 倍的余量够用，
     * 行为和以前完全一样。
     *
     * 全局最小若落在别处（哪怕是噪声造成的假谷），门槛只会**变松**，
     * 退回旧行为 —— 只会"不修"，不会"改坏"。
     */
    private fun relaxedLimit(cmnd: FloatArray): Float {
        var best = Float.MAX_VALUE
        for (t in minTau..maxTau) {
            if (cmnd[t] < best) best = cmnd[t]
        }
        val guard = best * DEEP_MIN_FACTOR
        return if (guard < fallbackThreshold.toFloat()) guard else fallbackThreshold.toFloat()
    }

    /**
     * 检查候选周期 [fixed] 是否只是超上限高频信号（真周期 < [minTau]）的倍周期（2T / 3T / 4T）。
     *
     * 比较原始差分函数 [diff] 的抛物线谷底（无 `tau / running` 斜率偏置）：
     * 若 `fixed / k` 处同样存在深谷（`cmnd < threshold`），且 [fixed] 处的失配能量并未比
     * `fixed / k` 深一倍以上（`fixedDiff >= subDiff * octaveRatio`），说明 `fixed / k`
     * 才是真正的短周期基频，当前候选只是超界哨音的次谐波假象。
     */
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

    /** 在 cmnd 上做抛物线插值细化 tau。 */
    private fun parabolic(tau: Int): Double {
        if (tau <= 0 || tau >= cmnd.size - 1) return tau.toDouble()
        val x0 = cmnd[tau - 1].toDouble()
        val x1 = cmnd[tau].toDouble()
        val x2 = cmnd[tau + 1].toDouble()
        val denom = 2.0 * (2.0 * x1 - x2 - x0)
        if (denom == 0.0) return tau.toDouble()
        return tau + (x2 - x0) / denom
    }

    /**
     * 局部极小点 [tau] 在 `[tau - 0.5, tau + 0.5]` 内的抛物线插值谷底函数值。
     *
     * 用于消除非整数周期落在两采样点之间时的离散网格量化误差。
     */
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
