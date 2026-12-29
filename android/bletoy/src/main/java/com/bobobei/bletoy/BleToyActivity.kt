package com.bobobei.bletoy

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import android.view.Gravity
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

/**
 * 仅供真机验收的虚拟啵啵贝外设：
 * 广播自定义 128-bit 服务 UUID ee01（不修改设备蓝牙名），提供 ee03 写入特征 / ee02 通知特征，
 * 解析手机主 App 发来的 12 字节帧并把三路强度显示在屏幕上 / 写入 Logcat(TAG=BleToy)。
 */
class BleToyActivity : Activity() {

    companion object {
        private const val TAG = "BleToy"
        private const val SERVICE_STR = "0000ee01-0000-1000-8000-00805f9b34fb"
        private const val WRITE_STR = "0000ee03-0000-1000-8000-00805f9b34fb"
        private const val NOTIFY_STR = "0000ee02-0000-1000-8000-00805f9b34fb"
        private val SERVICE_UUID: UUID = UUID.fromString(SERVICE_STR)
        private val WRITE_UUID: UUID = UUID.fromString(WRITE_STR)
        private val NOTIFY_UUID: UUID = UUID.fromString(NOTIFY_STR)
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private lateinit var logView: TextView
    private lateinit var titleView: TextView
    private val logLines = ArrayDeque<String>()
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var connectedDevice: BluetoothDevice? = null

    private val levels = IntArray(3)
    private var frameCount = 0
    private var advOk = false

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advOk = true
            Log.i(TAG, "Advertising started")
            runOnUiThread {
                appendLog("广播已启动：service=$SERVICE_STR")
                titleView.text = "BLE 测试玩具 · 广播中\n等待手机主 App 扫描并连接…"
            }
        }

