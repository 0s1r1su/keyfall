package com.keyfall.app.util

/**
 * Multiplatform logging wrapper.
 * Delegates to `android.util.Log` on Android (safely ignoring unmocked JVM test stubs)
 * and `NSLog` on iOS.
 */
expect object AppLog {
    fun w(tag: String, msg: String, tr: Throwable? = null)
    fun d(tag: String, msg: String)
}
