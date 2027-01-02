package com.bobobei.capture

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.io.ByteArrayOutputStream

enum class BleConnState { DISCONNECTED, CONNECTING, READY }

data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int?,
    val likely: Boolean,
)

data class BleState(
    val supported: Boolean = true,
    val adapterEnabled: Boolean = false,
    val scanning: Boolean = false,
    val recovering: Boolean = false,
    val devices: List<BleDeviceInfo> = emptyList(),
    val conn: BleConnState = BleConnState.DISCONNECTED,
    val statusText: String = "未连接",
    val deviceName: String? = null,
    val address: String? = null,
    val warning: String? = null,
    val levels: Levels = Levels(),
    val audioActive: Boolean = false,
    /** 玩具上报的当前电量百分比（0..100）；未收到有效状态通知时为 null。 */
    val batteryPercent: Int? = null,
    val batteryReading: Long = 0,
)

/**
 * 本机直连啵啵贝 Pro 的 BLE 中央设备实现（Android 10+）：
 *  - 扫描广播名/服务匹配的 SOSEXY；连接后必须发现 ee01 服务并拿到 ee03 写入特征；
 *  - 串行化 GATT 写入（Android 一次只能有一个未完成操作），自动合并只为最新目标值；
 *  - 连接后先强制写三路 0，三路归零成功后才进入 READY；
 *  - 10 秒同值保活；声控租约 1.6 秒看门狗（无帧自动归零）；连续写失败主动断链并告警；
 *  - 手动断开前先尝试三路归零，成功后再断开；归零失败给出「设备可能仍在运行」警告。
 *
 * 所有内部状态只在专用 HandlerThread 上访问；公开方法 post 到该线程。
 */
class BoboBleManager(context: Context) {

    companion object {
        private const val TAG = "BoboBle"
        const val SERVICE_UUID_STR = "0000ee01-0000-1000-8000-00805f9b34fb"
        const val WRITE_UUID_STR = "0000ee03-0000-1000-8000-00805f9b34fb"
        private val SERVICE_UUID: UUID = UUID.fromString(SERVICE_UUID_STR)
        private val WRITE_UUID: UUID = UUID.fromString(WRITE_UUID_STR)
        const val NOTIFY_UUID_STR = "0000ee02-0000-1000-8000-00805f9b34fb"
        private val NOTIFY_UUID: UUID = UUID.fromString(NOTIFY_UUID_STR)
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val ATTR_BATTERY = 0x0005

        private val MOTOR_MODES = arrayOf(0x07 to 0x08, 0x01 to 0x02, 0x03 to 0x04) // 吮吸 / 震动 / 电流
        private const val AUDIO_MAX_SUCTION = 100
        private const val AUDIO_MAX_VIBRATION = 100
        private const val AUDIO_MAX_ELECTRIC = 15
        private const val LEASE_TTL_MS = 1600L
        private const val KEEPALIVE_MS = 10_000L
        private const val WATCHDOG_MS = 200L
        // GATT 回调在部分机型/固件上可能因连接间隔抖动晚到；超时太短会误判为写失败并触发断链。
        private const val WRITE_TIMEOUT_MS = 1200L
        // 两次发起 GATT 写入之间的最小间隔：避免无响应写回调过快时连续 3 路背靠背灌满设备/协议栈。
        private const val MIN_WRITE_INTERVAL_MS = 40L
        private const val BUSY_RETRY_LIMIT = 24
        // 运行期偶发拒绝/超时重试容忍度（连续成功一次即清零）；初始归零/断开归零仍用更严格的 3 次。
        private const val RUNTIME_FAIL_LIMIT = 5
        private const val AUTO_RECONNECT_MAX = 5
        private const val GAME_ELECTRIC_PULSE_MS = 75L
        private const val GAME_ELECTRIC_OFF_MS = 175L
        private const val GAME_MAX_DURATION_MS = 120_000L

        fun requiredBlePermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }

