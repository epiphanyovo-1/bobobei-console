package com.bobobei.capture

import android.app.Dialog
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.content.*
import android.os.SystemClock
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import org.json.*
import kotlin.math.roundToInt

private fun clock(ms: Long) = "%02d:%02d".format(ms/60000, ms/1000%60)

internal data class Stage(val mode: TraditionalMode?, val seconds: Int, val s: Int, val v: Int,
    val e: Int = 0, val rise: Int = 0, val fall: Int = 0, val blend: Int = 3) {
    val name get() = mode?.name ?: "休息"
    fun json() = JSONObject().put("preset", mode?.id ?: -1).put("wave", mode?.wave?.json())
        .put("seconds", seconds).put("s",s).put("v",v).put("e",e)
        .put("rise",rise).put("fall",fall).put("blend",blend)
}

internal class ScriptPlayer(val title: String, val stages: List<Stage>,
    val progress: (Long,TraditionalLevels)->Unit, val finished: (String)->Unit) {
    var start = 0L
    val times = stages.runningFold(0L) { a,b -> a+b.seconds*1000L }
    val total = times.last()
    private fun engine(i:Int)=stages[i].mode?.let { PresetRuntime(it,times[i],i+132L) }
    private val engines=MutableList(stages.size) { engine(it) }
    private var frozen:Long?=null
    val paused get()=frozen!=null
    var silence:()->Unit={}
    fun position(now:Long)=frozen ?: (now-start).coerceAtLeast(0L)
    fun toggle() {
        val now=SystemClock.elapsedRealtime()
        val saved=frozen
        if(saved==null) {
            frozen=position(now).coerceAtMost(total-1)
            silence()
        } else {
            start=now-saved
            frozen=null
        }
    }
    fun neighbor(i:Int,step:Int):Int? {
        var j=i+step
        while(j in stages.indices) {
            if(stages[j].mode!=null) return j
            j+=step
        }
        return null
    }
    fun jump(step:Int) {
        val now=SystemClock.elapsedRealtime()
        val target=neighbor(index(position(now)),step) ?: return
        silence()
        // Rebuild stateful generators when replaying a preset.
        for(j in (target-1).coerceAtLeast(0)..stages.lastIndex) engines[j]=engine(j)
        if(paused) frozen=times[target] else start=now-times[target]
    }
    fun index(t: Long) = times.indexOfLast { it <= t }.coerceAtMost(stages.lastIndex)
    fun sample(t: Long): TraditionalLevels {
        if (t !in 0L until total) return TraditionalLevels.ZERO
        val i = index(t)
        val x = stages[i]
        val engine = engines[i] ?: return TraditionalLevels.ZERO
        val age = t-times[i]
        fun ramp(ms: Long, seconds: Int) = if (seconds == 0) 1.0 else (ms/(seconds*1000.0)).coerceIn(0.0,1.0)
        fun raw(j: Int, rt: PresetRuntime): TraditionalLevels {
            val a = stages[j]
            val out = rt.sample(t,TraditionalLevels(a.s,a.v,a.e))
            val gain = minOf(ramp(t-times[j],a.rise),ramp(times[j+1]-t,a.fall))
            fun level(n:Int, cap:Int) = (n.coerceIn(0,cap)*gain).roundToInt()
            return TraditionalLevels(level(out.suction,a.s),level(out.vibration,a.v),level(out.electric,a.e))
        }
        val now = raw(i,engine)
        if (i == 0 || age >= x.blend*1000L) return now
        val last = engines[i-1]?.let { raw(i-1,it) } ?: TraditionalLevels.ZERO
        val f = ramp(age,x.blend)
        val w = f*f*(3-2*f)
        fun mix(a:Int,b:Int,cap:Int) = (a*(1-w)+b*w).roundToInt().coerceIn(0,cap)
        return TraditionalLevels(mix(last.suction,now.suction,x.s),mix(last.vibration,now.vibration,x.v),
            (now.electric*w).roundToInt())
    }
}

