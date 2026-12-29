package com.bobobei.capture

import android.content.Context

/**
 * 小游戏参数：
 *  - maxSuction / maxVibration / maxElectric：人工选定的三路最大强度（三路都可为 0 = 不启用）
 *  - penaltyPercent：漏掉时惩罚模式强度，相对三路最大强度的百分比；默认 100% 即最高强度
 *  - penaltySeconds：惩罚模式持续时间（秒），默认 30 秒；期间不可重新开始并显示剩余时间
 * 电流通道在游戏输出中仍走短脉冲保护（≤75ms/次），所以 maxElectric 限制在 0..15。
 */
data class GameConfig(
    val maxSuction: Int = 40,
    val maxVibration: Int = 40,
    val maxElectric: Int = 0,
    val penaltyPercent: Int = 100,
    val penaltySeconds: Int = 30,
)

class GameConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("game_config", Context.MODE_PRIVATE)

    @Volatile
    var config: GameConfig = read()
        private set

    private fun read(): GameConfig = GameConfig(
        maxSuction = prefs.getInt("max_suction", 40),
        maxVibration = prefs.getInt("max_vibration", 40),
        maxElectric = prefs.getInt("max_electric", 0),
        penaltyPercent = prefs.getInt("penalty_percent", 100),
        penaltySeconds = prefs.getInt("penalty_seconds", 30),
    )

    @Synchronized
    fun update(newConfig: GameConfig) {
        val c = newConfig.copy(
            maxSuction = newConfig.maxSuction.coerceIn(0, 100),
            maxVibration = newConfig.maxVibration.coerceIn(0, 100),
            maxElectric = newConfig.maxElectric.coerceIn(0, 15),
            penaltyPercent = newConfig.penaltyPercent.coerceIn(0, 100),
            penaltySeconds = newConfig.penaltySeconds.coerceIn(5, 120),
        )
        config = c
        prefs.edit()
            .putInt("max_suction", c.maxSuction)
            .putInt("max_vibration", c.maxVibration)
            .putInt("max_electric", c.maxElectric)
            .putInt("penalty_percent", c.penaltyPercent)
            .putInt("penalty_seconds", c.penaltySeconds)
            .apply()
    }
}
