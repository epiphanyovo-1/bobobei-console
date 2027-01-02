package com.bobobei.capture

import android.app.Activity
import android.app.Dialog
import android.content.*
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*

class PulseDialog(val screen:MainActivity, val app:BoboApp, val free:()->Boolean):Dialog(screen) {
    private val ui=Handler(Looper.getMainLooper())
    private val panel=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    private val settings=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    private val dual=CheckBox(context).apply { text="双啵啵贝 · 双方必须连接" }
    private val code=EditText(context).apply { hint="粘贴好友的脉冲对决邀请"; setSingleLine() }
    private val info=TextView(context).apply { gravity=Gravity.CENTER; textSize=17f }
    private var round:PulseRoom?=null
    private var owns=false
    private var invite=""
    private fun dp(x:Int)=(x*context.resources.displayMetrics.density).toInt()
    private val peach=screen.getColor(R.color.accent)
    private val textColorMain=screen.getColor(R.color.text)
    private val subtle=screen.getColor(R.color.muted)
    private val format=Regex("PCL[12]-[a-zA-Z0-9_-]{22}")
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
        panel.addView(label("脉冲对决     ·     双人赛").apply {
            textSize=21f; setTextColor(textColorMain); setTypeface(null,Typeface.BOLD)
            setPadding(0,0,0,dp(10))
        })
        info.setTextColor(aqua)
        info.setPadding(0,dp(8),0,dp(8))
        dual.setTextColor(textColorMain)
        dual.buttonTintList=android.content.res.ColorStateList.valueOf(aqua)
        code.setTextColor(textColorMain)
        code.setHintTextColor(subtle)
        settings.background=shape(screen.getColor(R.color.surface),16)
        settings.setPadding(dp(12),dp(10),dp(12),dp(12))
        panel.addView(info)
        panel.addView(settings)
        settings.addView(label("每人 7 张，同色、同点或同功能可出，先出完获胜。单啵啵贝至少一方连接，双啵啵贝双方都要连接。"))
        settings.addView(button("查看牌规与联动说明") {
            androidx.appcompat.app.AlertDialog.Builder(screen).setTitle("脉冲对决 · 双人规则")
                .setMessage("""每回合 20 秒。摸牌后仅能出新摸到的牌，限 5 秒。剩两张时可预喊 PULSE，剩一张漏喊被抓罚摸 2 张。

0 可跨色打出，停止自己的互动。1–9 对方体验数字加 1 秒，无其他效果。禁止跳过对方；反转可在 3 秒内同色反弹，平时打出可再出一张。+2 可跨色接至 8 张，只结算一次互动。换色清除自己的邀请。+4 可质疑，出牌时有原色则出牌者摸 4，否则质疑者摸 6。

红脉冲、蓝潮汐、绿呼吸、黄混沌。禁止 4 秒，+2 为 6 秒，+4 为 10 秒。开局前本机勾选自动体验，结算后按本机强度运行。强制停止后本局不再启动。电流始终关闭。离开牌局或切到后台会结束对局。""")
                .setPositiveButton("知道了",null).show()
        })
        settings.addView(dual)

