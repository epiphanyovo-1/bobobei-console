package com.bobobei.capture

import android.app.DatePickerDialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*

private fun Long.date()=Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate()
private fun LocalDate.ms()=atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
private fun fmt(t:Long)=PlayRecordStore.formatDuration(t)
private fun PlayRecord.overlap(a:Long,b:Long)=(min(end,b)-max(startAt,a)).coerceAtLeast(0)
private fun Context.p(n:Int)=(resources.displayMetrics.density*n).roundToInt()
private fun Context.fill(color:Int,round:Int=18)=GradientDrawable().apply {
    setColor(getColor(color));cornerRadius=p(round).toFloat()
}

private class PeriodStats(rows:List<PlayRecord>,val start:LocalDate,val until:LocalDate) {
    val a=start.ms()
    val b=until.ms()
    val records=rows.filter { it.startAt in a until b || it.overlap(a,b)>0 }
    val usage=records.filterNot { it.connection }
    val modes=usage.groupBy { it.category }.mapValues { (_,list)->list.sumOf { it.overlap(a,b) } }
        .toList().sortedByDescending { it.second }
    val total=modes.sumOf { it.second }
    val connections=records.filter { it.connection }
    val connected=connections.sumOf { it.overlap(a,b) }
    val drops=connections.filter { it.startAt in a until b }.mapNotNull { it.loss }
    val ranking=usage.flatMap { r ->
        if(r.presets.isNotEmpty()) r.presets.filter { r.startAt+it.first in a until b }.map { it.second }
        else if(r.category=="控制台" && r.startAt in a until b && '·' in r.project &&
            r.project.substringAfter('·')!="自定义") listOf(r.project.substringAfter('·')) else emptyList()
    }.groupingBy { it }.eachCount().toList().sortedByDescending { it.second }
    fun percent(t:Long)=if(total==0L) "0%" else "%.1f%%".format(100.0*t/total)
    fun day(d:LocalDate)=usage.sumOf { it.overlap(d.ms(),d.plusDays(1).ms()) }
    fun report():String {
        val days=List(start.lengthOfMonth()) { start.plusDays(it.toLong()) }.map { it to day(it) }
        val peak=days.maxByOrNull { it.second }
        val count=days.count { it.second>0 }
        return buildString {
            appendLine("${YearMonth.from(start)}  ·  使用月报")
            appendLine("使用 ${fmt(total)}　活跃 $count 天")
            if(count>0 && peak!=null) {
                appendLine("活跃日均 ${fmt(total/count)}")
                appendLine("最活跃  ${peak.first}   ${fmt(peak.second)}")
            }
            appendLine("\n模式时长与占比")
            if(modes.isEmpty()) appendLine("暂无使用记录")
            modes.forEach { (m,t)->appendLine("$m    ${fmt(t)}    ${percent(t)}") }
            appendLine("\n常用预设")
            if(ranking.isEmpty()) appendLine("暂无可识别的预设")
            ranking.take(10).forEachIndexed { i,(n,v)->appendLine("${i+1}.  $n    $v 次") }
            appendLine("\n设备连接  ${fmt(connected)}")
            appendLine(if(drops.isEmpty()) "电量数据不足" else "电量消耗  ${drops.sum()} 个百分点（${drops.size} 次可统计连接）")
            appendLine("心率记录  ${usage.count { it.heart }} 次")
            append("\n按本地时间拆分跨日时长，连接不计入使用。电量按连接开始日归属。")
        }
    }
}

