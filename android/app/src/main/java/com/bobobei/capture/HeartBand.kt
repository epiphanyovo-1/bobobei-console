package com.bobobei.capture

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.*
import java.util.UUID

// Bluetooth SIG Heart Rate Service. Only keep the current sample in memory.
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class HeartBand(
    private val context: Context,
    private val status: (String) -> Unit,
    private val found: (String, () -> Unit) -> Unit,
    private val sample: (Int, Long) -> Unit,
    private val lost: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private fun uuid(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    private val service = uuid("180d")
    private val measurement = uuid("2a37")
    private val cccd = uuid("2902")
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var link: BluetoothGatt? = null
    private var session = 0
    private var received = false

    fun close() {
        session++
        val old = link
        link = null
        scan?.let { runCatching { scanner?.stopScan(it) } }
        scan = null
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
        main.removeCallbacksAndMessages(null)
    }

    private fun fail(reason: String) {
        close()
        lost(reason)
    }

    fun search() {
        close()
        val token = session
        val seen = mutableSetOf<String>()
        val callback = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                if (token == session) fail("扫描失败（$errorCode），请稍后重试")
            }
            override fun onScanResult(type: Int, result: ScanResult) {
                if (token != session || scan !== this) return
                val device = result.device
                val address = device.address
                if (!seen.add(address)) return
                val name = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull() ?: "心率设备"
                found("$name  ·  ${address.takeLast(5)}") {
                    if (token == session) connect(device)
                }
            }
        }
        scan = callback
        status("正在搜索心率广播…")
        try {
            scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                ?: return fail("请先开启蓝牙")
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(service)).build()
            scanner!!.startScan(listOf(filter), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            main.postDelayed({
                if (session == token) {
                    runCatching { scanner?.stopScan(callback) }
                    scan = null
                    status(if (seen.isEmpty()) "未找到广播，请确认手环支持并已开启蓝牙心率共享" else "请选择手环")
                }
            }, 12000)
        } catch (_: Exception) { fail("请检查附近设备权限和蓝牙状态") }
    }

    private fun connect(device: BluetoothDevice) {
        close()
        received = false
        val token = session
        status("正在连接并订阅心率…")
        val callback = object : BluetoothGattCallback() {
            fun dispatch(g: BluetoothGatt, action: () -> Unit) {
                main.post {
                    if (session == token && link === g) {
                        try { action() } catch (_: Exception) { fail("手环通信异常") }
                    }
                }
            }

            override fun onConnectionStateChange(g: BluetoothGatt, code: Int, state: Int) = dispatch(g) {
                if (code != 0 || state != BluetoothProfile.STATE_CONNECTED) fail("手环连接已断开")
                else if (!g.discoverServices()) fail("无法查询心率服务")
            }

            override fun onServicesDiscovered(g: BluetoothGatt, code: Int) = dispatch(g) {
                val c = g.getService(service)?.getCharacteristic(measurement)
                val descriptor = c?.getDescriptor(cccd)
                if (code != 0 || c == null || descriptor == null || !g.setCharacteristicNotification(c, true)) {
                    fail("手环未提供标准心率通知")
                } else {
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    if (!g.writeDescriptor(descriptor)) fail("无法订阅心率")
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, code: Int) = dispatch(g) {
                if (code != 0) fail("订阅失败，请检查手环授权")
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (c.uuid != measurement) return
                val time = SystemClock.elapsedRealtime()
                val bpm = HeartLogic.decode(c.value)
                dispatch(g) {
                    if (bpm == null) fail("心率无效或佩戴接触不良")
                    else {
                        received = true
                        sample(bpm, time)
                    }
                }
            }
        }
        try {
            link = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            main.postDelayed({ if (session == token && !received) fail("未收到心率，请检查手环并重新连接") }, 15000)
        } catch (_: Exception) { fail("无法连接手环，请检查蓝牙权限") }
    }
}
