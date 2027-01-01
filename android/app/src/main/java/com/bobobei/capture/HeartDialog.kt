package com.bobobei.capture

import androidx.core.widget.doAfterTextChanged
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.*
import android.text.InputType
import android.view.*
import android.widget.*
import com.google.android.material.button.MaterialButton

internal class HeartDialog(
    private val host: MainActivity,
    private val app: BoboApp,
    private val record: (Long, String) -> Unit
) : Dialog(host, R.style.Theme_Bobo) {
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = host.getSharedPreferences("heart", Context.MODE_PRIVATE)
    private fun dp(n: Int) = (n * host.resources.displayMetrics.density).toInt()
    private fun now() = SystemClock.elapsedRealtime()
    private fun box(vertical: Boolean = true) = LinearLayout(host).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun label(value: String, size: Int = 14, color: Int = R.color.muted) = TextView(host).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(host.getColor(color))
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun button(title: String, action: () -> Unit) = MaterialButton(host).apply {
        text = title
        cornerRadius = dp(10)
        minHeight = dp(54)
        letterSpacing = 0f
        setOnClickListener { action() }
    }
    private fun weight(n: Float = 1f) = LinearLayout.LayoutParams(0, -2, n)
    private fun fill(top: Int = 0) = LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(top) }
    private fun shape(color: Int, radius: Int = 12) = android.graphics.drawable.GradientDrawable().apply {
        setColor(host.getColor(color))
        cornerRadius = dp(radius).toFloat()
    }
    private fun card() = box().apply {
        background = shape(R.color.surface, 16)
        setPadding(dp(14),dp(10),dp(14),dp(12))
    }
    private fun TextView.medium() = apply {
        typeface = android.graphics.Typeface.create("sans-serif-medium", 0)
        letterSpacing = 0f
    }
    private val channels = listOf("吮吸","震动","电流")
    private val colors = listOf(R.color.suction,R.color.vibration,R.color.electric)
    private fun channel(i: Int) = label(channels[i],15,R.color.text).medium().apply {
        val dot = shape(colors[i],4)
        dot.setBounds(0,0,dp(7),dp(7))
        setCompoundDrawables(dot,null,null,null)
        compoundDrawablePadding = dp(8)
    }
    private val fields = mutableListOf<EditText>()
    private fun input(title: String, initial: Int): EditText {
        val key = "value${fields.size}"
        return EditText(host).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
            textSize = 17f
            medium()
            setSingleLine()
            minHeight = dp(46)
            setPadding(dp(4),0,dp(4),0)
            backgroundTintList = null
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(R.color.bg,9).apply {
                    setStroke(dp(1),host.getColor(R.color.accent))
                })
                addState(intArrayOf(),shape(R.color.bg,9))
            }
            setText(prefs.getInt(key,initial).toString())
            setSelectAllOnFocus(true)
            contentDescription = title
            fields.add(this)
        }
    }
    private fun cell() = weight().apply { marginStart = dp(8) }
    private val panel = box().apply { isFocusableInTouchMode = true }
    private val settings = ScrollView(host)
    private val devices = box()
    private val status = label("等待手环连接",13)
    private val live = label("— bpm",32,R.color.accent).medium().apply {
        setPadding(0,0,0,0)
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,18,32,1,android.util.TypedValue.COMPLEX_UNIT_SP)
        maxLines = 1
    }
    private val result = label("",14,R.color.accent).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
        doAfterTextChanged { visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE }
    }
    private val runtime = ScrollView(host)
    private val clock = label("",48,R.color.text).medium().apply {
        gravity = Gravity.CENTER
        fontFeatureSettings = "tnum"
    }
    private val contextLine = label("",14).apply { gravity = Gravity.CENTER }
    private val remaining = meter(R.color.accent)
    private val bars = colors.map { meter(it) }
    private val values = colors.map { label("",16,R.color.text).medium() }
    private fun meter(tint: Int) = com.google.android.material.progressindicator.LinearProgressIndicator(host).apply {
        trackThickness = dp(6)
        trackCornerRadius = dp(3)
        trackColor = host.getColor(R.color.control_surface)
        setIndicatorColor(host.getColor(tint))
        max = 100
    }
    private val scanButton = button("搜索心率手环") { searchBand() }.apply {
        backgroundTintList = android.content.res.ColorStateList.valueOf(host.getColor(R.color.control_surface))
        setTextColor(host.getColor(R.color.text))
        setPadding(dp(12),0,dp(12),0)
        textSize = 13f
    }
    private fun searchBand() {
        if (!BoboBleManager.hasBlePermissions(host)) {
            status.text = "请先到连接设备页授予蓝牙权限"
        } else {
            devices.removeAllViews()
            last = 0
            live.text = "— bpm"
            result.text = ""
            band.search()
        }
    }

    private fun buildSettings() {
        panel.addView(devices)
        panel.addView(label("请在华为或小米手环上开启标准蓝牙心率广播。",13))
        panel.addView(card().apply {
            addView(box(false).apply {
                addView(label("输出强度",16,R.color.text).medium(),weight(1.1f))
                for (name in listOf("基础","上限"))
                    addView(label(name,13).apply { gravity = Gravity.CENTER },cell())
            })
            channels.forEachIndexed { i, name ->
                addView(box(false).apply {
                    addView(channel(i),weight(1.1f))
                    addView(input(name+"基础强度",if (i==2) 0 else 5),cell())
                    addView(input(name+"强度上限",if (i==2) 0 else 15),cell())
                },fill(6))
            }
            addView(label("吮吸、震动 0–100，电流短脉冲 0–15。上限设为 0 即关闭。",12),fill(5))
        },fill(6))
        panel.addView(box(false).apply {
            fun setting(title: String, unit: String, initial: Int) = card().apply {
                addView(label("$title  ·  $unit",14,if (title == "危险心率") R.color.heart_label else R.color.text).medium())
                addView(input("$title（$unit）",initial),fill(4))
            }
            addView(setting("时长","秒",60),weight())
            addView(setting("危险心率","bpm",150).apply { background = shape(R.color.heart_threshold_bg,16) },weight().apply { marginStart = dp(10) })
        },fill(12))
        panel.addView(label("以启动时的心率为基准，心率上升时逐步增强，下降时减弱。",13),fill(6))
        panel.addView(label("达到阈值、心率中断 4 秒或离开页面即停止。阈值最高 180，不代表安全心率。手环有延迟，不适请立即停止，必要时使用设备电源键。",13))
    }

    private fun buildRuntime() {
        val content = box()
        runtime.addView(content)
        content.addView(card().apply {
            addView(label("剩余时间",14).apply { gravity = Gravity.CENTER })
            addView(clock)
            addView(remaining,fill(8))
            addView(contextLine,fill(10))
        },fill(14))
        content.addView(card().apply {
            addView(box(false).apply {
                addView(label("实时强度",16,R.color.text).medium(),weight())
                addView(label("当前 / 上限",13))
            })
            channels.indices.forEach { i ->
                addView(box(false).apply {
                    addView(channel(i),weight())
                    addView(values[i])
                },fill(8))
                addView(bars[i],fill(4))
            }
            setPadding(dp(16),dp(12),dp(16),dp(22))
        },fill(14))
    }

    private fun renderRun(t: Long) {
        val seconds = (until-t+999)/1000
        val time = "%02d:%02d".format(java.util.Locale.ROOT,seconds/60,seconds%60)
        if (clock.text.toString() != time) clock.text = time
        remaining.progress = ((until-t)*100/(config[6]*1000L)).toInt()
        for (i in 0..2) {
            val cap = config[i*2+1]
            val value = if (cap == 0) "已关闭" else "${output[i]} / $cap"
            if (values[i].text.toString() != value) values[i].text = value
            bars[i].progress = if (cap == 0) 0 else output[i]*100/cap
        }
    }

    private val start = button("开始心动模式") { begin() }
    private val stop = button("紧急停止并归零") { finishRun("已紧急停止") }
    private val band = HeartBand(host, { status.text = it }, { title, select ->
        devices.addView(button(title) { devices.removeAllViews(); select() })
    }, ::onSample, ::onLost)
    private var bpm = 0
    private var last = 0L
    private var origin = 0
    private var began = 0L
    private var until = 0L
    private var next = 0L
    private var running = false
    private var config = emptyList<Int>()
    private var output = IntArray(3)
    private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val root = FrameLayout(host).apply { setBackgroundColor(host.getColor(R.color.bg)) }
        val body = box().apply { setPadding(dp(18),dp(8),dp(18),dp(12)) }
        val width = minOf(host.resources.displayMetrics.widthPixels, dp(580))
        root.addView(body, FrameLayout.LayoutParams(width, -1, Gravity.CENTER_HORIZONTAL))
        setContentView(root)
        window?.statusBarColor = host.getColor(R.color.bg)
        window?.navigationBarColor = host.getColor(R.color.bg)
        body.addView(box(false).apply {
            addView(label("心动模式",22,R.color.text).medium(),weight())
            addView(button("返回游戏") { dismiss() }.apply {
                setTextColor(host.getColor(R.color.muted))
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
                setPadding(dp(8),0,0,0)
            })
        })
        body.addView(box(false).apply {
            background = shape(R.color.surface,16)
            setPadding(dp(14),dp(10),dp(14),dp(10))
            addView(ImageView(host).apply {
                setImageResource(R.drawable.ic_heart_signal)
            },LinearLayout.LayoutParams(dp(34),dp(34)).apply { marginEnd = dp(12) })
            addView(box().apply {
                addView(live)
                addView(status)
            },weight())
            addView(scanButton)
        })
        body.addView(settings, LinearLayout.LayoutParams(-1,0,1f))
        settings.addView(panel)
        buildSettings()
        buildRuntime()

        body.addView(runtime, LinearLayout.LayoutParams(-1,0,1f))
        runtime.visibility = View.GONE
        body.addView(result)
        body.addView(start,fill(6))
        body.addView(stop.apply {
            visibility = View.GONE
            textSize = 18f
            minHeight = dp(72)
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(host.getColor(R.color.danger))
        })
        handler.post(tick)
    }

    private fun ready(): Boolean {
        val capture = app.captureState.value
        return app.controlMode.value == ControlMode.LOCAL && app.ble.state.value.conn == BleConnState.READY &&
            !capture.running && !capture.starting && !app.ble.state.value.audioActive
    }

    private fun onSample(value: Int, time: Long) {
        if (closed) return
        if (now() - time >= HeartLogic.STALE || (last != 0L && time - last >= HeartLogic.STALE)) {
            onLost("心率信号中断")
            return
        }
        if (running) app.history.rate(began,value)
        bpm = value
        last = time
        live.text = "$value bpm"
        status.text = "已收到手环心率"
        if (running && bpm >= config[7]) finishRun("已达到危险心率阈值，停止输出")
    }

    private fun onLost(reason: String) {
        finishRun(reason)
        last = 0
        devices.removeAllViews()
        live.text = "— bpm"
        status.text = reason
        band.close()
    }

    private fun begin() {
        if (running || closed || !start.isEnabled) return
        fun error(msg: String) { result.text = msg }
        val c = fields.map { it.text.toString().toIntOrNull() ?: -1 }
        if (c[7] !in 31..180) return error("危险心率须为 31–180 bpm")
        if (c[6] !in 1..3600) return error("持续时间须为 1–3600 秒")
        for (i in 0..4 step 2) {
            if (c[i+1] !in 0..(if (i == 4) 15 else 100) || c[i] !in 0..c[i+1])
                return error("请检查各路范围，基础强度不能超过上限")
        }
        if (c[1]+c[3]+c[5] == 0) return error("请至少启用一路")
        if (!ready()) return error("请先直连啵啵贝并停止声控")
        if (last == 0L || now() - last >= HeartLogic.STALE) return error("请先连接手环并等待有效心率")
        if (bpm >= c[7]) return error("已达到危险心率，禁止启动")
        prefs.edit().apply { c.forEachIndexed { i, value -> putInt("value$i", value) } }.apply()
        config = c
        origin = bpm
        output = IntArray(3) { c[it*2] }
        running = true
        began = app.history.begin()
        app.history.rate(began,origin)
        until = now() + c[6]*1000L
        result.text = ""
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings.visibility = View.GONE
        start.visibility = View.GONE
        scanButton.visibility = View.GONE
        contextLine.text = "起始 $origin bpm     ·     ${config[7]} bpm 停止"
        runtime.scrollTo(0,0)
        renderRun(now())
        runtime.visibility = View.VISIBLE
        stop.visibility = View.VISIBLE
        stop.requestFocus()
        host.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(stop.windowToken, 0)
        send(now())
    }

    private fun send(t: Long) {
        val duration = minOf(950L, until-t, last+HeartLogic.STALE-t)
        if (duration < 100) return
        app.ble.gamePulse(output[0],output[1],output[2],duration)
        next = t+700
    }

    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            val t = now()
            when {
                last != 0L && t-last >= HeartLogic.STALE -> onLost("心率信号中断")
                !running -> Unit
                !ready() -> finishRun("设备连接或声控状态变化，已停止")
                t >= until -> finishRun("时间到，已结束")
                else -> {
                    if (t >= next) {
                        for (i in 0..2) output[i] = HeartLogic.level(config[i*2], config[i*2+1], origin, bpm, config[7], output[i])
                        send(t)
                    }
                    renderRun(t)
                }
            }
            handler.postDelayed(this,100)
        }
    }

    private fun finishRun(reason: String) {
        if (!running) return
        running = false
        app.ble.stopGame()
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stop.visibility = View.GONE
        runtime.visibility = View.GONE
        scanButton.visibility = View.VISIBLE
        settings.visibility = View.VISIBLE
        // A second tap at the stop position must not restart the session.
        start.isEnabled = false
        handler.postDelayed({ start.isEnabled = true }, 1500)
        start.visibility = View.VISIBLE
        result.text = reason
        record(began,reason)
    }

    override fun dismiss() {
        if (!closed) {
            closed = true
            finishRun("离开心动模式")
            handler.removeCallbacksAndMessages(null)
            band.close()
        }
        super.dismiss()
    }
}
