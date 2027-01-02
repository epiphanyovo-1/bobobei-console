package com.bobobei.capture

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Keeps the existing BLE maintenance thread runnable while a user connection is open. */
class BleLinkService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var wake:PowerManager.WakeLock?=null
    private var watching=false
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val app=application as BoboApp
        val channel="ble_link"
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel,"蓝牙连接",NotificationManager.IMPORTANCE_LOW))
            val launch=Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val notice=NotificationCompat.Builder(this,channel)
                .setSmallIcon(R.drawable.ic_stat_wave).setOngoing(true).setOnlyAlertOnce(true)
                .setContentTitle("啵啵贝 · 蓝牙连接维护")
                .setContentText("点击返回应用，查看连接或归零断开")
                .setContentIntent(PendingIntent.getActivity(this,41,launch,PendingIntent.FLAG_IMMUTABLE))
                .build()
            startForeground(1402,notice,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            if(!watching){
                watching=true
                wake=getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"BoboBei:ble-link").apply { acquire() }
                scope.launch {
                    app.ble.state.map { it.conn!=BleConnState.DISCONNECTED || it.recovering }
                        .distinctUntilChanged().collectLatest { active ->
                            if(!active) {
                                delay(750)
                                if(app.ble.state.value.let { it.conn==BleConnState.DISCONNECTED && !it.recovering }) stopSelf()
                            }
                        }
                }
            }
        } catch(e:Exception) {
            LinkEvents.add(this,"蓝牙后台维护不可用 · "+e.javaClass.simpleName)
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        scope.cancel()
        wake?.let { if(it.isHeld) it.release() }
        super.onDestroy()
    }
}
