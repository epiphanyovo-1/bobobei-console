package com.bobobei.capture

import android.content.Context

/**
 * 贪吃蛇《体温》每局标定（规则书 v3）：
 *  - dSuction (D吸) / dVibration (D震)：日常上限，1..100
 *  - pSuction (P吸) / pVibration (P震)：爆表惩罚上限，分别满足 D吸 ≤ P吸 ≤ 100、D震 ≤ P震 ≤ 100
 *  - cElectric (C电)：微电流上限 0..100；electricEnabled 为单独的“电流加罚”授权，默认关闭
 *  - penaltySeconds：自选“惩罚模式时间”（爆表满档高压持续秒数），1..120，默认 10 秒
 * 每局开始时锁定；一局结束（蜕皮/爆表结束/中止）后可修改，下一局开始生效。
 */
data class SnakeConfig(
    val dSuction: Int = 20,
    val pSuction: Int = 45,
    val dVibration: Int = 30,
    val pVibration: Int = 70,
    val cElectric: Int = 0,
    val electricEnabled: Boolean = false,
    val penaltySeconds: Int = 10,
) {
    fun normalized(): SnakeConfig {
        val ds = dSuction.coerceIn(1, 100)
        val ps = pSuction.coerceIn(ds, 100)
        val dv = dVibration.coerceIn(1, 100)
        val pv = pVibration.coerceIn(dv, 100)
        val ce = cElectric.coerceIn(0, 100)
        val psec = penaltySeconds.coerceIn(1, 120)
        return SnakeConfig(ds, ps, dv, pv, ce, electricEnabled, psec)
    }
}

class SnakeConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("snake_config", Context.MODE_PRIVATE)

    @Volatile
    var config: SnakeConfig = read()
        private set

    private fun read(): SnakeConfig = SnakeConfig(
        dSuction = prefs.getInt("d_suction", 20),
        pSuction = prefs.getInt("p_suction", 45),
        dVibration = prefs.getInt("d_vibration", 30),
        pVibration = prefs.getInt("p_vibration", 70),
        cElectric = prefs.getInt("c_electric", 0),
        electricEnabled = prefs.getBoolean("electric_enabled", false),
        penaltySeconds = prefs.getInt("penalty_seconds", 10),
    ).normalized()

    @Synchronized
    fun update(newConfig: SnakeConfig) {
        val c = newConfig.normalized()
        config = c
        prefs.edit()
            .putInt("d_suction", c.dSuction)
            .putInt("p_suction", c.pSuction)
            .putInt("d_vibration", c.dVibration)
            .putInt("p_vibration", c.pVibration)
            .putInt("c_electric", c.cElectric)
            .putBoolean("electric_enabled", c.electricEnabled)
            .putInt("penalty_seconds", c.penaltySeconds)
            .apply()
    }
}
