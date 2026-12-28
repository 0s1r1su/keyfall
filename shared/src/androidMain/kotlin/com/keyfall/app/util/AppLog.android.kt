package com.keyfall.app.util

import android.util.Log

actual object AppLog {
    actual fun w(tag: String, msg: String, tr: Throwable?) {
        try {
            if (tr != null) {
                Log.w(tag, msg, tr)
            } else {
                Log.w(tag, msg)
            }
        } catch (_: RuntimeException) {
            // android.util.Log is an unmocked stub in pure-JVM unit tests
        } catch (_: LinkageError) {
            // Fallback if android.util.Log is unavailable on JVM classpath
        }
    }

    actual fun d(tag: String, msg: String) {
        try {
            Log.d(tag, msg)
        } catch (_: RuntimeException) {
            // android.util.Log is an unmocked stub in pure-JVM unit tests
        } catch (_: LinkageError) {
            // Fallback if android.util.Log is unavailable on JVM classpath
        }
    }
}
