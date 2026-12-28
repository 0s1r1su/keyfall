package com.keyfall.app.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.Calendar
import java.util.UUID

actual val ioDispatcher: CoroutineDispatcher = Dispatchers.IO

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun nanoTime(): Long = System.nanoTime()

actual fun currentMonth1Based(): Int = Calendar.getInstance().get(Calendar.MONTH) + 1

actual fun randomUuidShort(len: Int): String =
    UUID.randomUUID().toString().replace("-", "").take(len.coerceAtLeast(1))

actual class PlatformLock actual constructor() {
    val monitor = Any()

    actual inline fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}
