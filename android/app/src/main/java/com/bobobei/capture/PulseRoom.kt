package com.bobobei.capture

import kotlin.concurrent.thread

// The host sends only the guest's hand. Commands are retried until the revision changes.
internal class PulseRoom(val host:Boolean,val dual:Boolean,val equipped:Boolean,key:String) {
    val me=if(host) 0 else 1
    private val wire=PhoneLink(host,"NET/$key")
    private val id=PhoneLink.token()
    private var peer="-"
    private var seq=0L
    private var seen=-1L
    private var game:PulseGame?=null
    private var request="-"
    private var number=1
    private val votes=BooleanArray(2)
    @Synchronized fun replay(round:Int) {
        if(stopped || number!=round || state.split('|').getOrNull(6)?.toIntOrNull() !in 0..2) return
        if(host) votes[0]=true else request="again"
    }
    private fun snapshot(g:PulseGame,p:Int)=g.view(p)+"|$number|${votes[p]}|${votes[1-p]}"
    @Volatile var state=""
    @Volatile var error=""
    @Volatile private var stopped=false
    @Volatile private var last=now()
    private fun now()=System.nanoTime()/1000000
    @Synchronized fun leave() {
        if(stopped) return
        if(peer=="-"){ close(); return }
        stopped=true
        val msg="PC3 $id $peer ${seq++} $dual $equipped leave"
        thread(isDaemon=true,name="pulse-leave") {
            try { wire.send(msg) } catch(_:Exception) {} finally { wire.close() }
        }
    }
    fun close(){ stopped=true; wire.close() }
    @Synchronized private fun fail(s:String) { if(!stopped) { error=s; close() } }
    @Synchronized fun action(rev:Int,cmd:String) {
        if(stopped || now()-last>3000) return
        if(host) game?.let { it.tick(); it.act(0,rev,cmd) } else request="$rev:$cmd"
    }
    @Synchronized private fun read(s:String) {
        val a=s.split(" ",limit=7)
        if(a.first() in listOf("PC1","PC2")){ fail("双方请安装同一版脉冲对决"); return }
        require(a.size==7 && a[0]=="PC3" && a[1].length==22)
        if((a[2]!="-" && a[2]!=id) || (peer!="-" && peer!=a[1])) return
        val n=a[3].toLong()
        if(n<=seen) return
        seen=n
        val remote=a[5].toBooleanStrict()
        if(a[4]!=dual.toString() || (if(dual) !equipped || !remote else !equipped && !remote)) {
            fail(if(dual) "双啵啵贝需要双方连接" else "至少一方需要连接啵啵贝"); return
        }
        peer=a[1]; last=now()
        if(a[2]!=id) return
        val body=a[6]
        if(body=="leave"){ fail("对方已退出，牌局结束"); return }
        if(host) {
            val g=game ?: PulseGame().also { game=it }
            g.tick()
            if(body!="-") {
                if(body.substringBefore('/').toInt()!=number) return
                val cmd=body.substringAfter('/')
                if(cmd=="again") {
                    if(g.winner>=0) votes[1]=true
                } else g.act(1,cmd.substringBefore(':').toInt(),cmd.substringAfter(':'))
            }
        } else if(body!="-") {
            val v=body.split('|')
            require(v.size==26 && v[6].toInt() in -1..2 && v[23].toInt() in number..number+1 && (19..20).all { v[it].toInt() in -1..53 } && (21..22).all { v[it].toInt() in 0..v[0].toInt() } && v[2].toInt() in 0..53 && v[3].toInt() in 0..3 &&
                v[12].toInt() in 0..3 && v[11].toInt() in -1..53 && v[15].all { it.code in 65..118 })
            val next=v[23].toInt()
            if(next!=number) {
                require(request=="again" && state.split('|')[6].toInt()>=0)
                number=next
                request="-"
            } else if(request!="again" && request.substringBefore(':')!=v[0]) request="-"
            state=body
        }
    }
    @Synchronized private fun frame():String {
        if(votes.all { it } && game?.winner in 0..2) {
            number++; votes.fill(false); game=PulseGame()
        }
        val body=game?.let { it.tick(); state=snapshot(it,0); snapshot(it,1) }
            ?: if(request=="-") "-" else "$number/$request"
        return "PC3 $id $peer ${seq++} $dual $equipped $body"
    }
    fun launch()=thread(isDaemon=true,name="pulse-room") {
        try {
            wire.open()
            if(stopped) return@thread
            thread(isDaemon=true,name="pulse-read") {
                try { while(!stopped) read(wire.receive()) }
                catch(_:Exception){ fail("连接中断，请重新建房") }
            }
            while(!stopped) {
                if(now()-last>(if(peer=="-") 120000 else 3500)) { fail("等待超时，请重新建房"); break }
                wire.send(frame())
                Thread.sleep(if(state.isEmpty()) 350 else 150)
            }
        } catch(_:Exception){ fail("房间连接失败，请检查网络") }
    }
}
