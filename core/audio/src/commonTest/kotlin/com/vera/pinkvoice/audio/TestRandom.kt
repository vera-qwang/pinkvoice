package com.vera.pinkvoice.audio

/**
 * 测试用的**确定性**伪随机数发生器。
 *
 * ## 为什么要自己写
 *
 * 两个原因，缺一不可：
 *
 * 1. `java.util.Random` 在 commonMain 里**不存在**（JVM 专有）；
 * 2. `kotlin.random.Random` 虽然跨平台，但**同一个种子在 JVM 和
 *    Kotlin/Native 上产生不同的序列** —— 那会让「同一份测试」在两个平台上
 *    跑出**不同的输入**，测的就不是同一件事了。
 *
 * 这个 LCG（Numerical Recipes 的参数）的结果只取决于种子，
 * **两个平台逐位一致**。
 *
 * ## 用法
 *
 * ```kotlin
 * val rnd = TestRandom(20261115)
 * val noise = FloatArray(16000) { rnd.nextFloat() * 0.2f - 0.1f }
 * ```
 *
 * 注意：测试里**尽量断言性质**（"白噪声不该产生高置信度音高"），
 * 而不是断言某个随机序列下的具体数字 —— 前者换平台、换种子都成立，
 * 后者一旦序列变了就得重新定基线。
 */
class TestRandom(seed: Long) {

    private var state: Long = seed

    /** 取下一个 31 位非负整数。 */
    private fun nextBits(): Int {
        state = state * 6364136223846793005L + 1442695040888963407L
        // 取高 31 位：非负，且避开低位最容易出现的规律性。
        return (state ushr 33).toInt()
    }

    /** [0, 1) 的浮点数。 */
    fun nextFloat(): Float = (nextBits() ushr 8) / (1 shl 24).toFloat()

    /** [0, 1) 的双精度浮点数。 */
    fun nextDouble(): Double = (nextBits() ushr 11).toDouble() / 9007199254740992.0

    /** [0, bound) 的整数。 */
    fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound 必须 > 0" }
        return nextBits() % bound
    }

    /** 随机布尔值。 */
    fun nextBoolean(): Boolean = (nextBits() and 1) == 1
}
