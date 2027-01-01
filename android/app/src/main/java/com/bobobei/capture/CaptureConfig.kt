// BoboBei Console · Android 声控实现署名：epiphanyovo-1
// 签名清单见 assets/audio/provenance.json
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context

/**
 * 声控驱动依据：
 *  - LOUDNESS_AND_FREQUENCY：响度与频率（频谱亮度）各占一半，默认
 *  - LOUDNESS：只看响度（音量）
 *  - FREQUENCY：只看频率（音高/频谱亮度，高频越多越高）
 */
enum class DriveSource { LOUDNESS_AND_FREQUENCY, LOUDNESS, FREQUENCY }

/**
 * 三路马达的声控映射参数。
 * maxSuction / maxVibration / maxElectric 是用户人工选定的「运行强度」：
 * 声音最强（驱动值=1）时输出该强度，声音越轻/频率越低，实际输出越接近 0。
 */
data class DspConfig(
    val sensitivity: Float = 1.0f,
    val maxSuction: Int = 85,
    val maxVibration: Int = 70,
    val maxElectric: Int = 10,
    val enabledSuction: Boolean = true,
    val enabledVibration: Boolean = true,
    val enabledElectric: Boolean = false,
    val driveSource: DriveSource = DriveSource.LOUDNESS_AND_FREQUENCY,
)

class CaptureConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("capture_config", Context.MODE_PRIVATE)

    @Volatile
    var config: DspConfig = read()
        private set

    private fun read(): DspConfig = DspConfig(
        sensitivity = prefs.getFloat("sensitivity", 1.0f),
        maxSuction = prefs.getInt("max_suction", 85),
        maxVibration = prefs.getInt("max_vibration", 70),
        maxElectric = prefs.getInt("max_electric", 10),
        enabledSuction = prefs.getBoolean("enabled_suction", true),
        enabledVibration = prefs.getBoolean("enabled_vibration", true),
        enabledElectric = prefs.getBoolean("enabled_electric", false),
        driveSource = runCatching {
            DriveSource.valueOf(prefs.getString("drive_source", DriveSource.LOUDNESS_AND_FREQUENCY.name)!!)
        }.getOrDefault(DriveSource.LOUDNESS_AND_FREQUENCY),
    )

    @Synchronized
    fun update(newConfig: DspConfig) {
        val c = newConfig.copy(
            sensitivity = newConfig.sensitivity.coerceIn(0.4f, 2.2f),
            maxSuction = newConfig.maxSuction.coerceIn(0, 100),
            maxVibration = newConfig.maxVibration.coerceIn(0, 100),
            maxElectric = newConfig.maxElectric.coerceIn(0, 15),
        )
        config = c
        prefs.edit()
            .putFloat("sensitivity", c.sensitivity)
            .putInt("max_suction", c.maxSuction)
            .putInt("max_vibration", c.maxVibration)
            .putInt("max_electric", c.maxElectric)
            .putBoolean("enabled_suction", c.enabledSuction)
            .putBoolean("enabled_vibration", c.enabledVibration)
            .putBoolean("enabled_electric", c.enabledElectric)
            .putString("drive_source", c.driveSource.name)
            .apply()
    }
}
