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

/**
 * 现有 Python 声控台服务的 WebSocket 客户端。
 * 握手：?token=...&name=...；协议见项目 README 的「HTTP / WebSocket 接口」。
 * 断线后自动重连；重连成功会拿到新的 client_id 与服务端全量状态。
 */
class StudioClient(context: Context) {
    companion object {
        private const val TAG = "BoboClient"
        private const val KEY_URL = "server_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_NAME = "nickname"
    }

    private val prefs = context.applicationContext.getSharedPreferences("studio_conn", Context.MODE_PRIVATE)
    private val okhttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val handler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(
        StudioState(nickname = prefs.getString(KEY_NAME, "安卓采集端") ?: "安卓采集端")
    )
    val state: StateFlow<StudioState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ServerEvent> = _events.asSharedFlow()

    @Volatile
    private var ws: WebSocket? = null
    private var socketGeneration = 0
    private var desired = false
    private var attempt = 0
    private var cfg: ConnConfig? = null

    var savedConfig: ConnConfig = ConnConfig(
        prefs.getString(KEY_URL, "") ?: "",
        prefs.getString(KEY_TOKEN, "") ?: "",
        prefs.getString(KEY_NAME, "安卓采集端") ?: "安卓采集端",
    )
        private set

    private val reconnectRunnable = Runnable {
        if (desired) openSocket()
    }

    fun connect(rawUrl: String, token: String, name: String): Boolean {
        val cleanUrl = rawUrl.trim()
        if (cleanUrl.isEmpty()) {
            reportConfigError("请填写服务器地址")
            return false
        }
        var effectiveToken = token.trim()
        if (effectiveToken.isEmpty()) {
            effectiveToken = normalizedHttp(cleanUrl).toHttpUrlOrNull()?.queryParameter("token").orEmpty()
        }
        if (effectiveToken.isEmpty()) {
            reportConfigError("请填写访问令牌（主人或访客 token）")
            return false
        }
        val c = ConnConfig(cleanUrl, effectiveToken, name.trim().ifEmpty { "安卓采集端" })
        if (buildWsUrl(c.rawUrl, c.token, c.name) == null) {
            reportConfigError("服务器地址格式不正确")
            return false
        }
        cfg = c
        savedConfig = c
        prefs.edit()
            .putString(KEY_URL, c.rawUrl)
            .putString(KEY_TOKEN, c.token)
            .putString(KEY_NAME, c.name)
            .apply()
        desired = true
        attempt = 0
        handler.removeCallbacks(reconnectRunnable)
        val old = ws
        ws = null
        try { old?.close(1000, "reconnect") } catch (_: Exception) { }
        _state.update {
            it.copy(
                conn = ConnState.CONNECTING,
                statusText = "连接中…",
                nickname = c.name,
                role = null,
                clientId = null,
            )
        }
        openSocket()
        return true
    }

    fun disconnect() {
        desired = false
        handler.removeCallbacks(reconnectRunnable)
        socketGeneration += 1
        val old = ws
        ws = null
        try { old?.close(1000, "user") } catch (_: Exception) { }
        _state.value = StudioState(nickname = savedConfig.name)
    }

    private fun reportConfigError(message: String) {
        _state.update { it.copy(conn = ConnState.DISCONNECTED, statusText = message) }
        _events.tryEmit(ServerEvent.Error("config", message))
    }

    private fun normalizedHttp(raw: String): String {
        val s = raw.trim()
        return when {
            s.startsWith("wss://", ignoreCase = true) -> "https://" + s.substring(6)
            s.startsWith("ws://", ignoreCase = true) -> "http://" + s.substring(5)
            s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
            else -> "http://$s"
        }
    }

    private fun buildWsUrl(raw: String, token: String, name: String): String? {
        val http = normalizedHttp(raw).toHttpUrlOrNull() ?: return null
        // OkHttp 的 WebSocket 使用 http/https URL 发起 Upgrade；不能把 scheme 设成 ws/wss，
        // 否则 HttpUrl.Builder 会抛 “unexpected scheme: ws”。
        val path = if (http.encodedPath.isEmpty() || http.encodedPath == "/") "/ws" else http.encodedPath
        val builder = http.newBuilder()
            .encodedPath(path)
            .query(null)
            .fragment(null)
        builder.addQueryParameter("token", token)
        if (name.isNotBlank()) builder.addQueryParameter("name", name)
        return builder.build().toString()
    }

