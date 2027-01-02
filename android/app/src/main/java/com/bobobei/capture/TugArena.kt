package com.bobobei.capture

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.*

/** One shared rope coordinate system, mirrored local skeletons for the two players. */
class TugArena(context:Context,private val day:Boolean):View(context) {
    companion object {
        val names=listOf("橘猫","奶狗","奶牛猫","柴犬","紫喵","斑点狗")
    }
    var pinkSkin=0
    var greenSkin=1
    private val ink=0xff292339.toInt()
    private val cream=0xfffff2d9.toInt()
    private val coral=0xffff647b.toInt()
    private val mint=0xff52efcf.toInt()
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap=Paint.Cap.ROUND
        strokeJoin=Paint.Join.ROUND
        textAlign=Paint.Align.CENTER
        typeface=Typeface.DEFAULT_BOLD
    }
    private val sky=LinearGradient(0f,0f,0f,264f,if(day) 0xff83cff7.toInt() else 0xff243464.toInt(),if(day) 0xfffff3cb.toInt() else 0xff8875b6.toInt(),Shader.TileMode.CLAMP)
    private val path=Path()
    private val clip=Path()
    private lateinit var g:Canvas
    private var left=0
    private var right=0
    private var shift=0f
    private var last=0L
    private var finish=0L
    private val hits=longArrayOf(-2000,-2000)
    private var time=0f
    private var playing=false
    private var localCat=true
    fun resetRound() {
        left=0
        right=0
        shift=0f
        finish=0L
        hits.fill(-2000L)
        invalidate()
    }
    fun update(cat:Int,dog:Int,host:Boolean,done:Boolean) {
        val now=SystemClock.uptimeMillis()
        playing=true
        localCat=host
        if(cat!=left) hits[0]=now
        if(dog!=right) hits[1]=now
        left=cat
        right=dog
        if(done && finish==0L) finish=now
        invalidate()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        clip.reset()
        val radius=18*resources.displayMetrics.density
        clip.addRoundRect(0f,0f,w.toFloat(),h.toFloat(),radius,radius,Path.Direction.CW)
    }
    private fun paint(color:Int,stroke:Float=0f):Paint {
        pen.color=color
        pen.style=if(stroke>0) Paint.Style.STROKE else Paint.Style.FILL
        pen.strokeWidth=stroke
        return pen
    }
    private fun oval(x:Float,y:Float,a:Float,b:Float,color:Int,edge:Float=0f) {
        g.drawOval(x-a,y-b,x+a,y+b,paint(color))
        if(edge>0) g.drawOval(x-a,y-b,x+a,y+b,paint(ink,edge))
    }
    private fun line(x:Float,y:Float,u:Float,v:Float,c:Int,w:Float) {
        g.drawLine(x,y,u,v,paint(c,w))
    }
    private fun curve(x:Float,y:Float,u:Float,v:Float,a:Float,b:Float,c:Int,w:Float) {
        path.rewind(); path.moveTo(x,y); path.quadTo(u,v,a,b)
        g.drawPath(path,paint(c,w))
    }
    private fun triangle(x:Float,y:Float,u:Float,v:Float,a:Float,b:Float,c:Int,e:Float=0f) {
        path.rewind(); path.moveTo(x,y); path.lineTo(u,v); path.lineTo(a,b); path.close()
        g.drawPath(path,paint(c))
        if(e>0) g.drawPath(path,paint(ink,e))
    }
    private fun label(s:String,x:Float,y:Float,size:Float,color:Int) {
        pen.textSize=size
        g.drawText(s,x,y,paint(color))
    }
    override fun onDraw(canvas:Canvas) {
        val now=SystemClock.uptimeMillis()
        val dt=(now-last).coerceIn(0,50)*.001f
        last=now
        time+=dt
        val t=time
        val target=102f*tanh((right-left)/17f)
        shift+=(target-shift)*(1-exp(-dt*10))
        val end=if(finish==0L) 0f else ((now-finish)/450f).coerceIn(0f,1f)
        val scale=min(width/800f,height/320f)
        g=canvas
        g.save()
        g.clipPath(clip)
        g.drawColor(0xff243464.toInt())
        g.translate(width/2f-400*scale,height/2f-160*scale)
        g.scale(scale,scale)
        val p=paint(cream)
        p.shader=sky
        g.drawRect(-800f,-100f,1600f,270f,p)
        p.shader=null
        if(day) {
            oval(400f,99f,46f,46f,0x55fff8d2)
            oval(400f,99f,34f,34f,0xffffc84e.toInt())
            for(i in 0..3) {
                val cx=47f+i*227+13*sin(t*.34f+i)
                val cy=111f+22*cos(i*4f)
                oval(cx,cy,51f,13f,Color.WHITE)
                oval(cx-15,cy-10,22f,18f,Color.WHITE)
                oval(cx+12,cy-17,20f,24f,Color.WHITE)
            }
        } else {
            for(i in 0..42) {
                val x=(i*137%800).toFloat()
                val y=(i*73%143).toFloat()
                val a=1.4f+sin(t*2+i)
                oval(x,y,a,a,0xbbfff3cb.toInt())
            }
            oval(398f,98f,44f,44f,0x25ffead4)
            oval(398f,98f,33f,33f,0xffffdfa4.toInt())
            oval(411f,87f,28f,28f,0xff56578e.toInt())
        }
        for(i in -2..8) {
            val x=i*116f
            oval(x,243f,127f,80f+31*cos(i*2f),if(day) 0xff91c5ae.toInt() else 0xff45487b.toInt())
            oval(x+25,258f,105f,52f+17*sin(i*2f),if(day) 0xff61ac91.toInt() else 0xff303962.toInt())
        }
        for(i in 0..1) {
            g.save()
            if(i==1) { g.translate(800f,0f); g.scale(-1f,1f) }
            curve(-5f,39f,140f,125f,335f,-4f,0xff242948.toInt(),3f)
            for(j in 0..9) {
                val f=j/10f
                val x=-5+290*f+50*f*f
                val y=39+172*f-215*f*f
                triangle(x,y,x+19,y+6-13*f,x+11+3*sin(t*2+j),y+22-j,if(j%2==0) coral else mint)
            }
            g.restore()
        }
        g.drawRect(-800f,251f,1600f,500f,paint(if(day) 0xffb6df93.toInt() else 0xff213349.toInt()))
        line(-800f,251f,1600f,251f,if(day) 0xff459479.toInt() else 0xff69b2a6.toInt(),6f)
        for(i in 0..39) {
            val x=i*21f
            val y=262f+i*43%53
            line(x,y,x+9,y,0x485cb6ad,3f)
        }
        line(400f,252f,400f,290f,0x99ffffff.toInt(),4f)
        triangle(391f,241f,409f,241f,400f,250f,cream)
        val center=400+shift
        val pullY=194+3*sin(t*3)
        val slack=if(playing) 3f+end*21 else 12+3*sin(t*2)
        val ropeY=pullY+slack*.5f
        for(i in 0..1) {
            val cat=i==0
            val dir=if(cat) 1f else -1f
            val age=(now-hits[i])*.001f
            val force=if(age<.52f) sin(min(age*18f,1.57f))*exp(-age*5) else 0f
            val outcome=(if(cat) left-right else right-left).compareTo(0)
            g.save()
            g.translate(center-dir*184,0f)
            g.scale(dir,1f)
            animal(cat,if(cat) pinkSkin else greenSkin,force,if(outcome==0) 0f else end*outcome,pullY)
            g.restore()
        }
        for(k in 0..2) curve(center-125,pullY,center,pullY+slack,center+125,pullY,
            when(k){0->ink;1->0xffc47c42.toInt();else->0xffffce7b.toInt()},18f-k*5)
        for(i in -9..9) {
            val x=i*13f
            val y=ropeY-slack*.5f*x*x/15625
            line(center+x-2,y-4,center+x+2,y+4,0xff9c5c35.toInt(),2.6f)
        }
        triangle(center-7,ropeY,center+8,ropeY,center+14*sin(t*5)+9,ropeY+31,coral,3f)
        oval(center,ropeY,10f,11f,coral,3f)
        for(i in 0..1) {
            val x=if(i==0) 225f else 575f
            val color=if(i==0) coral else mint
            g.drawRoundRect(x-85,10f,x+85,52f,21f,21f,paint(0xec20213d.toInt()))
            val mine=playing && localCat==(i==0)
            label((if(i==0) "粉队" else "青队")+(if(mine) " · 我" else ""),x-25,38f,20f,color)
            label((if(i==0) left else right).toString(),x+51,40f,26f,cream)
        }
        label("VS",400f,42f,26f,if(day) ink else cream)
        if(end>0 && left!=right) for(i in 0..36) {
            val x=(i*157%800).toFloat()
            val y=((now-finish)*.13f+i*39)%330
            line(x,y,x+6*sin(i+t*6),y+7,when(i%3){0->mint;1->coral;else->cream},4f)
        }
        g.restore()
        if(isShown) postInvalidateOnAnimation()
    }
    private fun limb(x:Float,y:Float,kx:Float,ky:Float,u:Float,v:Float,color:Int,w:Float) {
        for(i in 0..1) {
            val c=if(i==0) ink else color
            val size=w+if(i==0) 7f else 0f
            line(x,y,kx,ky,c,size)
            line(kx,ky,u,v,c,size)
        }
    }
    private fun animal(pink:Boolean,skin:Int,power:Float,result:Float,grip:Float) {
        val cat=skin%2==0
        val t=time+if(pink) 0f else 1.7f
        val fur=when(skin) {
            0->0xffffad55
            1->0xffffe4b1
            2->0xff77778d
            3->0xffe68a44
            4->0xffccaaff
            else->0xfffffaf0
        }.toInt()
        val shade=when(skin) {
            0->0xffce6939
            1->0xff945744
            3->0xffa94c2e
            4->0xff9156bd
            else->0xff37354e
        }.toInt()
        val jersey=if(pink) coral else mint
        val win=max(result,0f)
        val lose=max(-result,0f)
        val jump=win*abs(sin(t*6))*32
        val slip=(if(pink) shift else -shift).coerceAtLeast(0f)/102f
        val stride=sin(t*12)*slip*(1-abs(result))
        val x=-8-16*power+6*stride+lose*19
        val y=218+3*sin(t*3)+power*4-jump+lose*17
        val sx=x-12-13*power+lose*13
        val sy=y-44+power*8+lose*16
        oval(0f,261f,81-jump*.4f,9f,0x770d1828)
        // Tail bends independently at the rump and the tip.
        val tip=y-45+sin(t*5)*14+lose*33
        for(i in 0..1) {
            path.rewind()
            path.moveTo(x-18,y)
            path.cubicTo(x-68,y+12,x-99,tip+24,x-79,tip)
            if(cat) path.quadTo(x-67,tip-14,x-60,tip)
            g.drawPath(path,paint(if(i==0) ink else fur,if(i==0) 24f else 17f))
        }
        if(cat) oval(x-61,tip,8f,8f,cream)
        for(i in 0..1) {
            val sign=if(i==0) 1f else -1f
            val foot=sign*(41+power*8)+stride*12+lose*21
            val ground=251-jump-max(0f,sign*stride)*8
            val knee=x+sign*20+13+power*9
            limb(x+sign*10,y-7,knee,y+8-power*6,foot,ground,if(i==0) shade else fur,20f)
            oval(foot+5,ground,20f,10f,cream,4f)
            line(foot+10,ground+2,foot+11,ground+6,shade,2f)
        }
        limb(sx+19,sy+6,sx+47,sy+27-power*10,69f,grip-4,shade,17f)
        oval(69f,grip-6,13f,12f,cream,4f)
        g.save()
        g.translate((sx+x)/2,(sy+y)/2)
        g.rotate(-16-power*12+lose*28)
        oval(0f,0f,33f,40f,jersey,4f)
        oval(9f,8f,16f,22f,cream)
        g.restore()
        val hx=sx-4
        val hy=sy-36+2*sin(t*3)+lose*8
        g.save()
        g.translate(hx,hy)
        g.rotate(-6-power*11+lose*25+win*6*sin(t*6))
        if(cat || skin==3) for(side in listOf(-1f,1f)) {
            triangle(side*47,-8f,side*41,-53f,side*7,-29f,fur,5f)
            triangle(side*39,-17f,side*37,-41f,side*19,-26f,0xfff38272.toInt())
        }
        oval(0f,0f,51f,43f,fur,4.5f)
        if(skin==2) {
            oval(8f,11f,32f,27f,cream)
            oval(10f,-6f,13f,24f,cream)
            oval(-17f,-14f,12f,7f,shade)
        }
        if(skin==3) {
            oval(-12f,-15f,8f,4f,cream)
            oval(26f,-15f,8f,4f,cream)
            oval(8f,19f,40f,21f,cream)
        }
        if(skin==5) {
            oval(-26f,-23f,11f,10f,shade)
            oval(-9f,-32f,6f,5f,shade)
            oval(-31f,18f,9f,8f,shade)
        }
        if(skin==4) {
            triangle(-30f,-32f,-47f,-43f,-49f,-20f,coral,2f)
            triangle(-30f,-32f,-15f,-44f,-12f,-22f,coral,2f)
            oval(-30f,-32f,6f,6f,cream,2f)
        }
        if(cat) {
            if(skin==0) for(i in -1..1) line(i*13f,-36f,i*11f,-25f+if(i==0) 6 else 0,shade,5f)
            for(i in 0..1) line(-47f,3+i*9f,-37f,7+i*8f,shade,4f)
        } else if(skin!=3) {
            if(skin==1) oval(25f,-7f,20f,23f,0xffbd7545.toInt())
            for(i in 0..1) {
                g.save()
                g.translate(if(i==0) -43f else 43f,-19f)
                g.rotate((if(i==0) 28 else -28)+power*19+6*sin(t*6))
                oval(0f,10f,15f,29f,shade,4f)
                g.restore()
            }
        }
        oval(10f,19f,31f,20f,cream)
        for(i in 0..1) {
            val ex=if(i==0) -10f else 28f
            val d=if(i==0) 1f else -1f
            if(win>0 || t%4<.13f) curve(ex-7,0f,ex,-11f,ex+7,0f,ink,4f)
            else if(power>.27f || lose>0) {
                line(ex-6*d,-7f,ex+5*d,-1f,ink,4f)
                line(ex+5*d,-1f,ex-6*d,2f,ink,4f)
            } else {
                oval(ex,-2f,5.8f,8f,ink)
                oval(ex+2,-5f,2f,2f,Color.WHITE)
            }
            if(win==0f) line(ex-7*d,-17f,ex+5*d,-12f,ink,3.5f)
            oval(ex-6*d,10f,7f,3.5f,0xaaff7775.toInt())
        }
        oval(11f,11f,if(cat) 5f else 8f,5f,ink)
        if(win>0) {
            oval(11f,24f,9f,8f,ink)
            oval(11f,28f,6f,3f,coral)
        } else if(lose>0) curve(3f,26f,11f,15f,19f,26f,ink,3f)
        else for(d in listOf(-1f,1f)) curve(11f,15f,11+4*d,25f,11+10*d,19f,ink,3f)
        if(cat) for(i in 0..1) line(-28f,15f+i*5,-54f,13f+i*11,ink,2f)
        if(power>.1f || slip>.4f || lose>0) {
            oval(-50f,-15f+sin(t*8)*7,5f,8f,0xff87eaff.toInt(),2f)
        }
        g.restore()
        val elbow=sx+19+power*15
        limb(sx,sy+15,elbow,sy+37-12*power,47f,grip+2,fur,20f)
        oval(48f,grip+1,16f,14f,cream,4f)
        for(i in 0..1) line(48+i*6f,grip-7,47+i*6f,grip-2,shade,2.5f)
        if(power>.1f || slip>.25f) for(i in 0..4) {
            val f=(t*2+i*.21f)%1
            oval(-58-f*40,255-21*f-i%2*4,7-5*f,5-4*f,0x9ff6d3a7.toInt())
        }
    }
}
