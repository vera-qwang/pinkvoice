package com.vera.pinkvoice.audio

import android.media.AudioRecord
import android.media.AudioTimestamp

/**
 * 读取 AudioRecord 的采集时间戳。
 *
 * ## 为什么不用反射
 *
 * 旧实现用反射去拿 `getTimestamp` 的两种签名，理由是"API 24~35 用单参、
 * API 34+ 用双参"。查过 AOSP 与 SDK 的 API 元数据之后发现，这个前提是错的：
 *
 * - `AudioRecord` **从来没有公开过单参的 `getTimestamp(AudioTimestamp)`**。
 *   Android 8.0 / 10 / 13 的框架源码里都只有双参版本；
 *   SDK 的 `api-versions.xml` 里也只有
 *   `getTimestamp(AudioTimestamp, int)`（标注 since=24）。
 *   → 旧代码里那条单参反射分支**永远拿到 null**，是纯负担，
 *   还得让 R8 写 keep 规则保命。
 * - 双参版本 `getTimestamp(AudioTimestamp, int timebase)` 从 **API 24** 起
 *   就是公开 API，`AudioTimestamp.TIMEBASE_MONOTONIC` 同样是 API 24 起就有。
 *   本工程的 minSdk 是 26 → **所有受支持的设备都能直接调**，
 *   不需要版本分支。
 *
 * ## 时间基准一致
 *
 * 显式传 MONOTONIC 得到的结果和旧实现**完全一致**：
 * 旧实现最终走的也是双参分支（单参分支永远是 null），
 * 传的也是同一个常量。MONOTONIC 就是 `System.nanoTime()` 用的那个时钟，
 * 所以拿到的 `nanoTime` 可以直接和系统时钟比。
 */
class TimestampProbe {

    /**
     * 读取成功返回 true。
     *
     * `getTimestamp` 返回 0 表示成功（`ERROR` / `ERROR_INVALID_OPERATION` 是负值）。
     *
     * 读不出来时**不能抛** —— 录音器状态异常时平台会抛异常，
     * 而调用方（采集线程）扛不住这个，抛出去就是整个采集停摆。
     */
    fun read(record: AudioRecord, out: AudioTimestamp): Boolean {
        return runCatching {
            record.getTimestamp(out, AudioTimestamp.TIMEBASE_MONOTONIC) == 0
        }.getOrDefault(false)
    }
}
