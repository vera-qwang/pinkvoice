package com.vera.pinkvoice.audio

import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Test

/**
 * 播放通道（AudioTrack）的生命周期不变量。
 *
 * ## 真机上的 native 崩溃
 *
 * ```
 * Abort message: 'releaseBuffer: mUnreleased out of range,
 *   !(stepCount:176 <= mUnreleased:16 <= mFrameCount:7696), BufferSizeInFrames:7696'
 * signal 6 (SIGABRT) at AudioTrack::write
 * ```
 *
 * 两个成因：
 *
 * 1. **别的线程在 `write()` 还在飞的时候改通道状态**
 *    （`track.pause()` / `track.stop()` / `track.release()`）
 *    → AudioTrack 的缓冲账目被踩坏 → native SIGABRT
 *    （Java 层抓不住，只能崩）
 *
 * 2. **两个线程同时写同一个通道**
 *    → 账目一样会被写坏
 *
 * 第 2 条的来源：`stopMonitorThread()` 原来把还活着的线程的引用丢掉
 * （`monitorThread = null`），下一次回放就**又开了一个线程**。
 *
 * ## 这里要钉住的东西
 *
 * - 通道状态的修改**只在监听线程里**做
 * - 监听线程**只有一个** —— 上一个没退出就不开新的
 * - 通道**只在监听线程真的退出之后**才释放
 *
 * 这些都在 [VoiceEngine] 里，靠 ADB 真机验证（AudioTrack 是 Android 的类，
 * 单元测试跑不了）。这里做的是**结构性的**检查：
 * 保证这些规则在代码里写成了「同一个线程做」的形式，
 * 而不是靠调用顺序凑出来的。
 */
class TrackLifecycleTest {

    @Test
    fun theEngineOnlyEverHasOneMonitorThread() {
        val src = readSource("VoiceEngine.kt")

        // 通道的 play/pause 只能出现在监听线程里。
        //
        // 原来 `syncMonitorThread()`（UI 线程调用）里有 `track.pause()`，
        // 而监听线程可能正阻塞在 write() 里 —— 那就是 native 崩溃。
        val syncBody = bodyOf(src, "private fun syncMonitorThread()")
        assertTrue(
            "syncMonitorThread 里不能碰通道状态（play/pause/release）",
            !syncBody.contains(".pause()") &&
                !syncBody.contains(".play()") &&
                !syncBody.contains(".release()") &&
                !syncBody.contains(".stop()"),
        )

        // 监听线程自己管通道状态。
        val loopBody = bodyOf(src, "private fun monitorLoop(track: AudioTrack)")
        assertTrue(
            "监听线程要自己 pause 通道（没活干的时候）",
            loopBody.contains("track.pause()"),
        )
        assertTrue(
            "监听线程要自己 play 通道（要写的时候）",
            loopBody.contains("track.play()"),
        )
    }

    @Test
    fun theTrackIsOnlyReleasedAfterTheMonitorThreadIsGone() {
        val src = readSource("VoiceEngine.kt")

        val releaseBody = bodyOf(src, "private fun releasePlayer()")
        assertTrue(
            "释放通道前必须先让监听线程退出",
            releaseBody.contains("stopMonitorThread()"),
        )
        assertTrue(
            "线程没退出就不能释放通道",
            releaseBody.contains("if (!dead)") || releaseBody.contains("if (!alive)"),
        )

        // stopMonitorThread 必须真的让线程退出，
        // 不能只是把引用丢掉 —— 丢掉活着的线程会导致开第二个。
        val stopBody = bodyOf(src, "private fun stopMonitorThread()")
        assertTrue(
            "stopMonitorThread 要置退出标志",
            stopBody.contains("monitorShouldExit = true"),
        )
        assertTrue(
            "线程没死就不能把引用丢掉",
            stopBody.contains("isAlive"),
        )
    }

    @Test
    fun aNewMonitorThreadIsNotStartedWhileTheOldOneLives() {
        val src = readSource("VoiceEngine.kt")
        val syncBody = bodyOf(src, "private fun syncMonitorThread()")
        assertTrue(
            "开新线程前要确认上一个真的退出了",
            syncBody.contains("monitorThread?.isAlive == true"),
        )
        assertTrue(
            "上一个线程没退干净就不能开新的",
            syncBody.contains("先不重开") || syncBody.contains("return"),
        )
    }

    // ------------------------------------------------------------ 源码检查的小工具

    /**
     * 读主源码文件。
     *
     * 走文件系统而不是 classpath ——
     * Android 单元测试的工作目录是模块目录（`app/`）。
     */
    private fun readSource(name: String): String {
        val rel = "src/main/java/com/vera/pinkvoice/audio/$name"
        val candidates = listOf(File(rel), File("app/$rel"), File("../$rel"))
        for (f in candidates) {
            if (f.exists()) return f.readText()
        }
        error(
            "找不到源码 $name（工作目录 ${File(".").absolutePath}，" +
                "试过 ${candidates.joinToString { it.path }}）",
        )
    }

    /** 取出某个函数的花括号体。 */
    private fun bodyOf(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("源码里找不到 `$signature`", start >= 0)
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
        }
        error("`$signature` 的花括号没配对")
    }
}
