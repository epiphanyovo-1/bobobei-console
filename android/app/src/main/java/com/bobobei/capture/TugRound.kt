package com.bobobei.capture

import kotlin.concurrent.thread

// Only counts and readiness cross the link. Each player owns a 20 second clock.
class TugRound(val host:Boolean, val dual:Boolean, val equipped:Boolean, key:String, val skin:Int=if(host) 0 else 1) {
    init { require(skin in 0..5) }
    @Volatile var opponentSkin=if(host) 1 else 0
        private set
    private val wire = PhoneLink(host, "NET/$key")
    private val id = PhoneLink.token()
    @Volatile private var peer = "-"
    @Volatile private var paired = false
    @Volatile private var started = 0L
    @Volatile private var last = now()
    @Volatile private var closed = false
    @Volatile var error = ""
        private set
    @Volatile var mine = 0
        private set
    @Volatile var other = 0
        private set
    @Volatile private var finished = false
    @Volatile var number=1
        private set
    @Volatile var requested=false
        private set
    @Volatile var peerRequested=false
        private set
    fun available() = !closed && now()-last < 3500
    @Synchronized fun requestReplay() {
        if(over() && available()) requested=true
    }
    // The UI advances only after the local penalty timer has finished.
    @Synchronized fun advance():Boolean {
        if(!requested || !peerRequested || !over() || !available()) return false
        number++
        requested=false
        peerRequested=false
        mine=0
        other=0
        finished=false
        lastTap=now()-1000
        started=now()
        return true
    }
    private var lastTap = -1000L
    private fun now() = System.nanoTime()/1000000
    fun remaining() = if(started==0L) 23000L else 23000L-(now()-started)
    fun over() = finished && remaining()<=0
    @Synchronized fun tap():Boolean {
        val t=now()
        if(closed || remaining() !in 1..20000 || t-lastTap<80 || t-last>2000) return false
        lastTap=t
        mine++
        return true
    }
    fun close() { closed=true; wire.close() }
    private fun fail(reason:String) {
        if(!closed && !over()) error=reason
        close()
    }
    fun launch() {
        thread(isDaemon=true) {
            try {
                wire.open()
                if(closed) return@thread
                thread(isDaemon=true, name="tug-reader") {
                    try { while(!closed) accept(wire.receive()) }
                    catch(_:Exception) { fail("连接已断开，本局取消") }
                }
                var seq=0
                while(!closed) {
                    if(now()-last > (if(peer=="-") 120000 else 3500)) {
                        fail("等待超时，本局取消")
                        break
                    }
                    val frame=synchronized(this@TugRound) {
                        "T2 $id $peer ${seq++} $dual $equipped $mine ${remaining()<=0} $skin $number $requested"
                    }
                    wire.send(frame)
                    Thread.sleep(if(peer=="-") 450 else 150)
                }
            } catch(_:Exception) { fail("连接失败，请检查网络并重新建房") }
        }
    }
    private var seen=-1
    @Synchronized private fun accept(msg:String) {
        val p=msg.split(" ")
        if(p.first()=="T1") { fail("请双方更新至支持再来一把的版本"); return }
        require(p.size==11 && p[0]=="T2" && p[1].length==22)
        if(p[2]!="-" && p[2]!=id) return
        if(peer!="-" && p[1]!=peer) return
        val seq=p[3].toInt()
        if(seq<=seen) return
        seen=seq
        val remoteNumber=p[9].toInt()
        if(remoteNumber<number) return
        if(remoteNumber>number) {
            // A peer can observe our vote first and already be counting down.
            require(remoteNumber==number+1 && requested && over() && p[2]==id && p[1]==peer)
            peerRequested=true
            last=now()
            return
        }
        val remote=p[5].toBooleanStrict()
        if(p[4].toBooleanStrict()!=dual || !(if(dual) equipped && remote else equipped || remote)) {
            fail(if(dual) "双啵啵贝需要双方连接设备" else "至少一方需要连接设备")
            return
        }
        val avatar=p.getOrNull(8)?.toInt() ?: if(host) 1 else 0
        require(avatar in 0..5 && (peer=="-" || avatar==opponentSkin))
        opponentSkin=avatar
        peer=p[1]
        last=now()
        if(p[2]!=id) return
        if(!paired) { started=now(); paired=true }
        val count=p[6].toInt()
        require(count in other..250 && (!finished || count==other))
        other=count
        if(p[7].toBooleanStrict()) {
            require(remaining()<3500)
            finished=true
            if(p[10].toBooleanStrict()) peerRequested=true
        }
    }
}
