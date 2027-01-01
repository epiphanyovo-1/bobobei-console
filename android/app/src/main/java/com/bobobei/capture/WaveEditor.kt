// BoboBei Console · 预设整理、适配与实现署名：epiphanyovo-1
// 来源及签名见 assets/traditional/provenance.json。用户自建预设不在署名范围内。
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.animation.ValueAnimator
import android.content.Context
import android.view.animation.LinearInterpolator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.InputFilter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.roundToInt

private class TrackPlot(context: Context, val drawPoints: Boolean = false) : View(context) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trace = Path()
    var track = WaveTrack()
    var span = 5000L
    var channel = 0
    var changed: (List<Int>) -> Unit = {}
    private val colors = listOf(R.color.suction, R.color.vibration, R.color.electric)
    private val pad = 10 * d

    override fun onDraw(c: Canvas) {
        val w = width - 2 * pad
        val h = height - 2 * pad
        paint.style = Paint.Style.FILL
        paint.color = context.getColor(R.color.bg)
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 10*d, 10*d, paint)
        paint.strokeWidth = d
        paint.color = context.getColor(R.color.grid)
        for (i in 0..10) c.drawLine(pad+w*i/10, pad, pad+w*i/10, pad+h, paint)
        for (i in 0..2) c.drawLine(pad, pad+h*i/2, pad+w, pad+h*i/2, paint)
        val color = context.getColor(colors[channel])
        if (drawPoints) {
            paint.color = color
            paint.strokeWidth = 2*d
            var prev = 0f
            track.points.forEachIndexed { i, value ->
                val x = pad+w*i/10
                val y = pad+h*(100-value)/100
                if (i > 0) c.drawLine(x-w/10, prev, x, y, paint)
                c.drawCircle(x, y, 4*d, paint)
                prev = y
            }
            return
        }
        fun line(gated: Boolean) {
            trace.reset()
            for (i in 0..500) {
                val t = (span*i/500).coerceAtMost(span-1)
                val v = if (gated && t % TraditionalCustomEngine.E_PERIOD_MS >= TraditionalCustomEngine.E_ON_MS)
                    0 else track.value(t, span, 100)
                val x = pad+w*i/500
                val y = pad+h*(100-v)/100
                if (i == 0) trace.moveTo(x,y) else trace.lineTo(x,y)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.8f*d
            paint.color = color
            if (channel == 2 && !gated) paint.alpha = 88
            c.drawPath(trace, paint)
        }
        line(false)
        if (channel == 2) line(true)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!drawPoints) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent.requestDisallowInterceptTouchEvent(true)
                val i = ((e.x-pad)*10/(width-2*pad)).roundToInt().coerceIn(0,10)
                val v = (100-(e.y-pad)*100/(height-2*pad)).roundToInt().coerceIn(0,100)
                changed(track.points.toMutableList().apply { set(i,v) })
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}