internal class ScriptEditor(val ctx: Context, val modes: List<TraditionalMode>,
    val export: (String,String)->Unit, val openFile: ((String)->Unit)->Unit, val runLive: (ScriptPlayer)->Boolean, val stopLive: ()->Unit) {
    private val prefs = ctx.getSharedPreferences("scripts_v1",0)
    private val dialog = Dialog(ctx)
    private val root = column()
    private val list = column()
    private val title = EditText(ctx).apply { setSingleLine(); hint="剧本名称" }
    private val status = TextView(ctx).apply { textSize=15f }
    private val bar = ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal)
    private val stages = mutableListOf<Stage>()
    private val controls = mutableListOf<View>()
    private var busy = false
    private var preview: Runnable? = null
    private var activeRow=-1
    private var drag = -1
    private fun column() = LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL }
    private fun row(parent: LinearLayout) = LinearLayout(ctx).also { parent.addView(it,-1,-2) }
    private fun button(parent: LinearLayout, label: String, action: ()->Unit): MaterialButton {
        val b = MaterialButton(ctx).apply {
            text=label
            textSize=14f
            cornerRadius=ctx.dp(14)
            if(label!="开始" && label!="保存") {
                backgroundTintList=android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.control_surface))
                setTextColor(ctx.getColor(R.color.text))
            }
            setPadding(4,0,4,0)
            setOnClickListener { action() }
        }
        parent.addView(b,LinearLayout.LayoutParams(0,-2,1f).apply { marginStart=ctx.dp(2);marginEnd=ctx.dp(2) })
        return b
    }
    private fun note(s:String) = Toast.makeText(ctx,s,Toast.LENGTH_SHORT).show()
    private fun name() = title.text.toString().trim().let { if(it=="__recent__") "我的剧本" else it }.ifBlank { "我的剧本" }
    private fun data() = JSONObject().put("version",1).put("title",name())
        .put("stages",JSONArray(stages.map { it.json() })).toString()
    private fun save() {
        if(stages.isEmpty()) return note("请先添加阶段")
        prefs.edit().putString(name(),data()).putStringSet("__recent__",setOf(name())).apply()
        note("已保存 · "+name())
    }
    private fun defaults() {
        fun mode(n:String) = modes.first { it.wave == null && it.name == n }
        title.setText("潮起潮落")
        stages.clear()
        stages.addAll(listOf(
            Stage(mode("呼吸"),120,12,15,rise=20),
            Stage(mode("潮汐"),180,24,28,fall=10,blend=8),
            Stage(null,60,0,0,blend=0),
            Stage(mode("蓄力上升"),120,32,38,rise=12),
            Stage(mode("烟花"),180,45,50,fall=12,blend=8),
            Stage(mode("余韵"),240,16,18,fall=45,blend=10)))
        render()
    }
    private fun code():String {
        val bytes=java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bytes).use { it.write(data().toByteArray()) }
        return "BOBO1-"+android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
    }
    private fun share() {
        if(stages.isEmpty()) return note("请先添加阶段")
        val value=code()
        AlertDialog.Builder(ctx).setTitle("分享剧本").setItems(arrayOf("复制剧本码","分享剧本码")) { _,i ->
            if(i==0) {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("剧本码",value))
                note("剧本码已复制")
            } else ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type="text/plain"; putExtra(Intent.EXTRA_TEXT,value)
            },"分享剧本"))
        }.setNegativeButton("取消",null).show()
    }
    private fun importMenu() {
        val input=EditText(ctx).apply {
            hint="粘贴剧本码或 JSON"
            minLines=3;maxLines=5
            filters=arrayOf(android.text.InputFilter.LengthFilter(1048576))
        }
        val form=column().apply {
            setPadding(ctx.dp(22),ctx.dp(8),ctx.dp(22),0)
            addView(input)
        }
        val d=AlertDialog.Builder(ctx).setTitle("导入剧本").setView(form)
            .setNeutralButton("选择文件") { _,_-> openFile { text ->
                if(dialog.isShowing && !busy) importText(text)
            } }.setNegativeButton("取消",null).setPositiveButton("导入",null).show()
        d.getButton(-1).setOnClickListener { if(importText(input.text.toString())) d.dismiss() }
    }
    private fun parseScript(json:JSONObject):List<Stage> {
        require(json.getInt("version")==1)
        val arr=json.getJSONArray("stages")
        require(arr.length() in 1..256)
        return List(arr.length()) { i ->
            val o=arr.getJSONObject(i)
            fun n(key:String,max:Int=100):Int {
                val value=o.get(key) as Number
                require(value.toDouble() in 0.0..max.toDouble() && value.toDouble()==value.toInt().toDouble())
                return value.toInt()
            }
            val id=o.getInt("preset")
            val mode=if(id == -1) null else o.optJSONObject("wave")?.let {
                val wave=WavePreset.parse(it)
                require(wave.id==id && wave.title.length<=128)
                wave.mode()
            } ?: modes.first { it.wave==null && it.id==id }
            val sec=n("seconds",3600)
            require(sec>0)
            if(mode==null) Stage(null,sec,0,0,blend=0)
            else Stage(mode,sec,n("s"),n("v"),n("e"),n("rise",sec),n("fall",sec),n("blend",sec))
        }
    }
    private fun importText(raw:String):Boolean = runCatching {
        val s=raw.trim()
        val json=JSONObject(if(s.startsWith("BOBO1-")) {
            val bytes=android.util.Base64.decode(s.substring(6),android.util.Base64.URL_SAFE)
            java.util.zip.GZIPInputStream(bytes.inputStream()).scriptText()
        } else s)
        val parsed=parseScript(json)
        val base=json.getString("title").trim().take(80).ifBlank { "导入的剧本" }
        var key=base
        var count=1
        while(prefs.contains(key) || key==name()) key=base+" ("+(count++)+")"
        val peak=parsed.maxOf { it.e }
        AlertDialog.Builder(ctx).setTitle("导入 · "+key)
            .setMessage("${parsed.size} 个阶段   ·   ${clock(parsed.sumOf { it.seconds*1000L })}\n微电流上限 $peak%\n\n将替换当前编辑内容，已保存的剧本不受影响。")
            .setNegativeButton("取消",null).setPositiveButton("载入") { _,_ ->
                title.setText(key);stages.clear();stages.addAll(parsed);render()
                note("已载入，点击保存可加入剧本库")
            }.show()
        true
    }.getOrElse { note("剧本码或文件无效，请检查格式、阶段时长与强度");false }

    private fun plot(i:Int?=null) {
        if(stages.isEmpty()) return note("请先添加阶段")
        val view=ScriptPlot(ctx,stages.toList(),i).apply {
            background=ctx.rounded(R.color.surface)
            layoutParams=LinearLayout.LayoutParams(-1,minOf(ctx.dp(370),(ctx.resources.displayMetrics.heightPixels*.55).toInt()))
        }
        val body=column().apply {
            setPadding(ctx.dp(12),ctx.dp(8),ctx.dp(12),0)
            addView(view)
            addView(TextView(ctx).apply {
                text="单指查看峰值  ·  双指缩放或平移  ·  双击复原"
                gravity=Gravity.CENTER; textSize=12f;setTextColor(ctx.getColor(R.color.muted))
            })
        }
        val d=AlertDialog.Builder(ctx).setTitle(if(i==null) "整体波形" else stages[i].name+" · 阶段波形")
            .setView(body).setPositiveButton("关闭",null)
        if(i==null) d.setNeutralButton("模拟播放") { _,_->
            AlertDialog.Builder(ctx).setTitle("离线模拟").setItems(arrayOf("原速","10 倍速","60 倍速")) { _,j ->
                play(listOf(1,10,60)[j])
            }.setNegativeButton("取消",null).show()
        }
        d.show()
    }

    private fun load(key:String) {
        runCatching {
            val parsed=parseScript(JSONObject(prefs.getString(key,"")!!))
            title.setText(key)
            stages.clear()
            stages.addAll(parsed)
            render()
        }.onFailure { note("剧本读取失败，原记录已保留") }
    }
    private fun choose() {
        val keys = prefs.all.filterValues { it is String }.keys.sorted()
        AlertDialog.Builder(ctx).setTitle("我的剧本").setItems((listOf("内置 · 潮起潮落","＋ 新建空白剧本")+keys).toTypedArray()) { _,i ->
            when(i) {
                0 -> defaults()
                1 -> { title.setText(""); stages.clear(); render() }
                else -> load(keys[i-2])
            }
        }.show()
    }
    private fun pick(i:Int) {
        if(stages.size>=256) return note("最多支持 256 个阶段")
        val options = listOf<TraditionalMode?>(null)+modes
        AlertDialog.Builder(ctx).setTitle("添加阶段").setItems(options.map {
            if(it == null) "休息" else (if(it.wave != null) "自定义 · " else "")+it.name
        }.toTypedArray()) { _,j -> edit(i,Stage(options[j],60,20,20),true) }.setNegativeButton("取消",null).show()
    }
    private fun edit(i:Int,x:Stage,insert:Boolean=false) {
        val form = column()
        val pad = (20*ctx.resources.displayMetrics.density).toInt()
        form.setPadding(pad,0,pad,0)
        val fields = mutableListOf<EditText>()
        fun field(label:String,n:Int) {
            val r = row(form)
            r.addView(TextView(ctx).apply { text=label },LinearLayout.LayoutParams(0,-2,2f))
            val input = EditText(ctx).apply { inputType=2; setText(n.toString()); setSelectAllOnFocus(true) }
            fields.add(input)
            r.addView(input,LinearLayout.LayoutParams(0,-2,1f))
        }
        field("时长（秒）",x.seconds)
        if(x.mode != null) {
            field("吮吸上限 %",x.s); field("震动上限 %",x.v); field("微电流上限 %",x.e)
            field("渐入（秒）",x.rise); field("渐出（秒）",x.fall); field("平滑过渡（秒）",x.blend)
        }
        val b = AlertDialog.Builder(ctx).setTitle(x.name).setView(ScrollView(ctx).apply { addView(form) })
            .setPositiveButton("确定",null).setNegativeButton("取消",null)
        if(!insert) {
            b.setNeutralButton("删除") { _,_ -> stages.removeAt(i); render() }
        }
        val d = b.show()
        d.getButton(-1).setOnClickListener {
            val n = fields.map { it.text.toString().toIntOrNull() ?: -1 }
            if(n[0] !in 1..3600 || n.drop(1).take(3).any { it !in 0..100 } ||
                n.drop(4).any { it !in 0..n[0] }) {
                note("时长 1–3600 秒，强度 0–100，过渡时间不可超过阶段时长")
            } else {
                val a = if(x.mode == null) Stage(null,n[0],0,0,blend=0)
                    else Stage(x.mode,n[0],n[1],n[2],n[3],n[4],n[5],n[6])
                if(insert) stages.add(i,a) else stages[i]=a
                d.dismiss()
                render()
            }
        }
    }
    private fun render() {
        list.removeAllViews()
        bar.max=stages.sumOf { it.seconds }
        bar.progress=0
        status.text="00:00  /  "+clock(bar.max*1000L)+"    ·    长按拖动排序"
        stages.forEachIndexed { i,x ->
            val line=row(list).apply {
                gravity=Gravity.CENTER_VERTICAL
                background=ctx.rounded(R.color.surface)
                setPadding(ctx.dp(10),ctx.dp(7),ctx.dp(6),ctx.dp(7))
                (layoutParams as LinearLayout.LayoutParams).bottomMargin=ctx.dp(7)
            }
            line.addView(TextView(ctx).apply {
                text="%02d".format(i+1)
                setTextColor(ctx.getColor(R.color.accent))
                textSize=14f; gravity=Gravity.CENTER
                background=ctx.rounded(R.color.accent_track,11)
            },ctx.dp(32),ctx.dp(36))
            val label=column().apply {
                setPadding(ctx.dp(10),0,0,0)
                addView(TextView(ctx).apply {
                    text=x.name+"   "+clock(x.seconds*1000L)
                    textSize=16f;setTextColor(ctx.getColor(R.color.text))
                    setTypeface(typeface,Typeface.BOLD)
                })
                val details=row(this)
                fun tag(t:String,color:Int) {
                    details.addView(TextView(ctx).apply {
                        text=t;textSize=12f;setTextColor(ctx.getColor(color))
                    })
                }
                if(x.mode==null) tag("休息期间三路归零",R.color.muted)
                else {
                    tag("吸 ${x.s}%  ",R.color.suction)
                    tag("震 ${x.v}%  ",R.color.vibration)
                    tag("电 ${x.e}%",R.color.electric)
                }
                setOnClickListener { if(!busy) edit(i,x) }
                setOnLongClickListener {
                    if(busy) false else {
                        drag=i
                        startDragAndDrop(ClipData.newPlainText("stage","$i"),View.DragShadowBuilder(this),list,0)
                    }
                }
            }
            line.addView(label,LinearLayout.LayoutParams(0,-2,1f))
            line.getChildAt(0).setOnLongClickListener { label.performLongClick() }
            line.addView(object:View(ctx) {
                private val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color=ctx.getColor(R.color.muted)
                    style=Paint.Style.STROKE
                    strokeWidth=1.7f
                    strokeJoin=Paint.Join.ROUND
                }
                private val gear=Path().apply {
                    for(tooth in 0 until 8) {
                        for(point in 0..3) {
                            val angle=Math.toRadians(tooth*45.0+listOf(-15,-10,10,15)[point])
                            val radius=if(point==1 || point==2) 10f else 7.6f
                            val px=22f+radius*kotlin.math.cos(angle).toFloat()
                            val py=22f+radius*kotlin.math.sin(angle).toFloat()
                            if(tooth==0 && point==0) moveTo(px,py) else lineTo(px,py)
                        }
                    }
                    close()
                }
                override fun onDraw(c:Canvas) {
                    val scale=width/44f
                    c.save()
                    c.scale(scale,scale)
                    c.drawPath(gear,brush)
                    c.drawCircle(22f,22f,3.2f,brush)
                    c.restore()
                }
            }.apply {
                contentDescription="设置第${i+1}阶段 · ${x.name}"
                isFocusable=true
                setOnClickListener { if(!busy) edit(i,x) }
            },ctx.dp(44),ctx.dp(44))
            line.addView(object:View(ctx) {
                val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=ctx.getColor(R.color.muted) }
                override fun onDraw(c:Canvas) {
                    val u=width/44f
                    c.save(); c.scale(u,u)
                    brush.style=Paint.Style.STROKE;brush.strokeWidth=1.8f
                    c.drawPath(Path().apply {
                        moveTo(11f,22f);quadTo(22f,6f,33f,22f);quadTo(22f,38f,11f,22f);close()
                    },brush)
                    brush.style=Paint.Style.FILL;c.drawCircle(22f,22f,3.6f,brush)
                    c.restore()
                }
            }.apply {
                contentDescription="查看"+x.name+"波形"
                setOnClickListener { if(!busy) plot(i) }
            },ctx.dp(44),ctx.dp(44))
            line.addView(TextView(ctx).apply {
                text="＋";textSize=22f;gravity=Gravity.CENTER
                setTextColor(ctx.getColor(R.color.accent))
                contentDescription="在此阶段后插入"
                setOnClickListener { if(!busy) pick(i+1) }
            },ctx.dp(44),ctx.dp(44))
            line.setOnDragListener { v,event ->
                if(busy || event.localState !== list) false else {
                    when(event.action) {
                        DragEvent.ACTION_DRAG_ENTERED -> v.alpha=.45f
                        DragEvent.ACTION_DRAG_EXITED,DragEvent.ACTION_DRAG_ENDED -> v.alpha=1f
                        DragEvent.ACTION_DROP -> { stages.add(i,stages.removeAt(drag)); render() }
                    }
                    true
                }
            }
        }
        button(row(list),"＋  添加阶段") { if(!busy) pick(stages.size) }
    }
    private fun lock(value:Boolean) {
        busy=value
        if(!value && activeRow>=0) { list.getChildAt(activeRow)?.background=ctx.rounded(R.color.surface);activeRow=-1 }
        controls.forEach { it.isEnabled=!value }
        for(i in 0 until list.childCount) {
            val r=list.getChildAt(i) as LinearLayout
            for(j in 0 until r.childCount) r.getChildAt(j).isEnabled=!value
        }
    }
    private fun stop() {
        preview?.let { root.removeCallbacks(it); status.text="预览已停止"; preview=null }
        stopLive()
        lock(false)
    }
    private fun play(speed:Int) {
        if(busy || stages.isEmpty()) return note("请先添加阶段")
        if(speed==0) {
            lateinit var screen:PlaybackScreen
            var previous=-100L
            val live=ScriptPlayer(name(),stages.toList(),{ t,_ ->
                if(t<previous || t-previous>=100) {
                    previous=t
                    screen.update(t)
                    bar.progress=(t/1000).toInt()
                }
            },{ reason ->
                screen.dismiss()
                lock(false)
                if(reason.contains("完成")) bar.progress=bar.max
                status.text=reason
            })
            screen=PlaybackScreen(ctx,live,stopLive)
            if(runLive(live)) {
                lock(true)
                screen.show()
            }
            return
        }
        val prefix="离线 ×$speed"
        var last=-100L
        lateinit var player: ScriptPlayer
        player=ScriptPlayer(name(),stages.toList(), { t,l ->
            if(t-last>=100) {
                last=t
                bar.progress=(t/1000).toInt()
                val i=player.index(t)
                status.text="$prefix   ${clock(t)} / ${clock(player.total)}\n${i+1}  ${stages[i].name}   吸 ${l.suction}%  震 ${l.vibration}%  电 ${l.electric}%"
                if(activeRow!=i) {
                    activeRow=i
                    for(j in stages.indices) list.getChildAt(j).background=ctx.rounded(if(i==j) R.color.accent_track else R.color.surface)
                }
            }
        }, { reason ->
            lock(false)
            if(reason.contains("完成")) bar.progress=bar.max
            status.text=reason
            preview=null
        })
        lock(true)
        val start=SystemClock.elapsedRealtime()
        preview=object:Runnable {
            override fun run() {
                val t=(SystemClock.elapsedRealtime()-start)*speed
                if(t>=player.total) player.finished("离线预览完成 · "+clock(player.total))
                else { player.progress(t,player.sample(t)); root.postDelayed(this,32) }
            }
        }
        root.post(preview!!)
    }
    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        root.setBackgroundColor(ctx.getColor(R.color.bg))
        title.setTextColor(ctx.getColor(R.color.text))
        title.setTypeface(title.typeface,Typeface.BOLD)
        title.textSize=20f
        status.setTextColor(ctx.getColor(R.color.muted))
        status.setPadding(ctx.dp(4),ctx.dp(7),0,ctx.dp(4))
        status.textSize=13f
        list.setPadding(0,ctx.dp(10),0,ctx.dp(5))
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { stop() }
        val p=(14*ctx.resources.displayMetrics.density).toInt()
        root.setPadding(p,p,p,p)
        val header=row(root)
        header.addView(title,LinearLayout.LayoutParams(0,-2,2f))
        controls.add(title)
        controls.add(button(header,"保存") { save() })
        button(header,"关闭") { stop(); dialog.dismiss() }
        val tools=row(root)
        controls.add(button(tools,"剧本库") { choose() })
        controls.add(button(tools,"复制") {
            if(stages.isNotEmpty()) {
                var key=name()+" 副本"
                while(prefs.contains(key)) key+=" 2"
                title.setText(key); save()
            }
        })
        controls.add(button(tools,"导出") { export(name(),data()) })
        controls.add(button(tools,"导入") { importMenu() })
        controls.add(button(tools,"分享") { share() })
        root.addView(status)
        root.addView(bar,-1,-2)
        root.addView(ScrollView(ctx).apply { addView(list) },LinearLayout.LayoutParams(-1,0,1f))
        val footer=row(root)
        controls.add(button(footer,"预览") { plot() })
        controls.add(button(footer,"开始") {
            val e=stages.maxOfOrNull { it.e } ?: 0
            if(e==0) play(0) else AlertDialog.Builder(ctx).setTitle("确认启用微电流")
                .setMessage("本次剧本微电流最高 $e%，确认开始？")
                .setNegativeButton("取消",null).setPositiveButton("开始") { _,_ -> play(0) }.show()
        })
        button(footer,"紧急停止") { stop() }.apply {
            backgroundTintList=android.content.res.ColorStateList.valueOf(0xffbf2445.toInt())
            setTextColor(android.graphics.Color.WHITE)
        }
        defaults()
        prefs.getStringSet("__recent__",null)?.firstOrNull()?.let { load(it) }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.window?.setLayout(-1,-1)
    }
}

