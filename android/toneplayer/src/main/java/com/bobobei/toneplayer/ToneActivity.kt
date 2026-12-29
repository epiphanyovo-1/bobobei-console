package com.bobobei.toneplayer

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * 仅用于真机验收的“另一个 App”测试音源（USAGE_MEDIA）。
 *
 * 默认 mix：70Hz 低频 + 660Hz 中频 + 高频踩镲噪声（原来的综合测试源）。
 * 为验证「响度 / 频率驱动」映射，可通过 Intent extra `mode` 切换：
 *   loud_high  = 响、4000Hz   | quiet_high = 轻、4000Hz
 *   loud_low   = 响、80Hz     | quiet_low  = 轻、80Hz
 * 例：adb shell am start -n com.bobobei.toneplayer/.ToneActivity --es mode loud_high
 */
class ToneActivity : Activity() {

    @Volatile
    private var running = true
    private var track: AudioTrack? = null
    private var worker: Thread? = null
    private var descView: TextView? = null

    @Volatile
    private var mode = "mix"

    private fun labelFor(m: String): String = when (m) {
        "loud_high" -> "响 + 高频（4000Hz，幅度 0.80）"
        "quiet_high" -> "轻 + 高频（4000Hz，幅度 0.004）"
        "loud_low" -> "响 + 低频（80Hz，幅度 0.80）"
        "quiet_low" -> "轻 + 低频（80Hz，幅度 0.004）"
        else -> "混合（70Hz 低频 + 660Hz 中频 + 高频踩镲噪声）"
    }

    private fun applyMode(requested: String?) {
        mode = when (requested) {
            "loud_high", "quiet_high", "loud_low", "quiet_low", "mix" -> requested
            else -> "mix"
        }
        descView?.text = "测试音源正在播放\n\n当前：${labelFor(mode)}\n\n把它留在前台：打开声控 App 开始系统音频采集并授权后，再切回本页播放。"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFFF7F1F5.toInt())
            setBackgroundColor(0xFF0B0812.toInt())
            setPadding(60, 60, 60, 60)
        }
        descView = tv
        setContentView(tv)
        applyMode(intent?.getStringExtra("mode"))
        startTone()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyMode(intent?.getStringExtra("mode"))
    }

    private fun startTone() {
        val sr = 48000
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf * 2, 16384)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sr)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        val block = ShortArray(2400) // 50ms @48k
        worker = thread(name = "bobo-tone-player", isDaemon = true) {
            var sampleIndex = 0L
            var seed = 0x12345678L
            var prevNoise = 0.0
            fun rnd(): Double {
                seed = (seed * 1664525L + 1013904223L) and 0x7FFFFFFFL
                return (seed / 0x7FFFFFFFL.toDouble()) * 2.0 - 1.0
            }
            try {
                t.play()
                while (running) {
                    val currentMode = mode
                    for (i in block.indices) {
                        val ts = sampleIndex / sr.toDouble()
                        val v: Double = when (currentMode) {
                            "loud_high" -> 0.80 * sin(2 * PI * 4000 * ts)
                            "quiet_high" -> 0.004 * sin(2 * PI * 4000 * ts)
                            "loud_low" -> 0.80 * sin(2 * PI * 80 * ts)
                            "quiet_low" -> 0.004 * sin(2 * PI * 80 * ts)
                            else -> {
                                val cycle = ts % 0.5
                                // 低频：70Hz 持续 + 每个 0.5s 的 55Hz 鼓包
                                val low = 0.30 * sin(2 * PI * 70 * ts) +
                                    0.34 * exp(-cycle / 0.13) * sin(2 * PI * 55 * ts)
                                // 中频：660Hz 颤音 + 880Hz 轻和声
                                val mid = 0.18 * (0.65 + 0.35 * sin(2 * PI * 3.0 * ts)) * sin(2 * PI * 660 * ts) +
                                    0.06 * sin(2 * PI * 880 * ts)
                                // 高频：每 0.125s 一次 70ms 踩镲噪声（一阶高通）
                                val tick = ts % 0.125
                                var high = 0.0
                                if (tick < 0.07) {
                                    val white = rnd()
                                    val hp = white - prevNoise
                                    prevNoise = white
                                    high = 0.46 * exp(-tick / 0.022) * hp
                                }
                                tanh((low + mid + high) * 1.05) * 0.92
                            }
                        }
                        block[i] = (v.coerceIn(-1.0, 1.0) * 32767.0).toInt().toShort()
                        sampleIndex++
                    }
                    val written = t.write(block, 0, block.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) break
                }
            } catch (_: Exception) {
                // Activity 结束时停止
            }
        }
    }

    override fun onDestroy() {
        running = false
        try { track?.pause() } catch (_: Exception) { }
        try { track?.flush() } catch (_: Exception) { }
        try { track?.release() } catch (_: Exception) { }
        track = null
        super.onDestroy()
    }
}
