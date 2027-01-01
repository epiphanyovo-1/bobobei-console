// BoboBei Console · 预设整理、适配与实现署名：epiphanyovo-1
// 来源及签名见 assets/traditional/provenance.json。用户自建预设不在署名范围内。
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

data class TraditionalLevels(val suction: Int, val vibration: Int, val electric: Int) {
    companion object {
        val ZERO = TraditionalLevels(0, 0, 0)
    }
}

data class TraditionalMode(
    val id: Int,
    val reference: Int,
    val tickMs: Int,
    val name: String,
    val category: String,
    val loop: Boolean,
    val durationMs: Long?,
    val s: JSONObject,
    val v: JSONObject,
    val description: String,
    val wave: WavePreset? = null,
)

/** 数组顺序即面板顺序，旧预设保留手册编号。 */
object TraditionalModes {
    @Volatile
    private var cached: List<TraditionalMode>? = null

    fun load(context: Context): List<TraditionalMode> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val text = context.applicationContext.assets.open("traditional/modes.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(text)
            val arr = root.getJSONArray("modes")
            val list = ArrayList<TraditionalMode>(arr.length())
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                list.add(
                    TraditionalMode(
                        id = m.getInt("id"),
                        reference = m.optInt("reference", 20).coerceAtLeast(1),
                        tickMs = root.getInt("tick_ms").coerceAtLeast(1),
                        name = m.getString("name"),
                        category = m.optString("category"),
                        loop = m.optBoolean("loop", false),
                        durationMs = if (m.has("duration_ms") && !m.isNull("duration_ms")) m.getLong("duration_ms") else null,
                        s = m.getJSONObject("s"),
                        v = m.getJSONObject("v"),
                        description = m.optString("description", ""),
                    )
                )
            }
            cached = list
            return list
        }
    }
}

/**
 * 自定义传统模式：强度直接取用户滑杆（0..100）；频率 0=恒定，>0 映射为 0.2..10.0 Hz 的 50% 占空比方波。
 * 电击无频率：固定 120ms 通 / 380ms 断安全短脉冲。
 */
object TraditionalCustomEngine {
    const val E_PERIOD_MS = 500L
    const val E_ON_MS = 120L

    fun frequencyHz(freq: Int): Double =
        if (freq <= 0) 0.0 else 0.2 + (freq.coerceIn(1, 100) - 1) / 99.0 * 9.8

    fun frequencyLabel(freq: Int): String =
        if (freq <= 0) "0（恒定）" else String.format(java.util.Locale.US, "%.1f Hz", frequencyHz(freq))

    private fun pulsed(strength: Int, freq: Int, elapsed: Long): Int {
        val s = strength.coerceIn(0, 100)
        if (s == 0) return 0
        val hz = frequencyHz(freq)
        if (hz <= 0.0) return s
        val periodMs = 1000.0 / hz
        val phase = (elapsed % periodMs.toLong().coerceAtLeast(1L)) / periodMs
        return if (phase < 0.5) s else 0
    }

    fun sample(startElapsedMs: Long, nowElapsedMs: Long, cfg: TraditionalConfig): TraditionalLevels {
        val t = max(0L, nowElapsedMs - startElapsedMs)
        val c = cfg.normalized()
        val s = pulsed(c.customSuction, c.customSuctionFreq, t)
        val v = pulsed(c.customVibration, c.customVibrationFreq, t)
        val e = if (c.customElectric > 0 && (t % E_PERIOD_MS) < E_ON_MS) c.customElectric else 0
        return TraditionalLevels(s, v, e)
    }
}

