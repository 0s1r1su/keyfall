package com.keyfall.app.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

/** Shared Keyfall app version string displayed in settings & update checks. */
const val KEYFALL_VERSION_NAME: String = "2.0.0"

expect val ioDispatcher: CoroutineDispatcher

expect fun currentTimeMillis(): Long

expect fun nanoTime(): Long

expect fun currentMonth1Based(): Int

expect fun randomUuidShort(len: Int = 8): String

expect class PlatformLock() {
    inline fun <T> withLock(block: () -> T): T
}

/** Pure-Kotlin US-locale 1-decimal formatter (e.g. `1.2`). */
fun format1f(value: Float): String {
    if (!value.isFinite()) return "0.0"
    val neg = value < 0f
    val scaled = (abs(value.toDouble()) * 10.0).roundToLong()
    val whole = scaled / 10L
    val frac = scaled % 10L
    return if (neg && scaled != 0L) "-$whole.$frac" else "$whole.$frac"
}

/** Pure-Kotlin US-locale 2-decimal formatter (e.g. `1.25`). */
fun format2f(value: Float): String {
    if (!value.isFinite()) return "0.00"
    val neg = value < 0f
    val scaled = (abs(value.toDouble()) * 100.0).roundToLong()
    val whole = scaled / 100L
    val frac = scaled % 100L
    val fracStr = if (frac < 10L) "0$frac" else "$frac"
    return if (neg && scaled != 0L) "-$whole.$fracStr" else "$whole.$fracStr"
}

/** Formats duration seconds as `m:ss`. */
fun formatDurationMmSs(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val m = safe / 60
    val s = safe % 60
    return if (s < 10) "$m:0$s" else "$m:$s"
}

/** Pure-Kotlin fallback short hex ID generator. */
internal fun fallbackRandomHex(len: Int): String {
    val chars = "0123456789abcdef"
    val sb = StringBuilder(len)
    repeat(len.coerceAtLeast(1)) {
        sb.append(chars[Random.nextInt(chars.length)])
    }
    return sb.toString()
}
