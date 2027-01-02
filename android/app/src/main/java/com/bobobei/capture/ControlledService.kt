package com.bobobei.capture

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class ControlledService : Service() {
    private val app get()=application as BoboApp
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private var panel:LinearLayout?=null
    private var label:TextView?=null
    private var button:Button?=null
    private var wake:PowerManager.WakeLock?=null
    private var token:String?=null
    private var observing=false
    private var lastStopped:Boolean?=null
    private val channel="controlled_phone"
    override fun onBind(intent:Intent?)=null

    private fun launchApp()=Intent(this,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun notification():Notification {
        val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop=Intent(this,ControlledService::class.java).setAction("emergency").putExtra("session",token)
        return NotificationCompat.Builder(this,channel)
            .setSmallIcon(R.drawable.ic_stat_wave).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle(if(app.client.stopped) "受控中 · 已紧急停止" else "受控中")
            .setContentText("点击返回控制台，管理本次联机")
            .setContentIntent(PendingIntent.getActivity(this,20,launchApp(),flags))
            .addAction(0,"紧急停止",PendingIntent.getService(this,21,stop,flags)).build()
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val client=app.client
        if(!client.authorized) { stopSelf(); return START_NOT_STICKY }
        if(intent?.getStringExtra("session")!=client.sessionToken) return START_NOT_STICKY
        token=client.sessionToken
        if(intent?.action=="emergency") client.emergencyStop()
        if(observing) return START_NOT_STICKY
        observing=true
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel,"受控联机",NotificationManager.IMPORTANCE_LOW))
            startForeground(1401,notification(),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"BoboBei:controlled").apply { acquire() }
        } catch(_:Exception) {
            client.disconnect("无法启动后台联机服务，已停止")
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch {
            combine(client.state,app.controlUiVisible) { _,visible -> visible }.collect { visible ->
                if(!client.authorized || token!=client.sessionToken) {
                    hidePanel()
                    stopSelf()
                } else {
                    if(visible) hidePanel() else showPanel()
                    if(lastStopped!=client.stopped) {
                        lastStopped=client.stopped
                        getSystemService(NotificationManager::class.java).notify(1401,notification())
                    }
                }
            }
        }
        return START_NOT_STICKY
    }
    private fun dp(n:Int)=(resources.displayMetrics.density*n).toInt()
    private fun hidePanel() {
        panel?.let { runCatching { wm.removeViewImmediate(it) } }
        panel=null
    }
    private fun showPanel() {
        if(!Settings.canDrawOverlays(this)) {
            hidePanel()
            if(!app.client.stopped) app.client.emergencyStop()
            return
        }
        if(panel==null) {
            val params=WindowManager.LayoutParams(dp(164),WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT).apply {
                gravity=Gravity.TOP or Gravity.LEFT
                x=dp(16);y=dp(88)
            }
            val box=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(dp(10),dp(4),dp(10),dp(8))
                background=GradientDrawable().apply { setColor(Color.rgb(30,32,37));cornerRadius=dp(18).toFloat() }
            }
            label=TextView(this).apply {
                gravity=Gravity.CENTER
                textSize=16f
                setTextColor(Color.WHITE)
                setOnClickListener { startActivity(launchApp()) }
                var dx=0f;var dy=0f;var moved=false
                setOnTouchListener { v,e ->
                    when(e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { dx=e.rawX-params.x;dy=e.rawY-params.y;moved=false }
                        MotionEvent.ACTION_MOVE -> {
                            val x=(e.rawX-dx).toInt();val y=(e.rawY-dy).toInt()
                            if(moved || kotlin.math.abs(x-params.x)+kotlin.math.abs(y-params.y)>dp(6)){
                                moved=true
                                params.x=x.coerceIn(0,(resources.displayMetrics.widthPixels-box.width).coerceAtLeast(0))
                                params.y=y.coerceIn(0,(resources.displayMetrics.heightPixels-box.height-dp(48)).coerceAtLeast(0))
                                wm.updateViewLayout(box,params)
                            }
                        }
                        MotionEvent.ACTION_UP -> if(!moved) v.performClick()
                    }
                    true
                }
            }
            button=Button(this).apply {
                textSize=16f
                setTextColor(Color.WHITE)
                background=GradientDrawable().apply { setColor(Color.rgb(200,51,76));cornerRadius=dp(12).toFloat() }
                setOnClickListener { app.client.emergencyStop() }
            }
            box.addView(label,-1,dp(46))
            box.addView(button,-1,dp(50))
            try { wm.addView(box,params);panel=box }
            catch(_:Exception) { if(!app.client.stopped) app.client.emergencyStop();return }
        }
        label?.text=if(app.ble.state.value.conn!=BleConnState.READY) "蓝牙断开 · 请检查设备" else if(app.client.stopped) "受控中 · 已停止" else "受控中"
        button?.text="紧急停止"
    }
    override fun onDestroy() {
        scope.cancel()
        hidePanel()
        wake?.let { if(it.isHeld) it.release() }
        if(app.client.authorized && token==app.client.sessionToken) app.client.emergencyStop()
        super.onDestroy()
    }
}
