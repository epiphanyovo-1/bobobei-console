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
 *  - presetElectricOptIn：是否允许手册中 requires_opt_in=true 的可选微电流参与（默认关闭）
 *  - 预设强度按手册参考标定 D吸20 / D震30 / P吸45 / P震70 / C电8 缩放
 */
data class TraditionalConfig(
    val customSuction: Int = 20,
    val customVibration: Int = 30,
    val customElectric: Int = 0,
    val customSuctionFreq: Int = 0,
    val customVibrationFreq: Int = 0,
    val presetElectricOptIn: Boolean = false,
) {
    fun normalized(): TraditionalConfig = copy(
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
        presetElectricOptIn = prefs.getBoolean("preset_electric_opt_in", false),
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
            .putBoolean("preset_electric_opt_in", c.presetElectricOptIn)
            .apply()
    }
}