        override fun onStartFailure(errorCode: Int) {
            advOk = false
            Log.w(TAG, "Advertising failed: $errorCode")
            runOnUiThread {
                appendLog("广播启动失败：错误码 $errorCode")
                titleView.text = "BLE 测试玩具 · 广播失败（$errorCode）"
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.i(TAG, "connection state device=${device.address} status=$status newState=$newState")
            runOnUiThread {
                if (newState == BluetoothGatt.STATE_CONNECTED) {
                    connectedDevice = device
                    appendLog("已连接：${device.address}")
                    titleView.text = "BLE 测试玩具 · 已连接\n${device.address}"
                } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                    connectedDevice = null
                    appendLog("已断开：${device.address}")
                    titleView.text = "BLE 测试玩具 · 广播中\n等待手机主 App 扫描并连接…"
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            Log.i(TAG, "descriptor write ${descriptor.uuid} value=${value.joinToString("") { "%02X".format(it) }}")
            if (responseNeeded) {
                try { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) } catch (_: Exception) { }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (characteristic.uuid == WRITE_UUID) {
                handleFrame(value, responseNeeded, device, requestId, offset)
            } else if (responseNeeded) {
                try { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) } catch (_: Exception) { }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic,
        ) {
            try {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, characteristic.value ?: ByteArray(0))
            } catch (_: Exception) { }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleFrame(value: ByteArray, responseNeeded: Boolean, device: BluetoothDevice, requestId: Int, offset: Int) {
        val hex = value.joinToString(" ") { "%02X".format(it) }
        if (value.size == 12 && value[0].toInt() == 0x01 && value[1].toInt() == 0x01 && value[11].toInt() == 0x01) {
            val mode1 = value[5].toInt() and 0xFF
            val int1 = value[7].toInt() and 0xFF
            val mode2 = value[9].toInt() and 0xFF
            val motor = when {
                mode1 == 0x07 && mode2 == 0x08 -> 0
                mode1 == 0x01 && mode2 == 0x02 -> 1
                mode1 == 0x03 && mode2 == 0x04 -> 2
                else -> -1
            }
            if (motor >= 0) {
                levels[motor] = int1
                frameCount += 1
                Log.i(TAG, "RX frame#$frameCount motor=${arrayOf("suction", "vibration", "electric")[motor]} level=$int1 levels=${levels[0]}/${levels[1]}/${levels[2]} raw=[$hex]")
                runOnUiThread {
                    titleView.text = "BLE 测试玩具 · 已连接 ${device.address}\n已收 $frameCount 帧"
                    appendLog("RX motor=${arrayOf("吮吸", "震动", "电流")[motor]} level=$int1  (${levels[0]}/${levels[1]}/${levels[2]})")
                }
                // 通过通知特征回一帧确认（主 App 可订阅，也可以不订阅）
                val notify = notifyChar
                if (notify != null) {
                    try {
                        notify.value = byteArrayOf(0x01, levels[0].toByte(), levels[1].toByte(), levels[2].toByte())
                        gattServer?.notifyCharacteristicChanged(device, notify, false)
                    } catch (_: Exception) { }
                }
            } else {
                Log.w(TAG, "RX unknown frame [$hex]")
                runOnUiThread { appendLog("RX 未知帧 [$hex]") }
            }
        } else {
            Log.w(TAG, "RX bad frame [$hex]")
            runOnUiThread { appendLog("RX 非标准帧（${value.size} bytes）[$hex]") }
        }
        if (responseNeeded) {
            try {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            } catch (e: Exception) {
                Log.w(TAG, "sendResponse failed", e)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0812")) }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(50, 70, 50, 60)
        }
        titleView = TextView(this).apply {
            setTextColor(Color.parseColor("#F7F1F5"))
            textSize = 20f
            gravity = Gravity.CENTER_HORIZONTAL
            text = "BLE 测试玩具 · 初始化…"
        }
        val note = TextView(this).apply {
            setTextColor(Color.parseColor("#A59CAF"))
            textSize = 13f
            setLineSpacing(0f, 1.35f)
            text = "\n仅用于验收：以蓝牙外设方式广播服务 ee01，模拟一台啵啵贝 Pro。\n在主 App 里扫描到“SOSEXY（服务匹配）”并连接，这里会显示收到的三路强度。\n"
        }
        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#CFC6D8"))
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(0f, 1.25f)
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#15101F"))
        }
        container.addView(titleView)
        container.addView(note)
        container.addView(logView)
        root.addView(container)
        setContentView(root)
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        startPeripheral()
    }

    @SuppressLint("MissingPermission")
    private fun startPeripheral() {
        val hasConnect = checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val hasAdv = checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        if (!hasConnect || !hasAdv) {
            titleView.text = "BLE 测试玩具 · 缺少蓝牙权限"
            appendLog("请先授予 BLUETOOTH_CONNECT / BLUETOOTH_ADVERTISE 权限")
            return
        }
        val manager = getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter? = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            titleView.text = "BLE 测试玩具 · 请先打开蓝牙"
            appendLog("蓝牙未开启")
            return
        }
        appendLog("multipleAdvertisementSupported=${adapter.isMultipleAdvertisementSupported}")
        try {
            val server = manager.openGattServer(this, gattCallback)
            gattServer = server
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val writeChar = BluetoothGattCharacteristic(
                WRITE_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            val notify = BluetoothGattCharacteristic(
                NOTIFY_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            notify.addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            service.addCharacteristic(writeChar)
            service.addCharacteristic(notify)
            notifyChar = notify
            if (!server.addService(service)) {
                appendLog("addService 返回 false")
            } else {
                appendLog("GATT 服务已添加：ee01 / ee03 / ee02")
            }
            val adv = adapter.bluetoothLeAdvertiser
            advertiser = adv
            if (adv == null) {
                appendLog("此设备不支持 BLE 外设广播（bluetoothLeAdvertiser == null）")
                titleView.text = "BLE 测试玩具 · 不支持外设广播"
                return
            }
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
            adv.startAdvertising(settings, data, advertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "peripheral security", e)
            titleView.text = "BLE 测试玩具 · 权限不足"
            appendLog("SecurityException: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "peripheral failed", e)
            titleView.text = "BLE 测试玩具 · 启动失败"
            appendLog("启动失败：${e.message}")
        }
    }

    private fun appendLog(line: String) {
        val stamp = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
        logLines.addLast("[$stamp] $line")
        while (logLines.size > 60) logLines.removeFirst()
        logView.text = logLines.joinToString("\n")
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) { }
        try { gattServer?.close() } catch (_: Exception) { }
        advertiser = null
        gattServer = null
        super.onDestroy()
    }
}
