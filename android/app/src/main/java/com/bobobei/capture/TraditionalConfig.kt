// BoboBei Console · 预设整理、适配与实现署名：epiphanyovo-1
// 来源及签名见 assets/traditional/provenance.json。用户自建预设不在署名范围内。
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.content.Context

/**
 * 传统模式设置（只保存用户可调项；运行时状态不持久化，离页/退后台/断链立即归零）。
 *
 * 自定义模式：
 *  - 吮吸强度/震动强度/电击强度 0..100（用户直接设定）
 *  - 吮吸频率/震动频率 0..100：0 = 恒定输出；1..100 映射 0.2..10.0 Hz 方波（占空 50%）
 *  - 电击无频率滑块：固定 120ms 通 / 380ms 断安全短脉冲（强度为峰值）
 * 预设模式：
 *  - 吮吸和震动分别记忆，预设电流只在本次使用时有效。
 */
data class TraditionalConfig(
    val customSuction: Int = 20,
    val customVibration: Int = 30,
    val customElectric: Int = 0,
    val customSuctionFreq: Int = 0,
    val customVibrationFreq: Int = 0,
    val presetSuction: Int = 20,
    val presetVibration: Int = 20,
) {
    fun normalized(): TraditionalConfig = copy(
        presetSuction = presetSuction.coerceIn(0, 100),
        presetVibration = presetVibration.coerceIn(0, 100),
        customSuction = customSuction.coerceIn(0, 100),
        customVibration = customVibration.coerceIn(0, 100),
        customElectric = customElectric.coerceIn(0, 100),
        customSuctionFreq = customSuctionFreq.coerceIn(0, 100),
        customVibrationFreq = customVibrationFreq.coerceIn(0, 100),
    )
}

class TraditionalConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("traditional_config", Context.MODE_PRIVATE)

    @Volatile
    var config: TraditionalConfig = read()
        private set

    private fun read(): TraditionalConfig = TraditionalConfig(
        customSuction = prefs.getInt("custom_suction", 20),
        customVibration = prefs.getInt("custom_vibration", 30),
        customElectric = prefs.getInt("custom_electric", 0),
        customSuctionFreq = prefs.getInt("custom_suction_freq", 0),
        customVibrationFreq = prefs.getInt("custom_vibration_freq", 0),
        presetSuction = prefs.getInt("preset_suction", prefs.getInt("preset_strength", 20)),
        presetVibration = prefs.getInt("preset_vibration", prefs.getInt("preset_strength", 20)),
    ).normalized()

    @Synchronized
    fun update(newConfig: TraditionalConfig) {
        val c = newConfig.normalized()
        config = c
        prefs.edit()
            .putInt("custom_suction", c.customSuction)
            .putInt("custom_vibration", c.customVibration)
            .putInt("custom_electric", c.customElectric)
            .putInt("custom_suction_freq", c.customSuctionFreq)
            .putInt("custom_vibration_freq", c.customVibrationFreq)
            .putInt("preset_suction", c.presetSuction)
            .putInt("preset_vibration", c.presetVibration)
            .apply()
    }
}
