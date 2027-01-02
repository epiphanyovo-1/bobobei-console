package com.bobobei.capture

import android.app.Application
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import androidx.appcompat.app.AppCompatDelegate
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

enum class CaptureMode { SYSTEM, MIC }

/** 控制通道：本机直连蓝牙（默认，独立运行）或手机联机。 */
enum class ControlMode { LOCAL, REMOTE }

data class CaptureUiState(
    val starting: Boolean = false,
    val running: Boolean = false,
    val mode: CaptureMode? = null,
    val message: String? = null,
)

/** 主界面 / 采集服务 / 悬浮窗共用的统一控制快照，屏蔽「直连蓝牙」与「手机联机」差异。 */
data class ControlSnapshot(
    val mode: ControlMode = ControlMode.LOCAL,
    val linkLabel: String = "直连蓝牙",
    val linkConnected: Boolean = false,
    val deviceReady: Boolean = false,
    val levels: Levels = Levels(),
    val audioActive: Boolean = false,
    val audioMine: Boolean = false,
    val audioBy: String? = null,
    val warning: String? = null,
    val role: String? = null,
    val clients: Int = 0,
    val deviceName: String? = null,
    val deviceMode: String? = null,
    val statusText: String = "",
    val remoteConn: ConnState? = null,
    val bleConn: BleConnState? = null,
)

class BoboApp : Application() {
    internal val history by lazy { HistoryCapture(this) }
    lateinit var client: StudioClient
    lateinit var ble: BoboBleManager
    lateinit var captureConfig: CaptureConfigStore
    lateinit var gameConfig: GameConfigStore
    lateinit var snakeConfig: SnakeConfigStore
    lateinit var match3Config: Match3ConfigStore
    lateinit var flapConfig: FlapConfigStore
    lateinit var jumpConfig: JumpConfigStore
    lateinit var traditionalConfig: TraditionalConfigStore

    /** 采集服务写入，主界面与悬浮窗读取。 */
    val controlUiVisible = MutableStateFlow(false)
    val captureState = MutableStateFlow(CaptureUiState())

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences("app_state", Context.MODE_PRIVATE) }

    private val _controlMode = MutableStateFlow(ControlMode.LOCAL)
    val controlMode: StateFlow<ControlMode> = _controlMode.asStateFlow()

    lateinit var controlSnapshot: StateFlow<ControlSnapshot>
        private set

    val dayMode: Boolean
        get() = getSharedPreferences("appearance", MODE_PRIVATE).getBoolean("day", false)

    fun setDayMode(day: Boolean) {
        if (day == dayMode) return
        getSharedPreferences("appearance", MODE_PRIVATE).edit().putBoolean("day", day).apply()
        applyAppearance()
    }

    private fun applyAppearance() {
        AppCompatDelegate.setDefaultNightMode(
            if (dayMode) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES
        )
    }

    override fun onCreate() {
        super.onCreate()
        applyAppearance()
        captureConfig = CaptureConfigStore(this)
        gameConfig = GameConfigStore(this)
        snakeConfig = SnakeConfigStore(this)
        match3Config = Match3ConfigStore(this)
        flapConfig = FlapConfigStore(this)
        jumpConfig = JumpConfigStore(this)
        traditionalConfig = TraditionalConfigStore(this)
        client = StudioClient(this)
        ble = BoboBleManager(this)
        _controlMode.value = if (prefs.getString(KEY_MODE, "local") == "remote") ControlMode.REMOTE else ControlMode.LOCAL
        controlSnapshot = combine(_controlMode, client.state, ble.state) { mode, remote, local ->
            buildSnapshot(mode, remote, local)
        }.stateIn(
            appScope,
            SharingStarted.Eagerly,
            buildSnapshot(_controlMode.value, client.state.value, ble.state.value),
        )
        appScope.launch { controlSnapshot.collect { history.levels(it.levels) } }
        appScope.launch { captureState.collect { history.audio(it) } }
        appScope.launch { ble.state.collect { history.ble(it) } }
    }

    fun setControlMode(mode: ControlMode) {
        if (_controlMode.value == mode) return
        _controlMode.value = mode
        prefs.edit().putString(KEY_MODE, if (mode == ControlMode.REMOTE) "remote" else "local").apply()
    }

    private fun buildSnapshot(mode: ControlMode, s: StudioState, b: BleState): ControlSnapshot {
        return if (mode == ControlMode.LOCAL) {
            ControlSnapshot(
                mode = ControlMode.LOCAL,
                linkLabel = "直连蓝牙",
                linkConnected = b.conn == BleConnState.READY,
                deviceReady = b.conn == BleConnState.READY,
                levels = b.levels,
                audioActive = b.audioActive,
                audioMine = b.audioActive,
                audioBy = if (b.audioActive) "本机" else null,
                // 即使当前处于中继模式，也把直连蓝牙尚未解除的警告显示出来，避免切模式后把风险藏起来
                warning = b.warning ?: s.warning,
                role = null,
                clients = 0,
                deviceName = b.deviceName,
                deviceMode = "local",
                statusText = b.statusText,
                remoteConn = null,
                bleConn = b.conn,
            )
        } else {
            val connected = s.conn == ConnState.CONNECTED
            ControlSnapshot(
                mode = ControlMode.REMOTE,
                linkLabel = "手机联机",
                linkConnected = connected,
                deviceReady = connected && s.deviceConnected,
                levels = s.levels,
                audioActive = s.audioActive,
                audioMine = s.audioMine,
                audioBy = s.audioBy,
                warning = s.warning ?: b.warning,
                role = s.role,
                clients = s.clients,
                deviceName = s.deviceName,
                deviceMode = s.deviceMode,
                statusText = s.statusText,
                remoteConn = s.conn,
                bleConn = null,
            )
        }
    }

    companion object {
        private const val KEY_MODE = "control_mode"
    }
}
