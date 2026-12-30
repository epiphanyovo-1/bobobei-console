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
    val key: String,
    val name: String,
    val category: String,
    val loop: Boolean,
    val durationMs: Long?,
    val punishment: Boolean,
    val interactive: Boolean,
    val modifier: Boolean,
    val s: JSONObject,
    val v: JSONObject,
    val e: JSONObject,
) {
    /** 预设按钮文字：去掉名称中（）里的补充说明（完整名称仍用于状态与无障碍描述）。 */
    val displayName: String get() = name.replace(Regex("（[^）]*）"), "").replace(Regex("\\([^)]*\\)"), "").trim()
    val effectiveDurationMs: Long?
        get() = when {
            interactive -> null
            durationMs != null -> durationMs
            modifier -> 650L
            else -> null
        }
}

/** 读取 assets/traditional/modes.json（与《啵啵贝 Pro 运行模式参数手册 v1》内嵌 JSON 一致）。 */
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
                        key = m.optString("key"),
                        name = m.getString("name"),
                        category = m.optString("category"),
                        loop = m.optBoolean("loop", false),
                        durationMs = if (m.has("duration_ms") && !m.isNull("duration_ms")) m.getLong("duration_ms") else null,
                        punishment = m.optBoolean("punishment", false),
                        interactive = m.optBoolean("interactive", false),
                        modifier = m.optBoolean("modifier", false),
                        s = m.getJSONObject("s"),
                        v = m.getJSONObject("v"),
                        e = m.getJSONObject("e"),
                    )
                )
            }
            list.sortBy { it.id }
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

/**
 * 单个预设模式的运行时采样器。时间以 elapsedRealtime 毫秒计；输出按手册参考标定：
 * 日常 D吸20 / D震30；惩罚 P吸45 / P震70（不缩放）；可选 E C电8，且 requires_opt_in 默认关闭。
 */
