package com.bobobei.capture

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.util.UUID
import java.time.*
import java.util.concurrent.Executors

data class PointSample(val ms:Long,val levels:Levels,val bpm:Int=0)

class SessionTrace(private val start:Long) {
    private var stride=80L
    val points=ArrayList<PointSample>()
    val presets=mutableListOf<Pair<Long,String>>()
    private var lastPreset:Int?=null
    fun preset(index:Int,name:String?) {
        if(index==lastPreset) return
        lastPreset=index
        if(name!=null) presets.add(elapsed() to name)
    }
    private fun elapsed()=(System.currentTimeMillis()-start).coerceAtLeast(points.lastOrNull()?.ms ?: 0L)
    fun sample(levels:Levels,bpm:Int=0) {
        val t=elapsed()
        val last=points.lastOrNull()
        if(last!=null && bpm==0 && last.levels==levels) return
        val p=PointSample(t,levels,bpm)
        if(last!=null && last.bpm==0 && bpm==0 && t-last.ms<stride && points.size>1 &&
            t-points[points.lastIndex-1].ms<stride) points[points.lastIndex]=p
        else points.add(p)
        if(points.size>=16000) {
            val reduced=points.chunked(2).map { pair -> pair.lastOrNull { it.bpm>0 } ?: pair.last() }
            points.clear()
            points.addAll(reduced)
            stride*=2
        }
    }
}

data class PlayRecord(
    val startAt:Long, val durationMs:Long, val project:String, val outcome:String,
    val id:String=UUID.randomUUID().toString(),
    val firstBattery:Int?=null,val lastBattery:Int?=null,
    val presets:List<Pair<Long,String>> = emptyList(),
    val sampled:Boolean=false,val heart:Boolean=false
) {
    val end get()=startAt+durationMs
    val connection get()=project.startsWith("连接设备")
    val category get()=when(project.substringBefore('·')) {
        "传统模式","控制台" -> "控制台"
        "剧本" -> "剧本"
        "小游戏" -> "小游戏"
        else -> project.substringBefore('·')
    }
    val loss get()=if(firstBattery!=null && lastBattery!=null && firstBattery>=lastBattery)
        firstBattery-lastBattery else null
    fun json()=JSONObject().put("id",id).put("time",startAt).put("durationMs",durationMs)
        .put("project",project).put("outcome",outcome).put("first",firstBattery).put("last",lastBattery)
        .put("sampled",sampled).put("heart",heart)
        .put("presets",JSONArray(presets.map { JSONArray().put(it.first).put(it.second) }))
    companion object {
        fun parse(o:JSONObject,legacyIndex:Int?=null):PlayRecord {
            val time=o.getLong("time")
            val duration=o.getLong("durationMs")
            val id=if(o.has("id")) UUID.fromString(o.getString("id")).toString() else {
                require(legacyIndex!=null)
                UUID.nameUUIDFromBytes("legacy-$legacyIndex-$time".toByteArray()).toString()
            }
            val a=o.optJSONArray("presets") ?: JSONArray()
            fun battery(key:String)=if(o.has(key)) o.getInt(key).also { require(it in 0..100) } else null
            return PlayRecord(time,duration,o.getString("project"),o.getString("outcome"),id,
                battery("first"),battery("last"),List(a.length()) {
                    val row=a.getJSONArray(it)
                    row.getLong(0) to row.getString(1)
                },o.optBoolean("sampled"),o.optBoolean("heart"))
        }
    }
}

