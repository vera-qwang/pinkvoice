package com.vera.pinkvoice.audio

import platform.Foundation.NSLog

/**
 * iOS 实现：落到系统日志（Xcode console / Console.app 里能看到）。
 *
 * 用 `NSLog` 而不是 `print`：`NSLog` 会带上时间戳和进程名，
 * 在真机上手动连着 Xcode 看时好定位得多；而且它不会被 release 构建优化掉。
 */
actual object DspLog {
    actual fun d(tag: String, msg: String) {
        NSLog("[%@] %@", tag, msg)
    }
}
