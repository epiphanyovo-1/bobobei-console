package com.bobobei.capture

import kotlin.math.roundToInt

internal object HeartLogic {
    const val STALE = 4000L
    fun decode(bytes: ByteArray?): Int? {
        if (bytes == null || bytes.size < 2) return null
        val flags = bytes[0].toInt() and 255
        if (flags and 6 == 4) return null
        val wide = flags and 1 != 0
        if (wide && bytes.size < 3) return null
        val high = if (wide) (bytes[2].toInt() and 255) shl 8 else 0
        return (high + (bytes[1].toInt() and 255)).takeIf { it in 30..250 }
    }

    // Linear on either side of the starting BPM. Limit upward steps only.
    fun level(base: Int, cap: Int, start: Int, bpm: Int, limit: Int, previous: Int): Int {
        if (bpm >= limit || start >= limit) return 0
        val target = if (bpm <= start) base * bpm.toDouble() / start
            else base + (cap - base) * (bpm - start).toDouble() / (limit - start)
        return target.roundToInt().coerceIn(0, minOf(cap, previous + 2))
    }
}