internal class DataCenter(private val ctx:MainActivity,private val page:LinearLayout,
    private val store:PlayRecordStore,private val output:(String,String)->Unit,private val restore:()->Unit) {
    private var rows=listOf<PlayRecord>()
    private var day=LocalDate.now()
    private var limit=20
    private var filter="全部"
    private var selected=mutableSetOf<String>()
    private var selecting=false
    private var history:LinearLayout?=null
    private var deleteButton:MaterialButton?=null
    private var reportText=""
    private var monthOnly=false
    private val df=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private fun dp(n:Int)=ctx.p(n)
    private fun toast(s:String)=Toast.makeText(ctx,s,Toast.LENGTH_SHORT).show()
    private fun dialog()=MaterialAlertDialogBuilder(ctx)
    private fun block(parent:LinearLayout?=null)=LinearLayout(ctx).apply {
        orientation=LinearLayout.VERTICAL
        parent?.addView(this,-1,-2)
    }
    private fun card():LinearLayout=block().apply {
        background=ctx.fill(R.color.surface)
        setPadding(dp(15),dp(14),dp(15),dp(14))
        page.addView(this,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(12) })
    }
    private fun row(parent:LinearLayout)=LinearLayout(ctx).apply {
        gravity=Gravity.CENTER_VERTICAL
        parent.addView(this,-1,-2)
    }
    private fun text(parent:LinearLayout,s:String,size:Int=14,color:Int=R.color.text,
        weight:Float=0f,bold:Boolean=false)=TextView(ctx).apply {
        text=s;textSize=size.toFloat();setTextColor(ctx.getColor(color))
        if(bold) setTypeface(typeface,Typeface.BOLD)
        setPadding(0,dp(4),0,dp(4))
        if(weight>0) parent.addView(this,LinearLayout.LayoutParams(0,-2,weight))
        else parent.addView(this,-2,-2)
    }
    private fun button(parent:LinearLayout,s:String,action:()->Unit)=MaterialButton(ctx).apply {
        text=s;textSize=13f
        setPadding(dp(4),0,dp(4),0)
        minWidth=0;minimumWidth=0
        cornerRadius=dp(13)
        backgroundTintList=android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.control_surface))
        setTextColor(ctx.getColor(R.color.accent))
        setOnClickListener { action() }
        parent.addView(this,LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(2),0,dp(2),0) })
    }
    private fun heading(parent:LinearLayout,s:String)=text(parent,s,17,R.color.text,bold=true)
    private fun hint(parent:LinearLayout,s:String)=text(parent,s,12,R.color.muted)
    private fun change(date:LocalDate) {
        day=date;limit=20;monthOnly=false;selected.clear();selecting=false;draw()
    }
    fun refresh() {
        store.submit {
            val result=runCatching { store.all() }
            ctx.runOnUiThread {
                if(!ctx.isDestroyed) result.onSuccess { data ->
                    rows=data
                    selected.retainAll(rows.map { it.id }.toSet())
                    draw()
                }.onFailure { toast("历史文件读取失败，已保留原文件") }
            }
        }
    }
    fun write(uri:android.net.Uri,kind:String) {
        val report=reportText
        store.submit {
            val result=runCatching {
                checkNotNull(ctx.contentResolver.openOutputStream(uri,"wt")).use {
                    when(kind) {
                        "csv" -> store.csv(it)
                        "report" -> it.write(report.toByteArray())
                        else -> store.backup(it)
                    }
                }
            }
            ctx.runOnUiThread { toast(if(result.isSuccess) "已保存到所选位置" else "写入失败，请检查存储空间或权限") }
        }
    }
    fun restoreFile(uri:android.net.Uri) {
        dialog().setTitle("合并历史备份？").setMessage("仅导入本应用导出的历史备份。相同编号的记录将跳过，现有记录不会被覆盖。")
            .setNegativeButton("取消",null).setPositiveButton("恢复") { _,_->
                store.submit {
                    val result=runCatching { checkNotNull(ctx.contentResolver.openInputStream(uri)).use(store::restore) }
                    ctx.runOnUiThread {
                        result.onSuccess { toast("已恢复 $it 条记录");refresh() }
                            .onFailure { toast("备份无效或读取失败，未合并数据") }
                    }
                }
            }.show()
    }
    private fun draw() {
        page.removeAllViews()
        val month=YearMonth.from(day)
        val first=month.atDay(1)
        val stats=PeriodStats(rows,first,first.plusMonths(1))
        val monday=day.minusDays(day.dayOfWeek.value-1L)
        val week=PeriodStats(rows,monday,monday.plusWeeks(1))
        val overview=card()
        val nav=row(overview)
        button(nav,"‹ 上月") { change(day.minusMonths(1)) }
        text(nav,"$month",17,R.color.text,1.45f,true).apply {
            gravity=Gravity.CENTER
            setOnClickListener { pick() }
        }
        button(nav,"下月 ›") { change(day.plusMonths(1)) }.isEnabled=month<YearMonth.now()
        val totals=row(overview)
        listOf("当日" to stats.day(day),"当周" to week.total,"当月" to stats.total).forEach { (s,t) ->
            val col=block()
            totals.addView(col,LinearLayout.LayoutParams(0,-2,1f))
            text(col,s,12,R.color.muted)
            text(col,fmt(t),if(ctx.resources.configuration.screenWidthDp<380) 14 else 17,R.color.accent,bold=true)
        }
        val date=row(overview)
        text(date,"$day  ·  周一至周日",12,R.color.muted,2.7f)
        button(date,"选日期") { pick() }
        button(date,"今天") { change(LocalDate.now()) }
        val calendar=card()
        val cap=row(calendar)
        text(cap,"活跃日历",17,R.color.text,1f,true)
        text(cap,"少  ",12,R.color.muted)
        for(alpha in listOf(0,65,120,185,255)) {
            cap.addView(View(ctx).apply {
                background=ctx.fill(if(alpha==0) R.color.control_surface else R.color.accent,3)
                if(alpha!=0) this.alpha=alpha/255f
            },LinearLayout.LayoutParams(dp(11),dp(11)).apply { marginEnd=dp(3) })
        }
        text(cap," 多",12,R.color.muted)
        val end=minOf(first.plusMonths(1).minusDays(1),LocalDate.now())
        val begin=end.minusDays(end.dayOfWeek.value-1L).minusWeeks(52)
        val map=mutableMapOf<LocalDate,Long>()
        rows.filterNot { it.connection }.forEach { r ->
            var d=maxOf(begin,r.startAt.date())
            val last=minOf(end,r.end.date())
            while(d<=last) {
                val ms=r.overlap(d.ms(),d.plusDays(1).ms())
                map[d]=(map[d] ?: 0)+ms
                d=d.plusDays(1)
            }
        }
        val scroll=HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled=false }
        val heat=HeatMap(ctx,begin,end,day,map) { change(it) }
        scroll.addView(heat,dp(53*15+32),dp(137))
        calendar.addView(scroll,-1,dp(137))
        scroll.post { scroll.scrollTo(dp(15*((day.toEpochDay()-begin.toEpochDay())/7).toInt()+26)-scroll.width/2,0) }
        hint(calendar,"左右滑动浏览，点选日期。分档为 0、不到 1 分钟、1、10、30 分钟以上。")
        val summary=stats.report()
        val actions=row(calendar)
        button(actions,"当日明细") { subset("当日记录",rows.filter { it.startAt.date()==day || it.overlap(day.ms(),day.plusDays(1).ms())>0 }) }
        button(actions,"本周明细") { subset("周一  $monday  起",week.records) }
        button(actions,"查看月报") {
            reportText=summary
            dialog().setTitle("每月报告").setMessage(reportText).setPositiveButton("导出月报") { _,_->output("report","BoboBei-$month.txt") }
                .setNegativeButton("关闭",null).show()
        }
        val brief=card()
        heading(brief,"$month  ·  月报摘要")
        text(brief,summary.substringAfter("\n").substringBefore("\n\n"),14,R.color.muted)
        val insights=card()
        heading(insights,"$month  ·  模式占比")
        if(stats.modes.isEmpty()) hint(insights,"本月暂无已结束的使用记录")
        val colors=listOf(R.color.accent,R.color.suction,R.color.electric,R.color.vibration,R.color.accent2)
        stats.modes.forEachIndexed { i,(name,t) ->
            val line=row(insights)
            text(line,name,14,R.color.text,1f)
            text(line,fmt(t)+"    "+stats.percent(t),13,colors[i%colors.size],bold=true)
            insights.addView(ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal).apply {
                max=1000;progress=(1000.0*t/maxOf(1L,stats.total)).roundToInt()
                progressTintList=android.content.res.ColorStateList.valueOf(ctx.getColor(colors[i%colors.size]))
            },-1,dp(9))
        }
        hint(insights,"按已结束会话时长统计，含暂停和休息，设备连接单列。")
        val rank=card()
        heading(rank,"常用预设  ·  当月")
        if(stats.ranking.isEmpty()) hint(rank,"暂无预设记录")
        stats.ranking.take(5).forEachIndexed { i,(name,count) ->
            val line=row(rank)
            text(line,"%02d    ".format(i+1),14,R.color.accent,bold=true)
            text(line,name,14,R.color.text,1f)
            text(line,"$count 次",14,R.color.muted)
        }
        hint(rank,"按启动次数排名，含新版剧本实际进入的预设。")
        val device=card()
        heading(device,"设备  ·  当月")
        val line=row(device)
        text(line,"连接时长",14,R.color.muted,1f)
        text(line,fmt(stats.connected),17,R.color.suction,bold=true)
        val power=row(device)
        text(power,"累计电量消耗",14,R.color.muted,1f)
        text(power,if(stats.drops.isEmpty()) "数据不足" else "${stats.drops.sum()} 个百分点",16,R.color.accent,bold=true)
        hint(device,"按连接首末电量之差统计，排除缺失或回升记录。共 ${stats.drops.size} 次有效连接，按连接开始日归属。")
        button(row(device),"连接明细") { subset("本月连接",stats.connections) }
        val tools=card()
        heading(tools,"本地数据")
        hint(tools,"CSV 导出记录摘要。历史备份包含波形、心率等个人数据，请妥善保管。")
        val options=row(tools)
        button(options,"导出 CSV") { output("csv","BoboBei-history.csv") }
        button(options,"备份历史") { output("backup","BoboBei-${LocalDate.now()}.bobo") }
        button(options,"恢复备份") { restore() }
        history=card()
        showHistory()
    }
    private fun pick() {
        DatePickerDialog(ctx,{ _,y,m,d -> change(LocalDate.of(y,m+1,d)) },day.year,day.monthValue-1,day.dayOfMonth)
            .apply { datePicker.maxDate=System.currentTimeMillis() }.show()
    }
    private fun subset(title:String,records:List<PlayRecord>) {
        if(records.isEmpty()) return toast("该时段暂无记录")
        dialog().setTitle(title).setItems(records.map {
            "${PlayRecordStore.formatTime(it.startAt)}　${it.project}　${fmt(it.durationMs)}"
        }.toTypedArray()) { _,i-> detail(records[i]) }.setNegativeButton("关闭",null).show()
    }
    private fun remove(ids:Set<String>) {
        if(ids.isEmpty()) return toast("请先选择记录")
        dialog().setTitle("删除 ${ids.size} 条记录？").setMessage("对应波形和心率数据也会从本机移除，统计与月报会重新计算。此操作无法撤销。")
            .setNegativeButton("取消",null).setPositiveButton("删除") { _,_->
                store.submit {
                    val result=runCatching { store.remove(ids) }
                    ctx.runOnUiThread {
                        if(result.isFailure) toast("删除未完全成功，请检查存储空间")
                        selected.clear();selecting=false;refresh()
                    }
                }
            }.show()
    }
    private fun showHistory() {
        val panel=history ?: return
        panel.removeAllViews()
        val records=rows.filter { (!monthOnly || YearMonth.from(it.startAt.date())==YearMonth.from(day)) &&
            when(filter) {
                "全部" -> true
                "有心率" -> it.heart
                "有波形" -> it.sampled
                else -> it.category==filter
            } }
        heading(panel,"历史记录  ·  ${records.size}")
        val tools=row(panel)
        button(tools,if(monthOnly) "当月" else "所有月份") { monthOnly=!monthOnly;selected.clear();limit=20;showHistory() }
        button(tools,"$filter ▾") {
            val keys=(listOf("全部","有心率","有波形")+rows.map { it.category }).distinct()
            dialog().setItems(keys.toTypedArray()) { _,i-> filter=keys[i];selected.clear();limit=20;showHistory() }.show()
        }
        button(tools,if(selecting) "取消" else "选择删除") { selecting=!selecting;selected.clear();showHistory() }
        deleteButton=null
        if(selecting) {
            val group=row(panel)
            button(group,"全选筛选结果") { selected.addAll(records.map { it.id });showHistory() }
            deleteButton=button(group,"删除已选 (${selected.size})") { remove(selected.toSet()) }.apply { setTextColor(ctx.getColor(R.color.danger)) }
        }
        hint(panel,"点按记录查看详情。旧记录没有采样时无法回放。")
        records.take(limit).forEach { r ->
            val line=row(panel)
            val col=block()
            val check=if(selecting) CheckBox(ctx).apply { isChecked=r.id in selected;isClickable=false;line.addView(this) } else null
            line.addView(col,LinearLayout.LayoutParams(0,-2,1f))
            text(col,r.project,15,R.color.text,bold=true)
            hint(col,df.format(Instant.ofEpochMilli(r.startAt).atZone(ZoneId.systemDefault())))
            text(col,r.outcome,12,R.color.muted)
            val end=block();line.addView(end,-2,-2)
            text(end,fmt(r.durationMs),14,R.color.accent,bold=true)
            hint(end,when {r.heart->"心率 · 回放";r.sampled->"波形回放";else->"详情 ›"})
            line.setOnClickListener {
                if(check==null) detail(r) else {
                    if(!selected.add(r.id)) selected.remove(r.id)
                    check.isChecked=r.id in selected
                    deleteButton?.text="删除已选 (${selected.size})"
                }
            }
            panel.addView(View(ctx).apply { setBackgroundColor(ctx.getColor(R.color.divider)) },-1,dp(1))
        }
        if(records.size>limit) button(row(panel),"加载更多") {limit+=20;showHistory()}
    }
    private fun detail(r:PlayRecord) {
        store.submit {
            val points=runCatching { store.points(r) }.getOrNull()
            ctx.runOnUiThread {
                if(ctx.isDestroyed || ctx.isFinishing) return@runOnUiThread
                val body=block()
                body.setPadding(dp(20),dp(8),dp(20),dp(6))
                hint(body,df.format(Instant.ofEpochMilli(r.startAt).atZone(ZoneId.systemDefault()))+"    ·    "+fmt(r.durationMs))
                text(body,r.outcome)
                if(r.connection) {
                    text(body,"连接电量  "+(r.firstBattery?.let {"$it%"} ?: "—")+" → "+(r.lastBattery?.let {"$it%"} ?: "—"))
                    hint(body,r.loss?.let { "消耗 $it 个百分点" } ?: "电量数据不足或连接期间有充电")
                } else if(points.isNullOrEmpty()) hint(body,"没有可用的波形或心率采样")
                else playback(body,r,points)
                dialog().setTitle(r.project).setView(ScrollView(ctx).apply {addView(body)})
                    .setNegativeButton("删除记录") { _,_->remove(setOf(r.id)) }.setPositiveButton("关闭",null).show()
            }
        }
    }
    private fun playback(body:LinearLayout,r:PlayRecord,points:List<PointSample>) {
        val rates=points.map { it.bpm }.filter { it>0 }
        heading(body,"离线回放")
        hint(body,"仅回看应用输出采样，不连接或驱动设备。")
        if(rates.isNotEmpty()) text(body,"心率  ${rates.minOrNull()} – ${rates.maxOrNull()} bpm    平均 ${rates.average().roundToInt()} bpm",13,R.color.accent)
        val graph=TraceGraph(ctx,points,r.durationMs.coerceAtLeast(1))
        body.addView(graph,-1,dp(if(rates.isEmpty()) 210 else 280))
        val cursor=text(body,"",13,R.color.muted)
        val slider=SeekBar(ctx).apply { max=10000 }
        body.addView(slider,-1,-2)
        var active=false
        var position=0L
        var speed=1
        var last=0L
        val tools=row(body)
        lateinit var play:MaterialButton
        fun seek(t:Long) {
            position=t.coerceIn(0L,r.durationMs)
            graph.position=position
            graph.invalidate()
            slider.progress=(position*10000/r.durationMs.coerceAtLeast(1)).toInt()
            val sample=points.lastOrNull { it.ms<=position } ?: points.first()
            val l=sample.levels
            val bpm=points.lastOrNull { it.ms<=position && it.bpm>0 }
            cursor.text="${fmt(position)} / ${fmt(r.durationMs)}    吸 ${l.suction}%  震 ${l.vibration}%  电 ${l.electric}%"+
                (bpm?.let { "  ${it.bpm} bpm" } ?: "")
        }
        val tick=object:Runnable {
            override fun run() {
                if(!active || !body.isAttachedToWindow) return
                val now=android.os.SystemClock.elapsedRealtime()
                seek(position+(now-last)*speed)
                last=now
                if(position>=r.durationMs) { active=false;play.text="重播" }
                else body.postDelayed(this,50)
            }
        }
        play=button(tools,"播放") {
            active=!active
            body.removeCallbacks(tick)
            play.text=if(active) "暂停" else "播放"
            if(active) {
                if(position>=r.durationMs) seek(0)
                last=android.os.SystemClock.elapsedRealtime()
                body.post(tick)
            }
        }
        lateinit var rate:MaterialButton
        rate=button(tools,"1×") {
            speed=when(speed) {1->4;4->16;else->1}
            rate.text="${speed}×"
        }
        slider.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b:SeekBar,v:Int,user:Boolean) {
                if(user) seek(v*r.durationMs/10000)
            }
            override fun onStartTrackingTouch(b:SeekBar) { active=false;play.text="播放";body.removeCallbacks(tick) }
            override fun onStopTrackingTouch(b:SeekBar)=Unit
        })
        seek(0)
    }
}

