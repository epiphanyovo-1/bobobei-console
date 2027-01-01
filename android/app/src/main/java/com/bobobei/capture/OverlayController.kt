// BoboBei Console · Android 声控实现署名：epiphanyovo-1
// 签名清单见 assets/audio/provenance.json
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context
import android.content.res.Configuration
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 悬浮控制窗：始终浮在音乐 App 上方。
 * 折叠时是一条显示三路输出的小胶囊；点一下展开为带实时条形图与“停止声控 / 全部停止”的面板。
 * 拖动标题栏可以移动。悬浮窗本身不采集音频，只负责交互与显示。
 */
class OverlayController(
    context: Context,
    private val onStopAudio: () -> Unit,
    private val onStopAll: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val app = context.applicationContext as BoboApp
    private val prefs = app.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private fun themedContext(): Context {
        val mask = if (app.dayMode) Configuration.UI_MODE_NIGHT_NO else Configuration.UI_MODE_NIGHT_YES
        return app.createConfigurationContext(Configuration().apply { uiMode = mask })
    }
    private var scoped = themedContext()
    private val appearanceChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (added && key == "day") {
            val old = params
            hide()
            scoped = themedContext()
            if (!Settings.canDrawOverlays(scoped)) return@OnSharedPreferenceChangeListener
            runCatching { show() }.onFailure { return@OnSharedPreferenceChangeListener }
            params?.let { p ->
                if (old != null) {
                    p.x = old.x
                    p.y = old.y
                    p.width = old.width
                    body?.visibility = if (expanded) View.VISIBLE else View.GONE
                    root?.let { runCatching { wm.updateViewLayout(it, p) } }
                }
            }
        }
    }

    private fun dp(v: Number): Int = (v.toFloat() * density + 0.5f).toInt()

    private var root: LinearLayout? = null
    private var header: LinearLayout? = null
    private var body: LinearLayout? = null
    private var dotView: View? = null
    private var titleView: TextView? = null
    private var statusView: TextView? = null
    private val valueViews = ArrayList<TextView>(3)
    private val bars = ArrayList<LevelBarView>(3)
    private var params: WindowManager.LayoutParams? = null
    private var added = false
    private var expanded = true
    private var lastState = ControlSnapshot()
    private var lastCapture = CaptureUiState()

    private val cText get() = scoped.getColor(R.color.text)
    private val cMuted get() = scoped.getColor(R.color.muted)
    private val cFaint get() = scoped.getColor(R.color.faint)
    private val cSuction get() = scoped.getColor(R.color.suction)
    private val cVibration get() = scoped.getColor(R.color.vibration)
    private val cElectric get() = scoped.getColor(R.color.electric)
    private val cAccent get() = scoped.getColor(R.color.accent)
    private val cDanger get() = scoped.getColor(R.color.danger)
    private val cAmber get() = scoped.getColor(R.color.vibration)
    private val cOk get() = scoped.getColor(R.color.ok)

    fun show() {
        if (added) return
        check(Settings.canDrawOverlays(scoped)) { "未授予悬浮窗权限" }
        valueViews.clear()
        bars.clear()
        val built = build()
        wm.addView(built, params)
        added = true
        prefs.registerOnSharedPreferenceChangeListener(appearanceChanged)
        render(lastState, lastCapture)
    }

    fun hide() {
        if (!added) return
        val view = root
        added = false
        prefs.unregisterOnSharedPreferenceChangeListener(appearanceChanged)
        if (view != null) {
            try { wm.removeView(view) } catch (_: Exception) { }
        }
    }

    fun update(state: ControlSnapshot, capture: CaptureUiState) {
        lastState = state
        lastCapture = capture
        if (added) render(state, capture)
    }

    private fun build(): LinearLayout {
        val (sw, _) = screenSize()
        val p = WindowManager.LayoutParams(
            dp(286),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = max(0, sw - dp(286) - dp(10))
            y = dp(170)
        }
        params = p

        val container = LinearLayout(scoped).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(scoped.getColor(R.color.surface), 22f, scoped.getColor(R.color.divider), 1f)
            setPadding(dp(15), dp(11), dp(15), dp(13))
            elevation = dp(14).toFloat()
            clipToOutline = true
        }
        root = container

        val head = LinearLayout(scoped).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header = head

        val dot = View(scoped).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9))
            background = oval(cSuction)
        }
        dotView = dot
        head.addView(dot)

        val title = TextView(scoped).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
            setTextColor(cText)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            text = "啵啵贝 · 声控中"
        }
        titleView = title
        head.addView(title)

        val chevron = TextView(scoped).apply {
            setTextColor(cMuted)
            textSize = 16f
            text = "—"
            setPadding(dp(10), 0, dp(2), 0)
        }
        head.addView(chevron)
        container.addView(head)

        val bodyView = LinearLayout(scoped).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        body = bodyView

        val status = TextView(scoped).apply {
            setTextColor(cMuted)
            textSize = 10.5f
            text = "采集中"
        }
        statusView = status
        bodyView.addView(status)

        val labels = arrayOf("吮吸", "震动", "电流")
        val colors = intArrayOf(cSuction, cVibration, cElectric)
        for (i in 0..2) {
            val row = LinearLayout(scoped).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(9) }
            }
            val label = TextView(scoped).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setTextColor(colors[i])
                textSize = 12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                text = labels[i]
            }
            val value = TextView(scoped).apply {
                setTextColor(colors[i])
                textSize = 13f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                text = "0%"
            }
            row.addView(label)
            row.addView(value)
            bodyView.addView(row)
            valueViews.add(value)

            val bar = LevelBarView(scoped, colors[i]).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
                ).apply { topMargin = dp(4) }
            }
            bodyView.addView(bar)
            bars.add(bar)
        }

        val buttonRow = LinearLayout(scoped).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(13) }
        }
        val stopBtn = pillButton("停止声控", scoped.getColor(R.color.control_surface), cText).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
            setOnClickListener { onStopAudio() }
        }
        val allBtn = pillButton("全部停止", cDanger, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            setOnClickListener { onStopAll() }
        }
        buttonRow.addView(stopBtn)
        buttonRow.addView(allBtn)
        bodyView.addView(buttonRow)

        val hint = TextView(scoped).apply {
            setTextColor(cFaint)
            textSize = 9.5f
            gravity = Gravity.CENTER_HORIZONTAL
            text = "拖动标题移动 · 点标题收起"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        bodyView.addView(hint)
        container.addView(bodyView)

        head.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var moved = false

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                val p = params ?: return false
                val r = root ?: return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = p.x
                        startY = p.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                        if (moved) {
                            val (sw, sh) = screenSize()
                            val w = if (r.width > 0) r.width else dp(286)
                            val h = if (r.height > 0) r.height else dp(120)
                            p.x = (startX + dx).coerceIn(0, max(0, sw - w))
                            p.y = (startY + dy).coerceIn(0, max(0, sh - h))
                            if (added) {
                                try { wm.updateViewLayout(r, p) } catch (_: Exception) { }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!moved && event.actionMasked == MotionEvent.ACTION_UP) toggle()
                    }
                    else -> return false
                }
                return true
            }
        })
        return container
    }

    private fun toggle() {
        expanded = !expanded
        val p = params ?: return
        val r = root ?: return
        body?.visibility = if (expanded) View.VISIBLE else View.GONE
        val (sw, _) = screenSize()
        if (expanded) {
            p.width = dp(286)
            p.x = min(p.x, max(0, sw - dp(286)))
        } else {
            p.width = dp(204)
            p.x = min(p.x, max(0, sw - dp(204)))
        }
        if (added) {
            try { wm.updateViewLayout(r, p) } catch (_: Exception) { }
        }
        render(lastState, lastCapture)
    }

    private fun render(state: ControlSnapshot, capture: CaptureUiState) {
        if (!added) return
        val lv = state.levels
        val arr = intArrayOf(lv.suction, lv.vibration, lv.electric)
        for (i in 0..2) {
            valueViews.getOrNull(i)?.text = "${arr[i]}%"
            bars.getOrNull(i)?.setFraction(arr[i] / 100f)
        }
        val connected = state.linkConnected && state.deviceReady
        val dotColor = when {
            !connected -> cAmber
            capture.running -> cOk
            else -> cAmber
        }
        dotView?.background = oval(dotColor)
        titleView?.text = if (expanded) {
            val mode = if (capture.mode == CaptureMode.MIC) "麦克风拾音" else "系统声控"
            "啵啵贝 · $mode"
        } else {
            "声控 ${arr[0]}·${arr[1]}·${arr[2]}"
        }
        val status = buildString {
            append(
                when {
                    capture.running -> "采集中"
                    capture.starting -> "正在启动…"
                    else -> "已停止"
                }
            )
            append(" · ")
            append(if (connected) (if (state.mode == ControlMode.LOCAL) "直连蓝牙" else "服务器已同步") else "等待连接")
            if (state.audioActive) {
                append(" · 主持：")
                append(state.audioBy ?: "—")
                if (state.audioMine && state.mode == ControlMode.REMOTE) append("（本机）")
            }
        }
        statusView?.apply {
            text = status
            setTextColor(if (!connected) cAmber else cMuted)
        }
    }

    private fun pillButton(text: String, bgColor: Int, textColor: Int): TextView = TextView(scoped).apply {
        gravity = Gravity.CENTER
        this.text = text
        textSize = 12.5f
        setTextColor(textColor)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        background = roundedBg(bgColor, 12f, 0, 0f)
        isClickable = true
        isFocusable = true
    }

    private fun roundedBg(color: Int, radiusDp: Float, strokeColor: Int, strokeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 用 maximumWindowMetrics（整个显示区域）而不是 currentWindowMetrics：
            // 在自由窗口 / 桌面模式下后者可能只返回 App 窗口大小，会让悬浮窗在收起→展开时跳位置。
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }
}

/** 圆角水平强度条，用于悬浮窗。 */
class LevelBarView(context: Context, private val barColor: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f

    fun setFraction(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped != fraction) {
            fraction = clamped
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        paint.color = context.getColor(R.color.divider)
        canvas.drawRoundRect(RectF(0f, 0f, w, h), r, r, paint)
        if (fraction > 0f) {
            paint.color = barColor
            val fw = max(w * fraction, h)
            canvas.drawRoundRect(RectF(0f, 0f, fw, h), r, r, paint)
        }
    }
}
