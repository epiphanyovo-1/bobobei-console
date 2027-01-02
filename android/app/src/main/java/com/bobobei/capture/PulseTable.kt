package com.bobobei.capture

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import kotlin.math.*

private val pigments=intArrayOf(0xffcb344e.toInt(),0xff2667c8.toInt(),0xff078062.toInt(),0xffbc7104.toInt(),0xff493d76.toInt())
private fun Canvas.legend(s:String,x:Float,y:Float,size:Float,p:Paint,color:Int=Color.WHITE) {
    p.color=color; p.textAlign=Paint.Align.CENTER; p.textSize=size
    p.typeface=Typeface.DEFAULT_BOLD
    drawText(s,x,y-(p.ascent()+p.descent())/2,p)
}

// Draw at a fixed logical size so the table and hand share the same artwork.
internal class PulseFace(val card:Int):Drawable() {
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas:Canvas)=with(canvas) {
        val w=bounds.width().toFloat()
        val h=bounds.height().toFloat()
        if(w<=0 || h<=0) return@with
        save()
        translate(bounds.exactCenterX(),bounds.exactCenterY())
        scale(w/76,h/104)
        p.color=0x4400121c
        drawRoundRect(-37f,-48f,37f,52f,9f,9f,p)
        p.color=0xfffffaf0.toInt()
        drawRoundRect(-37f,-51f,37f,49f,9f,9f,p)
        val col=if(card<0) 0xff153651.toInt() else pigments[min(4,card/13)]
        p.color=col
        drawRoundRect(-34f,-48f,34f,46f,7f,7f,p)
        save(); rotate(28f)
        p.color=0x22ffffff
        drawRoundRect(-24f,-36f,24f,36f,22f,22f,p)
        restore()
        if(card<0) {
            p.style=Paint.Style.STROKE; p.strokeWidth=2f; p.color=0xff86dfcd.toInt()
            for(i in 1..3) drawCircle(0f,0f,7f*i,p)
            p.style=Paint.Style.FILL
        } else {
            val s=face(card)
            repeat(2) {
                legend(if(card>=52) "★" else suits[card/13].first().toString(),-22f,-36f,12f,p)
                rotate(180f)
            }
            legend(s,0f,-1f,if(s.length==1) 44f else if(s.startsWith("+")) 32f else 23f,p)
        }
        restore()
    }
    override fun setAlpha(alpha:Int) {}
    override fun setColorFilter(colorFilter:ColorFilter?) {}
    @Deprecated("Deprecated in Android") override fun getOpacity()=PixelFormat.TRANSLUCENT
}

internal class PulseTable(ctx:Context):View(ctx) {
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    private val art=Array(55) { PulseFace(it-1).apply { setBounds(-38,-52,38,52) } }
    private val last=intArrayOf(-1,-1)
    private val stamp=LongArray(2)
    private val playNo=IntArray(2)
    private var count=0
    private var deck=0
    private var top=0
    private var suit=0
    private var active=-1
    private val d=resources.displayMetrics.density
    init { visibility=GONE }
    fun showState(v:List<String>,me:Int) {
        visibility=VISIBLE
        count=v[14].toInt(); deck=v[13].toInt(); top=v[2].toInt(); suit=v[3].toInt()
        for(i in 0..1) {
            val seat=if(i==0) 1-me else me
            last[i]=v[19+seat].toInt()
            val n=v[21+seat].toInt()
            if(n!=playNo[i]) { stamp[i]=SystemClock.elapsedRealtime(); playNo[i]=n }
        }
        active=when { playNo.maxOrNull()==0 -> -1; playNo[0]>playNo[1] -> 0; else -> 1 }
        contentDescription="对方 $count 张，牌堆 $deck 张，当前 ${title(top)}，"+(0..1).joinToString { (if(it==0) "对方" else "我")+if(last[it]<0) "未出" else title(last[it]) }
        invalidate()
    }
    override fun onDraw(c:Canvas)=with(c) {
        val w=width/d
        val h=height/d
        save(); scale(d,d)
        p.shader=LinearGradient(0f,0f,w,h,0xff185952.toInt(),0xff102539.toInt(),Shader.TileMode.CLAMP)
        drawRoundRect(0f,0f,w,h,20f,20f,p); p.shader=null
        p.color=0x407ad7bf; p.style=Paint.Style.STROKE; p.strokeWidth=1f
        drawRoundRect(6f,6f,w-6,h-6,16f,16f,p)
        drawCircle(w/2,h/2,78f,p); drawCircle(w/2,h/2,73f,p)
        p.style=Paint.Style.FILL
        fun tile(card:Int,x:Float,y:Float,k:Float,angle:Float) {
            save(); translate(x,y); rotate(angle); scale(k,k); art[card+1].draw(this); restore()
        }
        val n=min(count,9)
        repeat(n) {
            val pos=it-(n-1)*.5f
            tile(-1,w/2+pos*12,23f+abs(pos),.31f,pos*4)
        }
        legend("对方  $count",48f,25f,12f,p)
        legend("余牌  $deck",w-48,25f,12f,p)
        val mid=h/2+3
        val gap=min(50f,w*.165f)
        for(i in 0..1) {
            val sign=if(i==0) -1 else 1
            val x=w/2+gap*sign
            val t=((SystemClock.elapsedRealtime()-stamp[i])/340f).coerceIn(0f,1f)
            val f=(1-t)*(1-t)
            if(i==active){
                p.color=0xffefce87.toInt()
                drawRoundRect(x-34,mid-45,x+34,mid+45,10f,10f,p)
            }
            if(last[i]>=0) tile(last[i],x-gap*f*sign,mid+sign*100*f,.80f-.20f*f,sign*16*f)
            else {
                p.color=0x22000000; drawRoundRect(x-30,mid-41,x+30,mid+41,8f,8f,p)
                legend("待出",x,mid,13f,p,0xffb5d7d2.toInt())
            }
            legend((if(i==0) "对方" else "我方")+if(i==active) " · 最新" else "",x,mid+56,12f,p)
            if(t<1) postInvalidateOnAnimation()
        }
        if(active<0) tile(top,w/2,mid,.74f,0f)
        legend("接  "+title(top)+"    /    "+suits[suit],w/2,h-18,14f,p,0xffffdda3.toInt())
        restore()
    }
}