private class HeatMap(ctx:Context,val begin:LocalDate,val end:LocalDate,val day:LocalDate,
    val values:Map<LocalDate,Long>,val select:(LocalDate)->Unit):View(ctx) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        setMeasuredDimension(context.p(53*15+32),context.p(137))
    }
    private val scale=resources.displayMetrics.density
    override fun onDraw(c:Canvas) {
        c.scale(scale,scale)
        paint.textSize=10f
        var lastMonth=-1
        for(col in 0..52) {
            val monday=begin.plusWeeks(col.toLong())
            val x=27f+15*col
            if(monday.monthValue!=lastMonth && col<=51) {
                paint.color=context.getColor(R.color.muted)
                c.drawText("${monday.monthValue}月",x,15f,paint)
                lastMonth=monday.monthValue
            }
            for(row in 0..6) {
                val d=monday.plusDays(row.toLong())
                if(d>end) break
                val y=23f+15*row
                if(col==0 && row%2==0) {
                    paint.color=context.getColor(R.color.muted)
                    c.drawText("一二三四五六日"[row].toString(),4f,y+10,paint)
                }
                val ms=values[d] ?: 0L
                paint.color=context.getColor(if(ms==0L) R.color.control_surface else R.color.accent)
                if(ms>0) paint.alpha=when { ms<60000 -> 65;ms<600000->120;ms<1800000->185;else->255 }
                c.drawRoundRect(x,y,x+12,y+12,3f,3f,paint)
                if(d==day) {
                    paint.color=context.getColor(R.color.text);paint.style=Paint.Style.STROKE;paint.strokeWidth=1.3f
                    c.drawRoundRect(x-1,y-1,x+13,y+13,3f,3f,paint)
                    paint.style=Paint.Style.FILL
                }
            }
        }
    }
    override fun onTouchEvent(e:MotionEvent):Boolean {
        if(e.actionMasked==MotionEvent.ACTION_UP) {
            val col=floor((e.x/scale-26)/15).toInt()
            val row=floor((e.y/scale-22)/15).toInt()
            val d=begin.plusDays((col*7+row).toLong())
            if(col in 0..52 && row in 0..6 && d<=end) select(d)
        }
        return true
    }
}

