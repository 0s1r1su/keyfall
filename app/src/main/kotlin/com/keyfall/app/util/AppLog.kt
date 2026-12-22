package com.keyfall.app.util

import android.util.Log

/**
 * Pure-JVM-safe logging wrapper.
 * Delegates to [android.util.Log] on Android and safely ignores unmocked
 * Android stub exceptions/errors in pure-JVM unit tests.
 */
object AppLog {
    fun w(tag: String, msg: String, tr: Throwable? = null) {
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

    fun d(tag: String, msg: String) {
        try {
            Log.d(tag, msg)
        } catch (_: RuntimeException) {
            // android.util.Log is an unmocked stub in pure-JVM unit tests
        } catch (_: LinkageError) {
            // Fallback if android.util.Log is unavailable on JVM classpath
        }
    }
}
