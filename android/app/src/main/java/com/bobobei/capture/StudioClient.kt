package com.bobobei.capture

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED }

data class Levels(val suction: Int = 0, val vibration: Int = 0, val electric: Int = 0)

data class AudioCaps(val suction: Int = 100, val vibration: Int = 100, val electric: Int = 15)

data class StudioState(
    val conn: ConnState = ConnState.DISCONNECTED,
    val statusText: String = "未连接",
    val role: String? = null,
    val clientId: String? = null,
    val nickname: String? = null,
    val deviceConnected: Boolean = false,
    val deviceMode: String? = null,
    val deviceName: String? = null,
    val warning: String? = null,
    val levels: Levels = Levels(),
    val audioActive: Boolean = false,
    val audioClientId: String? = null,
    val audioBy: String? = null,
    val audioMine: Boolean = false,
    val audioCaps: AudioCaps = AudioCaps(),
    val clients: Int = 0,
)

data class ConnConfig(val rawUrl: String = "", val token: String = "", val name: String = "安卓采集端")

sealed interface ServerEvent {
    data class Error(val code: String, val message: String) : ServerEvent
}
class StudioClient(context:Context) {
    private val app=context as BoboApp
    private fun trace(event:String)=LinkEvents.add(app,"远程 · $event")
    val state=MutableStateFlow(StudioState())
    val events=MutableSharedFlow<ServerEvent>()
    @Volatile private var session:Session?=null
    val authorized get()=session?.allowed==true
    val hosting get()=session?.link?.host==true
    val invite get()=session?.link?.takeIf { it.host }?.code
    private fun now()=android.os.SystemClock.elapsedRealtime()

    @Synchronized fun connect(code:String, host:Boolean) {
        if(session!=null) return
        val link=try { PhoneLink(host,code) } catch(_:Exception) {
            state.value=StudioState(statusText="邀请码格式不正确，请重新复制"); return
        }
        if(host && app.ble.state.value.conn!=BleConnState.READY) {
            state.value=StudioState(statusText="请先直连本机蓝牙，再创建联机"); return
        }
        app.ble.stopAll()
        if(!host) app.ble.disconnect()
        val s=Session(link)
        session=s
        trace((if(link.net) "异地" else "局域网")+(if(host) " · 创建" else " · 加入"))
        state.value=StudioState(ConnState.CONNECTING,"正在建立连接…",if(host) "被控方" else "控制方")
        s.start()
    }
    @Synchronized fun disconnect(reason:String="联机已结束") {
        val s=session ?: return
        trace(reason)
        session=null
        if(s.link.host) app.ble.stopAll()
        s.close()
        state.value=StudioState(statusText=reason)
    }
    @Synchronized fun approve() {
        val s=session ?: return
        if(s.link.host && app.ble.state.value.conn==BleConnState.READY && s.peer!="-" && now()-s.last<4000) {
            s.allowed=true
            state.update { it.copy(statusText="受控中 · 正在同步",clients=2) }
        }
    }
    @Synchronized fun emergencyStop() {
        val s=session ?: return
        if(s.link.host && s.allowed) s.lockOutput()
    }
    @Synchronized fun releaseStop() {
        val s=session ?: return
        if(s.link.host && s.allowed) s.unlockOutput()
    }
    val stopped get()=session?.emergency==true
    val sessionToken get()=session?.localToken

    // Keep only the most recent frame. Never replay a backlog after congestion.
    @Synchronized private fun command(value:String, start:Boolean=false) {
        val s=session ?: return
        if(s.link.host || !state.value.deviceConnected) return
        if(start) s.armed=true
        if(!s.armed && !value.startsWith("Z")) return
        if(value.startsWith("Z")) s.armed=false
        s.queue.clear()
        s.queue.offer(value)
    }
    fun beginManual()=command("M 0 0 0 0",true)
    fun startAudio()=command("A 0 0 0 0",true)
    fun sendAudioFrame(a:Int,b:Int,c:Int)=command("A $a $b $c 0")
    fun manual(l:TraditionalLevels,ms:Long)=command("M ${l.suction} ${l.vibration} ${l.electric} ${ms.coerceIn(0,120)}")
    fun stopAudio()=command("Z 0 0 0 0")
    fun stopAll() { if(hosting) emergencyStop() else stopAudio() }

