@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.keyfall.app.util

import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSDate
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970
import platform.QuartzCore.CACurrentMediaTime

actual fun currentTimeMillis(): Long =
    (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun nanoTime(): Long =
    (CACurrentMediaTime() * 1_000_000_000.0).toLong()

actual fun currentMonth1Based(): Int =
    NSCalendar.currentCalendar.component(NSCalendarUnitMonth, fromDate = NSDate()).toInt()

actual fun randomUuidShort(len: Int): String =
    NSUUID().UUIDString.replace("-", "").lowercase().take(len.coerceAtLeast(1))

actual class PlatformLock actual constructor() {
    val recursiveLock = NSRecursiveLock()

    actual inline fun <T> withLock(block: () -> T): T {
        recursiveLock.lock()
        return try {
            block()
        } finally {
            recursiveLock.unlock()
        }
    }
}