private fun Context.dp(n:Int) = (resources.displayMetrics.density*n).roundToInt()
private fun Context.rounded(color:Int,r:Int=16) = GradientDrawable().apply {
    cornerRadius=dp(r).toFloat()
    setColor(getColor(color))
}

private class ScriptPlot(ctx:Context, val items:List<Stage>, val single:Int?): View(ctx) {
    private val colors = intArrayOf(R.color.suction,R.color.vibration,R.color.electric).map(ctx::getColor)
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val times=items.runningFold(0L) { a,x -> a+x.seconds*1000L }
    private val from=single?.let { times[it] } ?: 0L
    private val span=single?.let { times[it+1]-from } ?: times.last()
    // Keep time samples, not screen columns, so zoom reveals peaks hidden at overview scale.
    private val stride=maxOf(20L,(span+159999L)/160000L)
    private val count=((span+stride-1)/stride).toInt()
    private var samples:Array<IntArray>?=null
    private var visible=span.toDouble()
    private var left=0.0
    private var cursor=0.0
    private var initialWidth=visible
    private var anchor=0.0
    private var distance=1.0
    private var multi=false
    private var worker:Thread?=null
    private fun d(n:Int)=context.dp(n).toFloat()
    private fun fraction(x:Float)=((x-d(18))/(width-2*d(18))).toDouble().coerceIn(0.0,1.0)
    private val taps=GestureDetector(ctx,object:GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e:MotionEvent)=true
        override fun onDoubleTap(e:MotionEvent):Boolean {
            left=0.0
            visible=span.toDouble()
            invalidate()
            return true
        }
    }).apply { setIsLongpressEnabled(false) }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        worker=kotlin.concurrent.thread {
            val player=ScriptPlayer("",items,{_,_->},{})
            val result=Array(3){IntArray(count)}
            for(k in 0 until count) {
                if(Thread.currentThread().isInterrupted) return@thread
                val out=player.sample(from+k*stride)
                result[0][k]=out.suction
                result[1][k]=out.vibration
                result[2][k]=out.electric
            }
            post { samples=result;invalidate() }
        }
    }
    override fun onDetachedFromWindow() { worker?.interrupt();super.onDetachedFromWindow() }
    override fun onTouchEvent(e:MotionEvent):Boolean {
        taps.onTouchEvent(e)
        when(e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                multi=false
                cursor=left+fraction(e.x)*visible
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                val up=e.actionMasked==MotionEvent.ACTION_POINTER_UP
                val skip=if(up) e.actionIndex else -1
                if(e.pointerCount-(if(up) 1 else 0)>=2) {
                    val i=if(skip==0) 1 else 0
                    val j=if(skip in 0..1) 2 else 1
                    val focus=fraction((e.getX(i)+e.getX(j))/2)
                    val gap=kotlin.math.hypot((e.getX(i)-e.getX(j)).toDouble(),
                        (e.getY(i)-e.getY(j)).toDouble()).coerceAtLeast(d(12).toDouble())
                    if(!multi || e.actionMasked!=MotionEvent.ACTION_MOVE) {
                        multi=true
                        initialWidth=visible
                        anchor=left+focus*visible
                        distance=gap
                    } else {
                        val minimum=minOf(span.toDouble(),maxOf(250.0,stride*12.0))
                        visible=(initialWidth*distance/gap).coerceIn(minimum,span.toDouble())
                        left=(anchor-focus*visible).coerceIn(0.0,span-visible)
                        cursor=left+focus*visible
                    }
                } else if(!multi) cursor=left+fraction(e.x)*visible
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        invalidate()
        return true
    }
    override fun onDraw(c:Canvas) {
        val a=d(18)
        val w=width-2*a
        val top=d(55)
        val h=(height-top-d(30))/3f
        if(w<=0 || h<=0) return
        val t=cursor.toLong().coerceIn(0,span-1)
        val pos=times.indexOfLast { it<=from+t }
        fun time(ms:Long)=clock(ms)+(if(visible<10000) ".%02d".format(ms%1000/10) else "")
        fun screen(ms:Double)=a+((ms-left)/visible*w).toFloat()
        fun label(s:String,x:Float,y:Float,color:Int,align:Paint.Align=Paint.Align.LEFT) {
            paint.style=Paint.Style.FILL;paint.color=color;paint.textSize=d(12);paint.textAlign=align
            c.drawText(s,x,y,paint)
        }
        val muted=context.getColor(R.color.muted)
        val accent=context.getColor(R.color.accent)
        val data=samples
        label(if(data==null) "正在生成波形…" else "%02d   %s".format(pos+1,items[pos].name.take(9)),a,d(24),accent)
        label(time(t)+" / "+clock(span),a+w,d(24),muted,Paint.Align.RIGHT)
        val day=resources.getBoolean(R.bool.day_ui)
        for(i in (single?.let { it..it } ?: items.indices)) {
            val x=screen((times[i]-from).toDouble()).coerceAtLeast(a)
            val right=screen((times[i+1]-from).toDouble()).coerceAtMost(a+w)
            if(right<=x) continue
            paint.style=Paint.Style.FILL
            paint.color=if(i%2==0) (if(day) 0xffeeeaf0.toInt() else 0xff16171c.toInt())
                else (if(day) 0xfffcfbfd.toInt() else 0xff2b2c34.toInt())
            c.drawRect(x,d(32),right,top+3*h,paint)
            paint.color=context.getColor(R.color.grid)
            c.drawLine(x,d(32),x,top+3*h,paint)
            if(right-x>d(25)) label(if(items[i].mode==null) "休" else "%02d".format(i+1),(x+right)/2,d(47),muted,Paint.Align.CENTER)
        }
        val pixels=w.toInt().coerceIn(1,1800)
        val step=visible/pixels
        val selected=((cursor-left)/step).toInt().coerceIn(0,pixels-1)
        for(i in 0..2) {
            val y=top+(i+1)*h-d(6)
            val color=colors[i]
            val values=data?.get(i)
            paint.color=context.getColor(R.color.grid)
            c.drawLine(a,y,a+w,y,paint)
            val path=Path()
            var peak=0
            for(k in 0 until pixels) {
                val x=a+w*k/pixels
                val start=((left+k*step)/stride).toInt().coerceAtMost(count-1)
                val end=((left+(k+1)*step)/stride).toInt().coerceIn(start+1,count)
                var value=0
                if(values!=null) for(j in start until end) value=maxOf(value,values[j])
                if(k==selected) peak=value
                val v=y-value*(h-d(30))/100
                if(k==0) path.moveTo(x,v) else path.lineTo(x,v)
                if(k==pixels-1) path.lineTo(a+w,v)
            }
            label(listOf("吮吸","震动","微电流")[i]+"   "+peak+"%",a+d(4),y-h+d(22),color)
            paint.color=color;paint.strokeWidth=d(1);paint.style=Paint.Style.STROKE
            c.drawPath(path,paint)
            path.lineTo(a+w,y);path.lineTo(a,y);path.close()
            paint.style=Paint.Style.FILL;paint.alpha=52;c.drawPath(path,paint)
        }
        paint.color=accent
        c.drawLine(screen(cursor),top,screen(cursor),top+h*3,paint)
        label(time(left.toLong()),a,height-d(10),muted)
        label("%.1f×".format(span/visible),a+w/2,height-d(10),accent,Paint.Align.CENTER)
        label(time((left+visible).toLong()),a+w,height-d(10),muted,Paint.Align.RIGHT)
    }
}

