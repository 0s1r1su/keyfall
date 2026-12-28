package com.keyfall.app.util

import platform.Foundation.NSLog

actual object AppLog {
    actual fun w(tag: String, msg: String, tr: Throwable?) {
        if (tr != null) {
            NSLog("W/$tag: $msg — ${tr.message ?: tr::class.simpleName}")
        } else {
            NSLog("W/$tag: $msg")
        }
    }

    actual fun d(tag: String, msg: String) {
        NSLog("D/$tag: $msg")
    }
}
