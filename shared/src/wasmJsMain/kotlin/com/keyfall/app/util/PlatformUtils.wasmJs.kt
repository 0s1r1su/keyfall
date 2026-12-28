package com.keyfall.app.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

actual val ioDispatcher: CoroutineDispatcher = Dispatchers.Default

actual fun currentTimeMillis(): Long = WebHost.nowMs()

actual fun nanoTime(): Long = WebHost.perfNowNs()

actual fun currentMonth1Based(): Int = WebHost.currentMonth1Based()

actual fun randomUuidShort(len: Int): String = fallbackRandomHex(len)

actual class PlatformLock actual constructor() {
    actual inline fun <T> withLock(block: () -> T): T = block()
}
