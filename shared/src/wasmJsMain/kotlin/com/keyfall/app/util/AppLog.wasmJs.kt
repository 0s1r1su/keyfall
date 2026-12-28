package com.keyfall.app.util

actual object AppLog {
    actual fun w(tag: String, msg: String, tr: Throwable?) {
        val suffix = if (tr != null) " — ${tr.message ?: tr::class.simpleName}" else ""
        WebHost.logWarn("W/$tag: $msg$suffix")
    }

    actual fun d(tag: String, msg: String) {
        WebHost.logDebug("D/$tag: $msg")
    }
}
