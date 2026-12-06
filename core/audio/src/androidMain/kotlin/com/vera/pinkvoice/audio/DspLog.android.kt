package com.vera.pinkvoice.audio

import android.util.Log

/** Android 实现：落到 logcat。 */
actual object DspLog {
    actual fun d(tag: String, msg: String) {
        Log.d(tag, msg)
    }
}