private class TraceGraph(ctx:Context,private val data:List<PointSample>,val duration:Long):View(ctx) {
    var position=0L
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val colors=listOf(R.color.suction,R.color.vibration,R.color.electric,R.color.accent)
    private val rates=data.filter { it.bpm>0 }
    private val paths=mutableListOf<Path>()
    private val labels=listOf("吮吸","震动","微电流","心率")
    private val lanes=if(rates.isEmpty()) 3 else 4
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        paths.clear()
        val low=(rates.minOfOrNull { it.bpm } ?: 0)-5
        val high=(rates.maxOfOrNull { it.bpm } ?: 0)+5
        val lane=h.toFloat()/lanes
        repeat(lanes) { i ->
            val path=Path()
            var previous=0f
            val list=if(i==3) rates else data
            list.forEachIndexed { j,p ->
                val fraction=when(i) {
                    0 -> p.levels.suction/100f
                    1 -> p.levels.vibration/100f
                    2 -> p.levels.electric/100f
                    else -> (p.bpm-low).toFloat()/(high-low)
                }
                val x=w*p.ms.toFloat()/duration
                val y=(i+1)*lane-context.p(5)-fraction*(lane-context.p(24))
                if(j==0) path.moveTo(x,y)
                else {
                    if(i<3) path.lineTo(x,previous)
                    path.lineTo(x,y)
                }
                previous=y
            }
            if(i<3) path.lineTo(w.toFloat(),previous)
            else if(list.size==1) path.addCircle(w*list[0].ms.toFloat()/duration,previous,context.p(2).toFloat(),Path.Direction.CW)
            paths.add(path)
        }
    }
    override fun onDraw(c:Canvas) {
        paint.textSize=context.p(12).toFloat()
        paint.strokeWidth=resources.displayMetrics.density*1.4f
        paths.forEachIndexed { i,path ->
            paint.color=context.getColor(colors[i])
            paint.style=Paint.Style.FILL
            c.drawText(labels[i],4f,i*height.toFloat()/lanes+context.p(14),paint)
            paint.style=Paint.Style.STROKE
            c.drawPath(path,paint)
        }
        val x=width*position.toFloat()/duration
        paint.color=context.getColor(R.color.text)
        c.drawLine(x,0f,x,height.toFloat(),paint)
    }
}
