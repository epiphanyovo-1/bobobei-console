package com.bobobei.capture

import android.content.Context

/**
 * 扑翅《高度驱动》规则书 v1 标定与开关（每局开始前设定，局中锁定）：
 *  - dSuction (D吸) / pSuction (P吸)：1..100，D吸 ≤ P吸
 *  - dVibration (D震) / pVibration (P震)：1..100，D震 ≤ P震
 *  - cElectric (C电)：0..100，独立；electricEnabled 为电流加罚授权（默认关闭）
 *  - mode：standard（标准版，默认，可收翅安全落地）/ hardcore（硬核版，撞毁必爆表）
 *  - burstSeconds：仅硬核版使用的固定爆表时长 T爆，1..120 秒，默认 10 秒
 * 待机与结算页可改；第一次扑翅起飞时锁定，原生桥返回本局快照。
 */
data class FlapConfig(
    val dSuction: Int = 20,
    val pSuction: Int = 45,
    val dVibration: Int = 30,
    val pVibration: Int = 70,
    val cElectric: Int = 0,
    val electricEnabled: Boolean = false,
    val mode: String = "standard",
    val burstSeconds: Int = 10,
) {
    fun normalized(): FlapConfig {
        val ds = dSuction.coerceIn(1, 100)
        val ps = pSuction.coerceIn(ds, 100)
        val dv = dVibration.coerceIn(1, 100)
        val pv = pVibration.coerceIn(dv, 100)
        val ce = cElectric.coerceIn(0, 100)
        val m = if (mode == "hardcore") "hardcore" else "standard"
        val bs = burstSeconds.coerceIn(1, 120)
        return FlapConfig(ds, ps, dv, pv, ce, electricEnabled, m, bs)
    }
}

class FlapConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("flap_config", Context.MODE_PRIVATE)

    @Volatile
    var config: FlapConfig = read()
        private set

    private fun read(): FlapConfig = FlapConfig(
        dSuction = prefs.getInt("d_suction", 20),
        pSuction = prefs.getInt("p_suction", 45),
        dVibration = prefs.getInt("d_vibration", 30),
        pVibration = prefs.getInt("p_vibration", 70),
        cElectric = prefs.getInt("c_electric", 0),
        electricEnabled = prefs.getBoolean("electric_enabled", false),
        mode = prefs.getString("mode", "standard") ?: "standard",
        burstSeconds = prefs.getInt("burst_seconds", 10),
    ).normalized()

    @Synchronized
    fun update(newConfig: FlapConfig) {
        val c = newConfig.normalized()
        config = c
        prefs.edit()
            .putInt("d_suction", c.dSuction)
            .putInt("p_suction", c.pSuction)
            .putInt("d_vibration", c.dVibration)
            .putInt("p_vibration", c.pVibration)
            .putInt("c_electric", c.cElectric)
            .putBoolean("electric_enabled", c.electricEnabled)
            .putString("mode", c.mode)
            .putInt("burst_seconds", c.burstSeconds)
            .apply()
    }
}
