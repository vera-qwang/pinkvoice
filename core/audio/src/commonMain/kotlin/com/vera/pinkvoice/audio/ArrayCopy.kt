package com.vera.pinkvoice.audio

/**
 * `java.lang.System.arraycopy` 的跨平台等价物。
 *
 * ## 为什么不用 `kotlin.collections.copyInto`
 *
 * JVM 上 `copyInto` 内部**就是** `System.arraycopy`（kotlin-stdlib 的
 * `FloatArray.copyInto` 实现只有一行：`System.arraycopy(this, startIndex, destination, destinationOffset, endIndex - startIndex)`），
 * 行为完全一致。
 *
 * 但 Kotlin/Native 的实现对「区间非法」的处理与 JDK 不同（那边会 clamp，
 * JDK 是抛异常）。本工程里有几处**故意依赖**「长度非法就崩」来暴露并发 bug：
 *
 * ```
 * VoiceQualityAnalyzer.kt:
 *   条件用的是旧值（通过），长度用的是新值（负数）→ 崩溃。
 * ```
 *
 * 换成 clamp 会把「崩溃」变成「静默的错数据」—— 那比崩溃难查得多，
 * 而且会让两个平台的行为**不一样**。而这个工程的核心承诺就是
 * 「Android 与 iOS 用同一份实现、读数必须一致」。
 *
 * 所以这里自己实现一份：语义严格对齐 JDK 的 `System.arraycopy`，
 * **两个平台行为完全一致**，不依赖任何平台实现细节。
 *
 * ## 语义（对齐 JDK）
 *
 * - `length` 为负、偏移为负、源区间或目标区间越界 → 抛 [IndexOutOfBoundsException]
 *   （JDK 抛的是它的子类 `ArrayIndexOutOfBoundsException`，
 *   捕获 `IndexOutOfBoundsException` 在两边都成立）。
 * - 源与目标**重叠** → memmove 语义（不会覆盖还没读的源数据），
 *   与 JDK 一致。本工程有几处自重叠拷贝依赖它：
 *   滑窗搬移（[YinPitchDetector]）、重采样缓冲搬移（[Resampler16kTo11k]）、
 *   分析窗口搬移（[VoiceQualityAnalyzer]）。
 *
 * ## 重叠为什么要自己写循环
 *
 * 重叠时不能直接用 `copyInto` —— 平台的 `copyInto` 是否保证 memmove 语义
 * 属于实现细节，跨平台不能依赖。所以重叠这一支自己按方向拷贝：
 *
 * - 目标在源**前面** → 从前往后拷；
 * - 目标在源**后面** → 从后往前拷。
 *
 * 不重叠时用 `copyInto`（两个平台都映射到平台的 memcpy，快且无分配）。
 */

/** 拷贝 [length] 个元素：src[srcPos..] → dst[dstPos..]。 */
fun copyArray(src: ByteArray, srcPos: Int, dst: ByteArray, dstPos: Int, length: Int) {
    checkCopyBounds(src.size, srcPos, dst.size, dstPos, length)
    if (length == 0) return
    if (src === dst) {
        if (dstPos < srcPos) {
            for (i in 0 until length) dst[dstPos + i] = src[srcPos + i]
        } else if (dstPos > srcPos) {
            for (i in length - 1 downTo 0) dst[dstPos + i] = src[srcPos + i]
        }
        return
    }
    src.copyInto(dst, dstPos, srcPos, srcPos + length)
}

/** 拷贝 [length] 个元素：src[srcPos..] → dst[dstPos..]。 */
fun copyArray(src: FloatArray, srcPos: Int, dst: FloatArray, dstPos: Int, length: Int) {
    checkCopyBounds(src.size, srcPos, dst.size, dstPos, length)
    if (length == 0) return
    if (src === dst) {
        if (dstPos < srcPos) {
            for (i in 0 until length) dst[dstPos + i] = src[srcPos + i]
        } else if (dstPos > srcPos) {
            for (i in length - 1 downTo 0) dst[dstPos + i] = src[srcPos + i]
        }
        return
    }
    src.copyInto(dst, dstPos, srcPos, srcPos + length)
}

/** 拷贝 [length] 个元素：src[srcPos..] → dst[dstPos..]。 */
fun copyArray(src: DoubleArray, srcPos: Int, dst: DoubleArray, dstPos: Int, length: Int) {
    checkCopyBounds(src.size, srcPos, dst.size, dstPos, length)
    if (length == 0) return
    if (src === dst) {
        if (dstPos < srcPos) {
            for (i in 0 until length) dst[dstPos + i] = src[srcPos + i]
        } else if (dstPos > srcPos) {
            for (i in length - 1 downTo 0) dst[dstPos + i] = src[srcPos + i]
        }
        return
    }
    src.copyInto(dst, dstPos, srcPos, srcPos + length)
}

/**
 * 边界检查，语义对齐 JDK 的 `System.arraycopy`。
 *
 * JDK 的判定式是：
 * `length < 0 || srcPos < 0 || destPos < 0 || srcPos + length > src.length || destPos + length > dest.length`
 * —— 整数运算也一样会溢出，这里刻意保持一致（数组长度都是几十万级别，
 * 溢出不现实，但对齐语义更重要）。
 */
private fun checkCopyBounds(srcSize: Int, srcPos: Int, dstSize: Int, dstPos: Int, length: Int) {
    if (length < 0) {
        throw IndexOutOfBoundsException("arraycopy: length < 0: $length")
    }
    if (srcPos < 0 || dstPos < 0) {
        throw IndexOutOfBoundsException("arraycopy: negative offset: srcPos=$srcPos dstPos=$dstPos")
    }
    if (srcPos + length > srcSize) {
        throw IndexOutOfBoundsException("arraycopy: src range out of bounds: $srcPos + $length > $srcSize")
    }
    if (dstPos + length > dstSize) {
        throw IndexOutOfBoundsException("arraycopy: dst range out of bounds: $dstPos + $length > $dstSize")
    }
}