internal fun java.io.InputStream.scriptText():String = use {
    val out=java.io.ByteArrayOutputStream()
    val buffer=ByteArray(8192)
    while(true) {
        val count=read(buffer)
        if(count<0) break
        require(out.size()+count<=1024*1024)
        out.write(buffer,0,count)
    }
    out.toString("UTF-8").trim().removePrefix("\uFEFF")
}

private class PlaybackScreen(private val ctx:Context, private val player:ScriptPlayer,
    private val stop:()->Unit) {
    private val window=Dialog(ctx)
    private val page=LinearLayout(ctx).apply {
        orientation=LinearLayout.VERTICAL
        gravity=Gravity.CENTER_HORIZONTAL
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(ctx.getColor(R.color.surface),ctx.getColor(R.color.bg)))
        setPadding(ctx.dp(20),ctx.dp(14),ctx.dp(20),ctx.dp(18))
    }
    private fun label(size:Int,color:Int,bold:Boolean=false)=TextView(ctx).apply {
        setTextColor(ctx.getColor(color))
        textSize=size.toFloat()
        gravity=Gravity.CENTER
        setSingleLine()
        ellipsize=android.text.TextUtils.TruncateAt.END
        if(bold) setTypeface(typeface,Typeface.BOLD)
    }
    private val title=label(19,R.color.text,true)
    private val state=label(13,R.color.accent,true)
    private val next=label(15,R.color.muted)
    private val time=label(12,R.color.muted)
    private val ring=object:View(ctx) {
        var fraction=0f
        var name=""
        var remaining=""
        val p=Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign=Paint.Align.CENTER }
        val bounds=RectF()
        override fun onDraw(c:Canvas) {
            val x=width/2f
            val y=height/2f
            val r=minOf(x*.86f,y*.86f,ctx.dp(148).toFloat())
            if(r<1) return
            val accent=ctx.getColor(R.color.accent)
            p.style=Paint.Style.FILL
            p.color=accent
            p.alpha=12
            c.drawCircle(x,y,r*1.11f,p)
            p.color=ctx.getColor(R.color.surface)
            c.drawCircle(x,y,r,p)
            bounds.set(x-r,y-r,x+r,y+r)
            p.style=Paint.Style.STROKE
            p.strokeWidth=r*.052f
            p.strokeCap=Paint.Cap.ROUND
            p.color=ctx.getColor(R.color.accent_track)
            c.drawCircle(x,y,r,p)
            p.color=accent
            c.drawArc(bounds,-90f,fraction*360f,false,p)
            val angle=fraction*2*Math.PI
            val px=x+r*kotlin.math.sin(angle).toFloat()
            val py=y-r*kotlin.math.cos(angle).toFloat()
            p.style=Paint.Style.FILL
            c.drawCircle(px,py,r*.056f,p)
            p.color=ctx.getColor(R.color.surface)
            c.drawCircle(px,py,r*.024f,p)
            fun draw(s:String,size:Float,offset:Float,color:Int,bold:Boolean) {
                p.typeface=if(bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                p.color=ctx.getColor(color)
                p.textSize=r*size
                val n=p.breakText(s,true,r*1.5f,null)
                c.drawText(if(n<s.length) s.take((n-1).coerceAtLeast(0))+"…" else s,x,y+offset*r,p)
            }
            draw(name,.21f,-.23f,R.color.accent,true)
            draw(remaining,.38f,.21f,R.color.text,true)
            draw("阶段剩余",.106f,.48f,R.color.muted,false)
        }
    }
    private inner class Transport(val direction:Int):View(ctx) {
        private val brush=Paint(Paint.ANTI_ALIAS_FLAG)
        private val triangle=Path().apply {
            moveTo(-8f,-11f); lineTo(10f,0f); lineTo(-8f,11f);close()
        }
        override fun onDraw(c:Canvas) {
            val middle=direction==0
            val radius=minOf(width,height)*.47f
            val fg=if(middle) R.color.on_accent else R.color.text
            brush.color=ctx.getColor(if(middle) R.color.accent else R.color.control_surface)
            c.save()
            c.translate(width/2f,height/2f)
            c.drawCircle(0f,0f,radius,brush)
            val scale=radius/(if(middle) 29f else 26f)
            c.scale(if(direction<0) -scale else scale,scale)
            brush.color=ctx.getColor(fg)
            if(middle && !player.paused) {
                c.drawRoundRect(-8f,-10f,-2f,10f,2f,2f,brush)
                c.drawRoundRect(2f,-10f,8f,10f,2f,2f,brush)
            } else {
                if(!middle) {
                    c.drawRoundRect(8f,-10f,11f,10f,1.5f,1.5f,brush)
                    c.translate(-2f,0f)
                } else c.translate(1f,0f)
                c.drawPath(triangle,brush)
            }
            c.restore()
        }
        init {
            isFocusable=true
            setOnClickListener {
                if(direction==0) player.toggle() else player.jump(direction)
                update(player.position(SystemClock.elapsedRealtime()))
            }
        }
    }
    private val back=Transport(-1)
    private val toggle=Transport(0)
    private val forward=Transport(1)
    private val ribbon=ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal).apply {
        max=10000
        progressTintList=android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.accent))
    }
    fun show() {
        window.requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.setCanceledOnTouchOutside(false)
        window.setOnCancelListener { stop() }
        window.setContentView(page)
        val short=ctx.resources.configuration.screenHeightDp<540
        val size=if(short) 58 else 78
        title.text=player.title
        page.addView(title,-1,ctx.dp(32))
        page.addView(state,-1,ctx.dp(28))
        page.addView(ring,LinearLayout.LayoutParams(-1,0,1f))
        page.addView(next,-1,ctx.dp(if(short) 30 else 44))
        val row=LinearLayout(ctx).apply { gravity=Gravity.CENTER }
        back.contentDescription="上一个预设"
        forward.contentDescription="下一个预设"
        val side=ctx.dp(if(short) 46 else 54)
        row.addView(back,side,side)
        row.addView(toggle,LinearLayout.LayoutParams(ctx.dp(size),ctx.dp(size)).apply {
            marginStart=ctx.dp(24);marginEnd=ctx.dp(24)
        })
        row.addView(forward,side,side)
        page.addView(row,-1,ctx.dp(size+6))
        page.addView(ribbon,-1,ctx.dp(if(short) 14 else 24))
        page.addView(time,-1,ctx.dp(if(short) 22 else 32))
        page.addView(MaterialButton(ctx).apply {
            text="紧急停止"
            textSize=17f
            cornerRadius=ctx.dp(17)
            backgroundTintList=android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.danger))
            setTextColor(Color.WHITE)
            setOnClickListener { stop() }
        },-1,ctx.dp(60))
        update(0L)
        window.show()
        window.window?.setLayout(-1,-1)
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    fun dismiss()=window.dismiss()
    fun update(t:Long) {
        val i=player.index(t)
        val stage=player.stages[i]
        val elapsed=t-player.times[i]
        val duration=stage.seconds*1000L
        val left=(duration-elapsed).coerceAtLeast(0)
        val mode=if(player.paused) "已暂停" else if(stage.mode==null) "休息中" else "播放中"
        state.text="%s    ·    %02d / %02d".format(mode,i+1,player.stages.size)
        ring.fraction=(elapsed.toFloat()/duration).coerceIn(0f,1f)
        ring.remaining=clock(left+999)
        ring.name=stage.name
        ring.contentDescription=stage.name+"，剩余 "+ring.remaining
        ring.invalidate()
        val target=player.neighbor(i,1)
        next.text=if(target!=null) "下一预设    "+player.stages[target].name
            else if(i<player.stages.lastIndex) "接下来    休息" else "最后一个阶段"
        back.isEnabled=player.neighbor(i,-1)!=null
        forward.isEnabled=target!=null
        back.alpha=if(back.isEnabled) 1f else .32f
        forward.alpha=if(forward.isEnabled) 1f else .32f
        toggle.contentDescription=if(player.paused) "继续播放" else "暂停播放"
        toggle.invalidate()
        ribbon.progress=(10000L*t/player.total).toInt()
        time.text="剧本进度    "+clock(t)+"  /  "+clock(player.total)
    }
}
