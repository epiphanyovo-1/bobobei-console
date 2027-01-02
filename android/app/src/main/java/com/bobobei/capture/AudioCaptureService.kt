// BoboBei Console · Android 声控实现署名：epiphanyovo-1
// 签名清单见 assets/audio/provenance.json
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 采集前台服务：
 *  - SYSTEM：MediaProjection + AudioPlaybackCapture（抓其他 App 的媒体播放）
 *  - MIC：麦克风拾音兜底
 * 采集线程每约 64–85ms 跑一次 FFT → 三路强度 → StudioClient WebSocket audio_frame；
 * 同时维持悬浮窗、前台通知，并监听服务器状态 / 错误，异常时自动停止采集。
 *
 * 生命周期与归零：用户点停止会发送 audio_stop（服务端写 0 并清租约）；系统停止录屏授权、
 * 主持人掉线、连接断开时服务自动停止；即使服务被强杀，服务端租约看门狗也会在约 1.6s 内归零。
 */
class AudioCaptureService : Service() {

    companion object {
        private const val TAG = "BoboCapture"
        private const val CHANNEL_ID = "bobo_capture"
        private const val NOTIF_ID = 4201

        const val ACTION_START_SYSTEM = "com.bobobei.capture.action.START_SYSTEM"
        const val ACTION_START_MIC = "com.bobobei.capture.action.START_MIC"
        const val ACTION_STOP = "com.bobobei.capture.action.STOP"
        const val ACTION_STOP_ALL = "com.bobobei.capture.action.STOP_ALL"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var app: BoboApp

    @Volatile
    private var active = false

    @Volatile
    private var capturing = false

    private var captureMode: CaptureMode? = null

    @Volatile
    private var captureControlMode: ControlMode? = null

    @Volatile
    private var record: AudioRecord? = null
    private var readerThread: Thread? = null
    private var projection: MediaProjection? = null
    private var overlay: OverlayController? = null

    private var audioStartSent = false
    private var leaseConfirmed = false

    override fun onCreate() {
        super.onCreate()
        app = application as BoboApp
        createNotificationChannel()
        scope.launch { app.controlSnapshot.collect { s -> onControlState(s) } }
        scope.launch { app.client.events.collect { ev -> onServerEvent(ev) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SYSTEM -> startCapture(CaptureMode.SYSTEM, intent)
            ACTION_START_MIC -> startCapture(CaptureMode.MIC, intent)
            ACTION_STOP -> stopInternal(sendStop = true, message = null)
            ACTION_STOP_ALL -> {
                allStopTransport()
                stopInternal(sendStop = false, message = null)
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ================================================================ 启动
    private fun startCapture(mode: CaptureMode, intent: Intent?) {
        if (active) return
        active = true
        captureMode = mode
        captureControlMode = app.controlSnapshot.value.mode
        audioStartSent = false
        leaseConfirmed = false
        app.captureState.value = CaptureUiState(starting = true, mode = mode)

        try {
            val type = if (mode == CaptureMode.SYSTEM) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(mode), type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopInternal(sendStop = false, message = "无法启动采集前台服务：${e.message}")
            return
        }

        val st = app.controlSnapshot.value
        if (!st.linkConnected) {
            stopInternal(false, if (st.mode == ControlMode.LOCAL) "尚未连接啵啵贝蓝牙，请先在 App 内扫描并连接" else "尚未连接到对方手机，请先在 App 内连接")
            return
        }
        if (!st.deviceReady) {
            stopInternal(false, if (st.mode == ControlMode.LOCAL) "蓝牙设备尚未就绪，请重新连接啵啵贝" else "请先作为控制方联机")
            return
        }
        if (st.audioActive && !st.audioMine) {
            stopInternal(false, "正在由 ${st.audioBy ?: "对方"} 进行声控，请先停止")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            stopInternal(false, "未授予悬浮窗权限，无法显示悬浮控制窗")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopInternal(false, "未授予录音权限，无法采集音频")
            return
        }

        try {
            if (mode == CaptureMode.SYSTEM) {
                val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
                val data: Intent? = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java) }
                if (code != Activity.RESULT_OK || data == null) {
                    stopInternal(false, "未获得系统音频采集授权")
                    return
                }
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = try {
                    mgr.getMediaProjection(code, data)
                } catch (e: SecurityException) {
                    Log.e(TAG, "getMediaProjection security", e)
                    null
                }
                if (mp == null) {
                    stopInternal(false, "创建 MediaProjection 失败，请重新授权")
                    return
                }
                projection = mp
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (active) {
                            Log.i(TAG, "MediaProjection stopped by system")
                            stopInternal(true, "系统已停止音频采集授权")
                        }
                    }
                }, mainHandler)
            }

            val rec = createRecord(mode)
            if (rec == null) {
                stopInternal(false, "无法初始化音频采集（设备可能不支持该音频格式）")
                return
            }
            record = rec
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                stopInternal(false, "音频采集启动失败，请重试")
                return
            }

            val ctl = OverlayController(
                this,
                onStopAudio = { stopInternal(sendStop = true, message = null) },
                onStopAll = {
                    allStopTransport()
                    stopInternal(sendStop = false, message = null)
                },
            )
            ctl.show()
            overlay = ctl

            capturing = true
            startReader(rec)

            audioStartSent = true
            if (captureControlMode == ControlMode.LOCAL) app.ble.startAudio() else app.client.startAudio()

            app.captureState.value = CaptureUiState(running = true, mode = mode)
            ctl.update(app.controlSnapshot.value, app.captureState.value)
            Log.i(TAG, "Capture started mode=$mode control=$captureControlMode rate=${rec.sampleRate}")
        } catch (e: SecurityException) {
            Log.e(TAG, "capture security exception", e)
            stopInternal(false, "采集授权无效或已过期，请重新授权")
        } catch (e: Exception) {
            Log.e(TAG, "capture start failed", e)
            stopInternal(false, "启动系统音频采集失败：${e.message}")
        }
    }

    /** 先试 48k 再试 44.1k；麦克风模式先试 UNPROCESSED 再退回 MIC。 */
    private fun createRecord(mode: CaptureMode): AudioRecord? {
        val rates = intArrayOf(48000, 44100)
        val sources = if (mode == CaptureMode.MIC) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(-1)
        }
        val mp = projection
        if (mode == CaptureMode.SYSTEM && mp == null) return null
        for (sr in rates) {
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sr)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val bufSize = max(minBuf * 2, 8192)
            for (source in sources) {
                var rec: AudioRecord? = null
                try {
                    val builder = AudioRecord.Builder()
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufSize)
                    if (mode == CaptureMode.SYSTEM) {
                        val config = AudioPlaybackCaptureConfiguration.Builder(mp!!)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build()
                        builder.setAudioPlaybackCaptureConfig(config)
                    } else {
                        builder.setAudioSource(source)
                    }
                    rec = builder.build()
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        return rec
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord init failed mode=$mode sr=$sr source=$source: ${e.message}")
                }
                try { rec?.release() } catch (_: Exception) { }
            }
        }
        return null
    }

    // ================================================================ 读取线程
    private fun startReader(rec: AudioRecord) {
        val processor = AudioProcessor(rec.sampleRate, app.captureConfig)
        val thread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val chunk = ShortArray(1024)
            val ring = ShortArray(AudioProcessor.N)
            var lastTick = 0L
            var tickCount = 0L
            try {
                while (capturing) {
                    val n = rec.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) {
                        if (!capturing) break
                        if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                            mainHandler.post {
                                if (active) stopInternal(false, "音频采集已中断（错误码 $n）")
                            }
                            break
                        }
                        continue
                    }
                    if (n >= ring.size) {
                        System.arraycopy(chunk, n - ring.size, ring, 0, ring.size)
                    } else {
                        System.arraycopy(ring, n, ring, 0, ring.size - n)
                        System.arraycopy(chunk, 0, ring, ring.size - n, n)
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (lastTick == 0L) lastTick = now
                    if (now - lastTick >= 62L) {
                        lastTick = now
                        val lv = processor.process(ring, now)
                        tickCount++
                        if (tickCount % 48L == 0L) {
                            val c = app.captureConfig.config
                            Log.d(TAG, "levels ${lv.suction}/${lv.vibration}/${lv.electric} sens=${c.sensitivity} electricOn=${c.enabledElectric} drive=${c.driveSource} run=${c.maxSuction}/${c.maxVibration}/${c.maxElectric}")
                        }
                        if (capturing) {
                            if (captureControlMode == ControlMode.LOCAL) {
                                val ble = app.ble.state.value
                                if (ble.conn == BleConnState.READY && !ble.audioActive) {
                                    // 断链后自动重连成功：重新建立声控会话并归零，随后继续按最新帧输出。
                                    app.ble.startAudio()
                                } else if (ble.audioActive) {
                                    app.ble.sendAudioFrame(lv.suction, lv.vibration, lv.electric)
                                }
                            } else if (captureControlMode == ControlMode.REMOTE && app.client.state.value.deviceConnected) {
                                app.client.sendAudioFrame(lv.suction, lv.vibration, lv.electric)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "audio reader crashed", e)
                if (capturing) {
                    mainHandler.post {
                        if (active) stopInternal(false, "音频采集出错：${e.message}")
                    }
                }
            } finally {
                try { rec.release() } catch (_: Exception) { }
                if (record === rec) record = null
            }
        }, "bobo-audio-reader")
        readerThread = thread
        thread.start()
    }

    // ================================================================ 状态监听
    private fun onControlState(s: ControlSnapshot) {
        overlay?.update(s, app.captureState.value)
        if (!active || !audioStartSent) return
        if (s.mode != captureControlMode) {
            stopInternal(false, "控制方式已切换，声控已停止")
            return
        }
        if (!s.linkConnected || (s.mode==ControlMode.REMOTE && !s.deviceReady)) {
            stopInternal(false, if (s.mode == ControlMode.LOCAL) "蓝牙连接已断开，声控已停止" else "与对方手机的连接已断开，声控已停止")
            return
        }
        if (s.audioActive && s.audioMine) leaseConfirmed = true
        if (leaseConfirmed) {
            if (!s.audioActive || !s.audioMine) {
                stopInternal(false, "声控会话已结束或被接管，本机采集已停止")
            } else if (!s.deviceReady) {
                stopInternal(false, "设备已断开，声控已停止")
            }
        }
    }

    private fun onServerEvent(ev: ServerEvent) {
        if (ev !is ServerEvent.Error) return
        if (captureControlMode != ControlMode.REMOTE) return
        if (!active || !audioStartSent) return
        if (ev.code in setOf("audio_busy", "audio_not_active", "audio_expired", "device_offline", "write_failed")) {
            stopInternal(false, ev.message)
        }
    }

    // ================================================================ 停止
    private fun stopInternal(sendStop: Boolean, message: String?) {
        if (!active) {
            stopSelf()
            return
        }
        active = false
        capturing = false

        val rec = record
        try { rec?.stop() } catch (_: Exception) { }
        val thread = readerThread
        readerThread = null
        if (thread == null) {
            try { rec?.release() } catch (_: Exception) { }
            if (record === rec) record = null
        }

        val mp = projection
        projection = null
        try { mp?.stop() } catch (_: Exception) { }

        val ctl = overlay
        overlay = null
        try { ctl?.hide() } catch (_: Exception) { }

        val snap = app.controlSnapshot.value
        val shouldStop = sendStop && audioStartSent && (snap.audioMine || captureControlMode==ControlMode.REMOTE) && snap.mode == captureControlMode
        if (shouldStop) {
            if (captureControlMode == ControlMode.LOCAL) app.ble.stopAudio() else app.client.stopAudio()
        }
        audioStartSent = false
        leaseConfirmed = false
        captureControlMode = null

        app.captureState.value = CaptureUiState(message = message)
        if (message != null) {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
        stopSelf()
    }

    override fun onDestroy() {
        if (active) {
            active = false
            capturing = false
            try { record?.stop() } catch (_: Exception) { }
            if (readerThread == null) {
                try { record?.release() } catch (_: Exception) { }
            }
            val mp = projection
            projection = null
            try { mp?.stop() } catch (_: Exception) { }
            try { overlay?.hide() } catch (_: Exception) { }
            overlay = null
            val snap = app.controlSnapshot.value
            if (audioStartSent && (snap.audioMine || captureControlMode==ControlMode.REMOTE) && snap.mode == captureControlMode) {
                try {
                    if (captureControlMode == ControlMode.LOCAL) app.ble.stopAudio() else app.client.stopAudio()
                } catch (_: Exception) { }
            }
            audioStartSent = false
            leaseConfirmed = false
            captureControlMode = null
            app.captureState.value = CaptureUiState()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun allStopTransport() {
        if (app.controlSnapshot.value.mode == ControlMode.LOCAL) app.ble.stopAll() else app.client.stopAll()
    }

    // ================================================================ 通知
    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "声控采集",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "采集运行状态与停止操作"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(mode: CaptureMode): Notification {
        val openIntent = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        val openPi = PendingIntent.getActivity(
            this, 100, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AudioCaptureService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 101, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val what = if (mode == CaptureMode.SYSTEM) "正在采集系统音频" else "正在用麦克风拾音"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_wave)
                .setContentTitle("啵啵贝控制台 · $what")
            .setContentText("悬浮窗控制中 · 点按打开 App，或在此停止并归零")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_stat_wave, "停止声控", stopPi)
            .build()
    }
}
