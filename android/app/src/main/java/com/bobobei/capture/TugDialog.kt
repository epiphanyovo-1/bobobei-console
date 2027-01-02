package com.bobobei.capture

import android.app.Activity
import android.app.Dialog
import android.content.*
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*

class TugDialog(val screen:MainActivity, val app:BoboApp, val free:()->Boolean):Dialog(screen) {
    private val ui=Handler(Looper.getMainLooper())
    private val panel=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    private val settings=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    private val dual=CheckBox(context).apply { text="双啵啵贝 · 双方必须连接" }
    private val code=EditText(context).apply { hint="粘贴好友的拔河邀请"; setSingleLine() }
    private val info=TextView(context).apply { gravity=Gravity.CENTER; textSize=17f }
    private val arena=TugArena(context,app.dayMode)
    private val action=Button(context)
    private val sliders=mutableListOf<SeekBar>()
    private var round:TugRound?=null
    private var emitAt=0L
    private var ended=false
    private val log=MatchHistory(app,"猫狗拔河")
    private var owns=false
    private var invite=""
    private fun dp(x:Int)=(x*context.resources.displayMetrics.density).toInt()
    private val peach=screen.getColor(R.color.accent)
    private val textColorMain=screen.getColor(R.color.text)
    private val subtle=screen.getColor(R.color.muted)
    private val preferences=screen.getSharedPreferences("tug_style",Context.MODE_PRIVATE)
    private var avatar=preferences.getInt("skin",0).coerceIn(0,5)
    private val format=Regex("TUG[12]-[a-zA-Z0-9_-]{22}")
    private var qrDialog:androidx.appcompat.app.AlertDialog?=null
    private var filling=false
    private val start=Button(context)
    private val aqua=screen.getColor(R.color.suction)
    private val night=screen.getColor(R.color.bg)
    private val slate=screen.getColor(R.color.control_surface)
    private fun shape(fill:Int,r:Int)=android.graphics.drawable.GradientDrawable().apply {
        setColor(fill); cornerRadius=dp(r).toFloat()
    }
    private fun Button.decorate(primary:Boolean) {
        backgroundTintList=null
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff),shape(if(primary) peach else slate,16),null)
        setTextColor(if(primary) screen.getColor(R.color.on_accent) else textColorMain)
        setTypeface(null,Typeface.BOLD)
        textSize=16f
        minHeight=dp(48)
        layoutParams=LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) }
    }
    private fun label(s:String)=TextView(context).apply { text=s; textSize=14f; setTextColor(subtle) }
    private fun button(s:String, run:()->Unit)=Button(context).apply { text=s; decorate(s.startsWith("开局")); setOnClickListener { run() } }
    private fun ready()=app.ble.state.value.conn==BleConnState.READY &&
        app.controlSnapshot.value.let { it.linkConnected && it.deviceReady }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(false)
        panel.setPadding(dp(18),dp(14),dp(18),dp(12))
        window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        panel.background=shape(night,24)
        panel.addView(label("猫狗拔河     ·     双人赛").apply {
            textSize=21f; setTextColor(textColorMain); setTypeface(null,Typeface.BOLD)
            setPadding(0,0,0,dp(10))
        })
        info.setTextColor(aqua)
        info.setPadding(0,dp(8),0,dp(8))
        dual.setTextColor(textColorMain)
        dual.buttonTintList=android.content.res.ColorStateList.valueOf(aqua)
        code.setTextColor(textColorMain)
        code.setHintTextColor(subtle)
        action.decorate(true)
        action.textSize=20f
        settings.background=shape(screen.getColor(R.color.surface),16)
        settings.setPadding(dp(12),dp(10),dp(12),dp(12))
        panel.addView(arena,-1,dp(138))
        panel.addView(info)
        panel.addView(settings)
        val choices=mutableMapOf<Int,Button>()
        fun select(index:Int) {
            avatar=index
            preferences.edit().putInt("skin",index).apply()
            arena.pinkSkin=index
            arena.greenSkin=if(index%2==0) 1 else 0
            arena.invalidate()
            choices.forEach { (i,b) ->
                b.isSelected=i==index
                b.background=shape(if(i==index) peach else slate,12)
                b.setTextColor(if(i==index) screen.getColor(R.color.on_accent) else textColorMain)
            }
        }
        settings.addView(label("我的形象  ·  双方可选同款").apply { setTextColor(textColorMain) })
        for(row in 0..1) {
            val strip=LinearLayout(context)
            for(col in 0..2) {
                val i=row+col*2
                val choice=button(TugArena.names[i]) { select(i) }
                choice.setPadding(0,0,0,0)
                choice.textSize=14f
                choices[i]=choice
                strip.addView(choice,LinearLayout.LayoutParams(0,dp(44),1f).apply { setMargins(dp(2),dp(4),dp(2),0) })
            }
            settings.addView(strip)
        }
        select(avatar)
        settings.addView(label("20 秒内点击多者胜。单啵啵贝至少一方连接，双啵啵贝双方都要连接。"))
        settings.addView(dual)
        dual.isChecked=preferences.getBoolean("dual",false)
        dual.setOnCheckedChangeListener { _,checked ->
            preferences.edit().putBoolean("dual",checked).apply()
            if(!filling) { invite=""; code.setText("") } }
        code.addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun afterTextChanged(s:android.text.Editable?) {
                val raw=s.toString().trim()
                if(format.matches(raw)) {
                    filling=true
                    dual.isChecked=raw[3]=='2'
                    filling=false
                    if(raw!=invite) invite=""
                }
            }
        })
        for(i in 0..6) {
            if(i==0 || i==3) settings.addView(label(if(i==0) "点击强度" else "落败自动惩罚 · 仅本机").apply { setTypeface(null,Typeface.BOLD); textSize=16f; setTextColor(textColorMain); setPadding(0,dp(8),0,dp(4)) })
            val name=if(i==6) "时长 / 秒" else listOf("吮吸","震动","电流")[i%3]
            val row=LinearLayout(context).apply { gravity=Gravity.CENTER_VERTICAL }
            val tint=listOf(aqua,screen.getColor(R.color.vibration),screen.getColor(R.color.electric))[i%3]
            val value=label("").apply { setTextColor(tint) }
            row.addView(value,dp(110),-2)
            val bar=SeekBar(context).apply {
                progressTintList=android.content.res.ColorStateList.valueOf(tint)
                thumbTintList=progressTintList
                progressBackgroundTintList=android.content.res.ColorStateList.valueOf(if(app.dayMode) 0xffdedbe6.toInt() else 0xff464b63.toInt())
                max=when(i){ 2,5->15; 6->30; else->100 }
                min=if(i==6) 1 else 0
                progress=preferences.getInt("level$i",when(i){0,1,3,4->10;6->3;else->0}).coerceIn(min,max)
                fun refresh(){ value.text="$name  $progress"; if(sliders.size==7) refreshStart() }
                refresh()
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b:SeekBar,p:Int,u:Boolean){ preferences.edit().putInt("level$i",p).apply(); refresh() }
                    override fun onStartTrackingTouch(b:SeekBar) {}
                    override fun onStopTrackingTouch(b:SeekBar) {}
                })
            }
            sliders.add(bar)
            row.addView(bar,LinearLayout.LayoutParams(0,dp(38),1f))
            settings.addView(row)
        }
        settings.addView(label("房主生成二维码，好友扫码或识别截图。双方设置完成后分别开局，请勿公开邀请。"))
        settings.addView(button("生成房间二维码并复制邀请") {
            invite="TUG${if(dual.isChecked) 2 else 1}-"+PhoneLink.token()
            code.setText(invite)
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("拔河邀请",invite))
            val qr=ImageView(context).apply {
                adjustViewBounds=true
                maxHeight=dp(315)
                setImageBitmap(InviteQr.render(invite))
                contentDescription="拔河房间二维码"
            }
            qrDialog=androidx.appcompat.app.AlertDialog.Builder(screen)
                .setTitle(if(dual.isChecked) "双啵啵贝 · 拔河邀请" else "单啵啵贝 · 拔河邀请")
                .setMessage("邀请码已复制。好友可扫码或识别截图，返回后双方点开局。")
                .setView(qr).setPositiveButton("返回设置",null).show()
        })
        val join=LinearLayout(context)
        listOf("扫码加入","相册识别").forEachIndexed { i,title ->
            join.addView(button(title){ screen.readTugInvite(i==1) },
                LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(2),dp(6),dp(2),0) })
        }
        settings.addView(join)
        settings.addView(code)
        settings.addView(label("开局即同意按本机设置自动执行落败惩罚。三路设为 0 可关闭，随时可停止退出。").apply { setTextColor(peach) })
        start.decorate(true)
        start.setOnClickListener { begin() }
        settings.addView(start)
        refreshStart()
        action.visibility=View.GONE
        panel.addView(action,-1,dp(76))
        panel.addView(button("停止并退出") { dismiss() })
        setContentView(ScrollView(context).apply { addView(panel) })
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
        info.text=if(ready()) "本机已连接" else "本机未连接 · 可作为无设备玩家"
    }
    private fun refreshStart() {
        start.text=if(!ready()) "开局 · 无设备参赛" else if((3..5).none { level(it)>0 }) "开局 · 惩罚已关闭"
            else "开局 · 落败自动执行 ${level(6)} 秒"+ "\n" +"吮吸 ${level(3)}   震动 ${level(4)}   电流 ${level(5)}"
    }
    fun receiveCode(value:String?) {
        if(!isShowing || round!=null) return
        val raw=value?.trim().orEmpty()
        if(!format.matches(raw) || raw==invite) {
            Toast.makeText(screen,"请使用好友的拔河房间二维码",Toast.LENGTH_SHORT).show()
            return
        }
        code.setText(raw)
        Toast.makeText(screen,if(dual.isChecked) "双啵啵贝邀请已填入" else "单啵啵贝邀请已填入",Toast.LENGTH_SHORT).show()
        start.post { start.requestRectangleOnScreen(Rect(0,0,start.width,start.height)) }
    }
    fun background() { if(round!=null) dismiss() }
    private fun begin() {
        val raw=code.text.toString().trim()
        if(!format.matches(raw)) { code.error="请生成、扫码或粘贴拔河邀请"; return }
        val two=raw[3]=='2'
        if(!free()) { Toast.makeText(screen,"请切回直连本机，停止其他控制",Toast.LENGTH_SHORT).show(); return }
        val summary=start.text.toString()
        refreshStart()
        if(start.text.toString()!=summary) { Toast.makeText(screen,"设备状态已变化，请核对开局设置",Toast.LENGTH_SHORT).show(); return }
        owns=ready()
        if(two && !owns) { Toast.makeText(screen,"双啵啵贝需要先连接本机设备",Toast.LENGTH_SHORT).show(); return }
        val r=TugRound(invite==raw,two,owns,raw.drop(5),avatar)
        round=r
        settings.visibility=View.GONE
        arena.layoutParams.height=(panel.width-dp(36))*2/5
        arena.requestLayout()
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        r.launch()
        play(r)
    }
    private fun play(r:TugRound) {
        ended=false
        emitAt=0L
        arena.resetRound()
        action.visibility=View.VISIBLE
        action.text="用力拉！"
        action.stateListAnimator=null
        action.setOnClickListener {
            if(valid(r) && r.tap()) {
                action.scaleX=.96f
                action.scaleY=.90f
                action.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                val now=SystemClock.elapsedRealtime()
                if(owns && now>=emitAt) {
                    emitAt=now+250
                    app.ble.gamePulse(level(0),level(1),level(2),75L)
                }
                drawScore(r)
            }
        }
        tick(r)
    }
    private fun level(i:Int)=sliders[i].progress
    private fun valid(r:TugRound)=free() && (!r.equipped || ready())
    private fun drawScore(r:TugRound) {
        arena.pinkSkin=if(r.host) r.skin else r.opponentSkin
        arena.greenSkin=if(r.host) r.opponentSkin else r.skin
        arena.update(if(r.host) r.mine else r.other, if(r.host) r.other else r.mine,r.host,r.over())
    }
    private fun tick(r:TugRound) {
        if(ended) return
        if(!valid(r) || r.error.isNotEmpty()) {
            logScore(r,"中止"); log.finish(r.error.ifEmpty { "本机设备或控制状态变化" })
            finishRound(r,r.error.ifEmpty { "本机连接或控制状态变化，已取消" })
            r.close()
            return
        }
        val ms=r.remaining()
        val who=if(r.host) "粉队" else "青队"
        val mode=if(r.dual) "双啵啵贝" else "单啵啵贝"
        if(ms<23000) log.begin(r.number,r.dual,r.host,owns)
        action.isEnabled=ms in 1..20000
        action.alpha=if(action.isEnabled) 1f else .5f
        drawScore(r)
        info.text=when {
            ms==23000L -> "$mode · $who · 正在连接或等待好友"
            ms>20000 -> "第 ${r.number} 局 · $who · 准备 ${(ms-19001)/1000}"
            ms>0 -> "$who · 剩余 ${(ms+999)/1000} 秒\n我方 ${r.mine}   对方 ${r.other}"
            else -> "正在核对结果…"
        }
        if(r.over()) {
            val result=when { r.mine>r.other->"胜利"; r.mine==r.other->"平局"; else->"落败" }
            logScore(r,result)
            finishRound(r,"第 ${r.number} 局 · $who · $result   ${r.mine} ∶ ${r.other}")
            if(owns && r.mine<r.other && (3..5).any { level(it)>0 }) {
                if(!valid(r)) { dismiss(); return }
                log.penalty("${level(6)} 秒 · 吮吸 ${level(3)} / 震动 ${level(4)} / 电流 ${level(5)}")
                app.ble.gamePenalty(level(3),level(4),level(5),level(6)*1000L)
                monitor(r,SystemClock.elapsedRealtime()+level(6)*1000L)
            } else {
                log.finish()
                // Ignore rapid taps carried over from the last second of play.
                ui.postDelayed({ replay(r) },750)
            }
        } else ui.postDelayed({ tick(r) },80)
    }
    private fun monitor(r:TugRound,until:Long) {
        val left=until-SystemClock.elapsedRealtime()
        if(left<=0 || !valid(r)) {
            app.ble.stopGame()
            log.finish(if(left<=0) "已完成" else "设备状态变化")
            action.text="已停止"
            replay(r)
        } else {
            action.text="惩罚剩余 ${(left+999)/1000} 秒"
            ui.postDelayed({ monitor(r,until) },100)
        }
    }
    private fun finishRound(r:TugRound,message:String) {
        ended=true
        if(owns) app.ble.stopGame()
        action.isEnabled=false
        action.alpha=1f
        action.text="本局结束"
        info.text=message
    }
    private fun replay(r:TugRound) {
        if(!isShowing || round!==r || !ended) return
        if(!valid(r) || !r.available()) {
            action.isEnabled=false
            action.text=if(!valid(r)) "本机状态已变化，请重新建房" else "对方已离开或连接中断"
            r.close()
            return
        }
        if(r.advance()) {
            play(r)
            return
        }
        action.isEnabled=!r.requested
        action.text=when {
            r.requested -> "已准备 · 等待对方"
            r.peerRequested -> "再来一把 · 对方已准备"
            else -> "再来一把"
        }
        action.setOnClickListener {
            if(valid(r) && r.available()) {
                r.requestReplay()
                action.isEnabled=false
                action.text="已准备 · 等待对方"
            }
        }
        ui.postDelayed({ replay(r) },150)
    }
    private fun logScore(r:TugRound,result:String) {
        val team=if(r.host) "粉队" else "青队"
        log.score(result,"$team · 我方 ${r.mine} 次 / 对方 ${r.other} 次 · 相差 ${kotlin.math.abs(r.mine-r.other)} 次")
    }
    override fun dismiss() {
        round?.let { if(!ended) logScore(it,"中止") }
        log.finish("提前退出")
        qrDialog?.dismiss()
        ui.removeCallbacksAndMessages(null)
        round?.close()
        if(owns && round!=null) app.ble.stopGame()
        super.dismiss()
    }
}