        fun hasBlePermissions(context: Context): Boolean =
            requiredBlePermissions().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }

        fun hasScanPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            }

        fun hasConnectPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        fun buildFrame(motor: Int, level: Int): ByteArray {
            val (m1, m2) = MOTOR_MODES[motor]
            val lvl = level.coerceIn(0, 100)
            return byteArrayOf(
                0x01, 0x01, 0x00, 0x02, 0x00, m1.toByte(), 0x11, lvl.toByte(), 0x00, m2.toByte(), 0x11, 0x01,
            )
        }
    }

    private val appContext = context.applicationContext
    private fun trace(event:String)=LinkEvents.add(appContext,"蓝牙 · $event")
    private val btManager = appContext.getSystemService(BluetoothManager::class.java)
    private val handlerThread = HandlerThread("bobo-ble").apply { start() }
    private val handler = Handler(handlerThread.looper)

    private val _state = MutableStateFlow(
        BleState(
            supported = btManager?.adapter != null,
            adapterEnabled = btManager?.adapter?.isEnabled == true,
        )
    )
    val state: StateFlow<BleState> = _state.asStateFlow()

    // ------------------------------------------------------------------ 扫描
    private var scanning = false
    private val devicesByAddress = LinkedHashMap<String, BleDeviceInfo>()
    private var devicesUpdateScheduled = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { handleScanResultLocked(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            handler.post { results.forEach { handleScanResultLocked(it) } }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                updateState { it.copy(scanning = false, statusText = "蓝牙扫描失败（错误码 $errorCode）") }
            }
        }
    }

    private val scanTimeoutRunnable = Runnable { stopScanLocked(finished = true) }

    private val devicesUpdateRunnable = Runnable {
        devicesUpdateScheduled = false
        flushDevicesLocked()
    }

    // ------------------------------------------------------------------ 连接 / GATT
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var notifySubscribeInFlight = false
    private var notifyReady = false
    private val notifyBuffer = ByteArrayOutputStream()
    private var notifyTag = -1
    private var gattReadyForWrites = false
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var pendingDeviceName = "蓝牙设备"

    private var pendingInit = false
    private var pendingDisconnect = false
    private var manualDisconnectRequested = false
    // 自动重连（仅针对曾进入 READY 的链路；手动断开/切换设备/蓝牙关闭不重连）
    private var lastConnectedAddress: String? = null
    private var lastConnectedName: String = ""
    private var reconnectTargetAddress: String? = null
    private var reconnectTargetName: String = ""
    private var reconnectInProgress = false
    private var autoReconnectAttempts = 0
    private var audioActive = false
    private var leaseDeadline = 0L
    private var manualActive = false
    private var manualElectricRepeating = false
    private var manualElectricLevel = 0
    private var manualDeadline = 0L

    // 引擎状态（只在 handler 线程访问）
    private val desired = IntArray(3)
    private val applied = IntArray(3) { -1 }
    private val dirty = BooleanArray(3)
    private var inFlight = -1
    private var inFlightLevel = 0
    private var inFlightFrame: ByteArray? = null
    private var inFlightType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var inFlightTriedFallback = false
    private var nextMotor = 0
    private var failCount = 0
    private var busyRetries = 0

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post { handleConnectionStateLocked(g, status, newState) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { handleServicesDiscoveredLocked(g, status) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post { handleCharacteristicWriteLocked(g, characteristic, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post { handleDescriptorWriteLocked(g, descriptor, status) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { if(g===gatt) handleNotificationLocked(characteristic, value) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value?.clone() ?: return
            handler.post { if(g===gatt) handleNotificationLocked(characteristic, value) }
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (_state.value.conn == BleConnState.CONNECTING && !pendingInit) {
            connectFailedLocked("连接超时", retryable = true)
        }
    }

    private val initTimeoutRunnable = Runnable {
        if (_state.value.conn == BleConnState.CONNECTING) {
            connectFailedLocked("连接后初始化或归零超时", retryable = true)
        }
    }

    private val disconnectTimeoutRunnable = Runnable {
        if (pendingDisconnect && _state.value.conn == BleConnState.READY) {
            pendingDisconnect = false
            failDisconnectedLocked("断开前归零超时，设备可能仍在运行，请立即用机身按键关机检查。")
        }
    }

    private val writeTimeoutRunnable = Runnable {
        if (inFlight >= 0) {
            handleWriteFailureLocked(inFlight, "写入超时")
        }
    }

    private val notifyTimeoutRunnable = Runnable {
        if (notifySubscribeInFlight) {
            Log.w(TAG, "battery notify subscription timed out; continuing without battery status")
            notifySubscribeInFlight = false
            notifyReady = false
            pumpLocked()
        }
    }

    private val keepaliveRunnable = object : Runnable {
        override fun run() {
            if (_state.value.conn != BleConnState.READY || !gattReadyForWrites) return
            if (!pendingDisconnect && !pendingInit) {
                for (m in 0..2) dirty[m] = true // 同值重发，防止设备约 60s 闲置断链
                pumpLocked()
            }
            handler.postDelayed(this, KEEPALIVE_MS)
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (_state.value.conn == BleConnState.READY) {
                if (audioActive && SystemClock.elapsedRealtime() > leaseDeadline) {
                    Log.w(TAG, "audio lease expired without frames; zeroing")
                    stopAudioLocked()
                }
                handler.postDelayed(this, WATCHDOG_MS)
            }
        }
    }

    private val manualReleaseRunnable: Runnable = Runnable {
        if (manualActive) finishManualPulseLocked()
    }

    private val manualElectricOffRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!manualActive) return
            if (desired[2] != 0) {
                desired[2] = 0
                dirty[2] = true
                updateState { it.copy(levels = Levels(desired[0], desired[1], 0)) }
                pumpLocked()
            }
            if (manualElectricRepeating && manualElectricLevel > 0 &&
                SystemClock.elapsedRealtime() + GAME_ELECTRIC_PULSE_MS < manualDeadline
            ) {
                handler.postDelayed(manualElectricOnRunnable, GAME_ELECTRIC_OFF_MS)
            }
        }
    }

    private val manualElectricOnRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!manualActive || manualElectricLevel <= 0) return
            if (SystemClock.elapsedRealtime() + GAME_ELECTRIC_PULSE_MS >= manualDeadline) return
            desired[2] = manualElectricLevel
            dirty[2] = true
            updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
            pumpLocked()
            handler.postDelayed(manualElectricOffRunnable, GAME_ELECTRIC_PULSE_MS)
        }
    }

    private var pumpScheduled = false
    private var retryAfter=0L
    private var lastWriteStartMs = 0L
    private val pumpRunnable = Runnable {
        pumpScheduled = false
        pumpLocked()
    }
    private val autoReconnectRunnable = Runnable {
        if (_state.value.conn != BleConnState.DISCONNECTED || manualDisconnectRequested) return@Runnable
        val addr = reconnectTargetAddress ?: return@Runnable
        val adapter = adapterOrNull()
        if (adapter == null || !adapter.isEnabled || !hasConnectPermission(appContext)) {
            cancelAutoReconnectLocked()
            updateState { it.copy(recovering=false) }
            return@Runnable
        }
        reconnectInProgress = true
        Log.i(TAG, "auto reconnect attempt $autoReconnectAttempts/$AUTO_RECONNECT_MAX -> $addr")
        openConnectionLocked(addr, reconnectTargetName.ifEmpty { lastConnectedName.ifEmpty { "蓝牙设备" } }, fromAuto = true)
    }

    init {
        handler.post { refreshAdapterLocked() }
    }

    // ================================================================ 公开 API
    fun refreshAdapter() = handler.post { refreshAdapterLocked() }

    fun startScan() = handler.post { startScanLocked() }

    fun stopScan() = handler.post { stopScanLocked(finished = true) }

    fun connect(address: String) = handler.post { connectLocked(address) }

    fun disconnect() = handler.post { disconnectLocked() }

    fun startAudio() = handler.post { startAudioLocked() }

    fun stopAudio() = handler.post { stopAudioLocked() }

    fun stopAll() = handler.post { stopAudioLocked() }

    /**
     * 小游戏短触发：吮吸/震动持续 durationMs，电流只保持 75ms 短脉冲（不会持续通电）。
     * 仅在 READY 且音频声控未运行时生效；到时会自动三路归零。
     */
    fun gamePulse(suction: Int, vibration: Int, electric: Int, durationMs: Long) {
        val s = suction.coerceIn(0, AUDIO_MAX_SUCTION)
        val v = vibration.coerceIn(0, AUDIO_MAX_VIBRATION)
        val e = electric.coerceIn(0, AUDIO_MAX_ELECTRIC)
        handler.post { gamePulseLocked(s, v, e, durationMs) }
    }

    /**
     * 惩罚模式长触发：吮吸/震动按 durationMs 持续；电流以 75ms 通 / 175ms 断循环，
     * 既在整段惩罚期间保持强度，又不违反电流短脉冲保护。到时自动三路归零。
     */
    fun gamePenalty(suction: Int, vibration: Int, electric: Int, durationMs: Long) {
        val s = suction.coerceIn(0, AUDIO_MAX_SUCTION)
        val v = vibration.coerceIn(0, AUDIO_MAX_VIBRATION)
        val e = electric.coerceIn(0, AUDIO_MAX_ELECTRIC)
        handler.post { gamePenaltyLocked(s, v, e, durationMs) }
    }

    /**
     * 打地鼠「持续强度」：命中后保持吮吸/震动在当前强度，直到下一次命中更新强度、
     * 或失败进入惩罚 / 停止游戏 / 离开页面。电流仍按 75ms 通 / 175ms 断循环脉冲。
     */
    fun gameHold(suction: Int, vibration: Int, electric: Int) {
        val s = suction.coerceIn(0, AUDIO_MAX_SUCTION)
        val v = vibration.coerceIn(0, AUDIO_MAX_VIBRATION)
        val e = electric.coerceIn(0, AUDIO_MAX_ELECTRIC)
        handler.post { gameHoldLocked(s, v, e) }
    }

    /**
     * 贪吃蛇《体温》输出通道：由 JS 按规则书逐帧计算波形（含爆表期间的 0.25s 微电流窗口），
     * 原生只负责保持/下发最近一次三路值；紧急停止、离开页面、断链、退后台由原生 stopGame() 归零。
     * 规则书允许电流在 0..100 独立标定，因此本入口不对电流做 15 封顶；仅吸收异常值。
     */
    fun snakeBegin() = handler.post {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY || audioActive) return@post
        cancelManualTimersLocked()
        manualActive = true
        manualDeadline = Long.MAX_VALUE
        for (m in 0..2) {
            desired[m] = 0
            dirty[m] = true
        }
        updateState { it.copy(levels = Levels()) }
        pumpLocked()
    }

    // 在 BLE 线程安排关断，主界面卡顿时也不延长当前脉冲。
    fun presetOutput(levels: TraditionalLevels, pulseEndMs: Long) = handler.post {
        val remaining = pulseEndMs - SystemClock.elapsedRealtime()
        val e = if (remaining > 0) levels.electric else 0
        snakeOutputLocked(levels.suction, levels.vibration, e)
        if (e > 0 && manualActive) handler.postDelayed(manualElectricOffRunnable, remaining)
    }

    fun snakeOutput(suction: Int, vibration: Int, electric: Int) {
        val s = suction.coerceIn(0, 100)
        val v = vibration.coerceIn(0, 100)
        val e = electric.coerceIn(0, 100)
        handler.post { snakeOutputLocked(s, v, e) }
    }

    /** 结束游戏输出并归零（与 stopAll 相同）。 */
    fun stopGame() = handler.post { stopAudioLocked() }

    fun sendAudioFrame(suction: Int, vibration: Int, electric: Int) {
        val s = suction.coerceIn(0, AUDIO_MAX_SUCTION)
        val v = vibration.coerceIn(0, AUDIO_MAX_VIBRATION)
        val e = electric.coerceIn(0, AUDIO_MAX_ELECTRIC)
        handler.post { sendAudioFrameLocked(s, v, e) }
    }

    // ================================================================ 工具
    private fun updateState(transform: (BleState) -> BleState) {
        _state.update(transform)
    }

    private fun adapterOrNull(): BluetoothAdapter? = btManager?.adapter

    private fun refreshAdapterLocked() {
        val adapter = adapterOrNull()
        val enabled = adapter?.isEnabled == true
        updateState { it.copy(supported = adapter != null, adapterEnabled = enabled) }
        if (!enabled && _state.value.recovering) {
            cancelAutoReconnectLocked()
            updateState { it.copy(recovering=false) }
        }
        if (!enabled && _state.value.conn != BleConnState.DISCONNECTED) {
            val wasReady = _state.value.conn == BleConnState.READY
            loseLinkLocked(
                statusText = "蓝牙已关闭",
                warning = if (wasReady) {
                    "蓝牙已关闭。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。"
                } else null,
            )
        }
    }

    private fun isToyName(name: String): Boolean {
        val upper = name.uppercase()
        return upper.startsWith("SOSEXY") || upper.startsWith("FUNF") || name.contains("啵啵贝")
    }

    // ================================================================ 扫描实现
    private fun startScanLocked() {
        if (scanning) return
        val adapter = adapterOrNull()
        if (adapter == null) {
            updateState { it.copy(supported = false, statusText = "这台设备不支持蓝牙") }
            return
        }
        if (!adapter.isEnabled) {
            updateState { it.copy(adapterEnabled = false, statusText = "请先打开系统蓝牙") }
            return
        }
        if (!hasScanPermission(appContext)) {
            updateState { it.copy(statusText = "缺少蓝牙扫描权限") }
            return
        }
        val scanner = try { adapter.bluetoothLeScanner } catch (e: SecurityException) { null }
        if (scanner == null) {
            updateState { it.copy(statusText = "无法获取蓝牙扫描器") }
            return
        }
        devicesByAddress.clear()
        handler.removeCallbacks(devicesUpdateRunnable)
        devicesUpdateScheduled = false
        scanning = true
        updateState { it.copy(scanning = true, devices = emptyList(), statusText = "正在扫描附近蓝牙设备（约 8 秒）…") }
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            scanner.startScan(null, settings, scanCallback)
        } catch (e: Exception) {
            Log.w(TAG, "startScan failed", e)
            scanning = false
            updateState { it.copy(scanning = false, statusText = "启动蓝牙扫描失败：${e.message}") }
            return
        }
        handler.removeCallbacks(scanTimeoutRunnable)
        handler.postDelayed(scanTimeoutRunnable, 8000)
    }

    private fun handleScanResultLocked(result: ScanResult) {
        if (!scanning) return
        val device = result.device
        val recordName = result.scanRecord?.deviceName?.trim().orEmpty()
        val deviceName = try { device.name?.trim().orEmpty() } catch (e: SecurityException) { "" }
        val name = recordName.ifEmpty { deviceName }
        val serviceMatch = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
        val toyName = isToyName(name)
        val likely = toyName || serviceMatch
        // 不再只保留 SOSEXY：列出所有扫到的 BLE 设备，由用户自己认准并选择要连接的那一台。
        // POS/手环/电视等都会出现；服务/名称命中啵啵贝特征的只加一个「疑似啵啵贝」提示，不隐藏其他设备。
        val displayName = when {
            name.isNotEmpty() && serviceMatch && !toyName -> "$name（服务匹配）"
            name.isNotEmpty() -> name
            serviceMatch -> "未命名设备（服务匹配）"
            else -> "未命名设备"
        }
        val previous = devicesByAddress[device.address]
        // 同地址的后续广播可能暂时缺少名称/服务信息：保留已经识别出的更强线索
        val mergedLikely = likely || previous?.likely == true
        val mergedName = if (
            (displayName == "未命名设备" || displayName == "未命名设备（服务匹配）") &&
            previous != null && !previous.name.startsWith("未命名设备")
        ) previous.name else displayName
        devicesByAddress[device.address] = BleDeviceInfo(mergedName, device.address, result.rssi, mergedLikely)
        if (!devicesUpdateScheduled) {
            devicesUpdateScheduled = true
            handler.postDelayed(devicesUpdateRunnable, 250)
        }
    }

    private fun flushDevicesLocked() {
        val list = devicesByAddress.values
            .sortedWith(compareByDescending<BleDeviceInfo> { it.likely }.thenByDescending { it.rssi ?: -999 })
            .take(50)
        updateState { it.copy(devices = list) }
    }

    private fun stopScanLocked(finished: Boolean) {
        handler.removeCallbacks(scanTimeoutRunnable)
        val wasScanning = scanning
        if (wasScanning) {
            scanning = false
            val scanner = try { adapterOrNull()?.bluetoothLeScanner } catch (e: SecurityException) { null }
            try { scanner?.stopScan(scanCallback) } catch (_: Exception) { }
        }
        if (devicesUpdateScheduled) {
            handler.removeCallbacks(devicesUpdateRunnable)
            devicesUpdateScheduled = false
            flushDevicesLocked()
        }
        if (finished) {
            val count = devicesByAddress.size
            val text = if (count == 0) {
                "未发现蓝牙设备。请确认系统蓝牙、附近设备/定位权限已开启，靠近啵啵贝后重试"
            } else {
                "扫描完成，发现 $count 个蓝牙设备；请从列表中自己选择你的啵啵贝"
            }
            updateState { it.copy(scanning = false, statusText = text) }
        } else if (wasScanning) {
            updateState { it.copy(scanning = false) }
        }
    }

    // ================================================================ 连接实现
    private fun autoReconnectDelayMs(attempt: Int): Long = when (attempt) {
        1 -> 800L
        2 -> 1_500L
        3 -> 2_500L
        4 -> 4_000L
        else -> 6_000L
    }

    private fun cancelAutoReconnectLocked() {
        handler.removeCallbacks(autoReconnectRunnable)
        reconnectInProgress = false
        autoReconnectAttempts = 0
        reconnectTargetAddress = null
        reconnectTargetName = ""
    }

    /** 链路意外断/写失败后安排指数退避自动重连；手动断开或蓝牙关闭不会走到这里。 */
    private fun scheduleAutoReconnectLocked() {
        if (manualDisconnectRequested || _state.value.conn != BleConnState.DISCONNECTED) return
        reconnectInProgress = false
        val adapter = adapterOrNull()
        if (adapter == null || !adapter.isEnabled) return
        if (!hasConnectPermission(appContext)) return
        val addr = (reconnectTargetAddress ?: lastConnectedAddress ?: return).takeIf { it.isNotBlank() } ?: return
        reconnectTargetAddress = addr
        if (reconnectTargetName.isBlank()) {
            reconnectTargetName = lastConnectedName.ifEmpty { pendingDeviceName.ifEmpty { "蓝牙设备" } }
        }
        if (autoReconnectAttempts >= AUTO_RECONNECT_MAX) {
            updateState { it.copy(recovering=false,statusText = "重连已尝试 $AUTO_RECONNECT_MAX 次，请检查设备并重新扫描，蓝牙地址可能已变化") }
            trace("重连次数用尽，请重新扫描并核对设备")
            Log.w(TAG, "auto reconnect gave up after $AUTO_RECONNECT_MAX attempts")
            return
        }
        autoReconnectAttempts += 1
        val delay = autoReconnectDelayMs(autoReconnectAttempts)
        handler.removeCallbacks(autoReconnectRunnable)
        handler.postDelayed(autoReconnectRunnable, delay)
        updateState {
            it.copy(recovering=true,statusText = "连接中断，${delay}ms 后自动重连并归零（${autoReconnectAttempts}/$AUTO_RECONNECT_MAX）…")
        }
        trace("重连 $autoReconnectAttempts/$AUTO_RECONNECT_MAX · 等待 ${delay}ms")
        Log.i(TAG, "auto reconnect scheduled attempt=$autoReconnectAttempts delay=$delay target=$addr")
    }

    /** 用户主动选择设备连接：清除之前的自动重连任务并走普通连接流程。 */
    private fun connectLocked(address: String) {
        if (!hasConnectPermission(appContext)) {
            updateState { it.copy(statusText = "缺少附近设备/蓝牙连接权限") }
            return
        }
        val adapter = adapterOrNull()
        if (adapter == null) {
            updateState { it.copy(supported = false, statusText = "这台设备不支持蓝牙") }
            return
        }
        if (!adapter.isEnabled) {
            updateState { it.copy(adapterEnabled = false, statusText = "请先打开系统蓝牙") }
            return
        }
        if (_state.value.conn != BleConnState.DISCONNECTED) return
        val name = devicesByAddress[address]?.name?.takeIf { it.isNotBlank() } ?: "蓝牙设备"
        cancelAutoReconnectLocked()
        manualDisconnectRequested = false
        reconnectTargetAddress = address
        reconnectTargetName = name
        openConnectionLocked(address, name, fromAuto = false)
        if(_state.value.conn==BleConnState.CONNECTING || _state.value.recovering) {
            try {
                appContext.startForegroundService(android.content.Intent(appContext,BleLinkService::class.java))
            } catch(e:Exception) { trace("无法启动后台维护 · "+e.javaClass.simpleName) }
        }
    }

    private fun openConnectionLocked(address: String, name: String, fromAuto: Boolean) {
        if (!hasConnectPermission(appContext)) {
            if (fromAuto) { cancelAutoReconnectLocked(); updateState { it.copy(recovering=false) } }
            updateState { it.copy(statusText = "缺少附近设备/蓝牙连接权限") }
            return
        }
        val adapter = adapterOrNull()
        if (adapter == null) {
            if (fromAuto) { cancelAutoReconnectLocked(); updateState { it.copy(recovering=false) } }
            updateState { it.copy(supported = false, statusText = "这台设备不支持蓝牙") }
            return
        }
        if (!adapter.isEnabled) {
            if (fromAuto) { cancelAutoReconnectLocked(); updateState { it.copy(recovering=false) } }
            updateState { it.copy(adapterEnabled = false, statusText = "请先打开系统蓝牙") }
            return
        }
        if (_state.value.conn != BleConnState.DISCONNECTED) return
        stopScanLocked(finished = false)
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            connectFailedLocked("蓝牙设备地址无效", retryable = false)
            return
        }
        pendingDeviceName = name
        if (!fromAuto) manualDisconnectRequested = false
        pendingInit = false
        pendingDisconnect = false
        clearEngineLocked()
        closeGattLocked()
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(initTimeoutRunnable)
        handler.removeCallbacks(disconnectTimeoutRunnable)
        updateState {
            it.copy(
                conn = BleConnState.CONNECTING, recovering=fromAuto,
                statusText = if (fromAuto) {
                    "正在自动重连 $name…（${autoReconnectAttempts}/$AUTO_RECONNECT_MAX）"
                } else {
                    "正在连接 $name…"
                },
                deviceName = name,
                address = address,
                // 不在这里清空 warning：只有真正连上并完成三路归零后才解除上一次的断链警告
                levels = Levels(),
                audioActive = false,
                batteryPercent = null,
            )
        }
        val newGatt = try {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            Log.w(TAG, "connectGatt failed", e)
            null
        }
        if (newGatt == null) {
            connectFailedLocked("无法发起蓝牙连接", retryable = true)
            return
        }
        gatt = newGatt
        handler.postDelayed(connectTimeoutRunnable, 12_000L)
        Log.i(TAG, "Connecting to $name ($address)" + if (fromAuto) " (auto #$autoReconnectAttempts)" else "")
    }

    private fun handleConnectionStateLocked(g: BluetoothGatt, status: Int, newState: Int) {
        if (g !== gatt) return
        if(newState==BluetoothProfile.STATE_DISCONNECTED) trace("GATT 断开 · 状态 $status · "+_state.value.conn)
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            if(_state.value.conn!=BleConnState.CONNECTING) return
            handler.removeCallbacks(connectTimeoutRunnable)
            updateState { it.copy(statusText = "已连接，正在发现服务…") }
            handler.removeCallbacks(initTimeoutRunnable)
            handler.postDelayed(initTimeoutRunnable, 8_000L)
            try {
                if (!g.discoverServices()) {
                    connectFailedLocked("无法启动 GATT 服务发现", retryable = true)
                }
            } catch (e: SecurityException) {
                connectFailedLocked("缺少蓝牙连接权限")
            } catch (e: Exception) {
                connectFailedLocked("服务发现失败：${e.message}", retryable = true)
            }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            handler.removeCallbacks(connectTimeoutRunnable)
            handler.removeCallbacks(initTimeoutRunnable)
            when (_state.value.conn) {
                BleConnState.READY -> loseLinkLocked(
                    statusText = "蓝牙链路断开",
                    warning = "蓝牙链路意外断开。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。",
                )
                BleConnState.CONNECTING -> connectFailedLocked(
                    if (manualDisconnectRequested) "已取消连接" else "连接未建立（GATT $status），请检查设备与距离",
                    retryable = !manualDisconnectRequested,
                )
                BleConnState.DISCONNECTED -> closeGattLocked()
            }
        } else if (newState == BluetoothProfile.STATE_CONNECTED && status != BluetoothGatt.GATT_SUCCESS) {
            connectFailedLocked("蓝牙连接失败（GATT 状态 $status）", retryable = true)
        }
    }

    private fun handleServicesDiscoveredLocked(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        if (_state.value.conn != BleConnState.CONNECTING) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            connectFailedLocked("GATT 服务发现失败（状态 $status）",retryable=true)
            return
        }
        val service = try { g.getService(SERVICE_UUID) } catch (e: SecurityException) { null }
        if (service == null) {
            connectFailedLocked("该设备没有 SOSEXY 控制服务（ee01），请选择正确的啵啵贝设备")
            return
        }
        val ch = try { service.getCharacteristic(WRITE_UUID) } catch (e: SecurityException) { null }
        if (ch == null) {
            connectFailedLocked("该设备没有写入特征（ee03），可能不是啵啵贝")
            return
        }
        val props = ch.properties
        val canWrite = (props and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
        if (!canWrite) {
            connectFailedLocked("该设备的写入特征不支持写入，可能不是啵啵贝")
            return
        }
        writeChar = ch
        notifyChar = try { service.getCharacteristic(NOTIFY_UUID) } catch (e: SecurityException) { null }
        notifySubscribeInFlight = false
        notifyReady = false
        notifyBuffer.reset()
        notifyTag = -1
        // 优先无响应写：Android 上带响应写会等待设备 ACK/回调，遇到固件回复慢或高频控制时
        // 更容易出现 GATT 栈忙/超时；特征声明支持 WRITE_NO_RESPONSE 时先用它（失败仍自动回退带响应写）。
        writeType = if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        gattReadyForWrites = true
        clearEngineLocked()
        pendingInit = true
        for (m in 0..2) {
            desired[m] = 0
            applied[m] = -1
            dirty[m] = true
        }
        updateState { it.copy(statusText = "正在初始化并归零…") }
        handler.removeCallbacks(initTimeoutRunnable)
        handler.postDelayed(initTimeoutRunnable, 8_000L)
        Log.i(TAG, "Services discovered, writeType=$writeType; zeroing all motors")
        try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) { }
        pumpLocked()
    }

    // ================================================================ 状态通知（电量）
    private fun clearNotifyStateLocked() {
        handler.removeCallbacks(notifyTimeoutRunnable)
        notifySubscribeInFlight = false
        notifyReady = false
        notifyBuffer.reset()
        notifyTag = -1
    }

    /** 在控制写入空闲时订阅 ee02 状态通知（写 CCCD 期间 pumpLocked 会等待）。 */
    @Suppress("DEPRECATION")
    private fun beginNotifySubscribeLocked() {
        val g = gatt ?: return
        val ch = notifyChar ?: return
        val props = ch.properties
        if ((props and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) == 0) {
            Log.w(TAG, "ee02 has no notify/indicate property; battery status unavailable")
            notifyChar = null
            return
        }
        val localOk = try { g.setCharacteristicNotification(ch, true) } catch (e: Exception) {
            Log.w(TAG, "setCharacteristicNotification failed", e)
            false
        }
        val cccd = try { ch.getDescriptor(CCCD_UUID) } catch (e: Exception) { null }
        if (!localOk || cccd == null) {
            Log.w(TAG, "ee02 CCCD unavailable; continuing without battery status")
            notifyChar = null
            pumpLocked()
            return
        }
        val payload = if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            byteArrayOf(0x01, 0x00)
        } else {
            byteArrayOf(0x02, 0x00)
        }
        notifySubscribeInFlight = true
        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, payload) == BluetoothStatusCodes.SUCCESS
            } else {
                cccd.value = payload
                g.writeDescriptor(cccd)
            }
        } catch (e: Exception) {
            Log.w(TAG, "write CCCD failed", e)
            false
        }
        if (!ok) {
            notifySubscribeInFlight = false
            notifyChar = null
            Log.w(TAG, "start CCCD write failed; continuing without battery status")
            pumpLocked()
            return
        }
        handler.removeCallbacks(notifyTimeoutRunnable)
        handler.postDelayed(notifyTimeoutRunnable, 2_500L)
        Log.i(TAG, "subscribing ee02 status notifications (CCCD=${payload.joinToString(" ") { "%02X".format(it) }})")
    }

    private fun handleDescriptorWriteLocked(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (g !== gatt) return
        if (descriptor.uuid != CCCD_UUID || !notifySubscribeInFlight) return
        handler.removeCallbacks(notifyTimeoutRunnable)
        notifySubscribeInFlight = false
        notifyReady = status == BluetoothGatt.GATT_SUCCESS
        if (notifyReady) {
            Log.i(TAG, "ee02 status notifications subscribed; waiting for battery/status reports")
        } else {
            Log.w(TAG, "ee02 notify subscribe failed (status=$status); continuing without battery status")
        }
        pumpLocked()
    }

    /** ee02 通知分片：tag、seq(从1)、最多18字节数据；短于20字节视为消息结束。 */
    private fun handleNotificationLocked(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic.uuid != NOTIFY_UUID) return
        if (value.size < 2) return
        val tag = value[0].toInt() and 0xFF
        val seq = value[1].toInt() and 0xFF
        if (seq == 1) {
            notifyBuffer.reset()
            notifyTag = tag
        } else if (tag != notifyTag || notifyBuffer.size() == 0) {
            Log.w(TAG, "ignore status fragment tag=$tag seq=$seq without start")
            return
        }
        val dataLen = value.size - 2
        if (dataLen > 0) notifyBuffer.write(value, 2, dataLen)
        if (value.size < 20) {
            val message = notifyBuffer.toByteArray()
            notifyBuffer.reset()
            notifyTag = -1
            parseStatusMessageLocked(message)
        }
    }

    /**
     * 内部消息：00 + 属性数量 + 若干(属性号2字节大端 + 标记1字节 + 值)。
     * 属性 0x0005 = 电量百分比（1 字节）。只依赖已知长度的属性，遇到未知属性停止解析。
     */
    private fun parseStatusMessageLocked(message: ByteArray) {
        if (message.isEmpty()) return
        var i = if ((message[0].toInt() and 0xFF) == 0x00) 1 else 0
        if (i >= message.size) return
        val count = message[i].toInt() and 0xFF
        i += 1
        var parsed = 0
        while (parsed < count) {
            if (i + 3 > message.size) break
            val attr = ((message[i].toInt() and 0xFF) shl 8) or (message[i + 1].toInt() and 0xFF)
            // message[i+2] 是标记（单字节值通常为 0x11）
            i += 3
            val valueLen = when (attr) {
                0x000A -> 2
                0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0009, 0x000B, 0x000D -> 1
                else -> {
                    Log.w(TAG, "unknown status attr=0x%04X; stop parsing this frame".format(attr))
                    break
                }
            }
            if (i + valueLen > message.size) break
            if (attr == ATTR_BATTERY) {
                val pct = message[i].toInt() and 0xFF
                if (pct in 0..100) {
                    val changed = _state.value.batteryPercent != pct
                    updateState { it.copy(batteryPercent = pct, batteryReading = it.batteryReading + 1) }
                    if (changed) {
                        Log.i(TAG, "toy battery: $pct%")
                    }
                }
            }
            i += valueLen
            parsed += 1
        }
    }

    private fun connectFailedLocked(reason: String, retryable: Boolean = false) {
        Log.w(TAG, "connect failed: $reason")
        trace(reason.substringBefore("：").take(50))
        val canRetry = retryable && !manualDisconnectRequested && reconnectTargetAddress!=null
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(initTimeoutRunnable)
        handler.removeCallbacks(writeTimeoutRunnable)
        handler.removeCallbacks(disconnectTimeoutRunnable)
        stopTimersLocked()
        pendingInit = false
        pendingDisconnect = false
        audioActive = false
        leaseDeadline = 0L
        closeGattLocked()
        clearEngineLocked()
        updateState {
            it.copy(
                conn = BleConnState.DISCONNECTED, recovering=false,
                statusText = reason,
                // 连接失败时保留上一次尚未解除的断链警告；成功归零进入 READY 时才清除
                warning = it.warning,
                levels = Levels(),
                audioActive = false,
                deviceName = null,
                address = null,
                batteryPercent = null,
            )
        }
        reconnectInProgress=false
        if(canRetry) scheduleAutoReconnectLocked()
    }

    /** 链路在 READY 状态下断开 / 写入失败：停止一切，给出「设备可能仍在运行」的警告。 */
    private fun loseLinkLocked(statusText: String, warning: String?) {
        trace(if(statusText=="蓝牙连接异常") warning.orEmpty().substringBefore("。") else statusText)
        Log.w(TAG, "link lost: $statusText / $warning")
        val oldState = _state.value
        val oldAddress = oldState.address
        if (!oldAddress.isNullOrBlank()) {
            lastConnectedAddress = oldAddress
            reconnectTargetAddress = oldAddress
            lastConnectedName = oldState.deviceName ?: pendingDeviceName
            reconnectTargetName = lastConnectedName
        }
        reconnectInProgress = false
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(initTimeoutRunnable)
        handler.removeCallbacks(writeTimeoutRunnable)
        handler.removeCallbacks(disconnectTimeoutRunnable)
        stopTimersLocked()
        pendingInit = false
        pendingDisconnect = false
        audioActive = false
        leaseDeadline = 0L
        closeGattLocked()
        clearEngineLocked()
        updateState {
            it.copy(
                conn = BleConnState.DISCONNECTED, recovering=false,
                statusText = statusText,
                warning = warning,
                levels = Levels(),
                audioActive = false,
                deviceName = null,
                address = null,
                batteryPercent = null,
            )
        }
        scheduleAutoReconnectLocked()
    }

    private fun failDisconnectedLocked(warning: String) {
        loseLinkLocked(statusText = "蓝牙连接异常", warning = warning)
    }

    // ================================================================ 写入队列
    @Suppress("DEPRECATION")
    private fun writeCharValue(g: BluetoothGatt, ch: BluetoothGattCharacteristic, frame: ByteArray, type: Int): Boolean {
        ch.writeType = type
        ch.value = frame
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ 使用带返回码的新接口：能准确区分 SUCCESS / GATT 忙 / 参数错误，
            // 避免旧 boolean 接口在部分 OEM 协议栈上误返回 false 导致误判断链。
            val status = g.writeCharacteristic(ch, frame, type)
            if (status != BluetoothStatusCodes.SUCCESS) {
                Log.w(TAG, "writeCharacteristic status=$status type=$type")
            }
            status == BluetoothStatusCodes.SUCCESS
        } else {
            g.writeCharacteristic(ch)
        }
    }

    private fun schedulePumpLocked(delayMs: Long) {
        handler.removeCallbacks(pumpRunnable)
        pumpScheduled = true
        handler.postDelayed(pumpRunnable, delayMs.coerceAtLeast(1L))
    }

    private fun scheduleRetryLocked(delay:Long) {
        retryAfter=SystemClock.elapsedRealtime()+delay
        schedulePumpLocked(delay)
    }
    private fun writeFailLimit(): Int {
        val critical = pendingInit || pendingDisconnect
        return if (critical) 3 else RUNTIME_FAIL_LIMIT
    }

    private fun writeRetryDelayMs(failCount: Int): Long = when (failCount) {
        0, 1 -> 150L
        2 -> 300L
        3 -> 500L
        else -> 800L
    }

    private fun pumpLocked() {
        val g = gatt
        val ch = writeChar
        if (g == null || ch == null || !gattReadyForWrites || inFlight >= 0) return
        // 订阅状态通知（写 CCCD）是独立 GATT 操作，期间暂停控制写入，避免 Android 返回栈忙。
        if (notifySubscribeInFlight) return
        val now = SystemClock.elapsedRealtime()
        // New control frames must not bypass a busy-stack delay. Zeroing takes priority.
        if(now<retryAfter && !pendingDisconnect && (pendingInit || desired.any { it!=0 })) {
            if(!pumpScheduled) schedulePumpLocked(retryAfter-now)
            return
        }
        if (lastWriteStartMs > 0L) {
            val since = now - lastWriteStartMs
            if (since in 0 until MIN_WRITE_INTERVAL_MS) {
                schedulePumpLocked(MIN_WRITE_INTERVAL_MS - since)
                return
            }
        }
        var motor = -1
        for (k in 0..2) {
            val idx = (nextMotor + k) % 3
            if (dirty[idx]) {
                motor = idx
                break
            }
        }
        if (motor < 0) {
            onQueueDrainedLocked()
            return
        }
        dirty[motor] = false
        nextMotor = (motor + 1) % 3
        val level = desired[motor].coerceIn(0, 100)
        val frame = buildFrame(motor, level)
        inFlight = motor
        inFlightLevel = level
        inFlightFrame = frame
        inFlightType = writeType
        inFlightTriedFallback = false
        val ok = try {
            writeCharValue(g, ch, frame, writeType)
        } catch (e: SecurityException) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "writeCharacteristic threw", e)
            false
        }
        if (!ok) {
            // GATT 栈暂时忙（极少见，因我们已严格串行）：保留脏标记，稍后重试；连续多次则计入失败
            dirty[motor] = true
            inFlight = -1
            inFlightFrame = null
            busyRetries += 1
            if (busyRetries >= BUSY_RETRY_LIMIT) {
                busyRetries = 0
                failCount += 1
                Log.w(TAG, "writeCharacteristic kept returning false; failCount=$failCount/${writeFailLimit()}")
                if (failCount >= writeFailLimit()) {
                    val disconnecting = pendingDisconnect
                    if (disconnecting) {
                        failDisconnectedLocked("断开前归零失败：GATT 写入请求被拒绝。设备可能仍在运行，请立即用机身按键关机检查。")
                    } else if (pendingInit) {
                        failDisconnectedLocked("连接后归零失败：GATT 写入请求被拒绝。设备状态未知，请立即用机身按键关机检查。")
                    } else {
                        failDisconnectedLocked("控制写入失败：GATT 写入请求被拒绝。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。")
                    }
                    return
                }
                scheduleRetryLocked(writeRetryDelayMs(failCount))
            } else {
                scheduleRetryLocked(35L)
            }
            return
        }
        lastWriteStartMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(writeTimeoutRunnable)
        handler.postDelayed(writeTimeoutRunnable, WRITE_TIMEOUT_MS)
    }

    private fun handleCharacteristicWriteLocked(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
        if (g !== gatt || ch.uuid!=WRITE_UUID) return
        if (inFlight < 0) return
        handler.removeCallbacks(writeTimeoutRunnable)
        val motor = inFlight
        if (status == BluetoothGatt.GATT_SUCCESS) {
            retryAfter=0L
            applied[motor] = inFlightLevel
            if (inFlightTriedFallback) writeType = inFlightType // 另一种写入方式有效，之后沿用
            failCount = 0
            busyRetries = 0
            inFlight = -1
            pumpLocked()
        } else {
            handleWriteFailureLocked(motor, "GATT 写入失败（状态 $status）")
        }
    }

    private fun handleWriteFailureLocked(motor: Int, reason: String) {
        if (inFlight < 0) return
        handler.removeCallbacks(writeTimeoutRunnable)
        // 先尝试另一种写入方式（带响应 <-> 无响应）一次
        val fallbackProperty=if(inFlightType==BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE else BluetoothGattCharacteristic.PROPERTY_WRITE
        if (!inFlightTriedFallback && desired[motor]==inFlightLevel &&
            ((writeChar?.properties ?: 0) and fallbackProperty)!=0) {
            val alt = if (inFlightType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            val g = gatt
            val ch = writeChar
            val frame = inFlightFrame
            if (g != null && ch != null && frame != null && gattReadyForWrites) {
                inFlightTriedFallback = true
                inFlightType = alt
                val ok = try { writeCharValue(g, ch, frame, alt) } catch (e: Exception) { false }
                if (ok) {
                    handler.postDelayed(writeTimeoutRunnable, WRITE_TIMEOUT_MS)
                    return
                }
            }
        }
        // 两种方式都失败
        val failedMotor = motor
        inFlight = -1
        failCount += 1
        busyRetries = 0
        dirty[failedMotor] = true
        nextMotor = (failedMotor + 1) % 3
        Log.w(TAG, "write failed motor=$failedMotor level=$inFlightLevel reason=$reason failCount=$failCount/${writeFailLimit()}")
        if (failCount >= writeFailLimit()) {
            if (pendingDisconnect) {
                failDisconnectedLocked("断开前归零失败：$reason。设备可能仍在运行，请立即用机身按键关机检查。")
            } else if (pendingInit) {
                failDisconnectedLocked("连接后归零失败：$reason。设备状态未知，请立即用机身按键关机检查。")
            } else {
                failDisconnectedLocked("控制写入失败：$reason。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。")
            }
            return
        }
        scheduleRetryLocked(writeRetryDelayMs(failCount))
    }

    private fun onQueueDrainedLocked() {
        if (pendingInit) {
            val wasAutoReconnect = reconnectInProgress
            pendingInit = false
            handler.removeCallbacks(initTimeoutRunnable)
            failCount = 0
            busyRetries = 0
            reconnectInProgress = false
            autoReconnectAttempts = 0
            reconnectTargetAddress = null
            reconnectTargetName = ""
            val readyState = _state.value
            readyState.address?.let { lastConnectedAddress = it }
            lastConnectedName = readyState.deviceName ?: pendingDeviceName
            lastConnectedName = lastConnectedName.ifBlank { "蓝牙设备" }
            startTimersLocked()
            updateState {
                it.copy(
                    conn = BleConnState.READY, recovering=false,
                    statusText = if (wasAutoReconnect) "已自动重连并归零" else "已连接并已归零",
                    deviceName = it.deviceName ?: pendingDeviceName,
                    warning = null,
                    levels = Levels(),
                    audioActive = false,
                    batteryPercent = null,
                )
            }
            trace(if(wasAutoReconnect) "已重连并归零" else "已连接并归零")
            Log.i(TAG, "BLE ready: ${pendingDeviceName} (${_state.value.address})" + if (wasAutoReconnect) " after auto reconnect" else "")
            if (notifyChar != null && !notifyReady) beginNotifySubscribeLocked()
            return
        }
        if (pendingDisconnect) {
            pendingDisconnect = false
            handler.removeCallbacks(disconnectTimeoutRunnable)
            stopTimersLocked()
            closeGattLocked()
            clearEngineLocked()
            pendingInit = false
            audioActive = false
            leaseDeadline = 0L
            updateState {
                it.copy(
                    conn = BleConnState.DISCONNECTED, recovering=false,
                    statusText = "已断开（已归零）",
                    warning = null,
                    levels = Levels(),
                    audioActive = false,
                    deviceName = null,
                    address = null,
                    batteryPercent = null,
                )
            }
            Log.i(TAG, "Disconnected gracefully")
        }
    }

    // ================================================================ 断开
    private fun disconnectLocked() {
        if(_state.value.conn!=BleConnState.DISCONNECTED || _state.value.recovering) trace("主动断开或取消")
        val hadAutoReconnect = reconnectInProgress || autoReconnectAttempts > 0
        manualDisconnectRequested = true
        cancelAutoReconnectLocked()
        when (_state.value.conn) {
            BleConnState.CONNECTING -> connectFailedLocked("已取消连接")
            BleConnState.READY -> {
                if (pendingDisconnect) return
                handler.removeCallbacks(disconnectTimeoutRunnable)
                audioActive = false
                leaseDeadline = 0L
                cancelManualTimersLocked()
                pendingDisconnect = true
                failCount = 0
                busyRetries = 0
                for (m in 0..2) {
                    desired[m] = 0
                    dirty[m] = true
                }
                updateState { it.copy(statusText = "正在归零并断开…", audioActive = false, levels = Levels()) }
                handler.postDelayed(disconnectTimeoutRunnable, 3000L)
                pumpLocked()
            }
            BleConnState.DISCONNECTED -> {
                if (hadAutoReconnect) {
                    updateState { it.copy(recovering=false,statusText = "已取消自动重连；请检查设备后手动重新连接") }
                }
            }
        }
    }

    private fun closeGattLocked() {
        cancelManualTimersLocked()
        val g = gatt
        gatt = null
        writeChar = null
        notifyChar = null
        clearNotifyStateLocked()
        gattReadyForWrites = false
        inFlight = -1
        inFlightFrame = null
        busyRetries = 0
        handler.removeCallbacks(writeTimeoutRunnable)
        handler.removeCallbacks(pumpRunnable)
        pumpScheduled = false
        retryAfter=0L
        lastWriteStartMs = 0L
        if (g != null) {
            try { g.disconnect() } catch (_: Exception) { }
            try { g.close() } catch (_: Exception) { }
        }
    }

    private fun clearEngineLocked() {
        cancelManualTimersLocked()
        for (m in 0..2) {
            desired[m] = 0
            applied[m] = -1
            dirty[m] = false
        }
        inFlight = -1
        inFlightFrame = null
        nextMotor = 0
        failCount = 0
        busyRetries = 0
        handler.removeCallbacks(pumpRunnable)
        handler.removeCallbacks(writeTimeoutRunnable)
        pumpScheduled = false
        retryAfter=0L
        lastWriteStartMs = 0L
    }

    private fun startTimersLocked() {
        stopTimersLocked()
        handler.postDelayed(keepaliveRunnable, KEEPALIVE_MS)
        handler.postDelayed(watchdogRunnable, WATCHDOG_MS)
    }

    private fun stopTimersLocked() {
        handler.removeCallbacks(keepaliveRunnable)
        handler.removeCallbacks(watchdogRunnable)
    }

    // ================================================================ 声控 / 归零
    private fun startAudioLocked() {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY) return
        cancelManualTimersLocked()
        val now = SystemClock.elapsedRealtime()
        audioActive = true
        leaseDeadline = now + LEASE_TTL_MS
        for (m in 0..2) {
            desired[m] = 0
            dirty[m] = true
        }
        updateState { it.copy(audioActive = true, levels = Levels()) }
        pumpLocked()
    }

    private fun sendAudioFrameLocked(suction: Int, vibration: Int, electric: Int) {
        if (_state.value.conn != BleConnState.READY || !audioActive) return
        val now = SystemClock.elapsedRealtime()
        leaseDeadline = now + LEASE_TTL_MS
        val vals = intArrayOf(suction, vibration, electric)
        var changed = false
        for (m in 0..2) {
            if (desired[m] != vals[m]) {
                desired[m] = vals[m]
                dirty[m] = true
                changed = true
            }
        }
        if (changed) {
            updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
            pumpLocked()
        }
    }

    private fun stopAudioLocked() {
        cancelManualTimersLocked()
        audioActive = false
        leaseDeadline = 0L
        for (m in 0..2) {
            desired[m] = 0
            dirty[m] = true
        }
        if (_state.value.conn == BleConnState.READY) {
            updateState { it.copy(levels = Levels(), audioActive = false) }
            pumpLocked()
        } else if (_state.value.levels != Levels() || _state.value.audioActive) {
            updateState { it.copy(levels = Levels(), audioActive = false) }
        }
    }

    // ================================================================ 小游戏短触发
    private fun setOutputLocked(s:Int,v:Int,e:Int) {
        // Retain pending stop/init/keepalive writes. Unchanged channels need no duplicate frame.
        if(desired[0]!=s){ desired[0]=s; dirty[0]=true }
        if(desired[1]!=v){ desired[1]=v; dirty[1]=true }
        if(desired[2]!=e){ desired[2]=e; dirty[2]=true }
    }

    private fun gamePulseLocked(suction: Int, vibration: Int, electric: Int, durationMs: Long) {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY || audioActive) return
        val dur = durationMs.coerceIn(40L, GAME_MAX_DURATION_MS)
        cancelManualTimersLocked()
        val now = SystemClock.elapsedRealtime()
        manualActive = true
        manualElectricRepeating = false
        manualElectricLevel = 0
        manualDeadline = now + dur
        setOutputLocked(suction,vibration,electric)
        updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
        handler.postDelayed(manualReleaseRunnable, dur)
        if (desired[2] > 0 && dur > GAME_ELECTRIC_PULSE_MS) {
            handler.postDelayed(manualElectricOffRunnable, GAME_ELECTRIC_PULSE_MS)
        }
        pumpLocked()
    }

    private fun gamePenaltyLocked(suction: Int, vibration: Int, electric: Int, durationMs: Long) {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY || audioActive) return
        val dur = durationMs.coerceIn(40L, GAME_MAX_DURATION_MS)
        cancelManualTimersLocked()
        val now = SystemClock.elapsedRealtime()
        manualActive = true
        manualElectricRepeating = electric > 0
        manualElectricLevel = electric
        manualDeadline = now + dur
        setOutputLocked(suction,vibration,electric)
        updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
        handler.postDelayed(manualReleaseRunnable, dur)
        if (electric > 0) handler.postDelayed(manualElectricOffRunnable, GAME_ELECTRIC_PULSE_MS)
        pumpLocked()
    }

    private fun gameHoldLocked(suction: Int, vibration: Int, electric: Int) {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY || audioActive) return
        cancelManualTimersLocked()
        manualActive = true
        manualElectricRepeating = electric > 0
        manualElectricLevel = electric
        manualDeadline = Long.MAX_VALUE // 持续保持，直到下一次命中/失败/停止
        setOutputLocked(suction,vibration,electric)
        updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
        if (electric > 0) handler.postDelayed(manualElectricOffRunnable, GAME_ELECTRIC_PULSE_MS)
        pumpLocked()
    }

    private fun snakeOutputLocked(suction: Int, vibration: Int, electric: Int) {
        if (pendingDisconnect || _state.value.conn != BleConnState.READY || audioActive) return
        cancelManualTimersLocked()
        manualActive = true
        manualElectricRepeating = false
        manualElectricLevel = 0
        manualDeadline = Long.MAX_VALUE
        setOutputLocked(suction,vibration,electric)
        updateState { it.copy(levels = Levels(desired[0], desired[1], desired[2])) }
        pumpLocked()
    }

    private fun finishManualPulseLocked() {
        cancelManualTimersLocked()
        for (m in 0..2) {
            desired[m] = 0
            dirty[m] = true
        }
        if (_state.value.conn == BleConnState.READY) {
            updateState { it.copy(levels = Levels()) }
            pumpLocked()
        } else if (_state.value.levels != Levels()) {
            updateState { it.copy(levels = Levels()) }
        }
    }

    private fun cancelManualTimersLocked() {
        handler.removeCallbacks(manualReleaseRunnable)
        handler.removeCallbacks(manualElectricOffRunnable)
        handler.removeCallbacks(manualElectricOnRunnable)
        manualActive = false
        manualElectricRepeating = false
        manualElectricLevel = 0
        manualDeadline = 0L
    }
}
