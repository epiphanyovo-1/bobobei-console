package com.bobobei.capture

import android.content.Context

/**
 * 跳一跳《蓄力》规则书 v1 标定与选项（每局开始前设定，局中锁定）：
 *  - dSuction (D吸) / pSuction (P吸)：1..100，D吸 ≤ P吸
 *  - dVibration (D震) / pVibration (P震)：1..100，D震 ≤ P震
 *  - cElectric (C电)：0..100，独立；electricEnabled 为电流加罚授权（默认关闭）
 *  - mode：standard（标准版，默认，有收手）/ hardcore（硬核版，无收手、必爆表）
 *  - baseT：标准版爆表公式 T=min(15, T基+N) 的 T基，1..120 秒，默认 4 秒
 *  - burstSeconds：硬核版固定爆表时长 T爆，1..120 秒，默认 10 秒
 *  - dwellWave：可选「特殊平台·逗留浪」，默认关闭
 *  - chargeTick：可选「蓄力滴答」，默认关闭
 * 待机/结算可改；第一次按住蓄力时通过 jumpStart() 锁定本局快照，进入结算页 jumpStop() 后解锁。
 */
data class JumpConfig(
    val dSuction: Int = 20,
    val pSuction: Int = 45,
    val dVibration: Int = 30,
    val pVibration: Int = 70,
    val cElectric: Int = 0,
    val electricEnabled: Boolean = false,
    val mode: String = "standard",
    val baseT: Int = 4,
    val burstSeconds: Int = 10,
    val dwellWave: Boolean = false,
    val chargeTick: Boolean = false,
) {
    fun normalized(): JumpConfig {
        val ds = dSuction.coerceIn(1, 100)
        val ps = pSuction.coerceIn(ds, 100)
        val dv = dVibration.coerceIn(1, 100)
        val pv = pVibration.coerceIn(dv, 100)
        val ce = cElectric.coerceIn(0, 100)
        return JumpConfig(
            ds, ps, dv, pv, ce, electricEnabled,
            if (mode == "hardcore") "hardcore" else "standard",
            baseT.coerceIn(1, 120), burstSeconds.coerceIn(1, 120),
            dwellWave, chargeTick,
        )
    }
}

class JumpConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("jump_config", Context.MODE_PRIVATE)

    @Volatile
    var config: JumpConfig = read()
        private set

    private fun read(): JumpConfig = JumpConfig(
        dSuction = prefs.getInt("d_suction", 20),
        pSuction = prefs.getInt("p_suction", 45),
        dVibration = prefs.getInt("d_vibration", 30),
        pVibration = prefs.getInt("p_vibration", 70),
        cElectric = prefs.getInt("c_electric", 0),
        electricEnabled = prefs.getBoolean("electric_enabled", false),
        mode = prefs.getString("mode", "standard") ?: "standard",
        baseT = prefs.getInt("base_t", 4),
        burstSeconds = prefs.getInt("burst_seconds", 10),
        dwellWave = prefs.getBoolean("dwell_wave", false),
        chargeTick = prefs.getBoolean("charge_tick", false),
    ).normalized()

    @Synchronized
    fun update(newConfig: JumpConfig) {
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
            .putInt("base_t", c.baseT)
            .putInt("burst_seconds", c.burstSeconds)
            .putBoolean("dwell_wave", c.dwellWave)
            .putBoolean("charge_tick", c.chargeTick)
            .apply()
    }
}