    private inner class Session(val link:PhoneLink) {
        val queue=java.util.concurrent.ArrayBlockingQueue<String>(1)
        private val id=PhoneLink.token()
        @Volatile var peer="-"
        @Volatile var allowed=false
        @Volatile var last=now()
        @Volatile var echo=0L
        @Volatile var paired=false
        private var sequence=0L
        private var action="Z"
        private var lastFrame=0L
        private var offsetFloor=Long.MIN_VALUE
        private var calibratedAt=0L
        private var electricUntil=0L
        private var nextElectric=0L
        private val started=now()
        private val originalAddress=app.ble.state.value.address
        private var lostAt=0L
        private fun checkDevice(t:Long):Boolean {
            if(!link.host) return true
            val b=app.ble.state.value
            if(b.conn==BleConnState.READY) {
                if(b.address!=originalAddress) { disconnect("蓝牙设备已更换，请重新授权");return false }
                if(lostAt!=0L && emergency) state.update { it.copy(statusText="蓝牙已重连 · 请确认设备状态后再解除急停") }
                lostAt=0L
                return true
            }
            if(lostAt==0L) {
                trace("蓝牙中断 · 暂停控制")
                lostAt=t
                if(allowed) lockOutput()
                state.update { it.copy(statusText="蓝牙断开，无法确认归零，请立即检查设备电源") }
            }
            // Keep the session, never the output, while the same BLE device is recovering.
            if(t-lostAt>120000 || (t-lostAt>15000 && !b.recovering && b.conn!=BleConnState.CONNECTING))
                disconnect("蓝牙未恢复，联机结束，请检查设备电源")
            return false
        }
        var armed=false
        @Volatile private var transport=link
        @Volatile private var paused=false
        val localToken=PhoneLink.token()
        @Volatile var emergency=false
        fun lockOutput() {
            emergency=true
            app.ble.stopAll()
            pause("已紧急停止")
            state.update { it.copy(deviceMode="estop",statusText="已紧急停止 · 联机保留",levels=Levels()) }
            queue.offer("H 0 0 0 0")
        }
        fun unlockOutput() {
            if(!emergency || !checkDevice(now())) return
            barrier=now()
            emergency=false
            state.update { it.copy(deviceMode=null,statusText="急停已解除 · 等待同步") }
            queue.offer("H 0 0 0 0")
        }
        private var barrier=0L
        private var sent=0L
        private var retryAt=0L
        private var failures=0
        private var openedAt=0L

        // Preserve the peer identity and sequence numbers across transport changes.
        // A fresh round trip and an explicit new start are required after a stop.
        private fun pause(reason:String) {
            if(paused) return
            trace(reason)
            paused=true
            barrier=now()
            armed=false
            queue.clear()
            if(link.host) app.ble.stopAll()
            action="Z"
            electricUntil=0
            state.update { it.copy(statusText=reason,levels=Levels(),deviceConnected=false,
                audioActive=false,audioMine=false,audioBy=null) }
        }
        fun close() {
            val wire=transport
            if(!paired || openedAt==0L) { wire.close(); return }
            val goodbye="$id $peer ${++sent} ${now()} $echo X 0 0 0 0"
            kotlin.concurrent.thread(isDaemon=true) {
                runCatching { wire.send(goodbye) }
                wire.close()
            }
            kotlin.concurrent.thread(isDaemon=true) { Thread.sleep(350); wire.close() }
        }
        private fun retry(old:PhoneLink,reason:String)=synchronized(this@StudioClient) {
            if(session!==this || transport!==old) return@synchronized
            trace("连接重试 · $reason")
            offsetFloor=Long.MIN_VALUE
            calibratedAt=0L
            old.close()
            if(paired) pause("网络中断，已归零，正在重连…")
            else state.update { it.copy(statusText="正在重试连接…") }
            transport=PhoneLink(link.host,link.code)
            openedAt=0
            retryAt=now()+minOf(4000L,500L shl minOf(failures++,3))
            Log.w("PhoneLink","retry: $reason")
            val next=transport
            kotlin.concurrent.thread(isDaemon=true) {
                Thread.sleep((retryAt-now()).coerceAtLeast(1))
                if(session===this && transport===next) open(next)
            }
        }
        fun start() {
            kotlin.concurrent.thread(isDaemon=true) {
                while(session===this) {
                    synchronized(this@StudioClient) {
                        if(session!==this) return@thread
                        val t=now()
                        checkDevice(t)
                        when {
                            !paired && t-started>120000 -> disconnect("配对超时，请重新创建邀请")
                            paired && t-last>60000 -> disconnect("对方已离线超过 60 秒，已停止，请重新配对")
                            link.host && action!="Z" && t-lastFrame>850 ->
                                pause("控制帧超时，已归零，正在同步…")
                            paired && t-last>4000 -> pause("心跳延迟，已归零，正在同步…")
                        }
                        if(session===this && paired && openedAt>0 && t-maxOf(last,openedAt)>6500)
                            retry(transport,"heartbeat")
                    }
                    Thread.sleep(50)
                }
            }
            open(link)
        }
        private fun open(wire:PhoneLink) {
            kotlin.concurrent.thread(isDaemon=true) {
                try {
                    wire.open()
                    synchronized(this@StudioClient) {
                        if(session!==this || transport!==wire) return@thread
                        openedAt=now()
                        if(!paired) state.update { it.copy(statusText=if(link.host) "等待控制方加入 · 邀请两分钟有效" else "等待被控方确认") }
                    }
                    kotlin.concurrent.thread(isDaemon=true) {
                        try {
                            while(session===this && transport===wire) read(wire,wire.receive())
                        } catch(e:Exception) { retry(wire,e.javaClass.simpleName) }
                    }
                    while(session===this && transport===wire) {
                        val cmd=queue.poll(220,TimeUnit.MILLISECONDS) ?: "H 0 0 0 0"
                        val message=synchronized(this@StudioClient) {
                            if(session!==this || transport!==wire) return@thread
                            val b=app.ble.state.value
                            val payload=when {
                                link.host && emergency -> "E 0 0 0 0"
                                link.host && paused -> "P 0 0 0 0"
                                link.host -> with(b.levels) {
                                    "${if(allowed) "Y" else "W"} $suction $vibration $electric ${if(b.audioActive) 1 else 0}"
                                }
                                paused -> "R 0 0 0 0"
                                // Repeat idle zero so losing a single QoS 0 stop cannot leave output active.
                                paired && !armed -> "Z 0 0 0 0"
                                else -> cmd
                            }
                            "$id $peer ${++sent} ${now()} $echo $payload"
                        }
                        wire.send(message)
                        if(link.net && !link.host) Thread.sleep(100)
                    }
                } catch(e:Exception) { retry(wire,e.javaClass.simpleName) }
            }
        }
        private fun read(wire:PhoneLink,message:String)=synchronized(this@StudioClient) {
            if(session!==this || transport!==wire) return@synchronized
            val f=message.split(' ')
            require(f.size==10)
            if(peer!="-" && peer!=f[0]) return@synchronized
            if(f[1]!="-" && f[1]!=id) return@synchronized
            if(f[2].toLong()<=sequence) return@synchronized
            peer=f[0]; sequence=f[2].toLong(); echo=f[3].toLong()
            val echoed=f[4].toLong()
            val age=now()-echoed
            if(f[1]!=id || age !in 0..4000) return@synchronized
            failures=0
            last=now()
            val op=f[5]
            if(op=="X") { disconnect("对方已结束联机，已停止输出"); return@synchronized }
            // The peer sent this packet after receiving our echoed timestamp.
            // Each sample therefore bounds the monotonic clock offset from below.
            // Keep the tightest recent bound so a slow return path alone cannot
            // make a freshly transmitted control frame appear stale.
            val floor=echoed-echo
            if(last-calibratedAt>30000 || floor>offsetFloor) {
                offsetFloor=floor
                calibratedAt=last
            }
            val frameAgeUpper=last-echo-offsetFloor+20
            if(link.host && (op=="A" || op=="M") && minOf(age,frameAgeUpper) !in 0..1400) return@synchronized
            // While latched, only heartbeat, sequence and disconnect processing is allowed.
            if(link.host && emergency) return@synchronized
            if(!link.host && op=="E") {
                pause("对方已紧急停止")
                state.update { it.copy(conn=ConnState.CONNECTED,deviceMode="estop",
                    deviceConnected=false,statusText="对方已紧急停止 · 等待对方解除",levels=Levels()) }
                return@synchronized
            }
            if(!link.host && op=="P") {
                pause("对方已归零，正在同步…")
                return@synchronized
            }
            if(paused) {
                if(echoed<=barrier || op!=(if(link.host) "R" else "Y")) return@synchronized
                trace("双向心跳恢复 · 等待重新启动")
                paused=false
            }
            val l=Levels(f[6].toInt(),f[7].toInt(),f[8].toInt())
            require(listOf(l.suction,l.vibration,l.electric).all { it in 0..100 })
            if(link.host) {
                if(!allowed) {
                    state.update { it.copy(statusText="收到联机请求 · 允许后对方可控制吮吸、震动和微电流，控制台最高 100%。请确认对方身份",clients=1) }
                    return@synchronized
                }
                val ble=app.ble
                if(!checkDevice(last)) return@synchronized
                if(op=="R" && action!="Z") { ble.stopAll(); action="Z" }
                if(op!="H" && op!="R" && !(op=="Z" && action=="Z")) {
                    lastFrame=last
                    if(op!=action) {
                        ble.stopAll()
                        if(op=="A") ble.startAudio()
                        if(op=="M") ble.snakeBegin()
                        action=op
                    }
                    when(op) {
                        "A" -> ble.sendAudioFrame(l.suction,l.vibration,l.electric)
                        "M" -> {
                            // Repeated frames may shorten, but never prolong, a pulse.
                            val end=last+f[9].toLong().coerceIn(0,120)
                            if(l.electric==0) electricUntil=0
                            else if(last>=nextElectric && end>last) {
                                electricUntil=end
                                nextElectric=last+400
                            }
                            ble.presetOutput(TraditionalLevels(l.suction,l.vibration,l.electric),minOf(end,electricUntil))
                        }
                        "Z" -> ble.stopAll()
                        else -> error("command")
                    }
                }
                state.update { it.copy(conn=ConnState.CONNECTED,statusText="受控中 · 可随时紧急停止",levels=ble.state.value.levels) }
            } else {
                if(op!="Y") return@synchronized
                val audio=f[9]=="1"
                state.update { it.copy(conn=ConnState.CONNECTED,statusText="控制方 · 已连接，可使用声控和控制台",deviceMode=null,deviceConnected=true,
                    levels=l,audioActive=audio,audioMine=audio,audioBy=if(audio) "本机" else null) }
            }
            if(!paired) trace("双方已连接")
            paired=true
        }
    }
}
