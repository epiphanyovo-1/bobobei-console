// BoboBei Console · 预设整理、适配与实现署名：epiphanyovo-1
// 来源及签名见 assets/traditional/provenance.json。用户自建预设不在署名范围内。
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

enum class WaveShape(val label: String) {
    SINE("正弦波"), SQUARE("方波"), TRIANGLE("三角波"), SAW("锯齿波"),
    PULSE("脉冲"), LINE("折线"), FALL("反向锯齿"), STEPS("阶梯波"), FLAT("恒定"), OFF("关闭")
}

data class WaveTrack(
    val shape: WaveShape = WaveShape.SINE,
    val amplitude: Int = 50,
    val tenthsHz: Int = 4,
    val width: Int = 25,
    val repeats: Int = 1,
    val points: List<Int> = listOf(0, 20, 60, 100, 75, 50, 25, 60, 80, 30, 0)
) {
    fun value(ms: Long, span: Long, limit: Int): Int {
        val t = ms % span
        val x = if (shape == WaveShape.LINE) (t * repeats % span).toDouble() / span
            else (t * tenthsHz % 10000) / 10000.0
        val level = when (shape) {
            WaveShape.SINE -> (1 - cos(2 * PI * x)) / 2
            WaveShape.SQUARE -> if (x < 0.5) 1.0 else 0.0
            WaveShape.TRIANGLE -> 1 - abs(2 * x - 1)
            WaveShape.SAW -> x
            WaveShape.FALL -> 1 - x
            WaveShape.PULSE -> if (x * 100 < width) 1.0 else 0.0
            WaveShape.STEPS -> (x * 5).toInt() / 4.0
            WaveShape.FLAT -> 1.0
            WaveShape.OFF -> 0.0
            WaveShape.LINE -> {
                val u = x * points.lastIndex
                val i = u.toInt()
                (points[i] + (points[i + 1] - points[i]) * (u - i)) / 100.0
            }
        }
        return (level * amplitude / 100 * limit.coerceIn(0, 100)).roundToInt()
    }

    fun json() = JSONObject().put("shape", shape.name).put("amplitude", amplitude)
        .put("freq", tenthsHz).put("width", width).put("repeats", repeats).put("points", JSONArray(points))

    companion object {
        fun parse(o: JSONObject) = WaveTrack(
            WaveShape.valueOf(o.getString("shape")), o.getInt("amplitude").coerceIn(0, 100),
            o.getInt("freq").coerceIn(2, 30), o.getInt("width").coerceIn(10, 90),
            o.getInt("repeats").coerceIn(1, 5),
            List(11) { o.getJSONArray("points").getInt(it).coerceIn(0, 100) }
        )
    }
}

data class WavePreset(val id: Int, val title: String, val span: Long, val tracks: List<WaveTrack>) {
    fun sample(ms: Long, limits: TraditionalLevels): TraditionalLevels {
        val open = ms % TraditionalCustomEngine.E_PERIOD_MS < TraditionalCustomEngine.E_ON_MS
        return TraditionalLevels(
            tracks[0].value(ms, span, limits.suction),
            tracks[1].value(ms, span, limits.vibration),
            if (open) tracks[2].value(ms, span, limits.electric) else 0
        )
    }

    fun mode() = TraditionalMode(id, 100, 10, title, "user", true, span, JSONObject(), JSONObject(),
        "${span / 1000.0} 秒", this)

    fun json() = JSONObject().put("id", id).put("title", title).put("span", span)
        .put("tracks", JSONArray(tracks.map { it.json() }))

    companion object {
        fun parse(o: JSONObject): WavePreset {
            val id = o.getInt("id")
            val span = o.getLong("span")
            require(id >= 1000 && span in 500L..5000L && span % 500L == 0L)
            return WavePreset(id, o.getString("title"), span,
                List(3) { WaveTrack.parse(o.getJSONArray("tracks").getJSONObject(it)) })
        }
    }
}

class WaveStore(context: Context) {
    private val prefs = context.getSharedPreferences("wave_presets", Context.MODE_PRIVATE)
    fun load(): List<WavePreset> = prefs.all.values.mapNotNull {
        runCatching { WavePreset.parse(JSONObject(it as String)) }.getOrNull()
    }.sortedByDescending { it.id }

    fun save(wave: WavePreset) = prefs.edit().putString(wave.id.toString(), wave.json().toString()).apply()
    fun remove(id: Int) = prefs.edit().remove(id.toString()).apply()
}

