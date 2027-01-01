// BoboBei Console · Android 声控实现署名：epiphanyovo-1
// 签名清单见 assets/audio/provenance.json
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * App 本地声控映射（Android 端新逻辑）：
 *
 *   1. 用户先在「声控映射与运行强度」里人工选定三路「运行强度」（满驱动时的输出上限）。
 *   2. 每帧计算声控驱动值 drive（0..1）：
 *        - 响度：PCM 的绝对 RMS dBFS，从 -55 dBFS 归一化到 -8 dBFS；
 *        - 频率：功率加权频谱质心，从 50Hz 到 12kHz 做对数归一化（高音/高频越多越高）；
 *        - 响度 + 频率：两者各 50%（默认）。
 *      drive 再乘以灵敏度（0.4–2.2×）并限幅到 0..1。
 *   3. 实际输出 = 人工选定的运行强度 × drive：
 *        - 吮吸：慢起慢落包络（起 0.10s / 落 0.38s）；
 *        - 震动：快速跟随（起 0.035s / 落 0.15s）；
 *        - 电流：仍是安全短脉冲（冷却 200ms、脉宽 75ms、衰减 85ms、每秒最多 5 次），
 *          脉冲高度 = 所选电流运行强度 × drive。
 *
 * 因此：捕获声音越响、或频率（音高/频谱亮度）越高 → 输出越接近人工选定强度；
 *       声音越轻、或频率越低 → 输出越低，安静时归零。
 * 注：网页版 / Python 服务端仍保留旧的「低/中/高频段」映射，不受此文件影响。
 */
