package com.vera.pinkvoice.audio

import android.media.AudioRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 采集线程的生命周期规则。
 *
 * ## 这里钉住的是什么
 *
 * 采集循环 break 出来有两条路，必须分开处理：
 *
 * 1. **正常停止**：用户按了停止，[VoiceEngine.stop] 先把 `running` 置成 false，
 *    采集线程下一轮看到 false 就退出 —— **不该报错**
 *    （用户自己知道停了，报错只会吓人）。
 * 2. **意外中断**：麦克风被别的应用抢走（`ERROR_DEAD_OBJECT`）
 *    或录音器失效（`ERROR_INVALID_OPERATION`），
 *    没有任何人叫停，`running` 还是 true —— **必须**发布错误状态，
 *    不然界面还显示"正在监听"，曲线冻住，用户完全不知道出了什么事。
 *
 * 另外：上一次采集线程还活着的时候**不能**开新的
 * （两个线程读同一个 AudioRecord，`stop()` 只会 join 其中一个）。
 *
 * 这些判断抽在 [CaptureLifecycle] 里 —— `AudioRecord` 是 Android 的类，
 * 单元测试里造不出来，但判断本身是最容易写错的地方，必须能被测到。
 */
class EngineLifecycleTest {

    @Test
    fun normalStopIsNotAnError() {
        // 用户按了停止 → stop() 先置 running = false → 采集线程看到 false 退出
        assertNull(
            "正常停止不该报错",
            CaptureLifecycle.errorMessage(running = false, readError = AudioRecord.ERROR_DEAD_OBJECT),
        )
        assertNull(
            "正常停止不该报错",
            CaptureLifecycle.errorMessage(running = false, readError = AudioRecord.ERROR_INVALID_OPERATION),
        )
    }

    @Test
    fun deadObjectWhileRunningIsReported() {
        val msg = CaptureLifecycle.errorMessage(
            running = true,
            readError = AudioRecord.ERROR_DEAD_OBJECT,
        )
        assertNotNull("麦克风被抢占必须报错", msg)
        assertTrue("文案要说清楚是麦克风的问题：$msg", msg!!.contains("麦克风"))
        assertTrue("文案要告诉用户已经停了：$msg", msg.contains("已停止监听"))
    }

    @Test
    fun invalidOperationWhileRunningIsReported() {
        val msg = CaptureLifecycle.errorMessage(
            running = true,
            readError = AudioRecord.ERROR_INVALID_OPERATION,
        )
        assertNotNull("录音器失效必须报错", msg)
        assertTrue("文案要告诉用户已经停了：$msg", msg!!.contains("已停止监听"))
    }

    @Test
    fun otherReadErrorsAreNotFatal() {
        // 0 和负的其它错误码都只是"这一块没数据"，继续读就行。
        assertNull(
            "其它错误不该中断采集",
            CaptureLifecycle.errorMessage(running = true, readError = 0),
        )
        assertNull(
            "其它错误不该中断采集",
            CaptureLifecycle.errorMessage(running = true, readError = -1),
        )
        assertNull(
            "其它错误不该中断采集",
            CaptureLifecycle.errorMessage(running = true, readError = -2),
        )
    }

    @Test
    fun aNewCaptureThreadNeedsThePreviousOneToBeDead() {
        assertFalse(
            "上一次采集线程还活着就不能开新的",
            CaptureLifecycle.canStartCapture(previousThreadAlive = true),
        )
        assertTrue(
            "上一次采集线程死了就能开新的",
            CaptureLifecycle.canStartCapture(previousThreadAlive = false),
        )
    }

    @Test
    fun theBusyMessageIsUserFacing() {
        assertTrue(
            "提示要说清楚是中文",
            CaptureLifecycle.CAPTURE_BUSY_MESSAGE.contains("采集线程"),
        )
        assertTrue(
            "提示要告诉用户怎么办",
            CaptureLifecycle.CAPTURE_BUSY_MESSAGE.contains("停止监听"),
        )
    }
}
