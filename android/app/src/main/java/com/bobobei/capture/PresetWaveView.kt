// BoboBei Console · 预设整理、适配与实现署名：epiphanyovo-1
// 来源及签名见 assets/traditional/provenance.json。用户自建预设不在署名范围内。
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.util.Locale

/** 独立采样器只读取当前设置，不改变正在播放的相位或随机序列。 */
class PresetWaveView(context: Context, mode: TraditionalMode, limits: TraditionalLevels,
                     private val caption: String? = null) : View(context) {
    var cursorMs: Long? = null
        set(value) {
            field = value
            invalidate()
        }
    private val path = Path()
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val channels = listOf("吮吸", "震动", "电流")
    private val colors = intArrayOf(R.color.suction, R.color.vibration, R.color.electric).map(context::getColor)
    private val muted = context.getColor(R.color.muted)
    private val span = mode.durationMs ?: when (mode.id) {
        9 -> 2400L
        11, 22 -> 12000L
        15 -> 4800L
        44 -> 6000L
        45 -> 10500L
        else -> mode.s.optLong("period_ms", 0L).takeIf { it > 0 }
            ?: (mode.s.optJSONArray("points")?.length() ?: 12) * mode.tickMs.toLong()
    }
    private val note = caption ?: if (mode.v.optString("type").startsWith("random")) "随机节奏示例" else "当前设置"
    private val series = Array(3) { IntArray((span / 10).toInt() + 1) }
    private val peaks: List<Int>

    init {
        val preview = PresetRuntime(mode, 0L, seed = 131L)
        for (i in series[0].indices) {
            val sample = preview.sample((i * 10L).coerceAtMost(span - 1), limits)
            series[0][i] = sample.suction
            series[1][i] = sample.vibration
            series[2][i] = sample.electric
        }
        peaks = series.map { it.maxOrNull() ?: 0 }
        contentDescription = "$note · ${seconds(span)} 秒，" +
            channels.indices.joinToString("，") { "${channels[it]}峰值 ${peaks[it]}" }
    }

    private fun seconds(ms: Long) = String.format(Locale.US, "%.2f", ms / 1000.0).trimEnd('0').trimEnd('.')

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((360 * dp).toInt(), widthMeasureSpec),
            resolveSize((286 * dp).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val left = 24 * dp
        val right = width - left
        val bottom = height - 30 * dp
        val row = (bottom - 8 * dp) / 3
        val scale = peaks.maxOrNull()?.coerceAtLeast(1) ?: 1
        if (row < 26 * dp || right <= left) return
        for (c in channels.indices) {
            val base = 8 * dp + (c + 1) * row
            val top = base - row + 26 * dp
            paint.style = Paint.Style.FILL
            paint.textSize = 13 * dp
            paint.color = colors[c]
            paint.textAlign = Paint.Align.LEFT
            canvas.drawText(channels[c], left, top - 7 * dp, paint)
            paint.textAlign = Paint.Align.RIGHT
            paint.color = muted
            paint.textSize = 12 * dp
            canvas.drawText(if (peaks[c] == 0) "无输出" else "峰值  ${peaks[c]}", right, top - 7 * dp, paint)
            paint.color = context.getColor(R.color.grid)
            paint.strokeWidth = dp
            for (i in 0..4) {
                val x = left + (right - left) * i / 4
                canvas.drawLine(x, top, x, base, paint)
            }
            canvas.drawLine(left, base, right, base, paint)
            path.rewind()
            val data = series[c]
            for (i in data.indices) {
                val x = left + (right - left) * i / data.lastIndex
                val y = base - (base - top) * data[i] / scale
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            paint.color = colors[c]
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.7f * dp
            paint.strokeJoin = Paint.Join.ROUND
            canvas.drawPath(path, paint)
            path.lineTo(right, base)
            path.lineTo(left, base)
            path.close()
            paint.style = Paint.Style.FILL
            paint.alpha = 30
            canvas.drawPath(path, paint)
            cursorMs?.let { ms ->
                val index = (ms.coerceIn(0, span) / 10).toInt()
                val x = left + (right - left) * index / data.lastIndex
                val y = base - (base - top) * data[index] / scale
                paint.color = context.getColor(R.color.cursor)
                paint.strokeWidth = dp
                canvas.drawLine(x, top, x, base, paint)
                paint.color = colors[c]
                canvas.drawCircle(x, y, 3.5f * dp, paint)
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText(data[index].toString(), width / 2f, top - 7 * dp, paint)
            }
        }
        paint.color = muted
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText("0 秒", left, bottom + 20 * dp, paint)
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(note, width / 2f, bottom + 20 * dp, paint)
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${seconds(span)} 秒", right, bottom + 20 * dp, paint)
    }
}