class PresetRuntime(
    val mode: TraditionalMode,
    val startElapsedMs: Long,
    val optInElectric: Boolean = false,
    seed: Long = System.nanoTime(),
) {
    private val rng = Random(seed)
    private var releaseAtElapsedMs: Long? = null
    private val sparsePulses = ArrayList<Pulse>()
    private var nextSparseStartMs = -1L
    private val burstPulses = ArrayList<Pulse>()
    private var burstCursorMs = 0L
    private var burstInitialized = false
    private val bernPulses = ArrayList<Pulse>()
    private var bernNextTick = 0L

    private data class Pulse(val startMs: Long, val endMs: Long, val level: Double)

    val isInteractive: Boolean get() = mode.interactive
    val releaseAtMs: Long? get() = releaseAtElapsedMs
    fun isReleasing(nowElapsedMs: Long): Boolean = releaseAtElapsedMs != null && !isEnded(nowElapsedMs)

    fun release(nowElapsedMs: Long) {
        if (mode.interactive && releaseAtElapsedMs == null) {
            releaseAtElapsedMs = max(0L, nowElapsedMs - startElapsedMs)
        }
    }

    fun isEnded(nowElapsedMs: Long): Boolean {
        val elapsed = max(0L, nowElapsedMs - startElapsedMs)
        if (mode.interactive) {
            val rel = releaseAtElapsedMs ?: return false
            val drop = mode.s.optLong("release_drop_ms", 150L)
            return elapsed >= rel + drop
        }
        val dur = mode.effectiveDurationMs ?: return false
        return elapsed >= dur
    }

    fun sample(nowElapsedMs: Long): TraditionalLevels {
        val elapsed = max(0L, nowElapsedMs - startElapsedMs)
        if (isEnded(nowElapsedMs)) return TraditionalLevels.ZERO
        if (mode.interactive) return sampleInteractive(elapsed)
        if (mode.modifier) return sampleModifier(elapsed)
        val rawS = evalSuction(mode.s, elapsed, mode.loop)
        val rawV = evalVibration(mode.v, elapsed, mode.loop)
        val sVal = scaleSuction(rawS)
        val vVal = scaleVibration(rawV)
        val eVal = evalElectric(mode.e, elapsed, vVal)
        return TraditionalLevels(sVal, vVal, eVal)
    }

    private fun sampleInteractive(elapsed: Long): TraditionalLevels {
        val sDef = mode.s
        val from = sDef.optDouble("from", 4.0)
        val to = sDef.optDouble("to", 20.0)
        val rise = sDef.optLong("rise_ms", 2500L).coerceAtLeast(1L)
        val dropTo = sDef.optDouble("release_drop_to", 3.0)
        val dropMs = sDef.optLong("release_drop_ms", 150L).coerceAtLeast(1L)
        val rel = releaseAtElapsedMs
        if (rel == null) {
            val sRaw = from + (to - from) * min(1.0, elapsed.toDouble() / rise)
            return TraditionalLevels(scaleSuction(sRaw), 0, 0)
        }
        val dt = elapsed - rel
        if (dt >= dropMs) return TraditionalLevels.ZERO
        val atRelease = from + (to - from) * min(1.0, rel.toDouble() / rise)
        val sRaw = atRelease + (dropTo - atRelease) * (dt.toDouble() / dropMs)
        val vDef = mode.v
        val vDur = vDef.optLong("duration_ms", 150L)
        val vLevel = vDef.optDouble("level", 15.0)
        val vRaw = if (dt < vDur) vLevel else 0.0
        return TraditionalLevels(scaleSuction(sRaw), scaleVibration(vRaw), 0)
    }

    private fun sampleModifier(elapsed: Long): TraditionalLevels {
        val dur = mode.effectiveDurationMs ?: 650L
        if (elapsed >= dur) return TraditionalLevels.ZERO
        val sDef = mode.s
        val delta = sDef.optDouble("delta", 2.0)
        val swellDur = sDef.optLong("duration_ms", 400L).coerceAtLeast(1L)
        val swell = if (elapsed < swellDur) {
            val p = elapsed.toDouble() / swellDur
            delta * (1.0 - abs(2.0 * p - 1.0))
        } else 0.0
        val vRaw = evalEvents(mode.v.optJSONArray("events"), elapsed)
        return TraditionalLevels(scaleSuction(swell), scaleVibration(vRaw), 0)
    }

    // ------------------------------------------------------------ 吮吸包络
    private fun evalSuction(s: JSONObject, t: Long, loop: Boolean): Double {
        return when (s.optString("type")) {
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
    private fun evalVibration(v: JSONObject, t: Long, loop: Boolean): Double {
        return when (v.optString("type")) {
            "none" -> 0.0
            "seq" -> {
                val segs = v.optJSONArray("segments") ?: return 0.0
                var period = v.optLong("period_ms", 0L)
                if (period <= 0) {
                    var sum = 0L
                    for (i in 0 until segs.length()) sum += segs.optJSONArray(i)?.optLong(0, 0L) ?: 0L
                    period = sum.coerceAtLeast(1L)
                }
                val tt = if (loop) t % period else t % period // 非循环：填满 duration 后截断；sample 已保证 t < duration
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

    // ------------------------------------------------------------ 微电流（返回缩放后的实际值）
    private fun evalElectric(e: JSONObject, t: Long, vScaled: Int): Int {
        val type = e.optString("type")
        if (type == "off") return 0
        val requires = e.optBoolean("requires_opt_in", false)
        if (requires && !optInElectric) return 0
        return when (type) {
            "gate_sync_with_v" -> if (vScaled > 0) scaleElectric(e.optDouble("level", 0.0)) else 0
            "pulse_periodic" -> {
                val period = e.optLong("period_ms", 2000L).coerceAtLeast(1L)
                val dur = e.optLong("duration_ms", 120L)
                if (t % period < dur) scaleElectric(e.optDouble("level", 0.0)) else 0
            }
            else -> 0
        }
    }

    // ------------------------------------------------------------ 缩放 / 截断（手册参考标定）
    private fun scaleSuction(raw: Double): Int {
        val maxLevel = if (mode.punishment) P_SUCTION else D_SUCTION
        val scaled = if (mode.punishment) raw * P_SUCTION / REF_P_S else raw * D_SUCTION / REF_D_S
        return scaled.roundToInt().coerceIn(0, maxLevel.toInt().coerceAtMost(100))
    }

    private fun scaleVibration(raw: Double): Int {
        val maxLevel = if (mode.punishment) P_VIBRATION else D_VIBRATION
        val scaled = if (mode.punishment) raw * P_VIBRATION / REF_P_V else raw * D_VIBRATION / REF_D_V
        return scaled.roundToInt().coerceIn(0, maxLevel.toInt().coerceAtMost(100))
    }

    private fun scaleElectric(raw: Double): Int = (raw * C_ELECTRIC / REF_C_E).roundToInt().coerceIn(0, C_ELECTRIC.toInt())

    companion object {
        // 《啵啵贝 Pro 运行模式参数手册 v1》参考标定
        const val REF_D_S = 20.0
        const val REF_D_V = 30.0
        const val REF_P_S = 45.0
        const val REF_P_V = 70.0
        const val REF_C_E = 8.0
        const val D_SUCTION = 20.0
        const val D_VIBRATION = 30.0
        const val P_SUCTION = 45.0
        const val P_VIBRATION = 70.0
        const val C_ELECTRIC = 8.0
    }
}
