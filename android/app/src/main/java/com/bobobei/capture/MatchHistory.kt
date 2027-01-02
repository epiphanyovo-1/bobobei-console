package com.bobobei.capture

import android.os.SystemClock

/** One trace per deal, including local penalty playback, excluding lobby and rematch wait. */
internal class MatchHistory(private val app:BoboApp, private val name:String) {
    private var start=0L
    private var mode=""
    private var outcome=""
    private var detail=""
    private var penalty=""
    private var penaltyAt=0L
    val active get()=start!=0L

    fun begin(number:Int,dual:Boolean,host:Boolean,equipped:Boolean) {
        if(active) return
        start=app.history.begin()
        mode="第 $number 局 · "+(if(dual) "双啵啵贝" else "单啵啵贝")+
            (if(host) " · 房主" else " · 加入者")+(if(equipped) " · 本机已连接" else " · 本机无设备")
        outcome=""; detail=""; penalty=""; penaltyAt=0L
    }
    fun score(result:String,summary:String) {
        if(!active) return
        outcome=result; detail=summary
    }
    fun penalty(description:String) {
        if(!active) return
        penalty=description
        penaltyAt=SystemClock.elapsedRealtime()
    }
    fun finish(reason:String="") {
        if(!active) return
        val id=start
        start=0L
        val text=buildString {
            append(outcome.ifBlank { "中止" }); append(" · "); append(mode)
            if(detail.isNotBlank()) append("\n$detail")
            if(penaltyAt!=0L) {
                val seconds=(SystemClock.elapsedRealtime()-penaltyAt)/1000.0
                append("\n失败惩罚 · $penalty · 计时 "+ "%.1f".format(seconds)+" 秒")
            }
            if(reason.isNotBlank()) append(" · $reason")
        }
        app.history.finish("联机对战·$name",id,text)
    }
}