class WaveEditor(private val ctx: Context, private val original: WavePreset?,
                 private val names: Set<String>, private val limits: TraditionalLevels, private val saved: () -> Unit) {
    private val store = WaveStore(ctx)
    private var channel = 0
    private var span = original?.span ?: 5000L
    private val tracks = original?.tracks?.toMutableList() ?: mutableListOf(
        WaveTrack(), WaveTrack(WaveShape.TRIANGLE, 40, 8), WaveTrack(WaveShape.OFF, 25, 4))
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val channelNames = listOf("吮吸","震动","电流")
    private val colors = listOf(R.color.suction, R.color.vibration, R.color.electric)
    private fun dp(n: Int) = (n*ctx.resources.displayMetrics.density).roundToInt()
    private fun text(s: String, size: Float = 13f) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(ctx.getColor(R.color.muted))
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun row() = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        body.addView(this, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun showPreview(draft: WavePreset) {
        val panel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val useLimits = CheckBox(ctx).apply {
            text = "按主页强度预览"
            setTextColor(ctx.getColor(R.color.text))
        }
        val chart = FrameLayout(ctx)
        val controls = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20),0,dp(20),0)
        }
        val play = MaterialButton(ctx).apply {
            cornerRadius = dp(12)
            setPadding(0,0,0,0)
        }
        val seek = SeekBar(ctx).apply {
            max = draft.span.toInt()
            contentDescription = "预览进度"
        }
        val clock = text("",13f).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        controls.addView(play,dp(68),dp(48))
        controls.addView(seek,LinearLayout.LayoutParams(0,dp(48),1f))
        controls.addView(clock,dp(56),dp(48))
        panel.addView(text("仅屏幕模拟，不会启动设备或保存修改。").apply {
            setPadding(dp(24),dp(6),dp(24),dp(4))
        })
        panel.addView(chart,MATCH_PARENT,dp(286))
        panel.addView(controls,MATCH_PARENT,WRAP_CONTENT)
        panel.addView(useLimits, LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply {
            marginStart = dp(18)
        })
        fun redraw() {
            val scaled = useLimits.isChecked
            val levels = if (scaled) limits else TraditionalLevels(100,100,100)
            val caption = if (scaled) "主页强度" else "设计振幅 %"
            chart.removeAllViews()
            chart.addView(PresetWaveView(ctx, draft.mode(), levels, caption).apply {
                cursorMs = seek.progress.toLong()
            },MATCH_PARENT,MATCH_PARENT)
        }
        redraw()
        useLimits.setOnCheckedChangeListener { _,_ -> redraw() }
        fun position(ms: Int) {
            (chart.getChildAt(0) as PresetWaveView).cursorMs = ms.toLong()
            clock.text = String.format(Locale.US, "%.2f s", ms / 1000.0)
        }
        val animation = ValueAnimator.ofInt(0,seek.max).apply {
            duration = draft.span
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { seek.progress = it.animatedValue as Int }
        }
        fun pause() {
            animation.cancel()
            play.text = "播放"
        }
        fun start() {
            val from = seek.progress
            play.text = "暂停"
            animation.start()
            animation.currentPlayTime = from.toLong()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) {
                if (user) pause()
                position(p)
            }
            override fun onStartTrackingTouch(b: SeekBar) = pause()
            override fun onStopTrackingTouch(b: SeekBar) = Unit
        })
        play.setOnClickListener { if (animation.isStarted) pause() else start() }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("${draft.title} · 预览")
            .setView(ScrollView(ctx).apply { addView(panel) })
            .setPositiveButton("返回编辑",null).create()
        dialog.setOnDismissListener { animation.cancel() }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = animation.cancel()
        })
        dialog.show()
        position(0)
        start()
    }

    fun show() {
        body.setPadding(dp(20),dp(4),dp(20),dp(8))
        val title = EditText(ctx).apply {
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(16))
            hint = "预设名称"
            setText(original?.title ?: "")
            textSize = 16f
        }
        val header = row()
        header.addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))
        header.addView(MaterialButton(ctx).apply {
            text = "预览"
            cornerRadius = dp(12)
            setPadding(0,0,0,0)
            setOnClickListener {
                val name = title.text.toString().trim().ifEmpty { "未命名预设" }
                showPreview(WavePreset(original?.id ?: 0, name, span, tracks.toList()))
            }
        }, dp(76), dp(48))
        val tabs = row()
        val buttons = channelNames.map { name ->
            MaterialButton(ctx).apply {
                text = name
                textSize = 14f
                cornerRadius = dp(12)
                setPadding(0,0,0,0)
                tabs.addView(this, LinearLayout.LayoutParams(0,dp(50),1f).apply { setMargins(dp(2),0,dp(2),0) })
            }
        }
        val plot = TrackPlot(ctx)
        body.addView(plot,MATCH_PARENT,dp(100))
        val summary = text("",12f)
        body.addView(summary,MATCH_PARENT,WRAP_CONTENT)
        val shape = MaterialButton(ctx).apply { cornerRadius = dp(10) }
        body.addView(shape,MATCH_PARENT,dp(50))
        val hint = text("拖动 11 个节点绘制一个周期",12f)
        body.addView(hint,MATCH_PARENT,WRAP_CONTENT)
        val points = TrackPlot(ctx,true)
        body.addView(points,MATCH_PARENT,dp(115))

        var syncing = false
        val sliders = listOf("单轮时长", "频率", "振幅", "占空比").map { name ->
            val r = row()
            val label = text(name)
            r.addView(label,dp(62),dp(46))
            val bar = SeekBar(ctx).apply { contentDescription = name }
            r.addView(bar, LinearLayout.LayoutParams(0,dp(46),1f))
            val value = text("").apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END }
            r.addView(value,dp(62),dp(46))
            Triple(label,bar,value)
        }
        val help = text("",12f)
        body.addView(help,MATCH_PARENT,WRAP_CONTENT)

        fun refresh() {
            syncing = true
            val t = tracks[channel]
            val line = t.shape == WaveShape.LINE
            val color = ctx.getColor(colors[channel])
            buttons.forEachIndexed { i, b ->
                b.setBackgroundColor(if (i == channel) color else ctx.getColor(R.color.control_surface))
                b.setTextColor(ctx.getColor(if (i == channel) R.color.bg else R.color.text))
            }
            for (view in listOf(plot,points)) {
                view.channel = channel
                view.track = t
                view.span = span
                view.invalidate()
            }
            points.visibility = if (line) View.VISIBLE else View.GONE
            hint.visibility = points.visibility
            shape.text = "波形    ${t.shape.label}   ▾"
            shape.setBackgroundColor(ctx.getColor(R.color.control_surface))
            shape.setTextColor(color)
            summary.text = "0 – ${span/1000.0} 秒    ·    " + if (channel == 2)
                "浅色为包络，亮色为短脉冲" else "振幅按主页强度缩放"
            fun bind(i: Int, max: Int, progress: Int, label: String, visible: Boolean = true) {
                val (_, bar, value) = sliders[i]
                (bar.parent as View).visibility = if (visible) View.VISIBLE else View.GONE
                bar.max = max
                bar.progress = progress
                bar.progressTintList = android.content.res.ColorStateList.valueOf(color)
                bar.thumbTintList = bar.progressTintList
                value.text = label
                value.setTextColor(color)
            }
            bind(0,9,(span/500).toInt()-1,"${span/1000.0} 秒")
            sliders[1].first.text = if (line) "重复次数" else "频率"
            if (line) bind(1,4,t.repeats-1,"${t.repeats} 次")
            else bind(1,28,t.tenthsHz-2,"${t.tenthsHz/10.0} Hz",t.shape != WaveShape.OFF && t.shape != WaveShape.FLAT)
            bind(2,100,t.amplitude,"${t.amplitude}%", t.shape != WaveShape.OFF)
            bind(3,80,t.width-10,"${t.width}%", t.shape == WaveShape.PULSE)
            help.text = when {
                t.shape == WaveShape.OFF -> "此通道已关闭。选择波形即可启用。"
                channel == 2 -> "需在主页调高电流强度。每 0.5 秒仅前 0.12 秒允许输出，部分波峰可能被截断。"
                line -> String.format(Locale.US,"折线频率 %.2f Hz · 单轮时长三路共用。", t.repeats*1000.0/span)
                else -> "单轮时长三路共用。到达末尾后从头循环。"
            }
            syncing = false
        }
        buttons.forEachIndexed { i,b -> b.setOnClickListener { channel = i; refresh() } }
        shape.setOnClickListener {
            val all = WaveShape.values()
            MaterialAlertDialogBuilder(ctx).setTitle("选择波形")
                .setItems(all.map { it.label }.toTypedArray()) { _, i ->
                    tracks[channel] = tracks[channel].copy(shape = all[i])
                    refresh()
                }.show()
        }
        points.changed = { tracks[channel] = tracks[channel].copy(points = it); refresh() }
        sliders.forEachIndexed { i, (_,bar,_) ->
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) {
                    if (!user || syncing) return
                    val t = tracks[channel]
                    when (i) {
                        0 -> span = (p+1)*500L
                        1 -> tracks[channel] = if (t.shape == WaveShape.LINE) t.copy(repeats = p+1) else t.copy(tenthsHz = p+2)
                        2 -> tracks[channel] = t.copy(amplitude = p)
                        3 -> tracks[channel] = t.copy(width = p+10)
                    }
                    refresh()
                }
                override fun onStartTrackingTouch(b: SeekBar) = Unit
                override fun onStopTrackingTouch(b: SeekBar) = Unit
            })
        }
        refresh()
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (original == null) "新建预设" else "编辑预设")
            .setView(ScrollView(ctx).apply { addView(body) })
            .setNegativeButton("取消",null).setPositiveButton("保存",null)
        if (original != null) builder.setNeutralButton("删除",null)
        val dialog = builder.show()
        dialog.getButton(-1).setOnClickListener {
            val name = title.text.toString().trim()
            if (name.isBlank() || name in names) {
                title.error = if (name.isBlank()) "请输入名称" else "已有同名预设"
                title.requestFocus()
                return@setOnClickListener
            }
            val id = original?.id ?: ((store.load().maxOfOrNull { it.id } ?: 999)+1)
            store.save(WavePreset(id,name,span,tracks.toList()))
            saved()
            dialog.dismiss()
        }
        if (original != null) dialog.getButton(-3).setOnClickListener {
            MaterialAlertDialogBuilder(ctx).setTitle("删除「${original.title}」？")
                .setNegativeButton("取消",null).setPositiveButton("删除") { _,_ ->
                    store.remove(original.id)
                    saved()
                    dialog.dismiss()
                }.show()
        }
    }
}