class PlayRecordStore(context:Context) {
    private val file=AtomicFile(File(context.filesDir,"play_records.json"))
    private val folder=File(context.filesDir,"play_samples")
    private fun path(r:PlayRecord)=File(folder,r.id+".bin")
    private fun read():List<PlayRecord> {
        val raw=try { file.readFully() } catch(_:FileNotFoundException) { return emptyList() }
        val arr=JSONArray(String(raw,Charsets.UTF_8))
        return List(arr.length()) { PlayRecord.parse(arr.getJSONObject(it),it) }
    }
    private fun write(rows:List<PlayRecord>) {
        val bytes=JSONArray(rows.map { it.json() }).toString().toByteArray()
        val out=file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch(e:Throwable) { file.failWrite(out); throw e }
    }
    private fun bytes(points:List<PointSample>):ByteArray {
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            points.forEach { p ->
                out.writeLong(p.ms)
                out.writeByte(p.levels.suction)
                out.writeByte(p.levels.vibration)
                out.writeByte(p.levels.electric)
                out.writeShort(p.bpm)
            }
        }
        return buffer.toByteArray()
    }
    private fun decode(data:ByteArray):List<PointSample> {
        require(data.size%13==0 && data.size in 13..208000)
        var previous=0L
        return DataInputStream(data.inputStream()).use { input ->
            fun level()=input.readUnsignedByte().also { require(it<=100) }
            List(data.size/13) {
                val t=input.readLong()
                require(t>=previous)
                previous=t
                PointSample(t,Levels(level(),level(),level()),input.readUnsignedShort().also { require(it<=1024) })
            }
        }
    }
    // All file operations run on the same background queue, including reads after a stop.
    fun submit(task:()->Unit)=queue.execute(task)
    fun all()=read().sortedByDescending { it.startAt }
    fun points(r:PlayRecord)=if(r.sampled) decode(path(r).readBytes()) else emptyList()
    fun add(r:PlayRecord,points:List<PointSample>) {
        val rows=read()
        if(points.isNotEmpty()) { folder.mkdirs();path(r).writeBytes(bytes(points)) }
        try { write(listOf(r)+rows) } catch(e:Exception) { path(r).delete();throw e }
    }
    fun remove(ids:Set<String>) {
        val (removed,kept)=read().partition { it.id in ids }
        write(kept)
        removed.forEach { if(path(it).exists()) check(path(it).delete()) }
    }
    fun backup(out:OutputStream) {
        out.bufferedWriter().use { writer ->
            writer.write("BOBOBEI-HISTORY-1\n")
            for(r in all()) {
                val json=r.json()
                if(r.sampled) json.put("trace",Base64.encodeToString(path(r).readBytes(),Base64.NO_WRAP))
                writer.write(json.toString())
                writer.newLine()
            }
        }
    }
    fun restore(input:InputStream):Int {
        val current=read()
        val ids=current.mapTo(mutableSetOf()){it.id}
        val extra=mutableListOf<PlayRecord>()
        try {
            input.bufferedReader().use { reader ->
                require(reader.readLine()=="BOBOBEI-HISTORY-1")
                var length=0L
                while(true) {
                    val line=reader.readLine() ?: break
                    length+=line.length
                    require(line.length<=2_000_000 && length<=512_000_000 && extra.size<100000)
                    val o=JSONObject(line)
                    val r=PlayRecord.parse(o)
                    require(r.startAt in 0L..253370764800000L && r.durationMs in 0L..31536000000L &&
                        r.project.length<=1024 && r.outcome.length<=16384 &&
                        r.presets.all { it.first in 0..r.durationMs && it.second.length<=256 })
                    if(!ids.add(r.id)) continue
                    extra.add(r)
                    if(r.sampled) {
                        val data=Base64.decode(o.getString("trace"),Base64.NO_WRAP)
                        require(decode(data).last().ms<=r.durationMs)
                        folder.mkdirs()
                        path(r).writeBytes(data)
                    }
                }
            }
            if(extra.isNotEmpty()) write(extra+current)
            return extra.size
        } catch(e:Exception) {
            extra.forEach { path(it).delete() }
            throw e
        }
    }
    fun csv(out:OutputStream) {
        fun quote(s:String):String {
            val safe=if(s.trimStart().firstOrNull() in listOf('=','+','-','@')) "'"+s else s
            return "\""+safe.replace("\"","\"\"")+"\""
        }
        out.bufferedWriter().use { w ->
            w.write("\uFEFF开始时间,时长毫秒,模式,项目,结果,起始电量,结束电量,消耗百分点,预设,波形,心率\r\n")
            for(r in all()) {
                val start=Instant.ofEpochMilli(r.startAt).atZone(ZoneId.systemDefault()).toOffsetDateTime()
                w.write(listOf(start,r.durationMs,r.category,r.project,r.outcome,r.firstBattery,r.lastBattery,
                    r.loss,r.presets.joinToString(" / "){it.second},r.sampled,r.heart)
                    .joinToString(","){quote(it?.toString().orEmpty())}+"\r\n")
            }
        }
    }
    companion object {
        private val queue=Executors.newSingleThreadExecutor()
        fun formatTime(startAt: Long): String {
            return java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(startAt))
        }

        fun formatDuration(ms: Long): String {
            val sec = Math.max(0L, ms / 1000)
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
            else String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
        }
    }
}