    private fun openSocket() {
        if (!desired) return
        val c = cfg ?: return
        val url = buildWsUrl(c.rawUrl, c.token, c.name)
        if (url == null) {
            dropConnection("服务器地址无效", schedule = false)
            return
        }
        _state.update { it.copy(conn = ConnState.CONNECTING, statusText = "连接中…") }
        val request = Request.Builder().url(url).build()
        val generation = ++socketGeneration
        val socket = okhttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != socketGeneration) return
                attempt = 0
                _state.update { it.copy(conn = ConnState.CONNECTED, statusText = "已连接") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != socketGeneration) return
                handleMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != socketGeneration) return
                try { webSocket.close(1000, null) } catch (_: Exception) { }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != socketGeneration) return
                Log.i(TAG, "WebSocket closed: $code $reason")
                dropConnection("连接已断开")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation != socketGeneration) return
                Log.w(TAG, "WebSocket failure", t)
                dropConnection("连接失败：${t.message ?: t.javaClass.simpleName}")
            }
        })
        ws = socket
    }

    private fun dropConnection(reason: String, schedule: Boolean = true) {
        socketGeneration += 1
        ws = null
        val reconnect = schedule && desired && cfg != null
        _state.update {
            it.copy(
                conn = if (reconnect) ConnState.CONNECTING else ConnState.DISCONNECTED,
                statusText = if (reconnect) "连接断开，重连中…" else reason,
                role = null,
                clientId = null,
                deviceConnected = false,
                deviceName = null,
                levels = Levels(),
                audioActive = false,
                audioClientId = null,
                audioBy = null,
                audioMine = false,
            )
        }
        if (reconnect) {
            attempt += 1
            val delay = minOf(5000L, 1000L * (1L shl minOf(attempt, 3)))
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, delay)
        }
    }

    private fun handleMessage(text: String) {
        val root = try { JSONObject(text) } catch (_: Exception) { return }
        when (root.optString("type")) {
            "hello" -> {
                val id = root.optString("client_id")
                _state.update {
                    it.copy(
                        clientId = id,
                        role = root.optString("role").takeIf { r -> r.isNotEmpty() },
                        nickname = root.optString("name").takeIf { n -> n.isNotEmpty() } ?: it.nickname,
                    )
                }
                root.optJSONObject("state")?.let { applyState(it) }
            }
            "state" -> root.optJSONObject("state")?.let { applyState(it) }
            "error" -> {
                val code = root.optString("code", "error")
                val message = root.optString("message", "服务器返回错误")
                _state.update { it.copy(statusText = message) }
                _events.tryEmit(ServerEvent.Error(code, message))
            }
            "ack", "pong" -> Unit
        }
    }

    private fun applyState(s: JSONObject) {
        val lv = s.optJSONObject("levels")
        val levels = Levels(
            lv?.optInt("suction", 0) ?: 0,
            lv?.optInt("vibration", 0) ?: 0,
            lv?.optInt("electric", 0) ?: 0,
        )
        val caps = s.optJSONObject("audio_caps")
        val audioCaps = AudioCaps(
            caps?.optInt("suction", 100) ?: 100,
            caps?.optInt("vibration", 100) ?: 100,
            caps?.optInt("electric", 15) ?: 15,
        )
        val dev = s.optJSONObject("device")
        val audio = s.optJSONObject("audio")
        _state.update { cur ->
            val active = audio?.optBoolean("active", false) ?: false
            val aid = audio.nullableString("client_id")
            cur.copy(
                levels = levels,
                audioCaps = audioCaps,
                deviceConnected = dev?.optBoolean("connected", false) ?: false,
                deviceMode = dev.nullableString("mode") ?: cur.deviceMode,
                deviceName = dev.nullableString("name"),
                warning = dev.nullableString("warning"),
                audioActive = active,
                audioClientId = aid,
                audioBy = audio.nullableString("by"),
                audioMine = active && aid != null && aid == cur.clientId,
                clients = s.optInt("clients", cur.clients),
            )
        }
    }

    private fun JSONObject?.nullableString(key: String): String? {
        if (this == null) return null
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotEmpty() }
    }

    private fun send(obj: JSONObject): Boolean {
        val socket = ws ?: return false
        if (_state.value.conn != ConnState.CONNECTED) return false
        return try {
            socket.send(obj.toString())
        } catch (e: Exception) {
            Log.w(TAG, "send failed", e)
            false
        }
    }

    fun startAudio() {
        send(JSONObject().put("type", "audio_start"))
    }

    fun stopAudio() {
        send(JSONObject().put("type", "audio_stop"))
    }

    fun stopAll() {
        send(JSONObject().put("type", "stop"))
    }

    fun sendAudioFrame(suction: Int, vibration: Int, electric: Int) {
        val levels = JSONObject()
            .put("suction", suction)
            .put("vibration", vibration)
            .put("electric", electric)
        send(JSONObject().put("type", "audio_frame").put("levels", levels))
    }
}
