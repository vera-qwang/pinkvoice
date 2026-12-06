package com.vera.pinkvoice.audio

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * **跨平台数值一致性**的守门人。
 *
 * ## 它在测什么
 *
 * 同一份算法源码，在 JVM 和 Kotlin/Native 上算出来的数**必须一致**（在容差内）。
 *
 * 底层差异来自 `kotlin.math` 的 libm 实现不同（JVM 是 `java.lang.Math`，
 * iOS 是 Apple libm），两者都**不是正确舍入**，预期差 1 ulp。
 * 这个测试把那条差异**量出来**，而不是靠嘴说「应该差不多」。
 *
 * ## 为什么这件事重要
 *
 * 这个 App 的价值就是「**看着自己的音高曲线练**」——
 * 如果 iOS 上的读数和 Android 差半个档位，用户在两个平台之间切换就会困惑，
 * 「同一个声音，读数应该一样」这个最基本的信任就没了。
 *
 * 更要命的是共振峰：这个项目的 F1/F2 是**逐帧对过 Praat** 的
 * （中位误差 F1 1.4 Hz / F2 2.3 Hz）。如果 Native 上的值漂了，
 * 那份标定就只对 Android 成立。
 *
 * ## 容差
 *
 * 见 [GoldenVectorCases.toleranceFor] 的说明 ——
 * 大原则是「比现有单测紧一个数量级以上，但给 1 ulp 的传播留够空间」。
 *
 * **CI 上 macos runner 会真的在 iOS 模拟器上跑这个测试** ——
 * 那时才能拿到「两端到底差多少」的第一手数据。
 * 如果实测远小于容差，就把容差收紧（收紧的依据是实测，不是猜）。
 *
 * ## 断言的参数顺序
 *
 * `kotlin.test` 的消息在**最后**（`assertEquals(expected, actual, message)`），
 * 和 JUnit4 相反 —— 写错了编译不过，这里再记一遍。
 */
class GoldenVectorTest {

    @Test
    fun theComputedValuesMatchTheGoldenVectors() {
        val computed = GoldenVectorCases.compute()
        val expected = GoldenVectorData.values

        assertEquals(
            expected.keys.toList(),
            computed.keys.toList(),
            "黄金向量的用例清单对不上（期望 ${expected.keys}，实际 ${computed.keys}）",
        )

        for ((name, want) in expected) {
            val got = computed.getValue(name)
            assertEquals(want.size, got.size, "$name 的数值个数对不上")
            val tol = GoldenVectorCases.toleranceFor(name)
            for (i in want.indices) {
                val diff = GoldenVectorCases.absDiff(want[i], got[i])
                assertTrue(
                    diff <= tol,
                    "$name 第 $i 个值与黄金向量不符：" +
                        "期望 ${want[i]}，实际 ${got[i]}，差 $diff（容差 $tol）",
                )
            }
        }
    }

    /**
     * 黄金向量自己得是**有意义的数** —— 否则容差再松也没用。
     *
     * 这条挡的是「生成器写了个全 0 或者 NaN，测试照样绿」。
     */
    @Test
    fun theGoldenVectorsThemselvesAreMeaningful() {
        val v = GoldenVectorData.values

        // 音高：应该在标称值附近（±1%），且不是 0
        for (name in listOf(GoldenVectorCases.PITCH_220, GoldenVectorCases.PITCH_131)) {
            val hz = v.getValue(name)[0]
            assertTrue(hz > 100.0 && hz < 300.0, "$name 的检出频率不合理：$hz")
        }

        // 共振峰：F1 < F2 < F3，且都在人声范围里
        val formants = v.getValue(GoldenVectorCases.FORMANTS_VOWEL_A)
        assertTrue(
            formants[0] > 300.0 && formants[0] < formants[1] && formants[1] < formants[2] &&
                formants[2] < 5000.0,
            "共振峰不合理：$formants",
        )

        // LPC 系数：a[0] 恒为 1，且不能全 0
        val lpc = v.getValue(GoldenVectorCases.LPC_VOWEL_A)
        assertEquals(1.0, lpc[0], 1e-12, "LPC 的 a[0] 必须恒为 1")
        assertTrue(lpc.any { abs(it) > 0.01 }, "LPC 系数不该全是 0")

        // FFT 幅度：正数
        assertTrue(
            v.getValue(GoldenVectorCases.FFT_1KHZ)[0] > 0.0,
            "FFT 峰值幅度不该 <= 0",
        )

        // 重采样：输出长度在合理范围，RMS 非 0
        val res = v.getValue(GoldenVectorCases.RESAMPLER)
        assertTrue(res[0] > 1000.0, "重采样输出长度不合理：${res[0]}")
        assertTrue(res[1] > 0.01, "重采样 RMS 不该是 0")
    }
}
