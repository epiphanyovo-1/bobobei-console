package com.bobobei.capture

import java.io.*
import java.net.*
import java.security.*
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.*
import javax.net.ssl.*
import kotlin.concurrent.thread

// One-use invitation. Only a hash of the random key appears in the MQTT topic.
class PhoneLink(val host:Boolean, val code:String) : Closeable {
    companion object {
        private val random = SecureRandom()
        private fun bytes(n:Int) = ByteArray(n).also { random.nextBytes(it) }
        fun token() = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(16))
        fun invite(lan:Boolean):String {
            val address = if (!lan) "NET" else NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp }.sortedByDescending { it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }.first { it is Inet4Address && it.isSiteLocalAddress }.hostAddress!!
            return "$address/${token()}"
        }
    }
    private val addr = code.substringBefore('/')
    val net = addr == "NET"
    private val secret = Base64.getUrlDecoder().decode(code.substringAfter('/'))
    init {
        require(secret.size == 16 && code.contains('/'))
        if (!net) require(addr.matches(Regex("[0-9.]{7,15}")) && InetAddress.getByName(addr).isSiteLocalAddress)
    }
    private val key = SecretKeySpec(secret,"AES")
    private val topic = "bb140/"+Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(secret))
    private val sendTopic = topic + if(host) "/h" else "/c"
    private val receiveTopic = topic + if(host) "/c" else "/h"
    @Volatile private var socket:Socket? = null
    @Volatile private var server:ServerSocket? = null
    @Volatile private var closed = false
    private lateinit var input:DataInputStream
    private lateinit var output:DataOutputStream
    override fun close() {
        closed = true
        thread(isDaemon=true) { runCatching { server?.close() }; runCatching { socket?.close() } }
    }
    fun open() {
        val raw = if (host && !net) {
            val listener = ServerSocket().also { server=it }
            check(!closed)
            listener.reuseAddress=true
            listener.use {
                it.bind(InetSocketAddress(addr,39418))
                it.soTimeout=120000
                it.accept()
            }.also { socket=it }
        } else Socket().also {
            socket=it
            check(!closed)
            it.connect(if(net) InetSocketAddress("broker.emqx.io",8883) else InetSocketAddress(addr,39418),8000)
        }
        socket=raw
        raw.keepAlive=true
        if(closed) { raw.close(); error("closed") }
        raw.soTimeout=8000
        raw.tcpNoDelay=true
        val s = if(!net) raw else ((SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(raw,"broker.emqx.io",8883,true) as SSLSocket).apply {
            sslParameters=sslParameters.apply { endpointIdentificationAlgorithm="HTTPS" }
            startHandshake()
        }
        input=DataInputStream(s.getInputStream())
        output=DataOutputStream(BufferedOutputStream(s.getOutputStream()))
        if(net) {
            packet(16) { writeUTF("MQTT"); writeByte(4); writeByte(2); writeShort(30); writeUTF(token()) }
            val ack=readPacket()
            require(ack.first==32 && ack.second.readUnsignedShort()==0)
            packet(130) { writeShort(1); writeUTF(receiveTopic); writeByte(0) }
            val sub=readPacket()
            require(sub.first==144 && sub.second.readUnsignedShort()==1 && sub.second.readUnsignedByte()==0)
            // The host can wait for the invitation to be delivered. The session watchdog
            // enforces a much shorter deadline once a peer has been approved.
            s.soTimeout=120000
        }
    }
    // MQTT 3.1.1 clean session, exact subscriptions, non-retained QoS 0.
    private fun packet(type:Int, body:DataOutputStream.()->Unit) {
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).body()
        output.writeByte(type)
        var n=buffer.size()
        do { output.writeByte(n%128 + if(n>=128) 128 else 0); n/=128 } while(n>0)
        buffer.writeTo(output)
        output.flush()
    }
    private fun readPacket():Pair<Int,DataInputStream> {
        val type=input.readUnsignedByte()
        var n=input.readUnsignedByte()
        if(n>=128) n=n%128+128*input.readUnsignedByte()
        require(n<=1024)
        return type to DataInputStream(ByteArray(n).also { input.readFully(it) }.inputStream())
    }
    @Synchronized fun send(text:String) {
        val iv=bytes(12)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key,GCMParameterSpec(128,iv))
        cipher.updateAAD(sendTopic.toByteArray())
        val data=iv+cipher.doFinal(text.toByteArray())
        if(net) packet(48) { writeUTF(sendTopic); write(data) }
        else { output.writeShort(data.size); output.write(data); output.flush() }
    }
    fun receive():String {
        val data=if(net) {
            val (type,body)=readPacket()
            require(type==48 && body.readUTF()==receiveTopic)
            body.readBytes()
        } else ByteArray(input.readUnsignedShort().also { require(it in 29..512) }).also { input.readFully(it) }
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data,0,12))
        cipher.updateAAD(receiveTopic.toByteArray())
        return String(cipher.doFinal(data,12,data.size-12),Charsets.UTF_8)
    }
}