// Application scope keeps BLE and audio timing independent of navigation and activity recreation.
internal class HistoryCapture(private val app:BoboApp) {
    val store=PlayRecordStore(app)
    val changes=kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val traces=mutableMapOf<Long,SessionTrace>()
    private var audio=0L
    private var source=""
    private var connection=0L
    private var device=""
    private var first:Int?=null
    private var last:Int?=null
    private var reading=-1L
    fun begin():Long {
        var t=System.currentTimeMillis()
        while(traces.containsKey(t)) t++
        traces[t]=SessionTrace(t).apply { sample(app.controlSnapshot.value.levels) }
        return t
    }
    fun levels(value:Levels) { traces.values.forEach { it.sample(value) } }
    fun rate(start:Long,bpm:Int) { traces[start]?.sample(app.controlSnapshot.value.levels,bpm) }
    fun preset(start:Long,index:Int,name:String?) { traces[start]?.preset(index,name) }
    fun audio(c:CaptureUiState) {
        if(c.running && audio==0L) {
            audio=begin()
            source=if(c.mode==CaptureMode.MIC) "麦克风" else "系统声音"
        } else if(!c.running && !c.starting && audio!=0L) {
            finish("声控",audio,"采集结束 · 来源：$source")
            audio=0
        }
    }
    fun ble(b:BleState) {
        if(b.conn==BleConnState.READY) {
            if(connection==0L) {
                connection=System.currentTimeMillis()
                device=b.deviceName?.takeIf { it.isNotBlank() }?.let { "连接设备·$it" } ?: "连接设备"
                first=null;last=null;reading=-1
            }
            if(b.batteryPercent!=null && b.batteryReading!=reading) {
                reading=b.batteryReading
                if(first==null) first=b.batteryPercent else last=b.batteryPercent
            }
        } else if(connection!=0L) {
            persist(PlayRecord(connection,(System.currentTimeMillis()-connection).coerceAtLeast(0L),
                device,"连接结束",firstBattery=first,lastBattery=last),emptyList())
            connection=0
        }
    }
    fun finish(project:String,start:Long,result:String) {
        if(start<=0) return
        val trace=traces.remove(start)
        val points=trace?.points.orEmpty()
        val presets=trace?.presets.orEmpty()
        val duration=maxOf(System.currentTimeMillis()-start,points.lastOrNull()?.ms ?: 0L,presets.lastOrNull()?.first ?: 0L)
        persist(PlayRecord(start,duration,project,result,presets=presets,sampled=points.isNotEmpty(),
            heart=points.any { it.bpm>0 }),points)
    }
    private fun persist(record:PlayRecord,points:List<PointSample>) {
        store.submit {
            runCatching { store.add(record,points) }
                .onSuccess { changes.value++ }
                .onFailure { android.os.Handler(app.mainLooper).post {
                    android.widget.Toast.makeText(app,"记录保存失败，请检查存储空间",android.widget.Toast.LENGTH_SHORT).show()
                } }
        }
    }
}