/** 三通道共用 elapsedRealtime 时钟，改变强度不重置相位。 */
class PresetRuntime(
    val mode: TraditionalMode,
    val startElapsedMs: Long,
    seed: Long = System.nanoTime(),
) {
    private val rng = Random(seed)
    private val sparsePulses = ArrayList<Pulse>()
    private var nextSparseStartMs = -1L
    private val burstPulses = ArrayList<Pulse>()
    private var burstCursorMs = 0L
    private var burstInitialized = false
    private val bernPulses = ArrayList<Pulse>()
    private var bernNextTick = 0L

    private data class Pulse(val startMs: Long, val endMs: Long, val level: Double)

    fun sample(nowElapsedMs: Long, limits: TraditionalLevels): TraditionalLevels {
        val total = max(0L, nowElapsedMs - startElapsedMs)
        mode.wave?.let { return it.sample(total, limits) }
        // 固定时长的两路共用同一轮起点，随机和多周期预设沿用连续时钟。
        val elapsed = mode.durationMs?.takeIf { it > 0 }?.let { total % it } ?: total
        val rawS = evalSuction(mode.s, elapsed, mode.loop)
        val rawV = evalVibration(mode.v, elapsed)
        fun scale(x: Double, limit: Int) =
            (x * limit.coerceIn(0, 100) / mode.reference).roundToInt().coerceIn(0, 100)
        // 电流用独立时钟，跨越预设循环边界时不重新触发。
        val e = if (total % TraditionalCustomEngine.E_PERIOD_MS < TraditionalCustomEngine.E_ON_MS)
            limits.electric.coerceIn(0, 100) else 0
        return TraditionalLevels(scale(rawS, limits.suction), scale(rawV, limits.vibration), e)
    }

    // 在相邻采样点间线性插值。每通道独立循环，允许不同周期。
    private fun curve(channel: JSONObject, elapsed: Long): Double {
        val points = channel.getJSONArray("points")
        val count = points.length()
        val index = ((elapsed / mode.tickMs) % count).toInt()
        val fraction = (elapsed % mode.tickMs).toDouble() / mode.tickMs
        val start = points.getDouble(index)
        return start + (points.getDouble((index + 1) % count) - start) * fraction
    }

    private fun evalSuction(s: JSONObject, t: Long, loop: Boolean): Double {
        return when (s.optString("type")) {
            "curve" -> curve(s, t)
            "const" -> s.optDouble("level", 0.0)
            "sine" -> {
                val period = s.optLong("period_ms", 4000L).coerceAtLeast(1L)
                val mn = s.optDouble("min", 0.0)
                val mx = s.optDouble("max", mn)
                val phase = (t % period).toDouble() / period
                (mn + mx) / 2.0 + (mx - mn) / 2.0 * sin(2.0 * PI * phase)
            }
            "triangle" -> {
                val period = s.optLong("period_ms", 4000L).coerceAtLeast(1L)
                val mn = s.optDouble("min", 0.0)
                val mx = s.optDouble("max", mn)
                val phase = (t % period).toDouble() / period
                if (phase < 0.5) mn + (mx - mn) * (phase * 2.0) else mx - (mx - mn) * ((phase - 0.5) * 2.0)
            }
            "keyframes" -> {
                val frames = s.optJSONArray("keyframes") ?: return 0.0
                val period = s.optLong("period_ms", 0L)
                val tt = if (loop && period > 0) t % period else t
                evalKeyframes(frames, tt.toDouble())
            }
            "stairs" -> {
                val steps = s.optJSONArray("steps") ?: return 0.0
                var total = 0L
                for (i in 0 until steps.length()) {
                    val st = steps.optJSONArray(i) ?: continue
                    total += st.optLong(0, 0L)
                }
                val tt = if (loop && total > 0) t % total else t
                var acc = 0L
                var lastLevel = 0.0
                for (i in 0 until steps.length()) {
                    val st = steps.optJSONArray(i) ?: continue
                    val dur = st.optLong(0, 0L)
                    val level = st.optDouble(1, 0.0)
                    if (tt < acc + dur) return level
                    acc += dur
                    lastLevel = level
                }
                val tail = s.optJSONObject("tail")
                if (tail != null) {
                    val td = tail.optLong("duration_ms", 0L).coerceAtLeast(1L)
                    val to = tail.optDouble("to", 0.0)
                    val p = ((tt - acc).toDouble() / td).coerceIn(0.0, 1.0)
                    return lastLevel + (to - lastLevel) * p
                }
                lastLevel
            }
            "decay" -> {
                val from = s.optDouble("from", 0.0)
                val to = s.optDouble("to", 0.0)
                val dur = s.optLong("duration_ms", 1L).coerceAtLeast(1L)
                val p = (t.toDouble() / dur).coerceIn(0.0, 1.0)
                val base = from + (to - from) * p
                val rPeriod = s.optLong("ripple_period_ms", 0L)
                val depth = s.optDouble("ripple_depth_pct", 0.0)
                val ripple = if (rPeriod > 0) abs(from - to) * depth / 100.0 * sin(2.0 * PI * (t % rPeriod).toDouble() / rPeriod) else 0.0
                max(0.0, base + ripple)
            }
            else -> 0.0
        }
    }

    private fun evalKeyframes(frames: JSONArray, t: Double): Double {
        val n = frames.length()
        if (n == 0) return 0.0
        fun ft(i: Int) = frames.optJSONArray(i)?.optDouble(0, 0.0) ?: 0.0
        fun fl(i: Int) = frames.optJSONArray(i)?.optDouble(1, 0.0) ?: 0.0
        if (n == 1) return fl(0)
        if (t <= ft(0)) return fl(0)
        if (t >= ft(n - 1)) return fl(n - 1)
        // 同一时刻多帧：取最后一帧（相邻同 t 表示瞬时跳变）
        var exact = Double.NaN
        for (i in 1 until n) if (abs(ft(i) - t) < 1e-9) exact = fl(i)
        if (!exact.isNaN()) return exact
        for (i in 1 until n) {
            val t0 = ft(i - 1)
            val t1 = ft(i)
            if (t > t0 && t < t1) {
                val l0 = fl(i - 1)
                val l1 = fl(i)
                return l0 + (l1 - l0) * ((t - t0) / (t1 - t0))
            }
        }
        return fl(n - 1)
    }

    // ------------------------------------------------------------ 震动包络（返回原始值）
    private fun evalVibration(v: JSONObject, t: Long): Double {
        return when (v.optString("type")) {
            "curve" -> curve(v, t)
            "none" -> 0.0
            "seq" -> {
                val segs = v.optJSONArray("segments") ?: return 0.0
                var period = v.optLong("period_ms", 0L)
                if (period <= 0) {
                    var sum = 0L
                    for (i in 0 until segs.length()) sum += segs.optJSONArray(i)?.optLong(0, 0L) ?: 0L
                    period = sum.coerceAtLeast(1L)
                }
                val tt = t % period
                var acc = 0L
                for (i in 0 until segs.length()) {
                    val seg = segs.optJSONArray(i) ?: continue
                    val dur = seg.optLong(0, 0L)
                    if (tt < acc + dur) return seg.optDouble(1, 0.0)
                    acc += dur
                }
                0.0
            }
            "events" -> evalEvents(v.optJSONArray("events"), t)
            "random_sparse" -> evalRandomSparse(v, t)
            "random_burst" -> evalRandomBurst(v, t)
            "bernoulli" -> evalBernoulli(v, t)
            else -> 0.0
        }
    }

    private fun evalEvents(events: JSONArray?, t: Long): Double {
        if (events == null) return 0.0
        var sum = 0.0
        for (i in 0 until events.length()) {
            val ev = events.optJSONArray(i) ?: continue
            val start = ev.optLong(0, 0L)
            val dur = ev.optLong(1, 0L)
            val level = ev.optDouble(2, 0.0)
            if (t >= start && t < start + dur) sum += level
        }
        return sum
    }

    private fun randIn(arr: JSONArray?, defaultMin: Double, defaultMax: Double): Double {
        val a = arr?.optDouble(0, defaultMin) ?: defaultMin
        val b = arr?.optDouble(1, defaultMax) ?: defaultMax
        val lo = min(a, b)
        val hi = max(a, b)
        return lo + rng.nextDouble() * (hi - lo)
    }

    private fun prune(pulses: ArrayList<Pulse>, elapsed: Long) {
        if (pulses.size > 64) pulses.removeAll { it.endMs < elapsed - 1500L }
    }

    private fun activePulse(pulses: List<Pulse>, elapsed: Long): Double {
        var level = 0.0
        for (p in pulses) if (elapsed >= p.startMs && elapsed < p.endMs) level = max(level, p.level)
        return level
    }

    private fun evalRandomSparse(v: JSONObject, elapsed: Long): Double {
        val gaps = v.optJSONArray("gap_ms")
        val pulseMs = v.optLong("pulse_ms", 120L)
        val levels = v.optJSONArray("level")
        if (nextSparseStartMs < 0) nextSparseStartMs = randIn(gaps, 250.0, 1500.0).toLong().coerceAtLeast(1L)
        val horizon = elapsed + 5000L
        var guard = 0
        while (nextSparseStartMs <= horizon && guard++ < 200) {
            val level = randIn(levels, 5.0, 11.0)
            sparsePulses.add(Pulse(nextSparseStartMs, nextSparseStartMs + pulseMs, level))
            nextSparseStartMs += pulseMs + randIn(gaps, 250.0, 1500.0).toLong().coerceAtLeast(1L)
        }
        prune(sparsePulses, elapsed)
        return activePulse(sparsePulses, elapsed)
    }

    private fun evalRandomBurst(v: JSONObject, elapsed: Long): Double {
        val silence = v.optJSONArray("silence_ms")
        val counts = v.optJSONArray("burst_count")
        val pulseMs = v.optLong("pulse_ms", 120L)
        val intra = v.optLong("intra_gap_ms", 120L)
        val levels = v.optJSONArray("level")
        if (!burstInitialized) {
            burstInitialized = true
            burstCursorMs = 0L
        }
        val horizon = elapsed + 5000L
        var guard = 0
        while (burstCursorMs <= horizon && guard++ < 100) {
            val silenceMs = randIn(silence, 2000.0, 5000.0).toLong().coerceAtLeast(0L)
            val c0 = (counts?.optInt(0, 3) ?: 3).toDouble()
            val c1 = (counts?.optInt(1, 5) ?: 5).toDouble()
            val lo = min(c0, c1).toInt().coerceAtLeast(1)
            val hi = max(c0, c1).toInt().coerceAtLeast(lo)
            val count = lo + rng.nextInt(hi - lo + 1)
            var t = burstCursorMs + silenceMs
            var lastEnd = t
            for (i in 0 until count) {
                val level = randIn(levels, 8.0, 12.0)
                burstPulses.add(Pulse(t, t + pulseMs, level))
                lastEnd = t + pulseMs
                t += pulseMs + intra
            }
            burstCursorMs = lastEnd
            if (count <= 0) burstCursorMs += 1
        }
        prune(burstPulses, elapsed)
        return activePulse(burstPulses, elapsed)
    }

    private fun evalBernoulli(v: JSONObject, elapsed: Long): Double {
        val tickMs = v.optLong("tick_ms", 250L).coerceAtLeast(1L)
        val prob = v.optDouble("probability", 0.5).coerceIn(0.0, 1.0)
        val pulseMs = v.optLong("pulse_ms", 120L)
        val levels = v.optJSONArray("level")
        val horizon = elapsed + 5000L
        var guard = 0
        while (bernNextTick * tickMs <= horizon && guard++ < 400) {
            val start = bernNextTick * tickMs
            if (rng.nextDouble() < prob) {
                val level = randIn(levels, 6.0, 12.0)
                bernPulses.add(Pulse(start, start + pulseMs, level))
            }
            bernNextTick++
        }
        prune(bernPulses, elapsed)
        return activePulse(bernPulses, elapsed)
    }
}