        dual.isChecked=prefs.getBoolean("dual",false)
        dual.setOnCheckedChangeListener { _,checked ->
            prefs.edit().putBoolean("dual",checked).apply()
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
        settings.addView(auto)
        auto.setOnCheckedChangeListener { _,on -> prefs.edit().putBoolean("auto",on).apply(); refreshStart() }
        val durationButton=button("失败惩罚时长    ·    ${penaltyText()}") {}
        durationButton.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(screen).setTitle("本机失败惩罚时长")
                .setSingleChoiceItems(penaltyOptions.map { if(it==0) "关闭" else "$it 秒" }.toTypedArray(),
                    penaltyOptions.indexOf(penaltySeconds)) { dialog,i ->
                    penaltySeconds=penaltyOptions[i]
                    prefs.edit().putInt("penaltySeconds",penaltySeconds).apply()
                    durationButton.text="失败惩罚时长    ·    ${penaltyText()}"
                    refreshStart(); dialog.dismiss()
                }.show()
        }
        settings.addView(durationButton)
        chooseLossWave()
        settings.addView(label("失败惩罚使用独立波形和强度，受本机通道上限约束。关闭自动体验或强制停止后仅预览，电流关闭。"))
        listOf("吮吸上限","震动上限","出牌体验强度","失败惩罚强度").forEachIndexed { i,name ->
            val value=label("$name  ${limits[i]}%")
            settings.addView(value)
            settings.addView(SeekBar(context).apply {
                max=100; progress=limits[i]
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b:SeekBar,p:Int,u:Boolean){ limits[i]=p; prefs.edit().putInt("level$i",p).apply(); refreshStart(); value.text="$name  $p%" }
                    override fun onStartTrackingTouch(b:SeekBar){}
                    override fun onStopTrackingTouch(b:SeekBar){}
                })
            },-1,dp(34))
        }
        suits.forEachIndexed { i,name ->
            val items=listOf("默认节奏")+waves.map { it.title }
            val b=button("") {}
            fun bind(){ b.text="$name    ·    "+items[1+waves.indexOfFirst { it.id==prefs.getInt("wave$i",-1) }] }
            bind()
            b.setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(screen).setTitle("$name · 个人预设")
                    .setItems(items.toTypedArray()){ _,j ->
                        prefs.edit().putInt("wave$i",waves.getOrNull(j-1)?.id ?: -1).apply()
                        bind()
                    }.show()
            }
            settings.addView(b)
        }

        settings.addView(label("房主生成二维码，好友扫码或识别截图。双方设置完成后分别开局，请勿公开邀请。"))
        settings.addView(button("生成房间二维码并复制邀请") {
            invite="PCL${if(dual.isChecked) 2 else 1}-"+PhoneLink.token()
            code.setText(invite)
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("脉冲对决邀请",invite))
            val qr=ImageView(context).apply {
                adjustViewBounds=true
                maxHeight=dp(315)
                setImageBitmap(InviteQr.render(invite))
                contentDescription="脉冲对决房间二维码"
            }
            qrDialog=androidx.appcompat.app.AlertDialog.Builder(screen)
                .setTitle(if(dual.isChecked) "双啵啵贝 · 脉冲对决邀请" else "单啵啵贝 · 脉冲对决邀请")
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
        start.decorate(true)
        refreshStart()
        start.setOnClickListener { begin() }
        settings.addView(start)
        panel.addView(table,-1,dp(214))
        panel.addView(board)
        panel.addView(prompt)
        panel.addView(graph,-1,dp(44))

        panel.addView(actions)
        panel.addView(cards)
        val shell=LinearLayout(context).apply {
            orientation=LinearLayout.VERTICAL
            background=shape(night,24)
            addView(ScrollView(context).apply { addView(panel) },LinearLayout.LayoutParams(-1,0,1f))
            val bar=LinearLayout(context)
            bar.addView(stop,LinearLayout.LayoutParams(0,dp(52),1.4f))
            bar.addView(button("退出房间") { dismiss() },LinearLayout.LayoutParams(0,dp(52),1f).apply { marginStart=dp(6) })
            addView(bar,LinearLayout.LayoutParams(-1,dp(52)).apply { setMargins(dp(18),dp(6),dp(18),dp(10)) })
        }
        setContentView(shell)
        window?.setLayout(-1,-1)
        info.text=if(ready()) "本机已连接" else "本机未连接 · 可作为无设备玩家"
    }
    private val prefs=screen.getSharedPreferences("pulse_settings",Context.MODE_PRIVATE)
    private val waves=WaveStore(screen).load()
    private data class LossWave(val key:String,val name:String,val color:Int=0,val mode:TraditionalMode?=null)
    private val lossWaves=suits.mapIndexed { i,name -> LossWave("base:$i",name,i) }+
        waves.map { LossWave("user:${it.id}",it.title,mode=it.mode()) }+
        TraditionalModes.load(screen).map { LossWave("preset:${it.id}",it.name,mode=it) }
    private var lossKey=prefs.getString("lossWave","base:1")
    private val lossWave get()=lossWaves.find { it.key==lossKey }
    private val lossName get()=lossWave?.name ?: "预设已移除，请重新选择"
    private var lossRuntime:PresetRuntime?=null
    private val log=MatchHistory(app,"脉冲对决")
    private var exitReason="本机退出"
    private fun canPunish()=penaltySeconds>0 && limits[3]>0 && lossWave!=null
    private fun punishment()=if(!canPunish()) "关闭" else "$lossName · ${limits[3]}% · ${penaltyText()}"
    private fun chooseLossWave() {
        val b=button("失败波形 · $lossName") {}
        b.setOnClickListener {
            val names=lossWaves.map { choice ->
                when {
                    choice.key.startsWith("user:") -> "自定义 · "+choice.name
                    choice.mode!=null -> "内置 · "+choice.name
                    else -> choice.name
                }
            }
            androidx.appcompat.app.AlertDialog.Builder(screen).setTitle("失败惩罚波形")
                .setSingleChoiceItems(names.toTypedArray(),lossWaves.indexOfFirst { it.key==lossKey }) { dialog,i ->
                    lossKey=lossWaves[i].key
                    prefs.edit().putString("lossWave",lossKey).apply()
                    b.text="失败波形 · $lossName"
                    refreshStart(); dialog.dismiss()
                }.show()
        }
        settings.addView(b)
    }
    private fun recordScore(r:PulseRoom,v:List<String>,win:Int) {
        val last=v[19+r.me].toInt()
        val other=v[20-r.me].toInt()
        val result=when(win){ r.me -> "胜利"; 2 -> "平局"; -1 -> "中止"; else -> "落败" }
        val detail=buildString {
            append("剩余手牌 · 我方 ${v[15].length} 张 / 对方 ${v[14]} 张")
            append("\n末次出牌 · 我方 "+(if(last<0) "未出" else title(last))+" / 对方 "+(if(other<0) "未出" else title(other)))
            append("\n牌堆剩余 ${v[13]} 张 · "+(if(armed) "体验强度 ${limits[2]}%" else if(stop.isEnabled) "仅预览" else "已强制停止"))
            if(win==1-r.me && !(armed && canPunish())) append(" · 未执行惩罚")
        }
        log.score(result,detail)
    }
    private fun output(now:Long) {
        val level=limits[if(penaltyStarted) 3 else 2]
        val a=minOf(level,limits[0])
        val b=minOf(level,limits[1])
        val pair=lossRuntime?.sample(now,TraditionalLevels(a,b,0))
        val suction=pair?.suction?.coerceIn(0,a) ?: sample(0,now-began,a)
        val vibration=pair?.vibration?.coerceIn(0,b) ?: sample(1,now-began,b)
        app.ble.gamePulse(suction,vibration,0,minOf(160L,until-now))
    }

    private val penaltyOptions=listOf(0,3,5,10,15,20,30)
    private var penaltySeconds=prefs.getInt("penaltySeconds",5).takeIf { it in penaltyOptions } ?: 5
    private var gameNo=0
    private var result:Dialog?=null
    private var resultStatus:TextView?=null
    private var replayStatus:TextView?=null
    private var wantsReplay=false
    private var penaltyStarted=false
    private fun penaltyText()=if(penaltySeconds==0) "关闭" else "$penaltySeconds 秒"
    private fun refreshStart(){
        start.text=when {
            !ready() -> "开局 · 无设备参赛"
            !auto.isChecked || (limits[2]==0 && !canPunish()) || (limits[0]==0 && limits[1]==0) -> "开局 · 仅预览"
            else -> "开局 · 自动体验 ${limits[2]}%\n失败惩罚 ${punishment()} · 电流关闭"
        }
    }
    private fun clearResult(){
        result?.dismiss(); result=null
        resultStatus=null; replayStatus=null; resultHalt=null
        wantsReplay=false; penaltyStarted=false
    }
    private fun finishGame(r:PulseRoom,v:List<String>,winner:Int,now:Long) {
        resetEffect()
        if(owns) app.ble.stopGame()
        val lost=winner==1-r.me
        val won=winner==r.me
        // Only the local settings determine duration, limits and waveform.
        if(lost && armed && canPunish()) {
            penaltyStarted=true
            val selected=checkNotNull(lossWave)
            effectColor=selected.color; effectCard=14
            wave=null
            lossRuntime=selected.mode?.let { PresetRuntime(it,now) }
            log.penalty(punishment())
            began=now; until=now+penaltySeconds*1000L
            running=true
        }
        if(!penaltyStarted) log.finish()
        val box=LinearLayout(context).apply {
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.CENTER_HORIZONTAL
            background=shape(night,24)
            setPadding(dp(20),dp(18),dp(20),dp(18))
        }
        fun line(s:String,size:Int,col:Int)=label(s).apply {
            gravity=Gravity.CENTER; textSize=size.toFloat(); setTextColor(col)
            setPadding(0,dp(5),0,dp(5)); box.addView(this,-1,-2)
        }
        line("脉冲对决    /    第 $gameNo 局",14,subtle)
        line(when { won -> "本局胜利"; lost -> "本局落败"; else -> "平局" },30,if(won) aqua else peach)
            .setTypeface(null,Typeface.BOLD)
        line("剩余手牌    我方 ${v[15].length}    ·    对方 ${v[14]}",16,textColorMain)
        resultStatus=line(when {
            !lost -> "本局结束"
            !owns -> "本机未连接设备 · 无惩罚"
            !armed -> "仅预览 · 无惩罚"
            !penaltyStarted -> "失败惩罚已关闭"
            else -> "失败惩罚 · ${penaltyText()}"
        },15,peach)
        val halt=button("强制停止") { stop.performClick() }.apply {
            background=shape(0xffb82340.toInt(),16); setTextColor(Color.WHITE)
            visibility=if(running) View.VISIBLE else View.GONE
        }
        box.addView(halt)
        replayStatus=line("双方选择再来一把后重新发牌",14,subtle)
        val again=button("再来一把") {}.apply {
            decorate(true)
            setOnClickListener { wantsReplay=true; isEnabled=false; text="已选择再来一把" }
        }
        box.addView(again)
        box.addView(button("退出房间") { dismiss() })
        result=Dialog(screen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(ScrollView(context).apply { addView(box) })
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setCanceledOnTouchOutside(false)
            setOnCancelListener { this@PulseDialog.dismiss() }
            show()
            window?.setLayout(minOf(dp(380),screen.resources.displayMetrics.widthPixels-dp(32)),-2)
        }
        resultHalt=halt
    }
    private var resultHalt:Button?=null
    private fun updateResult(r:PulseRoom,v:List<String>,now:Long) {
        if(penaltyStarted){
            resultStatus?.text=when {
                running -> "失败惩罚 · $lossName · ${limits[3]}% · 剩余 ${(until-now+999)/1000} 秒"
                !armed -> "已强制停止 · 本房间仅预览"
                else -> "失败惩罚已结束"
            }
            if(!running) resultHalt?.visibility=View.GONE
        }
        if(wantsReplay && !running && v[24]=="false") r.replay(gameNo)
        replayStatus?.text=when {
            wantsReplay && running -> "惩罚结束后准备下一局"
            wantsReplay -> "等待对方准备…"
            v[25]=="true" -> "对方想再来一把"
            else -> "双方选择再来一把后重新发牌"
        }
    }

    private val limits=IntArray(4){ i -> prefs.getInt("level$i",if(i<2) 100 else 10).coerceIn(0,100) }
    private val auto=CheckBox(context).apply { text="本房间自动体验"; isChecked=prefs.getBoolean("auto",true); setTextColor(textColorMain) }
    private var armed=false
    private val table=PulseTable(context)
    private val stop=button("强制停止") {
        armed=false
        resetEffect()
        if(owns) app.ble.stopGame()
        markStopped()
    }.apply {
        visibility=View.GONE
        background=shape(0xffb82340.toInt(),16); setTextColor(Color.WHITE)
    }
    private fun markStopped(){ stop.text="已停止 · 本房间仅预览"; stop.isEnabled=false }
    private val board=label("").apply { gravity=Gravity.CENTER; textSize=14f; setTypeface(null,Typeface.BOLD) }
    private val prompt=label("").apply { gravity=Gravity.CENTER }
    private val actions=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    private val cards=GridLayout(context).apply { columnCount=4 }
    private val colors=listOf(0xffc43851,0xff2666b4,0xff147456,0xff945900,0xff4b405f).map { it.toInt() }
    private var until=0L
    private var began=0L
    private var event=0
    private var effectColor=0
    private var effectCard=0
    private var wave:WavePreset?=null
    private var running=false
    private var rendered=-1
    private var picker:androidx.appcompat.app.AlertDialog?=null
    private fun sample(i:Int,t:Long,limit:Int):Int {
        wave?.let { return it.tracks[i].value(t%it.span,it.span,limit).coerceIn(0,limit) }
        val phase=t/1000.0
        val f=when(effectColor) {
            0 -> if(t%800<400) 1.0 else 0.0
            1 -> .5-.5*kotlin.math.cos(phase*Math.PI)
            2 -> if(t%3000<2000) kotlin.math.sin(t%3000*Math.PI/2000) else 0.0
            else -> listOf(.25,.75,0.0,.5,1.0,.25,0.0)[((t/400+effectCard)%7).toInt()]
        }
        return (limit*f).toInt().coerceIn(0,limit)
    }
    private val graph=object:View(context) {
        val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=dp(2).toFloat() }
        init { visibility=GONE }
        override fun onDraw(canvas:Canvas) {
            ink.color=colors[effectColor]
            var y=height.toFloat()
            for(x in 1..width) {
                val t=x*duration(effectCard)*1000L/width
                val next=height-dp(3)-maxOf(sample(0,t,100),sample(1,t,100))*(height-dp(6))/100
                canvas.drawLine(x-1f,y,x.toFloat(),next.toFloat(),ink)
                y=next.toFloat()
            }
        }
    }
    fun receiveCode(value:String?) {
        if(!isShowing || round!=null) return
        val raw=value?.trim().orEmpty()
        if(format.matches(raw) && raw!=invite) code.setText(raw) else code.error="请使用好友的脉冲对决邀请"
    }
    fun background(){ if(round!=null) { exitReason="切到后台"; dismiss() } }
    private fun begin() {
        val raw=code.text.toString().trim()
        if(!format.matches(raw)){ code.error="请生成、扫码或粘贴邀请"; return }
        if(!free()){ info.text="请切回本机直连并停止其他控制"; return }
        val shown=start.text
        refreshStart()
        if(shown!=start.text) { info.text="设备状态已变化，请核对开局设置"; return }
        owns=ready()
        if(raw[3]=='2' && !owns){ info.text="双啵啵贝需先连接本机设备"; return }
        val r=PulseRoom(raw==invite,raw[3]=='2',owns,raw.drop(5))
        armed=owns && auto.isChecked && (limits[2]>0 || canPunish()) && (limits[0]>0 || limits[1]>0)
        if(armed) stop.visibility=View.VISIBLE
        round=r
        settings.visibility=View.GONE
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        info.text="等待好友开局 · "+if(r.dual) "双啵啵贝" else "单啵啵贝"
        if(owns) app.ble.stopGame()
        resetEffect()
        r.launch()
        tick(r)
    }
    private fun resetEffect() {
        if(running) app.ble.stopGame()
        if(penaltyStarted && running) log.finish(if(armed) "已完成" else "强制停止")
        lossRuntime=null
        until=0; running=false
        graph.visibility=View.INVISIBLE; prompt.text=if(armed) "自动体验 · 等待结算" else "仅预览"
    }
    private fun tick(r:PulseRoom) {
        if(round!==r) return
        if(r.error.isNotEmpty() || !free() || (owns && !ready())) {
            exitReason=r.error.ifEmpty { "本机设备或控制状态变化" }
            Toast.makeText(screen,r.error.ifEmpty { "设备或控制状态变化，已退出" },Toast.LENGTH_SHORT).show()
            dismiss()
            return
        }
        val now=SystemClock.elapsedRealtime()
        val s=r.state
        if(s.isNotEmpty()) {
            val v=s.split('|')
            val win=v[6].toInt()
            if(gameNo!=v[23].toInt()){
                clearResult(); resetEffect()
                gameNo=v[23].toInt(); rendered=-1; event=0
                log.begin(gameNo,r.dual,r.host,owns)
            }
            val mine=v[1].toInt()==r.me
            info.text=if(win>=0) when(win){ r.me -> "你赢了！"; 2 -> "平局"; else -> "对方获胜" }
                else "你是玩家${r.me+1} · "+(if(mine) "轮到你" else "等待对方")+"  ${v[17]} 秒"
            if(rendered!=v[0].toInt()) {
                rendered=v[0].toInt()
                picker?.dismiss()
                recordScore(r,v,win)
                render(r,v,mine,win)
                if(win>=0) finishGame(r,v,win,now)
                else if(event!=v[9].toInt()) {
                    event=v[9].toInt()
                    if(v[10].toInt()==r.me) {
                        resetEffect()
                        effectCard=v[11].toInt()
                        effectColor=v[12].toInt()
                        if(duration(effectCard)>0) {
                            wave=waves.find { it.id==prefs.getInt("wave$effectColor",-1) }
                            until=now+duration(effectCard)*1000L
                            graph.visibility=View.VISIBLE; graph.invalidate()
                            if(armed && limits[2]>0) { running=true; began=now }
                        }
                    }
                }
            }
        }
        if(until>0) {
            if(now>=until) resetEffect() else {
                prompt.text=suits[effectColor]+" · "+(wave?.title ?: "默认节奏")+" · ${(until-now+999)/1000}s"+if(!running) "  仅预览" else "  自动体验"
                if(running) output(now)
            }
        }
        if(result!=null) updateResult(r,s.split('|'),now)
        ui.postDelayed({ tick(r) },100)
    }
    private fun render(r:PulseRoom,v:List<String>,mine:Boolean,win:Int) {
        val rev=rendered
        val top=v[2].toInt()
        val suit=v[3].toInt()
        val response=v[4]!="-1"
        val hand=v[15].map { it.code-65 }
        table.showState(v,r.me)
        board.text=v[16]
        board.setTextColor(textColorMain)
        actions.removeAllViews(); cards.removeAllViews()
        if(win>=0) return
        fun row(vararg choices:Pair<String,String>) {
            val line=LinearLayout(context)
            for((name,cmd) in choices) line.addView(button(name){ r.action(rev,cmd) }.apply { textSize=14f; setPadding(0,0,0,0) },
                LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(2),dp(4),dp(2),0) })
            actions.addView(line)
        }
        if(!mine) actions.addView(label("等待对方行动").apply { gravity=Gravity.CENTER },-1,dp(52))
        if(mine) when {
            response && top==53 -> row("接受 +4" to "accept","质疑" to "challenge")
            response -> row((if(v[5]=="0") "不反转" else "摸 ${v[5]} 张") to "accept")
            v[7]!="-1" -> row("放弃新牌" to "pass")
            else -> row("摸一张" to "draw")
        }
        if((hand.size==1 || (hand.size==2 && mine)) && v[18]=="false") row("PULSE！" to "call")
        if(v[8].toInt()==1-r.me) row("抓漏喊 · 罚摸 2 张" to "catch")
        actions.addView(label("我的手牌 · ${hand.size}    "+if(response) "反制阶段" else "点击亮牌打出"))
        val cols=((panel.width-dp(36))/dp(70)).coerceIn(4,8)
        cards.columnCount=cols
        val pad=((panel.width-dp(36)-dp(72)*minOf(hand.size,cols))/2).coerceAtLeast(0)
        cards.setPadding(pad,dp(4),pad,dp(4))
        hand.forEachIndexed { i,c ->
            val ok=mine && legal(c,top,suit,response) && (v[7]=="-1" || v[7].toInt()==i) &&
                !(v[5]=="8" && c<52 && c%13==12)
            val b=button(title(c)) {
                if(c<52) r.action(rev,"p$i") else {

                    picker=androidx.appcompat.app.AlertDialog.Builder(screen).setTitle("选择下一种颜色")
                        .setNegativeButton("强制停止"){ _,_ -> stop.performClick() }
                        .setItems(suits.toTypedArray()){ _,j -> r.action(rev,"p$i.$j") }.show()
                }
            }.apply {
                contentDescription=title(c)
                text=""; background=PulseFace(c)
                setPadding(0,0,0,0); isEnabled=ok
                alpha=if(ok || !mine) 1f else .42f
                if(ok) { translationY=dp(6).toFloat(); animate().translationY(0f).setDuration(170).start() }
            }
            cards.addView(b,GridLayout.LayoutParams().apply {
                columnSpec=GridLayout.spec(i%cols,1f); rowSpec=GridLayout.spec(i/cols)
                width=0; height=dp(94); setMargins(dp(3),dp(3),dp(3),dp(3))
            })
        }
    }
    override fun dismiss() {
        log.finish(exitReason)
        clearResult(); picker?.dismiss(); qrDialog?.dismiss()
        ui.removeCallbacksAndMessages(null)
        armed=false; round?.leave(); round=null
        if(owns) app.ble.stopGame()
        super.dismiss()
    }
}