class AudioProcessor(
    private val sampleRate: Int,
    private val configStore: CaptureConfigStore,
) {
    companion object {
        const val N = 2048
        private const val TWO_PI = Math.PI * 2.0
        private const val LOUDNESS_FLOOR_DB = -55.0
        private const val LOUDNESS_CEIL_DB = -8.0
        private const val FREQ_LOW_HZ = 50.0
        private const val FREQ_HIGH_HZ = 12000.0
        private const val ELECTRIC_PULSE_THRESHOLD = 0.06f
    }

    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val hann = FloatArray(N) { (0.5 - 0.5 * cos(TWO_PI * it / (N - 1))).toFloat() }

    private val smooth = FloatArray(3)
    private var lastPulseAt = -99.0
    private var pulseLevel = 0f
    private var pulseHoldUntil = 0.0
    private var lastProcessMs = 0L
    private val logFreqSpan = ln(FREQ_HIGH_HZ / FREQ_LOW_HZ)

    /** samples 必须正好是 N 个采样；nowMs 建议用 SystemClock.elapsedRealtime()。 */
    fun process(samples: ShortArray, nowMs: Long): Levels {
        var sumSquares = 0.0
        for (i in 0 until N) {
            val s = samples[i]
            re[i] = (s / 32768f) * hann[i]
            im[i] = 0f
            val d = s / 32768.0
            sumSquares += d * d
        }
        fft()

        // ---- 响度：绝对 dBFS，越响越高 ----
        val rms = sqrt(sumSquares / N)
        val db = 20.0 * log10(rms + 1e-9)
        val loudness = ((db - LOUDNESS_FLOOR_DB) / (LOUDNESS_CEIL_DB - LOUDNESS_FLOOR_DB))
            .coerceIn(0.0, 1.0)
            .toFloat()

        // ---- 频率：功率加权频谱质心（Hz），按对数刻度归一化；音越高/高频越多越高 ----
        val half = N / 2
        val binHz = sampleRate.toDouble() / N
        var sumP = 0.0
        var sumFP = 0.0
        for (k in 1 until half) {
            val freq = k * binHz
            if (freq < 30.0) continue
            if (freq > FREQ_HIGH_HZ) break
            val p = (re[k] * re[k] + im[k] * im[k]).toDouble()
            sumP += p
            sumFP += p * freq
        }
        val centroid = if (sumP > 1e-12) sumFP / sumP else 0.0
        val brightness = if (centroid <= FREQ_LOW_HZ || sumP <= 1e-12) {
            0f
        } else {
            (ln(centroid / FREQ_LOW_HZ) / logFreqSpan).coerceIn(0.0, 1.0).toFloat()
        }

        val cfg = configStore.config
        val sens = cfg.sensitivity.coerceIn(0.4f, 2.2f)
        val rawDrive = when (cfg.driveSource) {
            DriveSource.LOUDNESS -> loudness
            DriveSource.FREQUENCY -> brightness
            DriveSource.LOUDNESS_AND_FREQUENCY -> 0.5f * loudness + 0.5f * brightness
        }
        val drive = (rawDrive * sens).coerceIn(0f, 1f)

        val dt: Double
        if (lastProcessMs == 0L) {
            dt = 0.07
            lastProcessMs = nowMs
        } else {
            dt = ((nowMs - lastProcessMs) / 1000.0).coerceIn(0.015, 0.3)
            lastProcessMs = nowMs
        }
        val tSec = nowMs / 1000.0

        // ---- 吮吸：人工运行强度 × 驱动值，慢起慢落 ----
        val maxS = if (cfg.enabledSuction) cfg.maxSuction.coerceIn(0, 100).toFloat() else 0f
        val targetS = maxS * drive
        val tauS = if (targetS > smooth[0]) 0.10 else 0.38
        smooth[0] += (targetS - smooth[0]) * (1.0 - exp(-dt / tauS)).toFloat()

        // ---- 震动：人工运行强度 × 驱动值，快速跟随 ----
        val maxV = if (cfg.enabledVibration) cfg.maxVibration.coerceIn(0, 100).toFloat() else 0f
        val targetV = maxV * drive
        val tauV = if (targetV > smooth[1]) 0.035 else 0.15
        smooth[1] += (targetV - smooth[1]) * (1.0 - exp(-dt / tauV)).toFloat()

        // ---- 电流：人工运行强度 × 驱动值的短脉冲（200ms 冷却 / 75ms 脉宽 / 85ms 衰减）----
        val maxE = if (cfg.enabledElectric) cfg.maxElectric.coerceIn(0, 15).toFloat() else 0f
        if (cfg.enabledElectric && drive > ELECTRIC_PULSE_THRESHOLD && tSec - lastPulseAt > 0.2) {
            lastPulseAt = tSec
            pulseLevel = maxE * drive
            pulseHoldUntil = tSec + 0.075
        }
        var targetE = 0f
        if (cfg.enabledElectric) {
            targetE = if (tSec < pulseHoldUntil) {
                pulseLevel
            } else {
                (pulseLevel * exp(-max(0.0, tSec - pulseHoldUntil) / 0.085)).toFloat()
            }
            if (targetE < 0.6f) targetE = 0f
        } else {
            pulseLevel = 0f
            pulseHoldUntil = 0.0
        }
        val tauE = if (targetE > smooth[2]) 0.012 else 0.075
        smooth[2] += (targetE - smooth[2]) * (1.0 - exp(-dt / tauE)).toFloat()
        if (smooth[2] < 0.45f) smooth[2] = 0f

        return Levels(
            suction = Math.round(smooth[0]).coerceIn(0, maxS.toInt()),
            vibration = Math.round(smooth[1]).coerceIn(0, maxV.toInt()),
            electric = Math.round(smooth[2]).coerceIn(0, maxE.toInt()),
        )
    }

    /** 原地 radix-2 Cooley–Tukey FFT。 */
    private fun fft() {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val ang = -TWO_PI / len
            val wlenR = cos(ang).toFloat()
            val wlenI = sin(ang).toFloat()
            var start = 0
            while (start < N) {
                var wR = 1f
                var wI = 0f
                val halfLen = len shr 1
                for (k in 0 until halfLen) {
                    val a = start + k
                    val b = a + halfLen
                    val uR = re[a]
                    val uI = im[a]
                    val vR = re[b] * wR - im[b] * wI
                    val vI = re[b] * wI + im[b] * wR
                    re[a] = uR + vR
                    im[a] = uI + vI
                    re[b] = uR - vR
                    im[b] = uI - vI
                    val nwR = wR * wlenR - wI * wlenI
                    wI = wR * wlenI + wI * wlenR
                    wR = nwR
                }
                start += len
            }
            len = len shl 1
        }
    }
}
