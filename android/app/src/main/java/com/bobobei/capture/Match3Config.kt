package com.bobobei.capture

import android.content.Context

/**
 * 消消乐《回甘》规则书 v1 标定与开关（每局开始前设定，局中锁定）：
 *  - dSuction (D吸) / pSuction (P吸)：1..100，D吸 ≤ P吸
 *  - dVibration (D震) / pVibration (P震)：1..100，D震 ≤ P震
 *  - cElectric (C电)：0..100，独立；electricEnabled 为电流加罚授权（默认关闭）
 *  - inventoryBonus：存货加成（每颗未引爆特殊糖底噪 +5%×D吸，最多 +15%），默认关闭
 *  - caramelMode：false=慢品（默认，无落子计时）；true=焦糖模式（待机每步限时 10 秒）
 */
data class Match3Config(
    val dSuction: Int = 20,
    val pSuction: Int = 45,
    val dVibration: Int = 30,
    val pVibration: Int = 70,
    val cElectric: Int = 0,
    val electricEnabled: Boolean = false,
    val inventoryBonus: Boolean = false,
    val caramelMode: Boolean = false,
) {
    fun normalized(): Match3Config {
        val ds = dSuction.coerceIn(1, 100)
        val ps = pSuction.coerceIn(ds, 100)
        val dv = dVibration.coerceIn(1, 100)
        val pv = pVibration.coerceIn(dv, 100)
        return Match3Config(
            ds, ps, dv, pv,
            cElectric.coerceIn(0, 100),
            electricEnabled, inventoryBonus, caramelMode,
        )
    }
}

class Match3ConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("match3_config", Context.MODE_PRIVATE)

    @Volatile
    var config: Match3Config = read()
        private set

    private fun read(): Match3Config = Match3Config(
        dSuction = prefs.getInt("d_suction", 20),
        pSuction = prefs.getInt("p_suction", 45),
        dVibration = prefs.getInt("d_vibration", 30),
        pVibration = prefs.getInt("p_vibration", 70),
        cElectric = prefs.getInt("c_electric", 0),
        electricEnabled = prefs.getBoolean("electric_enabled", false),
        inventoryBonus = prefs.getBoolean("inventory_bonus", false),
        caramelMode = prefs.getBoolean("caramel_mode", false),
    ).normalized()

    @Synchronized
    fun update(newConfig: Match3Config) {
        val c = newConfig.normalized()
        config = c
        prefs.edit()
            .putInt("d_suction", c.dSuction)
            .putInt("p_suction", c.pSuction)
            .putInt("d_vibration", c.dVibration)
            .putInt("p_vibration", c.pVibration)
            .putInt("c_electric", c.cElectric)
            .putBoolean("electric_enabled", c.electricEnabled)
            .putBoolean("inventory_bonus", c.inventoryBonus)
            .putBoolean("caramel_mode", c.caramelMode)
            .apply()
    }
}
