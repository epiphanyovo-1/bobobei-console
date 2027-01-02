package com.bobobei.capture

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "BoboGame"
    }

    private lateinit var updater: InAppUpdater
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var updateStatus: TextView
    private lateinit var pageRecord: LinearLayout
    private lateinit var dataCenter: DataCenter
    private var historyFileKind=""
    private val saveHistory=registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if(uri!=null && historyFileKind.isNotEmpty()) dataCenter.write(uri,historyFileKind)
    }
    private val loadHistory=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) dataCenter.restoreFile(uri)
    }
    private var edgeingRecordStart = 0L
    @Volatile
    private var edgeingStatsJson: String? = null
    private var traditionalRecordStart = 0L
    private var traditionalRecordName = ""
    private var gameRecordStart = 0L
    private var gameRecordProject = ""
    private val gameRecordMeta = mutableMapOf<String, Any>()

    private enum class HomeTab { CONNECT, AUDIO, EDGEING, TRADITIONAL, GAME, RECORD }
    private enum class GameSubView { MENU, MOLE, SNAKE, MATCH3, FLAP, JUMP }
    private enum class TraditionalPanel { CUSTOM, PRESET }
    private enum class TraditionalKind { CUSTOM, PRESET }

    private lateinit var app: BoboApp
    private val client get() = app.client
    private val scanTug = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        result.contents?.let { if(pulse?.isShowing==true) pulse?.receiveCode(it) else tug?.receiveCode(it) }
    }
    private val pickTug = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val card=pulse?.takeIf { it.isShowing }
        val dialog=tug
        if(uri!=null && (dialog!=null || card!=null)) lifecycleScope.launch {
            val raw=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { InviteQr.read(contentResolver,uri) }.getOrNull()
            }
            if(card!=null) card.receiveCode(raw) else if(dialog===tug) dialog?.receiveCode(raw)
        }
    }
    private val tugCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if(!granted) toast("相机权限未开启，可用相册识别或粘贴邀请")
        else if(tug?.isShowing==true || pulse?.isShowing==true) scanTug.launch(com.journeyapps.barcodescanner.ScanOptions()
            .setDesiredBarcodeFormats("QR_CODE").setBeepEnabled(false).setOrientationLocked(false)
            .setPrompt("请扫描好友的对战房间二维码"))
    }
    fun readTugInvite(photo:Boolean) {
        if(photo) pickTug.launch("image/*")
        else tugCamera.launch(android.Manifest.permission.CAMERA)
    }
    private val scanInvite = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        result.contents?.let { joinQr(it) }
    }
    private val requestQrCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) toast("未开启相机，可从相册识别或粘贴邀请码")
        else if(app.controlMode.value==ControlMode.REMOTE && client.state.value.conn==ConnState.DISCONNECTED) {
            scanInvite.launch(com.journeyapps.barcodescanner.ScanOptions()
                .setDesiredBarcodeFormats("QR_CODE").setBeepEnabled(false)
                .setOrientationLocked(false).setPrompt("将异地邀请二维码放入框内"))
        }
    }
    private val pickInvite = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if(uri!=null) lifecycleScope.launch {
            val code = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { InviteQr.read(contentResolver,uri) }.getOrNull()
            }
            joinQr(code)
        }
    }
    private fun joinQr(code:String?) {
        if(app.controlMode.value!=ControlMode.REMOTE || client.state.value.conn!=ConnState.DISCONNECTED) return
        if(code==null || !InviteQr.valid(code)) {
            toast("未识别到异地邀请，请使用完整、清晰的联机二维码")
            return
        }
        fun join() {
            if(app.controlMode.value==ControlMode.REMOTE && client.state.value.conn==ConnState.DISCONNECTED) {
                editToken.text.clear()
                client.connect(code,false)
            }
        }
        if(app.ble.state.value.conn==BleConnState.DISCONNECTED) join()
        else androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("作为控制方加入？")
            .setMessage("加入将断开本机蓝牙设备，等待对方授权。")
            .setPositiveButton("加入") { _,_ -> join() }.setNegativeButton("取消",null).show()
    }
    @Volatile
    private var currentTab = HomeTab.CONNECT

    // 底部导航与分页容器
    private lateinit var rootScroll: ScrollView
    private lateinit var navConnect: LinearLayout
    private lateinit var navAudio: LinearLayout
    private lateinit var navEdgeing: LinearLayout
    private lateinit var navTraditional: LinearLayout
    private lateinit var navGame: LinearLayout
    private lateinit var navRecord: LinearLayout
    private lateinit var navLabelConnect: TextView
    private lateinit var navLabelAudio: TextView
    private lateinit var navLabelEdgeing: TextView
    private lateinit var navLabelTraditional: TextView
    private lateinit var navLabelGame: TextView
    private lateinit var navLabelRecord: TextView
    private lateinit var navIndConnect: View
    private lateinit var navIndAudio: View
    private lateinit var navIndEdgeing: View
    private lateinit var navIndTraditional: View
    private lateinit var navIndGame: View
    private lateinit var navIndRecord: View
    private lateinit var navBatteryIcon: ImageView
    private lateinit var navBatteryText: TextView
    private lateinit var modeRow: LinearLayout
    private lateinit var cardCapture: LinearLayout
    private lateinit var cardLive: LinearLayout
    private lateinit var cardMapping: LinearLayout
    private lateinit var cardHowTo: LinearLayout
    private lateinit var pageGame: LinearLayout
    private lateinit var pageTraditional: LinearLayout
    private lateinit var pageEdgeing: LinearLayout
    private lateinit var edgeingStatus: TextView
    private lateinit var edgeingWebView: WebView
    private lateinit var edgeingFrame: android.widget.FrameLayout
    private lateinit var edgeingMask: LinearLayout
    private lateinit var edgeingMaskText: TextView
    @Volatile
    private var edgeingActive = false
    private var edgeingWebLoaded = false
    private var lastEdgeingReadySig: String? = null
    private lateinit var gameMenu: LinearLayout
    private lateinit var pageMole: LinearLayout
    private lateinit var pageSnake: LinearLayout
    private lateinit var pageMatch3: LinearLayout
    private lateinit var pageFlap: LinearLayout
    private lateinit var pageJump: LinearLayout
    private lateinit var btnGameMole: MaterialButton
    private lateinit var btnGameSnake: MaterialButton
    private lateinit var btnMoleBack: MaterialButton
    private lateinit var btnSnakeBack: MaterialButton
    private lateinit var btnGameMatch3: MaterialButton
    private lateinit var btnMatch3Back: MaterialButton
    private lateinit var btnGameFlap: MaterialButton
    private lateinit var btnFlapBack: MaterialButton
    private lateinit var btnGameJump: MaterialButton
    private lateinit var btnJumpBack: MaterialButton
    private lateinit var headerTitle: TextView

    // 模式切换
    private lateinit var btnModeLocal: MaterialButton
    private lateinit var btnModeRemote: MaterialButton

    // 直连本机蓝牙卡
    private lateinit var cardLocal: LinearLayout
    private lateinit var localPill: TextView
    private lateinit var localStatus: TextView
    private lateinit var btnBleScan: MaterialButton
    private lateinit var btnBleDisconnect: MaterialButton
    private lateinit var scanList: LinearLayout

    // 联机卡
    private lateinit var cardRemote: LinearLayout
    private lateinit var editToken: EditText
    private lateinit var btnConnect: MaterialButton
    private lateinit var connDetail: TextView

    // 徽章 / 警告
    private lateinit var badgeConn: TextView
    private lateinit var badgeDevice: TextView
    private lateinit var badgeCapture: TextView
    private lateinit var warningBanner: TextView

    // 采集 / 输出
    private lateinit var btnSystemCapture: MaterialButton
    private lateinit var btnMicCapture: MaterialButton
    private lateinit var btnOverlayPerm: MaterialButton
    private lateinit var overlayStatus: TextView
    private lateinit var captureStatus: TextView
    private lateinit var liveSuction: TextView
    private lateinit var liveVibration: TextView
    private lateinit var liveElectric: TextView
    private lateinit var barSuction: ProgressBar
    private lateinit var barVibration: ProgressBar
    private lateinit var barElectric: ProgressBar
    private lateinit var btnStopAll: MaterialButton

    // 声控映射
    private lateinit var seekSens: SeekBar
    private lateinit var sensValue: TextView
    private lateinit var btnDriveBoth: MaterialButton
    private lateinit var btnDriveLoud: MaterialButton
    private lateinit var btnDriveFreq: MaterialButton
    private lateinit var driveHint: TextView
    private lateinit var switchSuction: MaterialSwitch
    private lateinit var switchVibration: MaterialSwitch
    private lateinit var switchElectric: MaterialSwitch
    private lateinit var seekMaxSuction: SeekBar
    private lateinit var seekMaxVibration: SeekBar
    private lateinit var seekMaxElectric: SeekBar
    private lateinit var valMaxSuction: TextView
    private lateinit var valMaxVibration: TextView
    private lateinit var valMaxElectric: TextView
    private lateinit var rowMaxSuction: View
    private lateinit var rowMaxVibration: View
    private lateinit var rowMaxElectric: View
    private lateinit var electricWarning: TextView

    // 小游戏
    private lateinit var seekGameSuction: SeekBar
    private lateinit var seekGameVibration: SeekBar
    private lateinit var seekGameElectric: SeekBar
    private lateinit var seekGamePenalty: SeekBar
    private lateinit var seekGamePenaltyTime: SeekBar
    private lateinit var valGameSuction: TextView
    private lateinit var valGameVibration: TextView
    private lateinit var valGameElectric: TextView
    private lateinit var valGamePenalty: TextView
    private lateinit var valGamePenaltyTime: TextView
    private lateinit var gameReadyStatus: TextView
    private lateinit var gameWebView: WebView

    private val gameLock = Any()
    @Volatile
    private var gameActive = false
    private var gamePenaltyUntilElapsed = 0L
    private var activeGameConfig = GameConfig()
    private var gameWebLoaded = false
    private var lastGameReadySig: String? = null
    private var gameLastAction: String = ""
    private var gameControlsEnabledState: Boolean? = null

    // 贪吃蛇《体温》
    private lateinit var seekSnakeDSuction: SeekBar
    private lateinit var seekSnakePSuction: SeekBar
    private lateinit var seekSnakeDVibration: SeekBar
    private lateinit var seekSnakePVibration: SeekBar
    private lateinit var seekSnakeCElectric: SeekBar
    private lateinit var seekSnakePenaltyTime: SeekBar
    private lateinit var valSnakeDSuction: TextView
    private lateinit var valSnakePSuction: TextView
    private lateinit var valSnakeDVibration: TextView
    private lateinit var valSnakePVibration: TextView
    private lateinit var valSnakeCElectric: TextView
    private lateinit var valSnakePenaltyTime: TextView
    private lateinit var checkSnakeElectric: CheckBox
    private lateinit var snakeReadyStatus: TextView
    private lateinit var snakeWebView: WebView
    @Volatile
    private var snakeActive = false
    private var snakeWebLoaded = false
    private var lastSnakeReadySig: String? = null
    private var snakeLastAction: String = ""
    private var snakeControlsEnabledState: Boolean? = null
    private var activeSnakeConfig = SnakeConfig()
    private var snakeConfigSyncing = false
    @Volatile
    private var gameSubView = GameSubView.MENU

    // 消消乐《回甘》
    private lateinit var seekM3DSuction: SeekBar
    private lateinit var seekM3PSuction: SeekBar
    private lateinit var seekM3DVibration: SeekBar
    private lateinit var seekM3PVibration: SeekBar
    private lateinit var seekM3CElectric: SeekBar
    private lateinit var valM3DSuction: TextView
    private lateinit var valM3PSuction: TextView
    private lateinit var valM3DVibration: TextView
    private lateinit var valM3PVibration: TextView
    private lateinit var valM3CElectric: TextView
    private lateinit var checkM3Electric: CheckBox
    private lateinit var checkM3Inventory: CheckBox
    private lateinit var checkM3Caramel: CheckBox
    private lateinit var match3ReadyStatus: TextView
    private lateinit var match3WebView: WebView
    @Volatile
    private var match3Active = false
    private var match3WebLoaded = false
    private var lastMatch3ReadySig: String? = null
    private var match3LastAction: String = ""
    private var match3ControlsEnabledState: Boolean? = null
    private var activeMatch3Config = Match3Config()
    private var match3ConfigSyncing = false

    // 扑翅《高度驱动》
    private lateinit var seekFlapDSuction: SeekBar
    private lateinit var seekFlapPSuction: SeekBar
    private lateinit var seekFlapDVibration: SeekBar
    private lateinit var seekFlapPVibration: SeekBar
    private lateinit var seekFlapCElectric: SeekBar
    private lateinit var seekFlapBurstSeconds: SeekBar
    private lateinit var valFlapDSuction: TextView
    private lateinit var valFlapPSuction: TextView
    private lateinit var valFlapDVibration: TextView
    private lateinit var valFlapPVibration: TextView
    private lateinit var valFlapCElectric: TextView
    private lateinit var valFlapBurstSeconds: TextView
    private lateinit var checkFlapElectric: CheckBox
    private lateinit var radioFlapMode: RadioGroup
    private lateinit var radioFlapStandard: RadioButton
    private lateinit var radioFlapHardcore: RadioButton
    private lateinit var btnFlapT5: MaterialButton
    private lateinit var btnFlapT10: MaterialButton
    private lateinit var btnFlapT15: MaterialButton
    private lateinit var btnFlapT20: MaterialButton
    private lateinit var flapReadyStatus: TextView
    private lateinit var flapWebView: WebView
    @Volatile
    private var flapActive = false
    private var flapWebLoaded = false
    private var lastFlapReadySig: String? = null
    private var flapLastAction: String = ""
    private var flapControlsEnabledState: Boolean? = null
    private var activeFlapConfig = FlapConfig()
    private var flapConfigSyncing = false

    // 跳一跳《蓄力》
    private lateinit var seekJumpDSuction: SeekBar
    private lateinit var seekJumpPSuction: SeekBar
    private lateinit var seekJumpDVibration: SeekBar
    private lateinit var seekJumpPVibration: SeekBar
    private lateinit var seekJumpCElectric: SeekBar
    private lateinit var seekJumpBaseT: SeekBar
    private lateinit var seekJumpBurstT: SeekBar
    private lateinit var valJumpDSuction: TextView
    private lateinit var valJumpPSuction: TextView
    private lateinit var valJumpDVibration: TextView
    private lateinit var valJumpPVibration: TextView
    private lateinit var valJumpCElectric: TextView
    private lateinit var valJumpBaseT: TextView
    private lateinit var valJumpBurstT: TextView
    private lateinit var checkJumpElectric: CheckBox
    private lateinit var checkJumpDwell: CheckBox
    private lateinit var checkJumpTick: CheckBox
    private lateinit var radioJumpMode: RadioGroup
    private lateinit var radioJumpStandard: RadioButton
    private lateinit var radioJumpHardcore: RadioButton
    private lateinit var btnJumpBaseT2: MaterialButton
    private lateinit var btnJumpBaseT4: MaterialButton
    private lateinit var btnJumpBaseT6: MaterialButton
    private lateinit var btnJumpBaseT8: MaterialButton
    private lateinit var btnJumpBaseT10: MaterialButton
    private lateinit var btnJumpBurstT5: MaterialButton
    private lateinit var btnJumpBurstT10: MaterialButton
    private lateinit var btnJumpBurstT15: MaterialButton
    private lateinit var btnJumpBurstT20: MaterialButton
    private lateinit var jumpReadyStatus: TextView
    private lateinit var jumpWebView: WebView
    @Volatile
    private var jumpActive = false
    private var jumpWebLoaded = false
    private var lastJumpReadySig: String? = null
    private var jumpLastAction: String = ""
    private var jumpControlsEnabledState: Boolean? = null
    private var activeJumpConfig = JumpConfig()
    private var jumpConfigSyncing = false

    // 控制台（自定义 / 40 预设）
    private lateinit var traditionalStatus: TextView
    private lateinit var traditionalLiveOut: TextView
    private lateinit var btnTraditionalStop: MaterialButton
    private lateinit var btnTraditionalCustomTab: MaterialButton
    private lateinit var btnTraditionalPresetTab: MaterialButton
    private lateinit var panelTraditionalCustom: LinearLayout
    private lateinit var panelTraditionalPreset: LinearLayout
    private lateinit var seekTraditionalSuctionStrength: SeekBar
    private lateinit var seekTraditionalVibrationStrength: SeekBar
    private lateinit var seekTraditionalElectricStrength: SeekBar
    private lateinit var seekTraditionalSuctionFreq: SeekBar
    private lateinit var seekTraditionalVibrationFreq: SeekBar
    private lateinit var valTraditionalSuctionStrength: TextView
    private lateinit var valTraditionalVibrationStrength: TextView
    private lateinit var valTraditionalElectricStrength: TextView
    private lateinit var valTraditionalSuctionFreq: TextView
    private lateinit var valTraditionalVibrationFreq: TextView
    private lateinit var btnTraditionalCustomToggle: MaterialButton
    private lateinit var presetSuction: SeekBar
    private lateinit var presetVibration: SeekBar
    private lateinit var presetElectric: SeekBar
    private fun presetLimits() = TraditionalLevels(presetSuction.progress, presetVibration.progress, presetElectric.progress)

    private lateinit var traditionalPresetGrid: GridLayout
    private var traditionalPanel = TraditionalPanel.CUSTOM
    private var traditionalActive = false
    private var traditionalKind: TraditionalKind? = null
    private var traditionalPresetId: Int? = null
    private var traditionalRuntime: PresetRuntime? = null
    private var traditionalCustomStartMs = 0L
    private var lastRemoteFrame=0L
    private var traditionalLastLevels: TraditionalLevels? = null
    private var traditionalLastTextMs = 0L
    private var traditionalStatusMessage = ""
    private val traditionalHandler = Handler(Looper.getMainLooper())
    private var traditionalTickScheduled = false
    private var traditionalModes: List<TraditionalMode> = emptyList()
    private val traditionalPresetButtons = LinkedHashMap<Int, MaterialButton>()
    private var traditionalUiSig: String? = null
    private var traditionalConfigSyncing = false
    private val traditionalTickRunnable = object : Runnable {
        override fun run() {
            traditionalTickScheduled = false
            tickTraditional()
        }
    }

    private var pendingMode: CaptureMode? = null
    private var pendingBleAction: (() -> Unit)? = null
    private var scanListSignature: String = ""

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val mode = pendingMode
        pendingMode = null
        if (audioOk && mode != null) {
            launchCapture(mode)
        } else if (!audioOk) {
            toast("需要录音权限才能采集音频（系统音频采集同样需要）")
        }
    }

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val granted = Settings.canDrawOverlays(this)
        updateOverlayStatus()
        val mode = pendingMode
        if (mode != null) {
            if (granted) {
                ensurePermissionsAndLaunch()
            } else {
                pendingMode = null
                toast("未授予悬浮窗权限，无法开始采集")
            }
        } else if (granted) {
            toast("悬浮窗权限已授予")
        }
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (BoboBleManager.hasBlePermissions(this)) {
            val action = pendingBleAction
            pendingBleAction = null
            action?.invoke()
        } else {
            pendingBleAction = null
            toast("需要“附近设备/蓝牙”权限才能扫描和连接啵啵贝")
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter != null && adapter.isEnabled) {
            val action = pendingBleAction
            pendingBleAction = null
            action?.invoke()
        } else {
            pendingBleAction = null
            toast("请开启系统蓝牙后重试")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as BoboApp
        WebView.setWebContentsDebuggingEnabled(true)
        setContentView(R.layout.activity_main)
        bindViews()
        setupAppearance()
        setupTraditionalUi()
        setupConfigUi()
        setupGameConfigUi()
        setupSnakeConfigUi()
        setupMatch3ConfigUi()
        setupFlapConfigUi()
        setupJumpConfigUi()
        setupWebView()
        setupSnakeWebView()
        setupMatch3WebView()
        setupFlapWebView()
        setupJumpWebView()
        setupEdgeingWebView()
        setupListeners()
        updateOverlayStatus()
        applyTabVisibility()
        dataCenter=DataCenter(this,pageRecord,app.history.store,{ kind,name ->
            historyFileKind=kind
            saveHistory.launch(name)
        },{ loadHistory.launch(arrayOf("*/*")) })
        lifecycleScope.launch {
            app.history.changes.collect { if(currentTab==HomeTab.RECORD) dataCenter.refresh() }
        }

        // App 内更新：启动时静默检查 GitHub Releases 最新版本；也可在「连接设备」页手动检查
        updater = InAppUpdater(this)
        val currentVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
        } catch (e: Exception) {
            "0"
        }
        updateStatus.text = "当前版本 v$currentVersion · 启动时自动检查更新（GitHub Releases）"
        findViewById<View>(R.id.linkEvents).setOnClickListener {
            val rows=TextView(this).apply {
                text=LinkEvents.recent(this@MainActivity)
                setTextIsSelectable(true)
                setPadding(dp(20),dp(8),dp(20),dp(12))
                setTextColor(getColor(R.color.text))
                setLineSpacing(dp(4).toFloat(),1f)
            }
            MaterialAlertDialogBuilder(this).setTitle("连接诊断 · 最近 60 条")
                .setView(android.widget.ScrollView(this).apply { addView(rows) })
                .setPositiveButton("关闭",null).show()
        }
        btnCheckUpdate.setOnClickListener { updater.checkForUpdate(silent = false) }
        if (savedInstanceState == null) updater.checkForUpdate(silent = true)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(app.controlSnapshot, app.captureState) { s, c -> s to c }
                    .collect { (s, c) -> render(s, c) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.ble.state.collect { b -> renderBleUi(b) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                client.events.collect { ev ->
                    if (ev is ServerEvent.Error && app.controlMode.value == ControlMode.REMOTE) {
                        val capturing = app.captureState.value.let { it.running || it.starting }
                        if (!capturing) toast(ev.message)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.controlUiVisible.value=true
        renderControlled()
        if (::updater.isInitialized) updater.retryPendingInstall()
        updateOverlayStatus()
        if (::app.isInitialized) app.ble.refreshAdapter()
    }

    private var guardDialog:android.app.Dialog?=null
    private var guardTitle:TextView?=null
    private var guardDetail:TextView?=null
    private var releaseButton:MaterialButton?=null
    private var lastRemoteStop=false

    private fun approveControl() {
        client.approve()
        if(!client.authorized) { toast("暂未收到对方心跳，请稍后再试");return }
        try {
            startForegroundService(Intent(this,ControlledService::class.java)
                .putExtra("session",client.sessionToken))
        } catch(_:Exception) {
            client.disconnect("启动后台联机服务失败，已归零")
        }
        renderControlled()
    }

    private fun renderControlled() {
        if(!client.authorized) {
            guardDialog?.dismiss()
            guardDialog=null
            return
        }
        if(isFinishing || isDestroyed || !app.controlUiVisible.value) return
        if(guardDialog==null) {
            fun dp(n:Int)=(resources.displayMetrics.density*n).toInt()
            val box=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(dp(22),dp(24),dp(22),dp(12))
            }
            fun info(size:Float,color:Int)=TextView(this).apply {
                gravity=android.view.Gravity.CENTER
                textSize=size
                setTextColor(getColor(color))
                box.addView(this,-1,-2)
            }
            guardTitle=info(24f,R.color.text).apply { setTypeface(typeface,android.graphics.Typeface.BOLD) }
            guardDetail=info(14f,R.color.muted).apply { setPadding(0,dp(10),0,dp(14)) }
            fun action(title:String,bg:Int,fg:Int,click:()->Unit)=MaterialButton(this).apply {
                text=title
                textSize=16f
                setTextColor(getColor(fg))
                backgroundTintList=android.content.res.ColorStateList.valueOf(getColor(bg))
                cornerRadius=dp(14)
                setOnClickListener { click() }
                box.addView(this,-1,dp(60))
            }
            action("紧急停止",R.color.danger,R.color.white) { client.emergencyStop();renderControlled() }
            releaseButton=action("解除急停",R.color.control_surface,R.color.text) { client.releaseStop();renderControlled() }
            action("结束联机",R.color.surface,R.color.muted) { client.disconnect();renderControlled() }
            guardDialog=android.app.Dialog(this).apply {
                requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
                setContentView(box)
                setCancelable(false)
                setCanceledOnTouchOutside(false)
                window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius=dp(24).toFloat()
                    setColor(this@MainActivity.getColor(R.color.surface))
                })
                show()
                window?.setLayout(minOf(dp(350),resources.displayMetrics.widthPixels-dp(36)),-2)
            }
        }
        guardTitle?.text="受控中"
        guardDetail?.text=when {
            client.state.value.statusText.startsWith("蓝牙") -> client.state.value.statusText
            client.stopped -> "已紧急停止 · 联机保留\n解除后需要对方重新启动"
            client.state.value.statusText.contains("归零") -> client.state.value.statusText
            else -> "对方可控制本机设备\n切到后台可通过悬浮窗紧急停止"
        }
        releaseButton?.visibility=if(client.stopped) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        guardDialog?.dismiss()
        guardDialog=null
        super.onDestroy()
    }

    private var heartDialog: HeartDialog? = null

    private var pulse:PulseDialog?=null
    private var tug:TugDialog?=null
    override fun onPause() {
        pulse?.background()
        tug?.background()
        heartDialog?.dismiss()
        heartDialog = null
        if (edgeingActive || currentTab == HomeTab.EDGEING) {
            stopEdgeing("App 已切到后台，寸止模式已归零")
        }
        if (traditionalActive) {
            stopTraditional("App 已切到后台，控制台已归零")
        }
        if (currentTab == HomeTab.GAME) {
            resetGameOnLeave("App 已切到后台，本局已结束")
            resetSnakeOnLeave("App 已切到后台，本局已中止")
            resetMatch3OnLeave("App 已切到后台，本局已中止")
            resetFlapOnLeave("App 已切到后台，本局已中止")
            resetJumpOnLeave("App 已切到后台，本局已中止")
        }
        app.controlUiVisible.value=false
        super.onPause()
    }

    // ============================================================ 战绩记录
    private fun addRecord(project: String, startAt: Long, outcome: String) {
        app.history.finish(project,startAt,outcome)
    }

    private fun startGameRecord(project: String) {
        gameRecordStart = app.history.begin()
        gameRecordProject = project
        gameRecordMeta.clear()
    }

    private fun finishGameRecordSimple(outcome: String) {
        val start = gameRecordStart
        if (start == 0L) return
        gameRecordStart = 0L
        addRecord(gameRecordProject.ifEmpty { "小游戏" }, start, outcome)
    }

    /** 小游戏自然结束/JS 主动停止：读取页面快照（各游戏暴露的 BoboX.getState()）生成结局摘要。 */
    private fun finishGameRecordFromWeb(web: WebView, fallbackReason: String) {
        val start = gameRecordStart
        if (start == 0L) return
        val project = gameRecordProject.ifEmpty { "小游戏" }
        gameRecordStart = 0L
        val js = "(function(){try{var names=['BoboSnake','BoboMatch3','BoboFlap','BoboJump'];for(var i=0;i<names.length;i++){var b=window[names[i]];if(b&&typeof b.getState==='function'){return JSON.stringify(b.getState());}}return '';}catch(e){return '';}})()"
        web.evaluateJavascript(js) { raw ->
            val outcome = summarizeGameSnapshot(project, raw, fallbackReason)
            addRecord(project, start, outcome)
        }
    }

    private fun summarizeGameSnapshot(project: String, raw: String?, fallback: String): String {
        val decoded = try {
            (org.json.JSONTokener(raw ?: "").nextValue() as? String) ?: ""
        } catch (_: Exception) {
            ""
        }
        val root = try {
            if (decoded.isBlank()) null else JSONObject(decoded)
        } catch (_: Exception) {
            null
        }
        val r = root?.optJSONObject("result") ?: return "已结束 · $fallback"
        val type = r.optString("type", "")
        if (type == "abort") return "中止 · ${r.optString("reason", fallback).ifBlank { fallback }}"
        return when (project) {
            "小游戏·贪吃蛇·体温" -> when (type) {
                "molt" -> "蜕皮结算 · 长度 ${r.optInt("len")} · 红${r.optInt("red")}/金${r.optInt("gold")}/冰${r.optInt("ice")}"
                "burst" -> "爆表 · 坚持 ${PlayRecordStore.formatDuration(r.optLong("durationMs"))} · 长度 ${r.optInt("len")} · 红${r.optInt("red")}/金${r.optInt("gold")}/冰${r.optInt("ice")}"
                "cold" -> "受凉结束 · 长度 ${r.optInt("len")} · 红${r.optInt("red")}/金${r.optInt("gold")}/冰${r.optInt("ice")}"
                else -> "已结束 · $fallback"
            }
            "小游戏·消消乐·回甘" -> when (type) {
                "seal" -> "封罐结算 · H ${r.optInt("H")} · G ${r.optInt("G")} · 总计 ${r.optInt("total")}"
                "burst" -> "爆表 · H ${r.optInt("preH")} · G ${r.optInt("G")} · 爆表 ${r.optInt("burstSec")} 秒"
                else -> "已结束 · $fallback"
            }
            "小游戏·扑翅·高度驱动" -> when (type) {
                "seal" -> "安全落地 · 穿过 ${r.optInt("N")} 管 · ${if (r.optString("mode") == "hardcore") "硬核版" else "标准版"}"
                "burst" -> "爆表 · 穿过 ${r.optInt("N")} 管 · 爆表 ${r.optInt("burstSec")} 秒"
                "cold" -> "受凉结束 · 穿过 0 管"
                else -> "已结束 · $fallback"
            }
            "小游戏·跳一跳·蓄力" -> when (type) {
                "burst" -> "爆表 · 第 ${r.optInt("N")} 跳 · 爆表 ${r.optInt("burstSec")} 秒"
                "close" -> "收手结算 · 第 ${r.optInt("N")} 跳"
                "cold" -> "受凉结束 · 第 0 跳"
                else -> "已结束 · $fallback"
            }
            else -> "已结束 · $fallback"
        }
    }

    private fun bindViews() {
        rootScroll = findViewById(R.id.rootScroll)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        updateStatus = findViewById(R.id.updateStatus)
        navConnect = findViewById(R.id.navConnect)
        navAudio = findViewById(R.id.navAudio)
        navEdgeing = findViewById(R.id.navEdgeing)
        navTraditional = findViewById(R.id.navTraditional)
        navGame = findViewById(R.id.navGame)
        navRecord = findViewById(R.id.navRecord)
        navLabelConnect = findViewById(R.id.navLabelConnect)
        navLabelAudio = findViewById(R.id.navLabelAudio)
        navLabelEdgeing = findViewById(R.id.navLabelEdgeing)
        navLabelTraditional = findViewById(R.id.navLabelTraditional)
        navLabelGame = findViewById(R.id.navLabelGame)
        navLabelRecord = findViewById(R.id.navLabelRecord)
        navIndConnect = findViewById(R.id.navIndConnect)
        navIndAudio = findViewById(R.id.navIndAudio)
        navIndEdgeing = findViewById(R.id.navIndEdgeing)
        navIndTraditional = findViewById(R.id.navIndTraditional)
        navIndGame = findViewById(R.id.navIndGame)
        navIndRecord = findViewById(R.id.navIndRecord)
        pageRecord = findViewById(R.id.pageRecord)
        navBatteryIcon = findViewById(R.id.navBatteryIcon)
        navBatteryText = findViewById(R.id.navBatteryText)
        modeRow = findViewById(R.id.modeRow)
        cardCapture = findViewById(R.id.cardCapture)
        cardLive = findViewById(R.id.cardLive)
        cardMapping = findViewById(R.id.cardMapping)
        cardHowTo = findViewById(R.id.cardHowTo)
        pageGame = findViewById(R.id.pageGame)
        gameMenu = findViewById(R.id.gameMenu)
        pageMole = findViewById(R.id.pageMole)
        pageSnake = findViewById(R.id.pageSnake)
        pageMatch3 = findViewById(R.id.pageMatch3)
        pageFlap = findViewById(R.id.pageFlap)
        pageJump = findViewById(R.id.pageJump)
        pageTraditional = findViewById(R.id.pageTraditional)
        pageEdgeing = findViewById(R.id.pageEdgeing)
        edgeingStatus = findViewById(R.id.edgeingStatus)
        edgeingWebView = findViewById(R.id.edgeingWebView)
        edgeingFrame = findViewById(R.id.edgeingFrame)
        edgeingMask = findViewById(R.id.edgeingMask)
        edgeingMaskText = findViewById(R.id.edgeingMaskText)
        btnGameMole = findViewById(R.id.btnGameMole)
        btnGameSnake = findViewById(R.id.btnGameSnake)
        btnMoleBack = findViewById(R.id.btnMoleBack)
        btnSnakeBack = findViewById(R.id.btnSnakeBack)
        btnGameMatch3 = findViewById(R.id.btnGameMatch3)
        btnMatch3Back = findViewById(R.id.btnMatch3Back)
        btnGameFlap = findViewById(R.id.btnGameFlap)
        btnFlapBack = findViewById(R.id.btnFlapBack)
        btnGameJump = findViewById(R.id.btnGameJump)
        btnJumpBack = findViewById(R.id.btnJumpBack)
        headerTitle = findViewById(R.id.headerTitle)

        seekGameSuction = findViewById(R.id.seekGameSuction)
        seekGameVibration = findViewById(R.id.seekGameVibration)
        seekGameElectric = findViewById(R.id.seekGameElectric)
        seekGamePenalty = findViewById(R.id.seekGamePenalty)
        seekGamePenaltyTime = findViewById(R.id.seekGamePenaltyTime)
        valGameSuction = findViewById(R.id.valGameSuction)
        valGameVibration = findViewById(R.id.valGameVibration)
        valGameElectric = findViewById(R.id.valGameElectric)
        valGamePenalty = findViewById(R.id.valGamePenalty)
        valGamePenaltyTime = findViewById(R.id.valGamePenaltyTime)
        gameReadyStatus = findViewById(R.id.gameReadyStatus)
        gameWebView = findViewById(R.id.gameWebView)

        seekSnakeDSuction = findViewById(R.id.seekSnakeDSuction)
        seekSnakePSuction = findViewById(R.id.seekSnakePSuction)
        seekSnakeDVibration = findViewById(R.id.seekSnakeDVibration)
        seekSnakePVibration = findViewById(R.id.seekSnakePVibration)
        seekSnakeCElectric = findViewById(R.id.seekSnakeCElectric)
        seekSnakePenaltyTime = findViewById(R.id.seekSnakePenaltyTime)
        valSnakeDSuction = findViewById(R.id.valSnakeDSuction)
        valSnakePSuction = findViewById(R.id.valSnakePSuction)
        valSnakeDVibration = findViewById(R.id.valSnakeDVibration)
        valSnakePVibration = findViewById(R.id.valSnakePVibration)
        valSnakeCElectric = findViewById(R.id.valSnakeCElectric)
        valSnakePenaltyTime = findViewById(R.id.valSnakePenaltyTime)
        checkSnakeElectric = findViewById(R.id.checkSnakeElectric)
        snakeReadyStatus = findViewById(R.id.snakeReadyStatus)
        snakeWebView = findViewById(R.id.snakeWebView)

        seekM3DSuction = findViewById(R.id.seekM3DSuction)
        seekM3PSuction = findViewById(R.id.seekM3PSuction)
        seekM3DVibration = findViewById(R.id.seekM3DVibration)
        seekM3PVibration = findViewById(R.id.seekM3PVibration)
        seekM3CElectric = findViewById(R.id.seekM3CElectric)
        valM3DSuction = findViewById(R.id.valM3DSuction)
        valM3PSuction = findViewById(R.id.valM3PSuction)
        valM3DVibration = findViewById(R.id.valM3DVibration)
        valM3PVibration = findViewById(R.id.valM3PVibration)
        valM3CElectric = findViewById(R.id.valM3CElectric)
        checkM3Electric = findViewById(R.id.checkM3Electric)
        checkM3Inventory = findViewById(R.id.checkM3Inventory)
        checkM3Caramel = findViewById(R.id.checkM3Caramel)
        match3ReadyStatus = findViewById(R.id.match3ReadyStatus)
        match3WebView = findViewById(R.id.match3WebView)

        seekFlapDSuction = findViewById(R.id.seekFlapDSuction)
        seekFlapPSuction = findViewById(R.id.seekFlapPSuction)
        seekFlapDVibration = findViewById(R.id.seekFlapDVibration)
        seekFlapPVibration = findViewById(R.id.seekFlapPVibration)
        seekFlapCElectric = findViewById(R.id.seekFlapCElectric)
        seekFlapBurstSeconds = findViewById(R.id.seekFlapBurstSeconds)
        valFlapDSuction = findViewById(R.id.valFlapDSuction)
        valFlapPSuction = findViewById(R.id.valFlapPSuction)
        valFlapDVibration = findViewById(R.id.valFlapDVibration)
        valFlapPVibration = findViewById(R.id.valFlapPVibration)
        valFlapCElectric = findViewById(R.id.valFlapCElectric)
        valFlapBurstSeconds = findViewById(R.id.valFlapBurstSeconds)
        checkFlapElectric = findViewById(R.id.checkFlapElectric)
        radioFlapMode = findViewById(R.id.radioFlapMode)
        radioFlapStandard = findViewById(R.id.radioFlapStandard)
        radioFlapHardcore = findViewById(R.id.radioFlapHardcore)
        btnFlapT5 = findViewById(R.id.btnFlapT5)
        btnFlapT10 = findViewById(R.id.btnFlapT10)
        btnFlapT15 = findViewById(R.id.btnFlapT15)
        btnFlapT20 = findViewById(R.id.btnFlapT20)
        flapReadyStatus = findViewById(R.id.flapReadyStatus)
        flapWebView = findViewById(R.id.flapWebView)

        seekJumpDSuction = findViewById(R.id.seekJumpDSuction)
        seekJumpPSuction = findViewById(R.id.seekJumpPSuction)
        seekJumpDVibration = findViewById(R.id.seekJumpDVibration)
        seekJumpPVibration = findViewById(R.id.seekJumpPVibration)
        seekJumpCElectric = findViewById(R.id.seekJumpCElectric)
        seekJumpBaseT = findViewById(R.id.seekJumpBaseT)
        seekJumpBurstT = findViewById(R.id.seekJumpBurstT)
        valJumpDSuction = findViewById(R.id.valJumpDSuction)
        valJumpPSuction = findViewById(R.id.valJumpPSuction)
        valJumpDVibration = findViewById(R.id.valJumpDVibration)
        valJumpPVibration = findViewById(R.id.valJumpPVibration)
        valJumpCElectric = findViewById(R.id.valJumpCElectric)
        valJumpBaseT = findViewById(R.id.valJumpBaseT)
        valJumpBurstT = findViewById(R.id.valJumpBurstT)
        checkJumpElectric = findViewById(R.id.checkJumpElectric)
        checkJumpDwell = findViewById(R.id.checkJumpDwell)
        checkJumpTick = findViewById(R.id.checkJumpTick)
        radioJumpMode = findViewById(R.id.radioJumpMode)
        radioJumpStandard = findViewById(R.id.radioJumpStandard)
        radioJumpHardcore = findViewById(R.id.radioJumpHardcore)
        btnJumpBaseT2 = findViewById(R.id.btnJumpBaseT2)
        btnJumpBaseT4 = findViewById(R.id.btnJumpBaseT4)
        btnJumpBaseT6 = findViewById(R.id.btnJumpBaseT6)
        btnJumpBaseT8 = findViewById(R.id.btnJumpBaseT8)
        btnJumpBaseT10 = findViewById(R.id.btnJumpBaseT10)
        btnJumpBurstT5 = findViewById(R.id.btnJumpBurstT5)
        btnJumpBurstT10 = findViewById(R.id.btnJumpBurstT10)
        btnJumpBurstT15 = findViewById(R.id.btnJumpBurstT15)
        btnJumpBurstT20 = findViewById(R.id.btnJumpBurstT20)
        jumpReadyStatus = findViewById(R.id.jumpReadyStatus)
        jumpWebView = findViewById(R.id.jumpWebView)

        btnModeLocal = findViewById(R.id.btnModeLocal)
        btnModeRemote = findViewById(R.id.btnModeRemote)

        cardLocal = findViewById(R.id.cardLocal)
        localPill = findViewById(R.id.localPill)
        localStatus = findViewById(R.id.localStatus)
        btnBleScan = findViewById(R.id.btnBleScan)
        btnBleDisconnect = findViewById(R.id.btnBleDisconnect)
        scanList = findViewById(R.id.scanList)

        cardRemote = findViewById(R.id.cardRemote)
        editToken = findViewById(R.id.editToken)
        btnConnect = findViewById(R.id.btnConnect)
        connDetail = findViewById(R.id.connDetail)

        badgeConn = findViewById(R.id.badgeConn)
        badgeDevice = findViewById(R.id.badgeDevice)
        badgeCapture = findViewById(R.id.badgeCapture)
        warningBanner = findViewById(R.id.warningBanner)

        btnSystemCapture = findViewById(R.id.btnSystemCapture)
        btnMicCapture = findViewById(R.id.btnMicCapture)
        btnOverlayPerm = findViewById(R.id.btnOverlayPerm)
        overlayStatus = findViewById(R.id.overlayStatus)
        captureStatus = findViewById(R.id.captureStatus)

        liveSuction = findViewById(R.id.liveSuction)
        liveVibration = findViewById(R.id.liveVibration)
        liveElectric = findViewById(R.id.liveElectric)
        barSuction = findViewById(R.id.barSuction)
        barVibration = findViewById(R.id.barVibration)
        barElectric = findViewById(R.id.barElectric)
        btnStopAll = findViewById(R.id.btnStopAll)

        seekSens = findViewById(R.id.seekSens)
        sensValue = findViewById(R.id.sensValue)
        btnDriveBoth = findViewById(R.id.btnDriveBoth)
        btnDriveLoud = findViewById(R.id.btnDriveLoud)
        btnDriveFreq = findViewById(R.id.btnDriveFreq)
        driveHint = findViewById(R.id.driveHint)
        switchSuction = findViewById(R.id.switchSuction)
        switchVibration = findViewById(R.id.switchVibration)
        switchElectric = findViewById(R.id.switchElectric)
        seekMaxSuction = findViewById(R.id.seekMaxSuction)
        seekMaxVibration = findViewById(R.id.seekMaxVibration)
        seekMaxElectric = findViewById(R.id.seekMaxElectric)
        valMaxSuction = findViewById(R.id.valMaxSuction)
        valMaxVibration = findViewById(R.id.valMaxVibration)
        valMaxElectric = findViewById(R.id.valMaxElectric)
        rowMaxSuction = findViewById(R.id.rowMaxSuction)
        rowMaxVibration = findViewById(R.id.rowMaxVibration)
        rowMaxElectric = findViewById(R.id.rowMaxElectric)
        electricWarning = findViewById(R.id.electricWarning)

        traditionalStatus = findViewById(R.id.traditionalStatus)
        traditionalLiveOut = findViewById(R.id.traditionalLiveOut)
        btnTraditionalStop = findViewById(R.id.btnTraditionalStop)
        btnTraditionalCustomTab = findViewById(R.id.btnTraditionalCustomTab)
        btnTraditionalPresetTab = findViewById(R.id.btnTraditionalPresetTab)
        panelTraditionalCustom = findViewById(R.id.panelTraditionalCustom)
        panelTraditionalPreset = findViewById(R.id.panelTraditionalPreset)
        seekTraditionalSuctionStrength = findViewById(R.id.seekTraditionalSuctionStrength)
        seekTraditionalVibrationStrength = findViewById(R.id.seekTraditionalVibrationStrength)
        seekTraditionalElectricStrength = findViewById(R.id.seekTraditionalElectricStrength)
        seekTraditionalSuctionFreq = findViewById(R.id.seekTraditionalSuctionFreq)
        seekTraditionalVibrationFreq = findViewById(R.id.seekTraditionalVibrationFreq)
        valTraditionalSuctionStrength = findViewById(R.id.valTraditionalSuctionStrength)
        valTraditionalVibrationStrength = findViewById(R.id.valTraditionalVibrationStrength)
        valTraditionalElectricStrength = findViewById(R.id.valTraditionalElectricStrength)
        valTraditionalSuctionFreq = findViewById(R.id.valTraditionalSuctionFreq)
        valTraditionalVibrationFreq = findViewById(R.id.valTraditionalVibrationFreq)
        btnTraditionalCustomToggle = findViewById(R.id.btnTraditionalCustomToggle)
        presetSuction = findViewById(R.id.presetSuction)
        presetVibration = findViewById(R.id.presetVibration)
        presetElectric = findViewById(R.id.presetElectric)
        traditionalPresetGrid = findViewById(R.id.traditionalPresetGrid)
    }

    // ============================================================ 控制台（自定义 / 预设）
    private var script: ScriptPlayer? = null
    private var exportData = ""
    private var fileReceiver: ((String)->Unit)? = null
    private val importScript = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val receiver = fileReceiver
        fileReceiver = null
        if (uri != null && receiver != null) {
            kotlin.concurrent.thread {
                val data = runCatching { checkNotNull(contentResolver.openInputStream(uri)).scriptText() }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) data.onSuccess(receiver).onFailure { toast("文件读取失败或超过 1 MB") }
                }
            }
        }
    }
    private val exportScript = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) runCatching {
            checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(exportData.toByteArray()) }
        }.onSuccess { toast("已导出剧本") }.onFailure { toast("导出失败") }
    }

    private fun setupTraditionalUi() {
        for ((button, panel) in listOf(
            R.id.settingsJump to R.id.optionsJump,
            R.id.settingsFlap to R.id.optionsFlap,
            R.id.settingsMatch3 to R.id.optionsMatch3,
            R.id.settingsMole to R.id.optionsMole,
            R.id.settingsSnake to R.id.optionsSnake
        )) {
            val card = findViewById<View>(panel)
            findViewById<MaterialButton>(button).apply {
                setOnClickListener {
                    val expand = card.visibility != View.VISIBLE
                    card.visibility = if (expand) View.VISIBLE else View.GONE
                    text = if (expand) "收起设置  ▴" else "游戏设置  ▾"
                }
            }
        }
        findViewById<View>(R.id.openScript).setOnClickListener {
            if (traditionalActive) stopTraditional("进入剧本模式，已归零")
            ScriptEditor(this, traditionalModes, { name, data ->
                exportData = data
                exportScript.launch("$name.json")
            }, { receiver ->
                fileReceiver = receiver
                importScript.launch(arrayOf("*/*"))
            }, { player ->
                val error = traditionalInvalidReason()
                if (error != null || traditionalActive || edgeingActive) {
                    toast(error ?: "请先停止其他模式")
                    false
                } else {
                    player.silence = {
                        if (script === player) {
                            if(app.controlMode.value==ControlMode.REMOTE) client.manual(TraditionalLevels.ZERO,0) else app.ble.snakeOutput(0, 0, 0)
                            traditionalLastLevels = null
                        }
                    }
                    script = player
                    if(app.controlMode.value==ControlMode.REMOTE) client.beginManual()
                    traditionalActive = true
                    traditionalKind = TraditionalKind.PRESET
                    traditionalRecordStart = app.history.begin()
                    traditionalRecordName = "剧本·" + player.title
                    traditionalStatusMessage = traditionalRecordName
                    if(app.controlMode.value==ControlMode.LOCAL) app.ble.snakeBegin()
                    player.start = SystemClock.elapsedRealtime()
                    scheduleTraditionalTick(20)
                    true
                }
            }, { if (script != null) stopTraditional("剧本已停止") }).show()
        }

        val cfg = app.traditionalConfig.config
        seekTraditionalSuctionStrength.progress = cfg.customSuction
        seekTraditionalVibrationStrength.progress = cfg.customVibration
        seekTraditionalElectricStrength.progress = cfg.customElectric
        seekTraditionalSuctionFreq.progress = cfg.customSuctionFreq
        seekTraditionalVibrationFreq.progress = cfg.customVibrationFreq
        presetSuction.progress = cfg.presetSuction
        presetVibration.progress = cfg.presetVibration
        traditionalPanel = TraditionalPanel.CUSTOM
        refreshTraditionalConfigLabels()
        try {
            findViewById<MaterialButton>(R.id.addWavePreset).setOnClickListener { editWave(null) }
            findViewById<View>(R.id.importWavePreset).setOnClickListener { importWaveCode() }
            findViewById<View>(R.id.exportWavePreset).setOnClickListener { exportWaveCode() }
            reloadPresets()
        } catch (e: Exception) {
            Log.e(TAG, "traditional modes load failed", e)
            traditionalStatusMessage = "预设参数加载失败：${e.message}"
        }
        onSeek(seekTraditionalSuctionStrength) { applyTraditionalConfigFromUi() }
        onSeek(seekTraditionalVibrationStrength) { applyTraditionalConfigFromUi() }
        onSeek(seekTraditionalElectricStrength) { applyTraditionalConfigFromUi() }
        onSeek(seekTraditionalSuctionFreq) { applyTraditionalConfigFromUi() }
        onSeek(seekTraditionalVibrationFreq) { applyTraditionalConfigFromUi() }
        // 竖排强度条是 rotation=270 的横向 SeekBar：拖动方向在屏幕上表现为竖向，
        // 默认会被外层 ScrollView 当成翻页手势抢走。触摸期间禁止外层拦截，松手/取消后恢复可翻页。
        val verticalBars = listOf(
            seekTraditionalSuctionStrength,
            seekTraditionalVibrationStrength,
            seekTraditionalElectricStrength,
        )
        verticalBars.forEach { bar ->
            bar.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        rootScroll.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        rootScroll.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
        fun bindPreset(bar: SeekBar, label: Int) {
            val value = findViewById<TextView>(label)
            value.text = bar.progress.toString()
            onSeek(bar) {
                value.text = bar.progress.toString()
                if (bar != presetElectric) {
                    val store = app.traditionalConfig
                    store.update(store.config.copy(presetSuction = presetSuction.progress, presetVibration = presetVibration.progress))
                }
                if (traditionalKind == TraditionalKind.PRESET) scheduleTraditionalTick(0)
            }
        }
        bindPreset(presetSuction, R.id.presetSuctionValue)
        bindPreset(presetVibration, R.id.presetVibrationValue)
        bindPreset(presetElectric, R.id.presetElectricValue)
        btnTraditionalCustomTab.setOnClickListener { switchTraditionalPanel(TraditionalPanel.CUSTOM) }
        btnTraditionalPresetTab.setOnClickListener { switchTraditionalPanel(TraditionalPanel.PRESET) }
        btnTraditionalCustomToggle.setOnClickListener {
            if (traditionalActive && traditionalKind == TraditionalKind.CUSTOM) {
                stopTraditional("自定义模式已结束")
            } else {
                startTraditionalCustom()
            }
        }
        btnTraditionalStop.setOnClickListener {
            if (traditionalActive) stopTraditional("已立即停止并归零", toast = true)
        }
        refreshTraditionalUi(force = true)
    }

    private fun exportWaveCode() {
        if (traditionalActive) stopTraditional("导出预设，输出已归零")
        val waves = WaveStore(this).load()
        if (waves.isEmpty()) {
            MaterialAlertDialogBuilder(this).setTitle("导出预设")
                .setMessage("还没有自定义预设。新建并保存后，就能复制预设码。")
                .setPositiveButton("新建预设") { _, _ -> editWave(null) }
                .setNegativeButton("取消", null).show()
            return
        }
        MaterialAlertDialogBuilder(this).setTitle("选择要导出的自定义预设")
            .setItems(waves.map { it.title }.toTypedArray()) { _, index ->
                val wave = waves[index]
                val code = WaveCode.encode(wave)
                val field = TextView(this).apply {
                    text = code
                    textSize = 14f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setPadding(dp(24),dp(16),dp(24),dp(8))
                }
                MaterialAlertDialogBuilder(this).setTitle("预设码 · " + wave.title)
                    .setView(field)
                    .setPositiveButton("复制预设码") { _, _ ->
                        getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText("预设码",code))
                        toast("预设码已复制")
                    }
                    .setNeutralButton("分享") { _, _ ->
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type="text/plain"
                            putExtra(Intent.EXTRA_TEXT,code)
                        },"分享预设码"))
                    }
                    .setNegativeButton("关闭",null).show()
            }.setNegativeButton("取消",null).show()
    }

    private fun importWaveCode() {
        if (traditionalActive) stopTraditional("导入预设，输出已归零")
        val input = android.widget.EditText(this).apply {
            hint = "粘贴 WAVE1- 开头的预设码"
            minLines = 3
            maxLines = 6
            textSize = 15f
            filters = arrayOf(android.text.InputFilter.LengthFilter(1024))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val form = android.widget.FrameLayout(this).apply {
            setPadding(dp(22),dp(8),dp(22),0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("导入预设")
            .setView(form).setNegativeButton("取消",null)
            .setNeutralButton("粘贴",null).setPositiveButton("下一步",null).show()
        dialog.getButton(-3).setOnClickListener {
            val clip = getSystemService(android.content.ClipboardManager::class.java).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
            if (text.isNullOrBlank()) toast("剪贴板中没有预设码") else input.setText(text)
        }
        dialog.getButton(-1).setOnClickListener {
            val store = WaveStore(this)
            val wave = runCatching { WaveCode.decode(input.text.toString(),store.nextId()) }.getOrNull()
            if (wave == null) {
                input.error = "预设码无效或不完整，请重新复制"
                input.requestFocus()
                return@setOnClickListener
            }
            val names = traditionalModes.map { it.name }.toSet()
            var name = wave.title
            var index = 2
            while (name in names) {
                val suffix = " (" + index++ + ")"
                name = wave.title.take(16-suffix.length).trimEnd { it.isHighSurrogate() || it.isWhitespace() } + suffix
            }
            val summary = listOf("吮吸","震动","微电流").zip(wave.tracks).joinToString("\n") { (label,t) ->
                "$label　${t.shape.label}　振幅 ${t.amplitude}%"
            }
            MaterialAlertDialogBuilder(this).setTitle("导入为「$name」")
                .setMessage("单轮 ${wave.span/1000.0} 秒\n$summary\n\n将新增一条自定义预设，不会自动播放。")
                .setNegativeButton("返回",null)
                .setPositiveButton("确认导入") { _, _ ->
                    store.save(wave.copy(title=name))
                    reloadPresets()
                    refreshTraditionalUi(force=true)
                    dialog.dismiss()
                    toast("已导入「$name」")
                }.show()
        }
    }

    private fun editWave(wave: WavePreset?) {
        if (traditionalActive) stopTraditional("编辑预设，输出已归零")
        val names = traditionalModes.filter { it.id != wave?.id }.map { it.name }.toSet()
        WaveEditor(this, wave, names, presetLimits()) {
            reloadPresets()
            refreshTraditionalUi(force = true)
        }.show()
    }

    private fun reloadPresets() {
        traditionalModes = WaveStore(this).load().map { it.mode() } + TraditionalModes.load(this)
        buildTraditionalPresetButtons()
    }

    private fun buildTraditionalPresetButtons() {
        traditionalPresetGrid.removeAllViews()
        traditionalPresetButtons.clear()
        val margin = dp(3)
        val wideScreen = resources.configuration.screenWidthDp >= 600
        for (mode in traditionalModes) {
            val b = MaterialButton(this)
            b.text = if (mode.wave == null) mode.name else "✎  ${mode.name}"
            b.textSize = if (wideScreen) 13f else 10.5f
            b.maxLines = 3
            b.isAllCaps = false
            b.gravity = Gravity.CENTER
            b.setPadding(dp(2), dp(2), dp(2), dp(2))
            b.insetTop = 0
            b.insetBottom = 0
            b.cornerRadius = dp(11)
            b.minimumWidth = 0
            b.minimumHeight = 0
            b.setIncludeFontPadding(false)
            b.setLineSpacing(0f, 1.0f)
            b.setTextColor(ContextCompat.getColor(this, R.color.text))
            b.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.control_surface))
            b.contentDescription = "${mode.id} ${mode.name}"
            val lp = GridLayout.LayoutParams()
            lp.width = 0
            lp.height = dp(52)
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            lp.rowSpec = GridLayout.spec(GridLayout.UNDEFINED)
            lp.setMargins(margin, margin, margin, margin)
            b.layoutParams = lp
            b.setOnClickListener { onTraditionalPresetClicked(mode) }
            b.setOnLongClickListener {
                val dialog = MaterialAlertDialogBuilder(this)
                    .setTitle("${mode.name} · 波形预览")
                    .setView(PresetWaveView(this, mode, presetLimits()))
                    .setPositiveButton("关闭", null)
                mode.wave?.let { wave ->
                    dialog.setNeutralButton("编辑") { _, _ -> editWave(wave) }
                }
                if (traditionalActive) {
                    dialog.setNegativeButton("立即停止并归零") { _, _ -> stopTraditional("已停止并归零") }
                }
                dialog.show()
                true
            }
            traditionalPresetGrid.addView(b)
            traditionalPresetButtons[mode.id] = b
        }
    }

    private fun refreshTraditionalConfigLabels() {
        val c = app.traditionalConfig.config
        valTraditionalSuctionStrength.text = c.customSuction.toString()
        valTraditionalVibrationStrength.text = c.customVibration.toString()
        valTraditionalElectricStrength.text = c.customElectric.toString()
        valTraditionalSuctionFreq.text = TraditionalCustomEngine.frequencyLabel(c.customSuctionFreq)
        valTraditionalVibrationFreq.text = TraditionalCustomEngine.frequencyLabel(c.customVibrationFreq)
    }

    private fun applyTraditionalConfigFromUi() {
        if (traditionalConfigSyncing) return
        val old = app.traditionalConfig.config
        val newCfg = old.copy(
            customSuction = seekTraditionalSuctionStrength.progress.coerceIn(0, 100),
            customVibration = seekTraditionalVibrationStrength.progress.coerceIn(0, 100),
            customElectric = seekTraditionalElectricStrength.progress.coerceIn(0, 100),
            customSuctionFreq = seekTraditionalSuctionFreq.progress.coerceIn(0, 100),
            customVibrationFreq = seekTraditionalVibrationFreq.progress.coerceIn(0, 100),
        )
        app.traditionalConfig.update(newCfg)
        refreshTraditionalConfigLabels()
        refreshTraditionalUi(force = true)
    }

    private fun switchTraditionalPanel(panel: TraditionalPanel) {
        if (traditionalPanel == panel) return
        traditionalPanel = panel
        if (!traditionalActive) traditionalStatusMessage = ""
        refreshTraditionalUi(force = true)
    }

    private fun traditionalInvalidReason(): String? {
        val s = app.controlSnapshot.value
        val c = app.captureState.value
        return when {
            currentTab != HomeTab.TRADITIONAL -> "已离开控制台，输出已归零"
            !s.linkConnected || !s.deviceReady || (s.mode==ControlMode.LOCAL && app.ble.state.value.conn!=BleConnState.READY) ->
                "请先直连蓝牙或作为控制方加入联机"
            c.running || c.starting -> "声控采集运行中，请先停止采集后再使用控制台"
            gameActive || snakeActive || match3Active || flapActive || jumpActive -> "小游戏运行中，请先结束小游戏"
            else -> null
        }
    }

    private fun canStartTraditional(): Boolean =
        currentTab == HomeTab.TRADITIONAL && traditionalInvalidReason() == null

    private fun updatePresetButtonStyles(canStart: Boolean) {
        val accent = ContextCompat.getColor(this, R.color.accent)
        val inactiveBg = ContextCompat.getColor(this, R.color.control_surface)
        val activeText = ContextCompat.getColor(this, R.color.on_accent)
        val textColor = ContextCompat.getColor(this, R.color.text)
        for ((id, b) in traditionalPresetButtons) {
            val active = traditionalActive && traditionalKind == TraditionalKind.PRESET && traditionalPresetId == id
            val enabled = active || canStart || traditionalActive
            // 断开连接仍可长按预览，短按由 onTraditionalPresetClicked 校验连接。
            b.alpha = if (enabled) 1f else 0.82f
            b.backgroundTintList = ColorStateList.valueOf(if (active) accent else inactiveBg)
            b.setTextColor(if (active) activeText else textColor)
        }
    }

    private fun refreshTraditionalUi(force: Boolean = false) {
        if (!::traditionalStatus.isInitialized) return
        val reason = if (currentTab == HomeTab.TRADITIONAL) traditionalInvalidReason() else null
        val sig = listOf(
            traditionalActive, traditionalKind, traditionalPresetId, traditionalPanel,
            reason, currentTab,
            app.traditionalConfig.config,
        ).joinToString("|")
        if (!force && sig == traditionalUiSig) return
        traditionalUiSig = sig
        panelTraditionalCustom.visibility = if (traditionalPanel == TraditionalPanel.CUSTOM) View.VISIBLE else View.GONE
        panelTraditionalPreset.visibility = if (traditionalPanel == TraditionalPanel.PRESET) View.VISIBLE else View.GONE
        val accent = ContextCompat.getColor(this, R.color.accent)
        val inactiveBg = ContextCompat.getColor(this, R.color.control_surface)
        val activeText = ContextCompat.getColor(this, R.color.on_accent)
        val muted = ContextCompat.getColor(this, R.color.muted)
        val customSel = traditionalPanel == TraditionalPanel.CUSTOM
        btnTraditionalCustomTab.backgroundTintList = ColorStateList.valueOf(if (customSel) accent else inactiveBg)
        btnTraditionalPresetTab.backgroundTintList = ColorStateList.valueOf(if (!customSel) accent else inactiveBg)
        btnTraditionalCustomTab.setTextColor(if (customSel) activeText else muted)
        btnTraditionalPresetTab.setTextColor(if (!customSel) activeText else muted)
        btnTraditionalCustomTab.alpha = 1f
        btnTraditionalPresetTab.alpha = 1f

        val canStart = canStartTraditional()
        val customActive = traditionalActive && traditionalKind == TraditionalKind.CUSTOM
        btnTraditionalCustomToggle.text = if (customActive) "停止自定义模式" else "开始自定义模式"
        val customToggleEnabled = customActive || canStart
        btnTraditionalCustomToggle.isEnabled = customToggleEnabled
        btnTraditionalCustomToggle.alpha = if (customToggleEnabled) 1f else 0.42f
        btnTraditionalCustomToggle.backgroundTintList = ColorStateList.valueOf(
            if (customActive) ContextCompat.getColor(this, R.color.danger) else accent
        )
        btnTraditionalCustomToggle.setTextColor(if (customActive) Color.WHITE else activeText)
        btnTraditionalStop.isEnabled = traditionalActive
        btnTraditionalStop.alpha = if (traditionalActive) 1f else 0.42f
        updatePresetButtonStyles(canStart)

        traditionalStatus.text = if (traditionalActive) {
            traditionalStatusMessage.ifEmpty { "运行中…" }
        } else {
            val fallback = if (traditionalPanel == TraditionalPanel.CUSTOM) {
                "未运行。调整强度/频率后点击「开始自定义模式」。"
            } else {
                "点按预设开始循环，再点同一预设停止。"
            }
            reason ?: traditionalStatusMessage.ifEmpty { fallback }
        }
        if (!traditionalActive) {
            traditionalLiveOut.text = "实时输出　吮吸 0% / 震动 0% / 微电流 0%"
        }
    }

    private fun scheduleTraditionalTick(delayMs: Long = 20L) {
        traditionalHandler.removeCallbacks(traditionalTickRunnable)
        traditionalTickScheduled = true
        traditionalHandler.postDelayed(traditionalTickRunnable, delayMs)
    }

    private fun stopTraditionalOutputOnly() {
        traditionalHandler.removeCallbacks(traditionalTickRunnable)
        traditionalTickScheduled = false
        finishTraditionalRecord("已结束")
        traditionalActive = false
        val ended = script
        script = null
        ended?.finished?.invoke(traditionalStatusMessage)
        traditionalKind = null
        traditionalPresetId = null
        traditionalRuntime = null
        traditionalLastLevels = null
        if(app.controlMode.value==ControlMode.REMOTE) client.stopAudio() else app.ble.stopGame()
    }

    private fun stopTraditional(message: String, toast: Boolean = false) {
        val wasScript = script != null
        val wasActive = traditionalActive
        if (wasActive) {
            traditionalStatusMessage = message
            finishTraditionalRecord(message)
            stopTraditionalOutputOnly()
            Log.i(TAG, "traditional stop: $message")
        }
        if (!wasScript) presetElectric.progress = 0
        traditionalStatusMessage = message
        traditionalLiveOut.text = "实时输出　吮吸 0% / 震动 0% / 微电流 0%"
        refreshTraditionalUi(force = true)
        if (toast) this.toast(message)
    }

    private fun startTraditionalCustom() {
        if (traditionalActive && traditionalKind == TraditionalKind.CUSTOM) {
            stopTraditional("自定义模式已结束")
            return
        }
        if (!canStartTraditional() && !traditionalActive) {
            val why = traditionalInvalidReason() ?: "当前无法开始自定义模式"
            toast(why)
            refreshTraditionalUi(force = true)
            return
        }
        if (traditionalActive) stopTraditionalOutputOnly()
        val now = SystemClock.elapsedRealtime()
        val cfg = app.traditionalConfig.config
        traditionalRecordStart = app.history.begin()
        traditionalRecordName = "控制台·自定义"
        if(app.controlMode.value==ControlMode.REMOTE) client.beginManual()
        traditionalActive = true
        traditionalKind = TraditionalKind.CUSTOM
        traditionalPresetId = null
        traditionalRuntime = null
        traditionalCustomStartMs = now
        traditionalLastLevels = null
        traditionalLastTextMs = 0L
        traditionalStatusMessage = "自定义模式运行中 · 强度/频率调整实时生效"
        if(app.controlMode.value==ControlMode.LOCAL) app.ble.snakeBegin()
        Log.i(
            TAG,
            "traditional start kind=custom S=${cfg.customSuction} V=${cfg.customVibration} E=${cfg.customElectric} Sfreq=${cfg.customSuctionFreq} Vfreq=${cfg.customVibrationFreq}",
        )
        scheduleTraditionalTick(20)
        refreshTraditionalUi(force = true)
    }

    private fun onTraditionalPresetClicked(mode: TraditionalMode) {
        val now = SystemClock.elapsedRealtime()
        if (traditionalActive && traditionalKind == TraditionalKind.PRESET && traditionalPresetId == mode.id) {
            stopTraditional("预设已结束：${mode.name}")
            return
        }
        if (!canStartTraditional() && !traditionalActive) {
            val why = traditionalInvalidReason() ?: "当前无法开始预设模式"
            toast(why)
            refreshTraditionalUi(force = true)
            return
        }
        if (traditionalActive) stopTraditionalOutputOnly()
        val rt = PresetRuntime(mode, now)
        traditionalRecordStart = app.history.begin()
        app.history.preset(traditionalRecordStart,0,mode.name)
        traditionalRecordName = "控制台·${mode.name}"
        if(app.controlMode.value==ControlMode.REMOTE) client.beginManual()
        traditionalActive = true
        traditionalKind = TraditionalKind.PRESET
        traditionalPresetId = mode.id
        traditionalRuntime = rt
        traditionalLastLevels = null
        traditionalLastTextMs = 0L
        traditionalStatusMessage = "循环中 · ${mode.name}" +
            if (mode.description.isEmpty()) "" else " · ${mode.description}"
        if(app.controlMode.value==ControlMode.LOCAL) app.ble.snakeBegin()
        Log.i(TAG, "traditional start kind=preset id=${mode.id} name=${mode.name} loop=${mode.loop}")
        scheduleTraditionalTick(20)
        refreshTraditionalUi(force = true)
    }

    private fun finishTraditionalRecord(reason: String) {
        val start = traditionalRecordStart
        if (start == 0L) return
        traditionalRecordStart = 0L
        addRecord(traditionalRecordName.ifEmpty { "控制台" }, start, reason)
    }

    private fun tickTraditional() {
        if (!traditionalActive) return
        val reason = traditionalInvalidReason()
        if (reason != null) {
            stopTraditional(reason)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val lv: TraditionalLevels
        val playing = script
        if (playing != null) {
            val t = playing.position(now)
            if (t >= playing.total) {
                stopTraditional("剧本已完成，输出已归零")
                return
            }
            if (!playing.paused) {
                val index=playing.index(t)
                app.history.preset(traditionalRecordStart,index,playing.stages[index].mode?.name)
            }
            lv = if (playing.paused) TraditionalLevels.ZERO else playing.sample(t)
            playing.progress(t, lv)
        } else if (traditionalKind == TraditionalKind.CUSTOM) {
            lv = TraditionalCustomEngine.sample(traditionalCustomStartMs, now, app.traditionalConfig.config)
        } else {
            val rt = traditionalRuntime
            if (rt == null) {
                stopTraditional("预设运行状态丢失，已停止")
                return
            }
            lv = rt.sample(now, presetLimits())
        }
        val remote=app.controlMode.value==ControlMode.REMOTE
        if (lv != traditionalLastLevels || (remote && now-lastRemoteFrame>=180)) {
            traditionalLastLevels = lv
            Log.d(TAG, "traditional out${if (traditionalKind == TraditionalKind.PRESET) "#${traditionalPresetId}" else "#custom"} S/V/E=${lv.suction}/${lv.vibration}/${lv.electric}")
            val runtime = traditionalRuntime
            if(remote) {
                lastRemoteFrame=now
                val phase=(now-(playing?.start ?: runtime?.startElapsedMs ?: traditionalCustomStartMs)) % TraditionalCustomEngine.E_PERIOD_MS
                client.manual(lv,TraditionalCustomEngine.E_ON_MS-phase)
            } else if (runtime != null || playing != null) {
                val phase = (now - (playing?.start ?: runtime!!.startElapsedMs)) % TraditionalCustomEngine.E_PERIOD_MS
                app.ble.presetOutput(lv, now - phase + TraditionalCustomEngine.E_ON_MS)
            } else {
                app.ble.snakeOutput(lv.suction, lv.vibration, lv.electric)
            }
        }
        val liveText = "实时输出　吮吸 ${lv.suction}% / 震动 ${lv.vibration}% / 微电流 ${lv.electric}%"
        if (now - traditionalLastTextMs >= 100L && traditionalLiveOut.text.toString() != liveText) {
            traditionalLastTextMs = now
            traditionalLiveOut.text = liveText
        }
        scheduleTraditionalTick(20)
    }

    // ============================================================ 声控映射设置
    private fun setupConfigUi() {
        val cfg = app.captureConfig.config
        seekSens.progress = (cfg.sensitivity * 100f).roundToInt().coerceIn(40, 220)
        seekMaxSuction.progress = cfg.maxSuction.coerceIn(0, 100)
        seekMaxVibration.progress = cfg.maxVibration.coerceIn(0, 100)
        seekMaxElectric.progress = cfg.maxElectric.coerceIn(0, 15)
        switchSuction.isChecked = cfg.enabledSuction
        switchVibration.isChecked = cfg.enabledVibration
        switchElectric.isChecked = cfg.enabledElectric
        refreshConfigLabels()

        onSeek(seekSens) { applyConfigFromUi() }
        onSeek(seekMaxSuction) { applyConfigFromUi() }
        onSeek(seekMaxVibration) { applyConfigFromUi() }
        onSeek(seekMaxElectric) { applyConfigFromUi() }
        switchSuction.setOnCheckedChangeListener { _, _ -> applyConfigFromUi() }
        switchVibration.setOnCheckedChangeListener { _, _ -> applyConfigFromUi() }
        switchElectric.setOnCheckedChangeListener { _, _ -> applyConfigFromUi(showElectricToast = switchElectric.isChecked) }
        btnDriveBoth.setOnClickListener { applyDriveSource(DriveSource.LOUDNESS_AND_FREQUENCY) }
        btnDriveLoud.setOnClickListener { applyDriveSource(DriveSource.LOUDNESS) }
        btnDriveFreq.setOnClickListener { applyDriveSource(DriveSource.FREQUENCY) }
    }

    private fun onSeek(seekBar: SeekBar, onChange: () -> Unit) {
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                onChange()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun applyConfigFromUi(showElectricToast: Boolean = false) {
        app.captureConfig.update(
            DspConfig(
                sensitivity = seekSens.progress / 100f,
                maxSuction = seekMaxSuction.progress,
                maxVibration = seekMaxVibration.progress,
                maxElectric = seekMaxElectric.progress,
                enabledSuction = switchSuction.isChecked,
                enabledVibration = switchVibration.isChecked,
                enabledElectric = switchElectric.isChecked,
                driveSource = app.captureConfig.config.driveSource,
            )
        )
        val c = app.captureConfig.config
        if (seekMaxSuction.progress != c.maxSuction) seekMaxSuction.progress = c.maxSuction
        if (seekMaxVibration.progress != c.maxVibration) seekMaxVibration.progress = c.maxVibration
        if (seekMaxElectric.progress != c.maxElectric) seekMaxElectric.progress = c.maxElectric
        refreshConfigLabels()
        if (showElectricToast && c.enabledElectric) {
            toast("电流声控已启用：保持短脉冲输出，强度随所选运行强度与声控驱动变化，请从低强度试起")
        }
    }

    private fun applyDriveSource(source: DriveSource) {
        val current = app.captureConfig.config
        val changed = current.driveSource != source
        if (changed) {
            app.captureConfig.update(current.copy(driveSource = source))
        }
        refreshConfigLabels()
        if (changed) {
            val label = when (source) {
                DriveSource.LOUDNESS_AND_FREQUENCY -> "响度 + 频率"
                DriveSource.LOUDNESS -> "仅响度"
                DriveSource.FREQUENCY -> "仅频率"
            }
            toast("声控驱动依据已切换为「$label」，实时生效")
        }
    }

    private fun refreshConfigLabels() {
        val c = app.captureConfig.config
        sensValue.text = String.format(Locale.US, "%.2f×", c.sensitivity)
        valMaxSuction.text = "${c.maxSuction}%"
        valMaxVibration.text = "${c.maxVibration}%"
        valMaxElectric.text = "${c.maxElectric}%"
        rowMaxSuction.alpha = if (c.enabledSuction) 1f else 0.38f
        rowMaxVibration.alpha = if (c.enabledVibration) 1f else 0.38f
        rowMaxElectric.alpha = if (c.enabledElectric) 1f else 0.38f
        seekMaxSuction.isEnabled = c.enabledSuction
        seekMaxVibration.isEnabled = c.enabledVibration
        seekMaxElectric.isEnabled = c.enabledElectric
        electricWarning.visibility = if (c.enabledElectric) View.VISIBLE else View.GONE

        val accent = ContextCompat.getColor(this, R.color.accent)
        val inactiveBg = ContextCompat.getColor(this, R.color.control_surface)
        val muted = ContextCompat.getColor(this, R.color.muted)
        fun styleDriver(button: MaterialButton, selected: Boolean) {
            button.backgroundTintList = ColorStateList.valueOf(if (selected) accent else inactiveBg)
            button.setTextColor(if (selected) ContextCompat.getColor(this, R.color.on_accent) else muted)
        }
        styleDriver(btnDriveBoth, c.driveSource == DriveSource.LOUDNESS_AND_FREQUENCY)
        styleDriver(btnDriveLoud, c.driveSource == DriveSource.LOUDNESS)
        styleDriver(btnDriveFreq, c.driveSource == DriveSource.FREQUENCY)
        driveHint.text = when (c.driveSource) {
            DriveSource.LOUDNESS_AND_FREQUENCY ->
                "默认：响度与频率各占一半。声音越响、音越高/高频越多 → 输出越高；越轻、越低沉 → 输出越低。"
            DriveSource.LOUDNESS ->
                "只看响度（音量）：越响越高，越轻越低，与音高/频率无关；音源整体偏小时可调高灵敏度。"
            DriveSource.FREQUENCY ->
                "只看频率（音高/频谱亮度）：高音、尖锐声、踩镲噪声越高；低沉鼓点/低音越低。"
        }
    }

    // ============================================================ 小游戏设置 / WebView / 原生桥
    private fun setupGameConfigUi() {
        val cfg = app.gameConfig.config
        seekGameSuction.progress = cfg.maxSuction.coerceIn(0, 100)
        seekGameVibration.progress = cfg.maxVibration.coerceIn(0, 100)
        seekGameElectric.progress = cfg.maxElectric.coerceIn(0, 15)
        seekGamePenalty.progress = cfg.penaltyPercent.coerceIn(0, 100)
        seekGamePenaltyTime.progress = cfg.penaltySeconds.coerceIn(5, 120)
        refreshGameConfigLabels()

        onSeek(seekGameSuction) { applyGameConfigFromUi() }
        onSeek(seekGameVibration) { applyGameConfigFromUi() }
        onSeek(seekGameElectric) { applyGameConfigFromUi() }
        onSeek(seekGamePenalty) { applyGameConfigFromUi() }
        onSeek(seekGamePenaltyTime) { applyGameConfigFromUi() }
    }

    private fun applyGameConfigFromUi() {
        app.gameConfig.update(
            GameConfig(
                maxSuction = seekGameSuction.progress,
                maxVibration = seekGameVibration.progress,
                maxElectric = seekGameElectric.progress,
                penaltyPercent = seekGamePenalty.progress,
                penaltySeconds = seekGamePenaltyTime.progress,
            )
        )
        val c = app.gameConfig.config
        if (seekGameSuction.progress != c.maxSuction) seekGameSuction.progress = c.maxSuction
        if (seekGameVibration.progress != c.maxVibration) seekGameVibration.progress = c.maxVibration
        if (seekGameElectric.progress != c.maxElectric) seekGameElectric.progress = c.maxElectric
        if (seekGamePenalty.progress != c.penaltyPercent) seekGamePenalty.progress = c.penaltyPercent
        if (seekGamePenaltyTime.progress != c.penaltySeconds) seekGamePenaltyTime.progress = c.penaltySeconds
        refreshGameConfigLabels()
    }

    private fun refreshGameConfigLabels() {
        val c = app.gameConfig.config
        valGameSuction.text = "${c.maxSuction}%"
        valGameVibration.text = "${c.maxVibration}%"
        valGameElectric.text = "${c.maxElectric}%"
        valGamePenalty.text = "${c.penaltyPercent}%"
        valGamePenaltyTime.text = "${c.penaltySeconds}秒"
    }

    private fun updateGameControlsEnabled(enabled: Boolean) {
        gameControlsEnabledState = enabled
        val alpha = if (enabled) 1f else 0.42f
        listOf(seekGameSuction, seekGameVibration, seekGameElectric, seekGamePenalty, seekGamePenaltyTime).forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
    }

    // ============================================================ 贪吃蛇标定 UI
    private fun setupSnakeConfigUi() {
        val c = app.snakeConfig.config
        seekSnakeDSuction.progress = c.dSuction.coerceIn(1, 100)
        seekSnakePSuction.progress = c.pSuction.coerceIn(1, 100)
        seekSnakeDVibration.progress = c.dVibration.coerceIn(1, 100)
        seekSnakePVibration.progress = c.pVibration.coerceIn(1, 100)
        seekSnakeCElectric.progress = c.cElectric.coerceIn(0, 100)
        seekSnakePenaltyTime.progress = c.penaltySeconds.coerceIn(1, 120)
        checkSnakeElectric.isChecked = c.electricEnabled
        refreshSnakeConfigLabels()

        onSeek(seekSnakeDSuction) { applySnakeConfigFromUi() }
        onSeek(seekSnakePSuction) { applySnakeConfigFromUi() }
        onSeek(seekSnakeDVibration) { applySnakeConfigFromUi() }
        onSeek(seekSnakePVibration) { applySnakeConfigFromUi() }
        onSeek(seekSnakeCElectric) { applySnakeConfigFromUi() }
        onSeek(seekSnakePenaltyTime) { applySnakeConfigFromUi() }
        checkSnakeElectric.setOnCheckedChangeListener { _, _ -> applySnakeConfigFromUi() }
    }

    private fun applySnakeConfigFromUi() {
        if (snakeConfigSyncing) return
        val prev = app.snakeConfig.config
        var ds = seekSnakeDSuction.progress.coerceIn(1, 100)
        var ps = seekSnakePSuction.progress.coerceIn(1, 100)
        var dv = seekSnakeDVibration.progress.coerceIn(1, 100)
        var pv = seekSnakePVibration.progress.coerceIn(1, 100)
        if (ds > ps) {
            // 拖高 D 时把 P 抬到 D；拖低 P 到 D 以下时把 D 降到 P（保持 D ≤ P）。
            if (ds != prev.dSuction && ps == prev.pSuction) ps = ds else ds = ps
        }
        if (dv > pv) {
            if (dv != prev.dVibration && pv == prev.pVibration) pv = dv else dv = pv
        }
        app.snakeConfig.update(
            SnakeConfig(
                dSuction = ds,
                pSuction = ps,
                dVibration = dv,
                pVibration = pv,
                cElectric = seekSnakeCElectric.progress.coerceIn(0, 100),
                electricEnabled = checkSnakeElectric.isChecked,
                penaltySeconds = seekSnakePenaltyTime.progress.coerceIn(1, 120),
            )
        )
        val c = app.snakeConfig.config
        snakeConfigSyncing = true
        try {
            if (seekSnakeDSuction.progress != c.dSuction) seekSnakeDSuction.progress = c.dSuction
            if (seekSnakePSuction.progress != c.pSuction) seekSnakePSuction.progress = c.pSuction
            if (seekSnakeDVibration.progress != c.dVibration) seekSnakeDVibration.progress = c.dVibration
            if (seekSnakePVibration.progress != c.pVibration) seekSnakePVibration.progress = c.pVibration
            if (seekSnakeCElectric.progress != c.cElectric) seekSnakeCElectric.progress = c.cElectric
            if (seekSnakePenaltyTime.progress != c.penaltySeconds) seekSnakePenaltyTime.progress = c.penaltySeconds
            if (checkSnakeElectric.isChecked != c.electricEnabled) checkSnakeElectric.isChecked = c.electricEnabled
            refreshSnakeConfigLabels()
        } finally {
            snakeConfigSyncing = false
        }
    }

    private fun refreshSnakeConfigLabels() {
        val c = app.snakeConfig.config
        valSnakeDSuction.text = c.dSuction.toString()
        valSnakePSuction.text = c.pSuction.toString()
        valSnakeDVibration.text = c.dVibration.toString()
        valSnakePVibration.text = c.pVibration.toString()
        valSnakeCElectric.text = if (c.electricEnabled) c.cElectric.toString() else "${c.cElectric}（未启用）"
        valSnakePenaltyTime.text = "${c.penaltySeconds}秒"
    }

    private fun updateSnakeControlsEnabled(enabled: Boolean) {
        snakeControlsEnabledState = enabled
        val alpha = if (enabled) 1f else 0.42f
        listOf(seekSnakeDSuction, seekSnakePSuction, seekSnakeDVibration, seekSnakePVibration, seekSnakeCElectric, seekSnakePenaltyTime, checkSnakeElectric).forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
    }

    // ============================================================ 消消乐标定 UI
    private fun setupMatch3ConfigUi() {
        val c = app.match3Config.config
        seekM3DSuction.progress = c.dSuction.coerceIn(1, 100)
        seekM3PSuction.progress = c.pSuction.coerceIn(1, 100)
        seekM3DVibration.progress = c.dVibration.coerceIn(1, 100)
        seekM3PVibration.progress = c.pVibration.coerceIn(1, 100)
        seekM3CElectric.progress = c.cElectric.coerceIn(0, 100)
        checkM3Electric.isChecked = c.electricEnabled
        checkM3Inventory.isChecked = c.inventoryBonus
        checkM3Caramel.isChecked = c.caramelMode
        refreshMatch3ConfigLabels()

        onSeek(seekM3DSuction) { applyMatch3ConfigFromUi() }
        onSeek(seekM3PSuction) { applyMatch3ConfigFromUi() }
        onSeek(seekM3DVibration) { applyMatch3ConfigFromUi() }
        onSeek(seekM3PVibration) { applyMatch3ConfigFromUi() }
        onSeek(seekM3CElectric) { applyMatch3ConfigFromUi() }
        checkM3Electric.setOnCheckedChangeListener { _, _ -> applyMatch3ConfigFromUi() }
        checkM3Inventory.setOnCheckedChangeListener { _, _ -> applyMatch3ConfigFromUi() }
        checkM3Caramel.setOnCheckedChangeListener { _, _ -> applyMatch3ConfigFromUi() }
    }

    private fun applyMatch3ConfigFromUi() {
        if (match3ConfigSyncing) return
        val prev = app.match3Config.config
        var ds = seekM3DSuction.progress.coerceIn(1, 100)
        var ps = seekM3PSuction.progress.coerceIn(1, 100)
        var dv = seekM3DVibration.progress.coerceIn(1, 100)
        var pv = seekM3PVibration.progress.coerceIn(1, 100)
        if (ds > ps) { if (ds != prev.dSuction && ps == prev.pSuction) ps = ds else ds = ps }
        if (dv > pv) { if (dv != prev.dVibration && pv == prev.pVibration) pv = dv else dv = pv }
        app.match3Config.update(
            Match3Config(
                dSuction = ds, pSuction = ps, dVibration = dv, pVibration = pv,
                cElectric = seekM3CElectric.progress.coerceIn(0, 100),
                electricEnabled = checkM3Electric.isChecked,
                inventoryBonus = checkM3Inventory.isChecked,
                caramelMode = checkM3Caramel.isChecked,
            )
        )
        val c = app.match3Config.config
        match3ConfigSyncing = true
        try {
            if (seekM3DSuction.progress != c.dSuction) seekM3DSuction.progress = c.dSuction
            if (seekM3PSuction.progress != c.pSuction) seekM3PSuction.progress = c.pSuction
            if (seekM3DVibration.progress != c.dVibration) seekM3DVibration.progress = c.dVibration
            if (seekM3PVibration.progress != c.pVibration) seekM3PVibration.progress = c.pVibration
            if (seekM3CElectric.progress != c.cElectric) seekM3CElectric.progress = c.cElectric
            if (checkM3Electric.isChecked != c.electricEnabled) checkM3Electric.isChecked = c.electricEnabled
            if (checkM3Inventory.isChecked != c.inventoryBonus) checkM3Inventory.isChecked = c.inventoryBonus
            if (checkM3Caramel.isChecked != c.caramelMode) checkM3Caramel.isChecked = c.caramelMode
            refreshMatch3ConfigLabels()
        } finally {
            match3ConfigSyncing = false
        }
    }

    private fun refreshMatch3ConfigLabels() {
        val c = app.match3Config.config
        valM3DSuction.text = c.dSuction.toString()
        valM3PSuction.text = c.pSuction.toString()
        valM3DVibration.text = c.dVibration.toString()
        valM3PVibration.text = c.pVibration.toString()
        valM3CElectric.text = if (c.electricEnabled) c.cElectric.toString() else "${c.cElectric}（未启用）"
    }

    private fun updateMatch3ControlsEnabled(enabled: Boolean) {
        match3ControlsEnabledState = enabled
        val alpha = if (enabled) 1f else 0.42f
        listOf(seekM3DSuction, seekM3PSuction, seekM3DVibration, seekM3PVibration, seekM3CElectric, checkM3Electric, checkM3Inventory, checkM3Caramel).forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
    }

    // ============================================================ 扑翅标定 UI
    private fun setupFlapConfigUi() {
        val c = app.flapConfig.config
        seekFlapDSuction.progress = c.dSuction.coerceIn(1, 100)
        seekFlapPSuction.progress = c.pSuction.coerceIn(1, 100)
        seekFlapDVibration.progress = c.dVibration.coerceIn(1, 100)
        seekFlapPVibration.progress = c.pVibration.coerceIn(1, 100)
        seekFlapCElectric.progress = c.cElectric.coerceIn(0, 100)
        seekFlapBurstSeconds.progress = c.burstSeconds.coerceIn(1, 120)
        checkFlapElectric.isChecked = c.electricEnabled
        radioFlapStandard.isChecked = c.mode != "hardcore"
        radioFlapHardcore.isChecked = c.mode == "hardcore"
        refreshFlapConfigLabels()

        onSeek(seekFlapDSuction) { applyFlapConfigFromUi() }
        onSeek(seekFlapPSuction) { applyFlapConfigFromUi() }
        onSeek(seekFlapDVibration) { applyFlapConfigFromUi() }
        onSeek(seekFlapPVibration) { applyFlapConfigFromUi() }
        onSeek(seekFlapCElectric) { applyFlapConfigFromUi() }
        onSeek(seekFlapBurstSeconds) { applyFlapConfigFromUi() }
        checkFlapElectric.setOnCheckedChangeListener { _, _ -> applyFlapConfigFromUi() }
        radioFlapMode.setOnCheckedChangeListener { _, _ -> applyFlapConfigFromUi() }
        btnFlapT5.setOnClickListener { setFlapBurstPreset(5) }
        btnFlapT10.setOnClickListener { setFlapBurstPreset(10) }
        btnFlapT15.setOnClickListener { setFlapBurstPreset(15) }
        btnFlapT20.setOnClickListener { setFlapBurstPreset(20) }
        updateFlapBurstControlsEnabled(flapActive.not())
    }

    private fun setFlapBurstPreset(seconds: Int) {
        if (flapActive || flapConfigSyncing) return
        seekFlapBurstSeconds.progress = seconds.coerceIn(1, 120)
        applyFlapConfigFromUi()
    }

    private fun applyFlapConfigFromUi() {
        if (flapConfigSyncing || flapActive) return
        val prev = app.flapConfig.config
        var ds = seekFlapDSuction.progress.coerceIn(1, 100)
        var ps = seekFlapPSuction.progress.coerceIn(1, 100)
        var dv = seekFlapDVibration.progress.coerceIn(1, 100)
        var pv = seekFlapPVibration.progress.coerceIn(1, 100)
        if (ds > ps) { if (ds != prev.dSuction && ps == prev.pSuction) ps = ds else ds = ps }
        if (dv > pv) { if (dv != prev.dVibration && pv == prev.pVibration) pv = dv else dv = pv }
        val mode = if (radioFlapHardcore.isChecked) "hardcore" else "standard"
        app.flapConfig.update(
            FlapConfig(
                dSuction = ds, pSuction = ps, dVibration = dv, pVibration = pv,
                cElectric = seekFlapCElectric.progress.coerceIn(0, 100),
                electricEnabled = checkFlapElectric.isChecked,
                mode = mode,
                burstSeconds = seekFlapBurstSeconds.progress.coerceIn(1, 120),
            )
        )
        val c = app.flapConfig.config
        flapConfigSyncing = true
        try {
            if (seekFlapDSuction.progress != c.dSuction) seekFlapDSuction.progress = c.dSuction
            if (seekFlapPSuction.progress != c.pSuction) seekFlapPSuction.progress = c.pSuction
            if (seekFlapDVibration.progress != c.dVibration) seekFlapDVibration.progress = c.dVibration
            if (seekFlapPVibration.progress != c.pVibration) seekFlapPVibration.progress = c.pVibration
            if (seekFlapCElectric.progress != c.cElectric) seekFlapCElectric.progress = c.cElectric
            if (seekFlapBurstSeconds.progress != c.burstSeconds) seekFlapBurstSeconds.progress = c.burstSeconds
            if (checkFlapElectric.isChecked != c.electricEnabled) checkFlapElectric.isChecked = c.electricEnabled
            if (radioFlapHardcore.isChecked != (c.mode == "hardcore")) {
                radioFlapStandard.isChecked = c.mode != "hardcore"
                radioFlapHardcore.isChecked = c.mode == "hardcore"
            }
            refreshFlapConfigLabels()
        } finally {
            flapConfigSyncing = false
        }
        updateFlapBurstControlsEnabled(flapControlsEnabledState != false)
        pushFlapConfigToWeb()
    }

    private fun refreshFlapConfigLabels() {
        val c = app.flapConfig.config
        valFlapDSuction.text = c.dSuction.toString()
        valFlapPSuction.text = c.pSuction.toString()
        valFlapDVibration.text = c.dVibration.toString()
        valFlapPVibration.text = c.pVibration.toString()
        valFlapCElectric.text = if (c.electricEnabled) c.cElectric.toString() else "${c.cElectric}（未启用）"
        val preset = c.burstSeconds == 5 || c.burstSeconds == 10 || c.burstSeconds == 15 || c.burstSeconds == 20
        valFlapBurstSeconds.text = "${c.burstSeconds} 秒" + if (preset) "（预设）" else "（自定义）"
    }

    private fun updateFlapBurstControlsEnabled(controlsEnabled: Boolean) {
        val active = controlsEnabled && radioFlapHardcore.isChecked
        val alpha = if (active) 1f else 0.38f
        listOf(seekFlapBurstSeconds, btnFlapT5, btnFlapT10, btnFlapT15, btnFlapT20, valFlapBurstSeconds).forEach {
            it.isEnabled = active
            it.alpha = alpha
        }
        if (::valFlapBurstSeconds.isInitialized) valFlapBurstSeconds.alpha = if (radioFlapHardcore.isChecked) (if (controlsEnabled) 1f else 0.42f) else 0.55f
    }

    private fun updateFlapControlsEnabled(enabled: Boolean) {
        flapControlsEnabledState = enabled
        val alpha = if (enabled) 1f else 0.42f
        listOf(seekFlapDSuction, seekFlapPSuction, seekFlapDVibration, seekFlapPVibration, seekFlapCElectric, checkFlapElectric, radioFlapStandard, radioFlapHardcore).forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
        updateFlapBurstControlsEnabled(enabled)
    }

    private fun flapConfigJson(c: FlapConfig): String = JSONObject()
        .put("dSuction", c.dSuction)
        .put("pSuction", c.pSuction)
        .put("dVibration", c.dVibration)
        .put("pVibration", c.pVibration)
        .put("cElectric", c.cElectric)
        .put("electricEnabled", c.electricEnabled)
        .put("mode", c.mode)
        .put("burstSeconds", c.burstSeconds)
        .toString()

    private fun pushFlapConfigToWeb() {
        if (!flapWebLoaded) return
        val c = if (flapActive) activeFlapConfig else app.flapConfig.config
        flapWebView.evaluateJavascript(
            "window.BoboFlap && window.BoboFlap.setConfig(${JSONObject.quote(flapConfigJson(c))})",
            null,
        )
    }

    // ============================================================ 跳一跳标定 UI
    private fun setupJumpConfigUi() {
        val c = app.jumpConfig.config
        seekJumpDSuction.progress = c.dSuction.coerceIn(1, 100)
        seekJumpPSuction.progress = c.pSuction.coerceIn(1, 100)
        seekJumpDVibration.progress = c.dVibration.coerceIn(1, 100)
        seekJumpPVibration.progress = c.pVibration.coerceIn(1, 100)
        seekJumpCElectric.progress = c.cElectric.coerceIn(0, 100)
        seekJumpBaseT.progress = c.baseT.coerceIn(1, 120)
        seekJumpBurstT.progress = c.burstSeconds.coerceIn(1, 120)
        checkJumpElectric.isChecked = c.electricEnabled
        checkJumpDwell.isChecked = c.dwellWave
        checkJumpTick.isChecked = c.chargeTick
        radioJumpStandard.isChecked = c.mode != "hardcore"
        radioJumpHardcore.isChecked = c.mode == "hardcore"
        refreshJumpConfigLabels()

        onSeek(seekJumpDSuction) { applyJumpConfigFromUi() }
        onSeek(seekJumpPSuction) { applyJumpConfigFromUi() }
        onSeek(seekJumpDVibration) { applyJumpConfigFromUi() }
        onSeek(seekJumpPVibration) { applyJumpConfigFromUi() }
        onSeek(seekJumpCElectric) { applyJumpConfigFromUi() }
        onSeek(seekJumpBaseT) { applyJumpConfigFromUi() }
        onSeek(seekJumpBurstT) { applyJumpConfigFromUi() }
        checkJumpElectric.setOnCheckedChangeListener { _, _ -> applyJumpConfigFromUi() }
        checkJumpDwell.setOnCheckedChangeListener { _, _ -> applyJumpConfigFromUi() }
        checkJumpTick.setOnCheckedChangeListener { _, _ -> applyJumpConfigFromUi() }
        radioJumpMode.setOnCheckedChangeListener { _, _ -> applyJumpConfigFromUi() }
        btnJumpBaseT2.setOnClickListener { setJumpBasePreset(2) }
        btnJumpBaseT4.setOnClickListener { setJumpBasePreset(4) }
        btnJumpBaseT6.setOnClickListener { setJumpBasePreset(6) }
        btnJumpBaseT8.setOnClickListener { setJumpBasePreset(8) }
        btnJumpBaseT10.setOnClickListener { setJumpBasePreset(10) }
        btnJumpBurstT5.setOnClickListener { setJumpBurstPreset(5) }
        btnJumpBurstT10.setOnClickListener { setJumpBurstPreset(10) }
        btnJumpBurstT15.setOnClickListener { setJumpBurstPreset(15) }
        btnJumpBurstT20.setOnClickListener { setJumpBurstPreset(20) }
        updateJumpTControlsEnabled(true)
    }

    private fun setJumpBasePreset(seconds: Int) {
        if (jumpActive || jumpConfigSyncing || radioJumpHardcore.isChecked) return
        seekJumpBaseT.progress = seconds.coerceIn(1, 120)
        applyJumpConfigFromUi()
    }

    private fun setJumpBurstPreset(seconds: Int) {
        if (jumpActive || jumpConfigSyncing || !radioJumpHardcore.isChecked) return
        seekJumpBurstT.progress = seconds.coerceIn(1, 120)
        applyJumpConfigFromUi()
    }

    private fun applyJumpConfigFromUi() {
        if (jumpConfigSyncing || jumpActive) return
        val prev = app.jumpConfig.config
        var ds = seekJumpDSuction.progress.coerceIn(1, 100)
        var ps = seekJumpPSuction.progress.coerceIn(1, 100)
        var dv = seekJumpDVibration.progress.coerceIn(1, 100)
        var pv = seekJumpPVibration.progress.coerceIn(1, 100)
        if (ds > ps) { if (ds != prev.dSuction && ps == prev.pSuction) ps = ds else ds = ps }
        if (dv > pv) { if (dv != prev.dVibration && pv == prev.pVibration) pv = dv else dv = pv }
        app.jumpConfig.update(
            JumpConfig(
                dSuction = ds, pSuction = ps, dVibration = dv, pVibration = pv,
                cElectric = seekJumpCElectric.progress.coerceIn(0, 100),
                electricEnabled = checkJumpElectric.isChecked,
                mode = if (radioJumpHardcore.isChecked) "hardcore" else "standard",
                baseT = seekJumpBaseT.progress.coerceIn(1, 120),
                burstSeconds = seekJumpBurstT.progress.coerceIn(1, 120),
                dwellWave = checkJumpDwell.isChecked,
                chargeTick = checkJumpTick.isChecked,
            )
        )
        val c = app.jumpConfig.config
        jumpConfigSyncing = true
        try {
            if (seekJumpDSuction.progress != c.dSuction) seekJumpDSuction.progress = c.dSuction
            if (seekJumpPSuction.progress != c.pSuction) seekJumpPSuction.progress = c.pSuction
            if (seekJumpDVibration.progress != c.dVibration) seekJumpDVibration.progress = c.dVibration
            if (seekJumpPVibration.progress != c.pVibration) seekJumpPVibration.progress = c.pVibration
            if (seekJumpCElectric.progress != c.cElectric) seekJumpCElectric.progress = c.cElectric
            if (seekJumpBaseT.progress != c.baseT) seekJumpBaseT.progress = c.baseT
            if (seekJumpBurstT.progress != c.burstSeconds) seekJumpBurstT.progress = c.burstSeconds
            if (checkJumpElectric.isChecked != c.electricEnabled) checkJumpElectric.isChecked = c.electricEnabled
            if (checkJumpDwell.isChecked != c.dwellWave) checkJumpDwell.isChecked = c.dwellWave
            if (checkJumpTick.isChecked != c.chargeTick) checkJumpTick.isChecked = c.chargeTick
            if (radioJumpHardcore.isChecked != (c.mode == "hardcore")) {
                radioJumpStandard.isChecked = c.mode != "hardcore"
                radioJumpHardcore.isChecked = c.mode == "hardcore"
            }
            refreshJumpConfigLabels()
        } finally {
            jumpConfigSyncing = false
        }
        updateJumpTControlsEnabled(jumpControlsEnabledState != false)
        pushJumpConfigToWeb()
    }

    private fun refreshJumpConfigLabels() {
        val c = app.jumpConfig.config
        valJumpDSuction.text = c.dSuction.toString()
        valJumpPSuction.text = c.pSuction.toString()
        valJumpDVibration.text = c.dVibration.toString()
        valJumpPVibration.text = c.pVibration.toString()
        valJumpCElectric.text = if (c.electricEnabled) c.cElectric.toString() else "${c.cElectric}（未启用）"
        val basePreset = c.baseT == 2 || c.baseT == 4 || c.baseT == 6 || c.baseT == 8 || c.baseT == 10
        val burstPreset = c.burstSeconds == 5 || c.burstSeconds == 10 || c.burstSeconds == 15 || c.burstSeconds == 20
        valJumpBaseT.text = "${c.baseT} 秒" + if (basePreset) "（预设）" else "（自定义）"
        valJumpBurstT.text = "${c.burstSeconds} 秒" + if (burstPreset) "（预设）" else "（自定义）"
    }

    private fun updateJumpTControlsEnabled(controlsEnabled: Boolean) {
        val hard = radioJumpHardcore.isChecked
        val stdActive = controlsEnabled && !hard
        val hardActive = controlsEnabled && hard
        listOf(seekJumpBaseT, btnJumpBaseT2, btnJumpBaseT4, btnJumpBaseT6, btnJumpBaseT8, btnJumpBaseT10, valJumpBaseT).forEach {
            it.isEnabled = stdActive
            it.alpha = if (stdActive) 1f else (if (!controlsEnabled) 0.42f else 0.5f)
        }
        listOf(seekJumpBurstT, btnJumpBurstT5, btnJumpBurstT10, btnJumpBurstT15, btnJumpBurstT20, valJumpBurstT).forEach {
            it.isEnabled = hardActive
            it.alpha = if (hardActive) 1f else (if (!controlsEnabled) 0.42f else 0.5f)
        }
    }

    private fun updateJumpControlsEnabled(enabled: Boolean) {
        jumpControlsEnabledState = enabled
        val alpha = if (enabled) 1f else 0.42f
        listOf(seekJumpDSuction, seekJumpPSuction, seekJumpDVibration, seekJumpPVibration, seekJumpCElectric,
            checkJumpElectric, checkJumpDwell, checkJumpTick, radioJumpStandard, radioJumpHardcore).forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
        updateJumpTControlsEnabled(enabled)
    }

    private fun jumpConfigJson(c: JumpConfig): String = JSONObject()
        .put("dSuction", c.dSuction)
        .put("pSuction", c.pSuction)
        .put("dVibration", c.dVibration)
        .put("pVibration", c.pVibration)
        .put("cElectric", c.cElectric)
        .put("electricEnabled", c.electricEnabled)
        .put("mode", c.mode)
        .put("baseT", c.baseT)
        .put("burstSeconds", c.burstSeconds)
        .put("dwellWave", c.dwellWave)
        .put("chargeTick", c.chargeTick)
        .toString()

    private fun pushJumpConfigToWeb() {
        if (!jumpWebLoaded) return
        val c = if (jumpActive) activeJumpConfig else app.jumpConfig.config
        jumpWebView.evaluateJavascript(
            "window.BoboJump && window.BoboJump.setConfig(${JSONObject.quote(jumpConfigJson(c))})",
            null,
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        gameWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        gameWebView.setBackgroundColor(Color.parseColor("#0B0812"))
        gameWebView.isLongClickable = false
        gameWebView.setOnLongClickListener { true }
        gameWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/game/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                gameWebLoaded = true
                lastGameReadySig = null
                updateGameReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
            }
        }
        gameWebView.webChromeClient = WebChromeClient()
        gameWebView.addJavascriptInterface(GameBridge(), "AndroidGame")
        gameWebView.loadUrl("file:///android_asset/game/index.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupSnakeWebView() {
        snakeWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        snakeWebView.setBackgroundColor(Color.parseColor("#0B0812"))
        snakeWebView.isLongClickable = false
        snakeWebView.setOnLongClickListener { true }
        snakeWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/snake/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                snakeWebLoaded = true
                lastSnakeReadySig = null
                updateSnakeReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
            }
        }
        snakeWebView.webChromeClient = WebChromeClient()
        snakeWebView.addJavascriptInterface(GameBridge(), "AndroidGame")
        snakeWebView.loadUrl("file:///android_asset/snake/index.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupMatch3WebView() {
        match3WebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        match3WebView.setBackgroundColor(Color.parseColor("#0B0812"))
        match3WebView.isLongClickable = false
        match3WebView.setOnLongClickListener { true }
        match3WebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/match3/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                match3WebLoaded = true
                lastMatch3ReadySig = null
                updateMatch3Readiness(app.controlSnapshot.value, app.captureState.value, force = true)
            }
        }
        match3WebView.webChromeClient = WebChromeClient()
        match3WebView.addJavascriptInterface(GameBridge(), "AndroidGame")
        match3WebView.loadUrl("file:///android_asset/match3/index.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupFlapWebView() {
        flapWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        flapWebView.setBackgroundColor(Color.parseColor("#0B0812"))
        flapWebView.isLongClickable = false
        flapWebView.setOnLongClickListener { true }
        flapWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/flap/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                flapWebLoaded = true
                lastFlapReadySig = null
                pushFlapConfigToWeb()
                updateFlapReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
            }
        }
        flapWebView.webChromeClient = WebChromeClient()
        flapWebView.addJavascriptInterface(GameBridge(), "AndroidGame")
        flapWebView.loadUrl("file:///android_asset/flap/index.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupJumpWebView() {
        jumpWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        jumpWebView.setBackgroundColor(Color.parseColor("#0B0812"))
        jumpWebView.isLongClickable = false
        jumpWebView.setOnLongClickListener { true }
        jumpWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/jump/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                jumpWebLoaded = true
                lastJumpReadySig = null
                pushJumpConfigToWeb()
                updateJumpReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
            }
        }
        jumpWebView.webChromeClient = WebChromeClient()
        jumpWebView.addJavascriptInterface(GameBridge(), "AndroidGame")
        jumpWebView.loadUrl("file:///android_asset/jump/index.html")
    }

    // ============================================================ 寸止模式（Edgeing-game WebView）
    private fun setupEdgeingWebView() {
        edgeingWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        edgeingWebView.setBackgroundColor(getColor(R.color.edge_bg))
        edgeingWebView.isLongClickable = false
        edgeingWebView.setOnLongClickListener { true }
        // WebView 在普通 ScrollView 内：默认外层会抢走竖向滑动，导致开始页和「指示词」弹窗列表滑不动。
        // 触摸期间禁止外层拦截，让 WebView 自己处理内部滚动/滑杆/弹窗列表。
        edgeingWebView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        edgeingWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/edgeing/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (resources.getBoolean(R.bool.day_ui)) {
                    view?.evaluateJavascript("document.documentElement.classList.add('day')", null)
                }
                edgeingWebLoaded = true
                lastEdgeingReadySig = null
                updateEdgeingUi()
            }
        }
        edgeingWebView.webChromeClient = WebChromeClient()
        edgeingWebView.addJavascriptInterface(EdgeingBridge(), "EdgeingBridge")
        edgeingWebView.loadUrl("file:///android_asset/edgeing/index.html")
    }

    private inner class EdgeingBridge {
        @JavascriptInterface
        fun start(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartEdgeingOnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("寸止模式启动超时")
            runOnUiThread {
                try { result.set(tryStartEdgeingOnUi()) } catch (e: Exception) { result.set("寸止模式启动失败：${e.message}") } finally { latch.countDown() }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "寸止模式启动超时"
        }

        @JavascriptInterface
        fun output(suction: Int, vibration: Int, electric: Int) {
            if (!edgeingActive || currentTab != HomeTab.EDGEING) return
            app.ble.snakeOutput(suction.coerceIn(0, 100), vibration.coerceIn(0, 100), electric.coerceIn(0, 100))
        }

        @JavascriptInterface
        fun stop() {
            if (!edgeingActive) return
            edgeingActive = false
            app.ble.stopGame()
            runOnUiThread { handleEdgeingStoppedByJs() }
        }

        /** 打开指示词弹窗等需要完整显示内部卡片时，把外层 ScrollView 对齐到寸止页顶部。 */
        @JavascriptInterface
        fun scrollToTop() {
            runOnUiThread {
                if (currentTab == HomeTab.EDGEING) {
                    rootScroll.post { rootScroll.scrollTo(0, pageEdgeing.top) }
                }
            }
        }

        @JavascriptInterface
        fun stats(json: String) {
            edgeingStatsJson = json
        }
    }

    private fun edgeingInvalidReason(): String? {
        val s = app.controlSnapshot.value
        val c = app.captureState.value
        return when {
            currentTab != HomeTab.EDGEING -> "已离开寸止模式，输出已归零"
            s.mode != ControlMode.LOCAL -> "寸止模式仅支持「直连本机」：请到连接设备页切换为直连并连接啵啵贝"
            s.bleConn != BleConnState.READY || !s.linkConnected || !s.deviceReady || app.ble.state.value.conn != BleConnState.READY ->
                "蓝牙尚未连接就绪：请先到连接设备页连接啵啵贝并归零"
            c.running || c.starting -> "声控采集运行中，请先停止采集后再使用寸止模式"
            gameActive || snakeActive || match3Active || flapActive || jumpActive || traditionalActive ->
                "其他小游戏或控制台运行中，请先停止后再使用寸止模式"
            else -> null
        }
    }

    private fun updateEdgeingUi() {
        if (!::edgeingStatus.isInitialized || !::edgeingMask.isInitialized) return
        val reason = edgeingInvalidReason()
        val usable = reason == null && edgeingWebLoaded
        edgeingStatus.text = when {
            !edgeingWebLoaded -> if (reason != null && currentTab == HomeTab.EDGEING) reason else "正在加载寸止模式…"
            reason != null -> reason
            edgeingActive -> "寸止游戏运行中：按当前指示词的三通道强度实时联动；停 / 我快到了 / 紧急停止立即归零"
            else -> "已就绪：点击游戏内「开始」后联动啵啵贝；电击默认关闭（强度为 0，可在「指示词编辑」中调整）"
        }
        edgeingMask.visibility = if (usable) View.GONE else View.VISIBLE
        if (!usable) {
            edgeingMaskText.text = when {
                reason != null -> reason + "\n\n连接就绪后会自动进入游戏界面。"
                else -> "正在加载寸止模式…"
            }
        }
        lastEdgeingReadySig = "${usable}|${reason ?: ""}|${edgeingActive}"
    }

    private fun tryStartEdgeingOnUi(): String {
        synchronized(gameLock) {
            if (edgeingActive) return "OK"
            val why = edgeingInvalidReason()
            if (why != null) return why
            edgeingActive = true
            edgeingRecordStart = app.history.begin()
            edgeingStatsJson = null
            app.ble.snakeBegin()
            Log.i(TAG, "edgeing start (local BLE session)")
            updateEdgeingUi()
            // 用户可能在开始页向下滚动后才能点到「开始」：把外层页面滚回寸止页顶部，
            // 让固定高度的游戏页（590px 紧凑布局）从顶栏到按钮完整显示在屏幕内。
            rootScroll.post { rootScroll.scrollTo(0, pageEdgeing.top) }
            return "OK"
        }
    }

    private fun stopEdgeing(message: String, stopWeb: Boolean = true) {
        val wasActive = edgeingActive
        if (wasActive) {
            edgeingActive = false
            app.ble.stopGame()
            Log.i(TAG, "edgeing stop: $message")
            finishEdgeingRecord(message)
        }
        if (stopWeb && edgeingWebLoaded) {
            edgeingWebView.evaluateJavascript(
                "(function(){try{if(window.BoboEdgeing&&window.BoboEdgeing.forceStop)window.BoboEdgeing.forceStop();}catch(e){}})()",
                null,
            )
        }
        if (wasActive || currentTab == HomeTab.EDGEING) updateEdgeingUi()
    }

    private fun handleEdgeingStoppedByJs() {
        if (edgeingActive) finishEdgeingRecord("已停止")
        edgeingActive = false
        lastEdgeingReadySig = null
        updateEdgeingUi()
    }

    private fun finishEdgeingRecord(fallbackReason: String) {
        val start = edgeingRecordStart
        if (start == 0L) return
        edgeingRecordStart = 0L
        val stats = try {
            edgeingStatsJson?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }
        val ending = when (stats?.optString("ending", "") ?: "") {
            "lottery" -> "抽选"
            "allow" -> "一定允许"
            "deny" -> "一定憋着"
            "handsfree" -> "放手高潮"
            "continuous" -> "连续"
            "extension" -> "延长战"
            else -> ""
        }
        val edges = stats?.optInt("edges", 0) ?: 0
        val allowed = stats?.optBoolean("allowed", false) == true
        val interrupted = stats?.optBoolean("interrupted", false) == true
        val outcome = when {
            stats == null -> "中止 · $fallbackReason"
            interrupted -> "紧急停止 · 忍住 $edges 次"
            ending.isNotEmpty() -> "$ending · ${if (allowed) "可以了" else "憋着"} · 忍住 $edges 次"
            else -> "中止 · 忍住 $edges 次"
        }
        addRecord("寸止模式", start, outcome)
        edgeingStatsJson = null
    }

    private inner class GameBridge {
        @JavascriptInterface
        fun requestStart(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartGameOnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("小游戏启动超时")
            runOnUiThread {
                try {
                    result.set(tryStartGameOnUi())
                } catch (e: Exception) {
                    result.set("小游戏启动失败：${e.message}")
                } finally {
                    latch.countDown()
                }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "小游戏启动超时"
        }

        @JavascriptInterface
        fun onHit(combo: Int) {
            runOnUiThread { handleGameHit(combo) }
        }

        @JavascriptInterface
        fun onMiss(score: Int) {
            runOnUiThread { handleGameMiss(score) }
        }

        @JavascriptInterface
        fun onForfeit(score: Int) {
            runOnUiThread { handleGameForfeit(score) }
        }

        @JavascriptInterface
        fun onPenaltyEnd() {
            runOnUiThread { handleGamePenaltyEnded() }
        }

        @JavascriptInterface
        fun getPenaltySeconds(): Int {
            synchronized(gameLock) {
                val c = if (gameActive) activeGameConfig else app.gameConfig.config
                return c.penaltySeconds.coerceIn(5, 120)
            }
        }

        @JavascriptInterface
        fun getSnakeConfig(): String {
            synchronized(gameLock) {
                val c = if (snakeActive) activeSnakeConfig else app.snakeConfig.config
                return JSONObject()
                    .put("dSuction", c.dSuction)
                    .put("pSuction", c.pSuction)
                    .put("dVibration", c.dVibration)
                    .put("pVibration", c.pVibration)
                    .put("cElectric", c.cElectric)
                    .put("electricEnabled", c.electricEnabled)
                    .put("penaltySeconds", c.penaltySeconds)
                    .toString()
            }
        }

        @JavascriptInterface
        fun snakeStart(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartSnakeOnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("贪吃蛇启动超时")
            runOnUiThread {
                try {
                    result.set(tryStartSnakeOnUi())
                } catch (e: Exception) {
                    result.set("贪吃蛇启动失败：${e.message}")
                } finally {
                    latch.countDown()
                }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "贪吃蛇启动超时"
        }

        @JavascriptInterface
        fun snakeOutput(suction: Int, vibration: Int, electric: Int) {
            if (!snakeActive) return
            app.ble.snakeOutput(suction, vibration, electric)
        }

        @JavascriptInterface
        fun snakeStop() {
            // 先停止接受输出并立即排入三路归零，再回主线程做 UI 状态收尾。
            snakeActive = false
            app.ble.stopGame()
            runOnUiThread { handleSnakeStoppedByJs() }
        }

        @JavascriptInterface
        fun getMatch3Config(): String {
            synchronized(gameLock) {
                val c = if (match3Active) activeMatch3Config else app.match3Config.config
                return JSONObject()
                    .put("dSuction", c.dSuction)
                    .put("pSuction", c.pSuction)
                    .put("dVibration", c.dVibration)
                    .put("pVibration", c.pVibration)
                    .put("cElectric", c.cElectric)
                    .put("electricEnabled", c.electricEnabled)
                    .put("inventoryBonus", c.inventoryBonus)
                    .put("caramelMode", c.caramelMode)
                    .toString()
            }
        }

        @JavascriptInterface
        fun match3Start(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartMatch3OnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("消消乐启动超时")
            runOnUiThread {
                try { result.set(tryStartMatch3OnUi()) } catch (e: Exception) { result.set("消消乐启动失败：${e.message}") } finally { latch.countDown() }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "消消乐启动超时"
        }

        @JavascriptInterface
        fun match3Output(suction: Int, vibration: Int, electric: Int) {
            if (!match3Active) return
            app.ble.snakeOutput(suction, vibration, electric)
        }

        @JavascriptInterface
        fun match3Stop() {
            match3Active = false
            app.ble.stopGame()
            runOnUiThread { handleMatch3StoppedByJs() }
        }

        @JavascriptInterface
        fun getFlapConfig(): String {
            synchronized(gameLock) {
                val c = if (flapActive) activeFlapConfig else app.flapConfig.config
                return flapConfigJson(c)
            }
        }

        @JavascriptInterface
        fun flapStart(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartFlapOnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("扑翅启动超时")
            runOnUiThread {
                try { result.set(tryStartFlapOnUi()) } catch (e: Exception) { result.set("扑翅启动失败：${e.message}") } finally { latch.countDown() }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "扑翅启动超时"
        }

        @JavascriptInterface
        fun flapOutput(suction: Int, vibration: Int, electric: Int) {
            if (!flapActive) return
            app.ble.snakeOutput(suction, vibration, electric)
        }

        @JavascriptInterface
        fun flapStop() {
            flapActive = false
            app.ble.stopGame()
            runOnUiThread { handleFlapStoppedByJs() }
        }

        @JavascriptInterface
        fun getJumpConfig(): String {
            synchronized(gameLock) {
                val c = if (jumpActive) activeJumpConfig else app.jumpConfig.config
                return jumpConfigJson(c)
            }
        }

        @JavascriptInterface
        fun jumpStart(): String {
            if (Looper.myLooper() == Looper.getMainLooper()) return tryStartJumpOnUi()
            val latch = CountDownLatch(1)
            val result = AtomicReference("跳一跳启动超时")
            runOnUiThread {
                try { result.set(tryStartJumpOnUi()) } catch (e: Exception) { result.set("跳一跳启动失败：${e.message}") } finally { latch.countDown() }
            }
            return if (latch.await(1500, TimeUnit.MILLISECONDS)) result.get() else "跳一跳启动超时"
        }

        @JavascriptInterface
        fun jumpOutput(suction: Int, vibration: Int, electric: Int) {
            if (!jumpActive) return
            app.ble.snakeOutput(suction, vibration, electric)
        }

        @JavascriptInterface
        fun jumpStop() {
            jumpActive = false
            app.ble.stopGame()
            runOnUiThread { handleJumpStoppedByJs() }
        }
    }

    private fun tryStartGameOnUi(): String {
        synchronized(gameLock) {
            if (gameActive) return "游戏已在进行中"
            if (snakeActive) return "贪吃蛇进行中，请先结束贪吃蛇"
            if (match3Active) return "消消乐进行中，请先结束消消乐"
            if (flapActive) return "扑翅进行中，请先结束扑翅"
            if (jumpActive) return "跳一跳进行中，请先结束跳一跳"
            if (traditionalActive) return "控制台运行中，请先停止控制台"
            if (edgeingActive) return "寸止模式运行中，请先停止寸止模式"
            val penaltyLeft = penaltyRemainingSeconds()
            if (penaltyLeft > 0) return "惩罚模式进行中，剩余 $penaltyLeft 秒，暂时不能重新开始"
            if (currentTab != HomeTab.GAME || gameSubView != GameSubView.MOLE) return "请先在小游戏菜单进入「打地鼠」"
            val s = app.controlSnapshot.value
            if (s.mode != ControlMode.LOCAL) return "当前是联机模式：小游戏仅支持「直连本机」"
            if (!s.linkConnected || !s.deviceReady) return "啵啵贝尚未连接就绪，请先到「连接设备」页连接"
            val cap = app.captureState.value
            if (cap.running || cap.starting) return "声控采集进行中，请先到「声控」页停止采集"
            val cfg = app.gameConfig.config
            if (cfg.maxSuction == 0 && cfg.maxVibration == 0 && cfg.maxElectric == 0) {
                return "三路最大强度都是 0，请先至少设置一路"
            }
            activeGameConfig = cfg
            gameActive = true
            startGameRecord("小游戏·打地鼠")
            gamePenaltyUntilElapsed = 0
            gameLastAction = "等待第一只地鼠…"
            updateGameControlsEnabled(false)
            lastGameReadySig = null
            updateGameReadiness(s, cap, force = true)
            return "OK"
        }
    }

    private fun handleGameHit(combo: Int) {
        if (!gameActive) return
        val c = activeGameConfig
        val comboValue = combo.coerceIn(1, 100)
        val prevCombo = gameRecordMeta["maxCombo"] as? Int ?: 0
        if (comboValue > prevCombo) gameRecordMeta["maxCombo"] = comboValue
        val pct = (comboValue * 5).coerceAtMost(100)
        val s = Math.round(c.maxSuction * pct / 100f).coerceIn(0, 100)
        val v = Math.round(c.maxVibration * pct / 100f).coerceIn(0, 100)
        val e = Math.round(c.maxElectric * pct / 100f).coerceIn(0, 15)
        app.ble.gameHold(s, v, e)
        Log.i(TAG, "hit combo=$comboValue pct=$pct hold outputs=$s/$v/$e")
        gameLastAction = "第 $comboValue 连击 → 持续强度 $pct% · 输出 吮吸 $s / 震动 $v / 电流 $e"
        gameReadyStatus.text = "进行中 · $gameLastAction"
    }

    private fun handleGameMiss(score: Int) {
        triggerGamePenalty(score, byQuit = false)
    }

    private fun handleGameForfeit(score: Int) {
        triggerGamePenalty(score, byQuit = true)
    }

    private fun penaltyRemainingSeconds(): Long {
        val left = gamePenaltyUntilElapsed - SystemClock.elapsedRealtime()
        return if (left > 0) (left + 999) / 1000 else 0
    }

    private fun triggerGamePenalty(score: Int, byQuit: Boolean) {
        if (!gameActive) return
        gameActive = false
        val c = activeGameConfig
        val factor = c.penaltyPercent.coerceIn(0, 100) / 100f
        val s = Math.round(c.maxSuction * factor).coerceIn(0, 100)
        val v = Math.round(c.maxVibration * factor).coerceIn(0, 100)
        val e = Math.round(c.maxElectric * factor).coerceIn(0, 15)
        val seconds = c.penaltySeconds.coerceIn(5, 120)
        val maxCombo = gameRecordMeta["maxCombo"] as? Int ?: 0
        finishGameRecordSimple("得分 $score · 最高连击 $maxCombo · ${if (byQuit) "主动结束" else "漏掉·进入惩罚 ${seconds} 秒"}")
        val durationMs = seconds * 1000L
        app.ble.gamePenalty(s, v, e, durationMs)
        gamePenaltyUntilElapsed = SystemClock.elapsedRealtime() + durationMs
        Log.i(
            TAG,
            "${if (byQuit) "forfeit(as failure)" else "miss"} score=$score penaltyPercent=${c.penaltyPercent} seconds=$seconds outputs=$s/$v/$e",
        )
        gameLastAction = if (byQuit) {
            "已结束本局（按失败处理，得分 $score）→ 惩罚模式 ${seconds} 秒：吮吸 $s / 震动 $v / 电流 $e"
        } else {
            "本局失败（得分 $score）→ 惩罚模式 ${seconds} 秒：吮吸 $s / 震动 $v / 电流 $e"
        }
        updateGameControlsEnabled(false)
        lastGameReadySig = null
        updateGameReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
        gameReadyStatus.text = gameLastAction
    }

    private fun handleGamePenaltyEnded() {
        if (gameActive) return
        Log.i(TAG, "penalty ended")
        gamePenaltyUntilElapsed = 0
        gameLastAction = ""
        updateGameControlsEnabled(true)
        lastGameReadySig = null
        updateGameReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
    }

    private fun updateGameReadiness(s: ControlSnapshot, c: CaptureUiState, force: Boolean = false) {
        val capActive = c.running || c.starting
        val penaltyLeftSec = penaltyRemainingSeconds()
        val ready: Boolean
        val reason: String
        when {
            gameActive -> {
                ready = false
                reason = ""
            }
            penaltyLeftSec > 0 -> {
                ready = false
                reason = "惩罚模式进行中，剩余 $penaltyLeftSec 秒，暂时不能重新开始"
            }
            snakeActive || match3Active || flapActive || jumpActive || traditionalActive || edgeingActive -> {
                ready = false
                reason = when {
                    traditionalActive -> "控制台运行中，请先停止控制台"
                    edgeingActive -> "寸止模式运行中，请先停止寸止模式"
                    else -> "其他小游戏进行中，请先结束后再开始打地鼠"
                }
            }
            s.mode != ControlMode.LOCAL -> {
                ready = false
                reason = "小游戏仅支持「直连本机」模式：请到「连接设备」页切换为直连并连接啵啵贝"
            }
            !s.linkConnected -> {
                ready = false
                reason = "尚未连接啵啵贝：请到「连接设备」页扫描并连接"
            }
            !s.deviceReady -> {
                ready = false
                reason = "蓝牙设备尚未就绪，请重新连接"
            }
            capActive -> {
                ready = false
                reason = "声控采集进行中：请到「声控」页停止采集后再开始游戏"
            }
            else -> {
                ready = true
                reason = "连接就绪 · 无尽模式：打中触发，漏掉或结束本局即失败并进入惩罚"
            }
        }
        val status = when {
            gameActive -> "进行中 · $gameLastAction"
            gameLastAction.isNotEmpty() -> gameLastAction
            else -> reason
        }
        if (gameReadyStatus.text?.toString() != status) gameReadyStatus.text = status
        val signature = "$ready|$reason"
        if (force || signature != lastGameReadySig) {
            lastGameReadySig = signature
            val msgArg = JSONObject.quote(if (gameActive) "" else reason)
            gameWebView.evaluateJavascript(
                "window.BoboMole && window.BoboMole.setReady(${if (ready) "true" else "false"}, $msgArg)",
                null,
            )
        }
    }

    private fun resetGameOnLeave(reason: String) {
        val wasPenalty = SystemClock.elapsedRealtime() < gamePenaltyUntilElapsed
        if (gameActive || wasPenalty) Log.i(TAG, "end: $reason")
        val maxCombo = gameRecordMeta["maxCombo"] as? Int ?: 0
        finishGameRecordSimple("中止 · 最高连击 $maxCombo · $reason")
        gameActive = false
        gamePenaltyUntilElapsed = 0
        gameLastAction = ""
        app.ble.stopGame()
        updateGameControlsEnabled(true)
        lastGameReadySig = null
        if (gameWebLoaded) {
            gameWebView.evaluateJavascript(
                "window.BoboMole && window.BoboMole.stopForLeave(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    private fun endGameDueToNative(reason: String) {
        val wasPenalty = SystemClock.elapsedRealtime() < gamePenaltyUntilElapsed
        if (!gameActive && !wasPenalty) return
        Log.i(TAG, "end: $reason")
        val maxCombo = gameRecordMeta["maxCombo"] as? Int ?: 0
        finishGameRecordSimple("中止 · 最高连击 $maxCombo · $reason")
        gameActive = false
        gamePenaltyUntilElapsed = 0
        gameLastAction = ""
        app.ble.stopGame()
        updateGameControlsEnabled(true)
        lastGameReadySig = null
        if (gameWebLoaded) {
            gameWebView.evaluateJavascript(
                "window.BoboMole && window.BoboMole.forceStop(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    // ============================================================ 贪吃蛇《体温》原生联动
    private fun tryStartSnakeOnUi(): String {
        synchronized(gameLock) {
            if (snakeActive) return "贪吃蛇已在进行中"
            if (match3Active) return "消消乐进行中，请先结束消消乐"
            if (flapActive) return "扑翅进行中，请先结束扑翅"
            if (jumpActive) return "跳一跳进行中，请先结束跳一跳"
            if (traditionalActive) return "控制台运行中，请先停止控制台"
            if (edgeingActive) return "寸止模式运行中，请先停止寸止模式"
            if (gameActive || penaltyRemainingSeconds() > 0) return "打地鼠游戏或惩罚进行中，请先结束后再开始贪吃蛇"
            if (currentTab != HomeTab.GAME || gameSubView != GameSubView.SNAKE) return "请先在小游戏菜单进入「贪吃蛇」页"
            val s = app.controlSnapshot.value
            if (s.mode != ControlMode.LOCAL) return "当前是联机模式：小游戏仅支持「直连本机」"
            if (!s.linkConnected || !s.deviceReady) return "啵啵贝尚未连接就绪，请先到「连接设备」页连接"
            val cap = app.captureState.value
            if (cap.running || cap.starting) return "声控采集进行中，请先到「声控」页停止采集"
            activeSnakeConfig = app.snakeConfig.config.normalized()
            snakeActive = true
            startGameRecord("小游戏·贪吃蛇·体温")
            snakeLastAction = "进行中 · 贪吃蛇《体温》"
            updateSnakeControlsEnabled(false)
            lastSnakeReadySig = null
            updateSnakeReadiness(s, cap, force = true)
            app.ble.snakeBegin()
            Log.i(
                TAG,
                "snake start D/P=${activeSnakeConfig.dSuction}/${activeSnakeConfig.pSuction} V=${activeSnakeConfig.dVibration}/${activeSnakeConfig.pVibration} E=${activeSnakeConfig.cElectric}/${activeSnakeConfig.electricEnabled} penalty=${activeSnakeConfig.penaltySeconds}s",
            )
            return "OK"
        }
    }

    private fun handleSnakeStoppedByJs() {
        Log.i(TAG, "snake stop (native zero)")
        finishGameRecordFromWeb(snakeWebView, "贪吃蛇结束")
        snakeActive = false
        snakeLastAction = ""
        app.ble.stopGame()
        updateSnakeControlsEnabled(true)
        lastSnakeReadySig = null
        updateSnakeReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
    }

    private fun resetSnakeOnLeave(reason: String) {
        if (snakeActive) Log.i(TAG, "snake end: $reason")
        finishGameRecordSimple("中止 · $reason")
        snakeActive = false
        snakeLastAction = ""
        app.ble.stopGame()
        updateSnakeControlsEnabled(true)
        lastSnakeReadySig = null
        if (snakeWebLoaded) {
            snakeWebView.evaluateJavascript(
                "window.BoboSnake && window.BoboSnake.forceStop(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    private fun updateSnakeReadiness(s: ControlSnapshot, c: CaptureUiState, force: Boolean = false) {
        val capActive = c.running || c.starting
        val ready: Boolean
        val reason: String
        when {
            snakeActive -> {
                ready = false
                reason = ""
            }
            currentTab != HomeTab.GAME || gameSubView != GameSubView.SNAKE -> {
                ready = false
                reason = "请先在小游戏菜单进入「贪吃蛇」页"
            }
            gameActive || penaltyRemainingSeconds() > 0 -> {
                ready = false
                reason = "打地鼠游戏或惩罚进行中，请先结束后再开始贪吃蛇"
            }
            match3Active -> {
                ready = false
                reason = "消消乐进行中，请先结束后再开始贪吃蛇"
            }
            flapActive -> {
                ready = false
                reason = "扑翅进行中，请先结束后再开始贪吃蛇"
            }
            jumpActive -> {
                ready = false
                reason = "跳一跳进行中，请先结束后再开始贪吃蛇"
            }
            traditionalActive -> {
                ready = false
                reason = "控制台运行中，请先停止控制台后再开始贪吃蛇"
            }
            edgeingActive -> {
                ready = false
                reason = "寸止模式运行中，请先停止寸止模式后再开始贪吃蛇"
            }
            s.mode != ControlMode.LOCAL -> {
                ready = false
                reason = "小游戏仅支持「直连本机」模式：请到「连接设备」页切换为直连并连接啵啵贝"
            }
            !s.linkConnected -> {
                ready = false
                reason = "尚未连接啵啵贝：请到「连接设备」页扫描并连接"
            }
            !s.deviceReady -> {
                ready = false
                reason = "蓝牙设备尚未就绪，请重新连接"
            }
            capActive -> {
                ready = false
                reason = "声控采集进行中：请到「声控」页停止采集后再开始游戏"
            }
            else -> {
                ready = true
                reason = "连接就绪 · 贪吃蛇《体温》：先在页面设定 D/P/C 上限，再点击开始游戏"
            }
        }
        val status = when {
            snakeActive -> snakeLastAction.ifEmpty { "进行中 · 贪吃蛇《体温》" }
            snakeLastAction.isNotEmpty() -> snakeLastAction
            else -> reason
        }
        if (snakeReadyStatus.text?.toString() != status) snakeReadyStatus.text = status
        val signature = "$ready|$reason"
        if (force || signature != lastSnakeReadySig) {
            lastSnakeReadySig = signature
            val msgArg = JSONObject.quote(if (snakeActive) "" else reason)
            snakeWebView.evaluateJavascript(
                "window.BoboSnake && window.BoboSnake.setReady(${if (ready) "true" else "false"}, $msgArg)",
                null,
            )
        }
    }

    // ============================================================ 消消乐《回甘》原生联动
    private fun tryStartMatch3OnUi(): String {
        synchronized(gameLock) {
            if (match3Active) return "消消乐已在进行中"
            if (gameActive || penaltyRemainingSeconds() > 0) return "打地鼠游戏或惩罚进行中，请先结束后再开始消消乐"
            if (snakeActive) return "贪吃蛇进行中，请先结束后再开始消消乐"
            if (flapActive) return "扑翅进行中，请先结束后再开始消消乐"
            if (jumpActive) return "跳一跳进行中，请先结束后再开始消消乐"
            if (traditionalActive) return "控制台运行中，请先停止控制台"
            if (edgeingActive) return "寸止模式运行中，请先停止寸止模式"
            if (currentTab != HomeTab.GAME || gameSubView != GameSubView.MATCH3) return "请先在小游戏菜单进入「消消乐」页"
            val s = app.controlSnapshot.value
            if (s.mode != ControlMode.LOCAL) return "当前是联机模式：小游戏仅支持「直连本机」"
            if (!s.linkConnected || !s.deviceReady) return "啵啵贝尚未连接就绪，请先到「连接设备」页连接"
            val cap = app.captureState.value
            if (cap.running || cap.starting) return "声控采集进行中，请先到「声控」页停止采集"
            activeMatch3Config = app.match3Config.config.normalized()
            match3Active = true
            startGameRecord("小游戏·消消乐·回甘")
            match3LastAction = "进行中 · 消消乐《回甘》"
            updateMatch3ControlsEnabled(false)
            lastMatch3ReadySig = null
            updateMatch3Readiness(s, cap, force = true)
            app.ble.snakeBegin()
            Log.i(
                TAG,
                "match3 start D/P=${activeMatch3Config.dSuction}/${activeMatch3Config.pSuction} V=${activeMatch3Config.dVibration}/${activeMatch3Config.pVibration} E=${activeMatch3Config.cElectric}/${activeMatch3Config.electricEnabled} inv=${activeMatch3Config.inventoryBonus} caramel=${activeMatch3Config.caramelMode}",
            )
            return "OK"
        }
    }

    private fun handleMatch3StoppedByJs() {
        Log.i(TAG, "match3 stop (native zero)")
        finishGameRecordFromWeb(match3WebView, "消消乐结束")
        match3Active = false
        match3LastAction = ""
        app.ble.stopGame()
        updateMatch3ControlsEnabled(true)
        lastMatch3ReadySig = null
        updateMatch3Readiness(app.controlSnapshot.value, app.captureState.value, force = true)
    }

    private fun resetMatch3OnLeave(reason: String) {
        if (match3Active) Log.i(TAG, "match3 end: $reason")
        finishGameRecordSimple("中止 · $reason")
        match3Active = false
        match3LastAction = ""
        app.ble.stopGame()
        updateMatch3ControlsEnabled(true)
        lastMatch3ReadySig = null
        if (match3WebLoaded) {
            match3WebView.evaluateJavascript(
                "window.BoboMatch3 && window.BoboMatch3.forceStop(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    private fun updateMatch3Readiness(s: ControlSnapshot, c: CaptureUiState, force: Boolean = false) {
        val capActive = c.running || c.starting
        val ready: Boolean
        val reason: String
        when {
            match3Active -> { ready = false; reason = "" }
            currentTab != HomeTab.GAME || gameSubView != GameSubView.MATCH3 -> { ready = false; reason = "请先在小游戏菜单进入「消消乐」页" }
            gameActive || penaltyRemainingSeconds() > 0 -> { ready = false; reason = "打地鼠游戏或惩罚进行中，请先结束后再开始消消乐" }
            snakeActive -> { ready = false; reason = "贪吃蛇进行中，请先结束后再开始消消乐" }
            flapActive -> { ready = false; reason = "扑翅进行中，请先结束后再开始消消乐" }
            jumpActive -> { ready = false; reason = "跳一跳进行中，请先结束后再开始消消乐" }
            traditionalActive -> { ready = false; reason = "控制台运行中，请先停止控制台后再开始消消乐" }
            edgeingActive -> { ready = false; reason = "寸止模式运行中，请先停止寸止模式后再开始消消乐" }
            s.mode != ControlMode.LOCAL -> { ready = false; reason = "小游戏仅支持「直连本机」模式：请到「连接设备」页切换为直连并连接啵啵贝" }
            !s.linkConnected -> { ready = false; reason = "尚未连接啵啵贝：请到「连接设备」页扫描并连接" }
            !s.deviceReady -> { ready = false; reason = "蓝牙设备尚未就绪，请重新连接" }
            capActive -> { ready = false; reason = "声控采集进行中：请到「声控」页停止采集后再开始游戏" }
            else -> { ready = true; reason = "连接就绪 · 消消乐《回甘》：先在页面设定上限与开关，再点击开始游戏" }
        }
        val status = when {
            match3Active -> match3LastAction.ifEmpty { "进行中 · 消消乐《回甘》" }
            match3LastAction.isNotEmpty() -> match3LastAction
            else -> reason
        }
        if (match3ReadyStatus.text?.toString() != status) match3ReadyStatus.text = status
        val signature = "$ready|$reason"
        if (force || signature != lastMatch3ReadySig) {
            lastMatch3ReadySig = signature
            val msgArg = JSONObject.quote(if (match3Active) "" else reason)
            match3WebView.evaluateJavascript(
                "window.BoboMatch3 && window.BoboMatch3.setReady(${if (ready) "true" else "false"}, $msgArg)",
                null,
            )
        }
    }

    // ============================================================ 扑翅《高度驱动》原生联动
    private fun tryStartFlapOnUi(): String {
        synchronized(gameLock) {
            if (flapActive) return "扑翅已在进行中"
            if (gameActive || penaltyRemainingSeconds() > 0) return "打地鼠游戏或惩罚进行中，请先结束后再开始扑翅"
            if (snakeActive) return "贪吃蛇进行中，请先结束后再开始扑翅"
            if (match3Active) return "消消乐进行中，请先结束后再开始扑翅"
            if (jumpActive) return "跳一跳进行中，请先结束后再开始扑翅"
            if (traditionalActive) return "控制台运行中，请先停止控制台"
            if (edgeingActive) return "寸止模式运行中，请先停止寸止模式"
            if (currentTab != HomeTab.GAME || gameSubView != GameSubView.FLAP) return "请先在小游戏菜单进入「扑翅」页"
            val s = app.controlSnapshot.value
            if (s.mode != ControlMode.LOCAL) return "当前是联机模式：小游戏仅支持「直连本机」"
            if (!s.linkConnected || !s.deviceReady) return "啵啵贝尚未连接就绪，请先到「连接设备」页连接"
            val cap = app.captureState.value
            if (cap.running || cap.starting) return "声控采集进行中，请先到「声控」页停止采集"
            activeFlapConfig = app.flapConfig.config.normalized()
            flapActive = true
            startGameRecord("小游戏·扑翅·高度驱动")
            flapLastAction = "进行中 · 扑翅《高度驱动》"
            updateFlapControlsEnabled(false)
            lastFlapReadySig = null
            updateFlapReadiness(s, cap, force = true)
            pushFlapConfigToWeb()
            app.ble.snakeBegin()
            Log.i(
                TAG,
                "flap start D/P=${activeFlapConfig.dSuction}/${activeFlapConfig.pSuction} V=${activeFlapConfig.dVibration}/${activeFlapConfig.pVibration} E=${activeFlapConfig.cElectric}/${activeFlapConfig.electricEnabled} mode=${activeFlapConfig.mode} T=${activeFlapConfig.burstSeconds}s",
            )
            return "OK"
        }
    }

    private fun handleFlapStoppedByJs() {
        Log.i(TAG, "flap stop (native zero)")
        finishGameRecordFromWeb(flapWebView, "扑翅结束")
        flapActive = false
        flapLastAction = ""
        app.ble.stopGame()
        updateFlapControlsEnabled(true)
        lastFlapReadySig = null
        updateFlapReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
    }

    private fun resetFlapOnLeave(reason: String) {
        if (flapActive) Log.i(TAG, "flap end: $reason")
        finishGameRecordSimple("中止 · $reason")
        flapActive = false
        flapLastAction = ""
        app.ble.stopGame()
        updateFlapControlsEnabled(true)
        lastFlapReadySig = null
        if (flapWebLoaded) {
            flapWebView.evaluateJavascript(
                "window.BoboFlap && window.BoboFlap.forceStop(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    private fun updateFlapReadiness(s: ControlSnapshot, c: CaptureUiState, force: Boolean = false) {
        val capActive = c.running || c.starting
        val ready: Boolean
        val reason: String
        when {
            flapActive -> { ready = false; reason = "" }
            currentTab != HomeTab.GAME || gameSubView != GameSubView.FLAP -> { ready = false; reason = "请先在小游戏菜单进入「扑翅」页" }
            gameActive || penaltyRemainingSeconds() > 0 -> { ready = false; reason = "打地鼠游戏或惩罚进行中，请先结束后再开始扑翅" }
            snakeActive -> { ready = false; reason = "贪吃蛇进行中，请先结束后再开始扑翅" }
            match3Active -> { ready = false; reason = "消消乐进行中，请先结束后再开始扑翅" }
            jumpActive -> { ready = false; reason = "跳一跳进行中，请先结束后再开始扑翅" }
            traditionalActive -> { ready = false; reason = "控制台运行中，请先停止控制台后再开始扑翅" }
            edgeingActive -> { ready = false; reason = "寸止模式运行中，请先停止寸止模式后再开始扑翅" }
            s.mode != ControlMode.LOCAL -> { ready = false; reason = "小游戏仅支持「直连本机」模式：请到「连接设备」页切换为直连并连接啵啵贝" }
            !s.linkConnected -> { ready = false; reason = "尚未连接啵啵贝：请到「连接设备」页扫描并连接" }
            !s.deviceReady -> { ready = false; reason = "蓝牙设备尚未就绪，请重新连接" }
            capActive -> { ready = false; reason = "声控采集进行中：请到「声控」页停止采集后再开始游戏" }
            else -> { ready = true; reason = "连接就绪 · 扑翅《高度驱动》：可在上方设定模式与上限，点击画面 / 空格 / ↑ 起飞" }
        }
        val status = when {
            flapActive -> flapLastAction.ifEmpty { "进行中 · 扑翅《高度驱动》" }
            flapLastAction.isNotEmpty() -> flapLastAction
            else -> reason
        }
        if (flapReadyStatus.text?.toString() != status) flapReadyStatus.text = status
        val signature = "$ready|$reason"
        if (force || signature != lastFlapReadySig) {
            lastFlapReadySig = signature
            val msgArg = JSONObject.quote(if (flapActive) "" else reason)
            flapWebView.evaluateJavascript(
                "window.BoboFlap && window.BoboFlap.setReady(${if (ready) "true" else "false"}, $msgArg)",
                null,
            )
        }
    }

    // ============================================================ 跳一跳《蓄力》原生联动
    private fun tryStartJumpOnUi(): String {
        synchronized(gameLock) {
            if (jumpActive) return "跳一跳已在进行中"
            if (gameActive || penaltyRemainingSeconds() > 0) return "打地鼠游戏或惩罚进行中，请先结束后再开始跳一跳"
            if (snakeActive) return "贪吃蛇进行中，请先结束后再开始跳一跳"
            if (match3Active) return "消消乐进行中，请先结束后再开始跳一跳"
            if (flapActive) return "扑翅进行中，请先结束后再开始跳一跳"
            if (traditionalActive) return "控制台运行中，请先停止控制台"
            if (edgeingActive) return "寸止模式运行中，请先停止寸止模式"
            if (currentTab != HomeTab.GAME || gameSubView != GameSubView.JUMP) return "请先在小游戏菜单进入「跳一跳」页"
            val s = app.controlSnapshot.value
            if (s.mode != ControlMode.LOCAL) return "当前是联机模式：小游戏仅支持「直连本机」"
            if (!s.linkConnected || !s.deviceReady) return "啵啵贝尚未连接就绪，请先到「连接设备」页连接"
            val cap = app.captureState.value
            if (cap.running || cap.starting) return "声控采集进行中，请先到「声控」页停止采集"
            activeJumpConfig = app.jumpConfig.config.normalized()
            jumpActive = true
            startGameRecord("小游戏·跳一跳·蓄力")
            jumpLastAction = "进行中 · 跳一跳《蓄力》"
            updateJumpControlsEnabled(false)
            lastJumpReadySig = null
            updateJumpReadiness(s, cap, force = true)
            pushJumpConfigToWeb()
            app.ble.snakeBegin()
            Log.i(
                TAG,
                "jump start D/P=${activeJumpConfig.dSuction}/${activeJumpConfig.pSuction} V=${activeJumpConfig.dVibration}/${activeJumpConfig.pVibration} E=${activeJumpConfig.cElectric}/${activeJumpConfig.electricEnabled} mode=${activeJumpConfig.mode} baseT=${activeJumpConfig.baseT}s Tburst=${activeJumpConfig.burstSeconds}s dwell=${activeJumpConfig.dwellWave} tick=${activeJumpConfig.chargeTick}",
            )
            return "OK"
        }
    }

    private fun handleJumpStoppedByJs() {
        Log.i(TAG, "jump stop (native zero)")
        finishGameRecordFromWeb(jumpWebView, "跳一跳结束")
        jumpActive = false
        jumpLastAction = ""
        app.ble.stopGame()
        updateJumpControlsEnabled(true)
        lastJumpReadySig = null
        updateJumpReadiness(app.controlSnapshot.value, app.captureState.value, force = true)
    }

    private fun resetJumpOnLeave(reason: String) {
        if (jumpActive) Log.i(TAG, "jump end: $reason")
        finishGameRecordSimple("中止 · $reason")
        jumpActive = false
        jumpLastAction = ""
        app.ble.stopGame()
        updateJumpControlsEnabled(true)
        lastJumpReadySig = null
        if (jumpWebLoaded) {
            jumpWebView.evaluateJavascript(
                "window.BoboJump && window.BoboJump.forceStop(${JSONObject.quote(reason)})",
                null,
            )
        }
    }

    private fun updateJumpReadiness(s: ControlSnapshot, c: CaptureUiState, force: Boolean = false) {
        val capActive = c.running || c.starting
        val ready: Boolean
        val reason: String
        when {
            jumpActive -> { ready = false; reason = "" }
            currentTab != HomeTab.GAME || gameSubView != GameSubView.JUMP -> { ready = false; reason = "请先在小游戏菜单进入「跳一跳」页" }
            gameActive || penaltyRemainingSeconds() > 0 -> { ready = false; reason = "打地鼠游戏或惩罚进行中，请先结束后再开始跳一跳" }
            snakeActive -> { ready = false; reason = "贪吃蛇进行中，请先结束后再开始跳一跳" }
            match3Active -> { ready = false; reason = "消消乐进行中，请先结束后再开始跳一跳" }
            flapActive -> { ready = false; reason = "扑翅进行中，请先结束后再开始跳一跳" }
            traditionalActive -> { ready = false; reason = "控制台运行中，请先停止控制台后再开始跳一跳" }
            edgeingActive -> { ready = false; reason = "寸止模式运行中，请先停止寸止模式后再开始跳一跳" }
            s.mode != ControlMode.LOCAL -> { ready = false; reason = "小游戏仅支持「直连本机」模式：请到「连接设备」页切换为直连并连接啵啵贝" }
            !s.linkConnected -> { ready = false; reason = "尚未连接啵啵贝：请到「连接设备」页扫描并连接" }
            !s.deviceReady -> { ready = false; reason = "蓝牙设备尚未就绪，请重新连接" }
            capActive -> { ready = false; reason = "声控采集进行中：请到「声控」页停止采集后再开始游戏" }
            else -> { ready = true; reason = "连接就绪 · 跳一跳《蓄力》：可在上方设定模式与上限，按住画面 / 空格 / 按钮蓄力" }
        }
        val status = when {
            jumpActive -> jumpLastAction.ifEmpty { "进行中 · 跳一跳《蓄力》" }
            jumpLastAction.isNotEmpty() -> jumpLastAction
            else -> reason
        }
        if (jumpReadyStatus.text?.toString() != status) jumpReadyStatus.text = status
        val signature = "$ready|$reason"
        if (force || signature != lastJumpReadySig) {
            lastJumpReadySig = signature
            val msgArg = JSONObject.quote(if (jumpActive) "" else reason)
            jumpWebView.evaluateJavascript(
                "window.BoboJump && window.BoboJump.setReady(${if (ready) "true" else "false"}, $msgArg)",
                null,
            )
        }
    }

    private fun showGameSubView(view: GameSubView) {
        if (gameSubView == view) return
        when (gameSubView) {
            GameSubView.MOLE -> resetGameOnLeave("已返回小游戏菜单，本局已结束")
            GameSubView.SNAKE -> resetSnakeOnLeave("已返回小游戏菜单，本局已中止")
            GameSubView.MATCH3 -> resetMatch3OnLeave("已返回小游戏菜单，本局已中止")
            GameSubView.FLAP -> resetFlapOnLeave("已返回小游戏菜单，本局已中止")
            GameSubView.JUMP -> resetJumpOnLeave("已返回小游戏菜单，本局已中止")
            GameSubView.MENU -> Unit
        }
        gameSubView = view
        applyTabVisibility()
        rootScroll.post { rootScroll.scrollTo(0, 0) }
        lastGameReadySig = null
        lastSnakeReadySig = null
        lastMatch3ReadySig = null
        lastFlapReadySig = null
        lastJumpReadySig = null
        render(app.controlSnapshot.value, app.captureState.value)
    }

    private fun switchTab(tab: HomeTab) {
        if (currentTab == tab) return
        if (tab != HomeTab.EDGEING && (currentTab == HomeTab.EDGEING || edgeingActive)) {
            stopEdgeing("已离开寸止模式，输出已归零")
        }
        if (tab != HomeTab.TRADITIONAL && ::presetElectric.isInitialized) presetElectric.progress = 0
        if (tab != HomeTab.TRADITIONAL && traditionalActive) {
            stopTraditional("已离开控制台，输出已归零")
        }
        if (currentTab == HomeTab.GAME) {
            resetGameOnLeave("已离开小游戏，本局已结束")
            resetSnakeOnLeave("已离开小游戏，本局已中止")
            resetMatch3OnLeave("已离开小游戏，本局已中止")
            resetFlapOnLeave("已离开小游戏，本局已中止")
            resetJumpOnLeave("已离开小游戏，本局已中止")
        }
        currentTab = tab
        if (tab == HomeTab.GAME) gameSubView = GameSubView.MENU
        if (tab == HomeTab.TRADITIONAL && !traditionalActive) traditionalStatusMessage = ""
        if (tab == HomeTab.RECORD) dataCenter.refresh()
        applyTabVisibility()
        rootScroll.post { rootScroll.scrollTo(0, 0) }
        lastGameReadySig = null
        lastSnakeReadySig = null
        lastMatch3ReadySig = null
        lastFlapReadySig = null
        lastJumpReadySig = null
        traditionalUiSig = null
        refreshTraditionalUi(force = true)
        render(app.controlSnapshot.value, app.captureState.value)
    }

    private fun setupAppearance() {
        fun bind(id: Int, day: Boolean) {
            val button = findViewById<MaterialButton>(id)
            val active = app.dayMode == day
            val foreground = getColor(if (active) R.color.on_accent else R.color.muted)
            button.isSelected = active
            button.setTextColor(foreground)
            button.iconTint = ColorStateList.valueOf(foreground)
            button.backgroundTintList = ColorStateList.valueOf(
                getColor(if (active) R.color.accent else R.color.control_surface)
            )
            button.setOnClickListener { app.setDayMode(day) }
        }
        bind(R.id.themeNight, false)
        bind(R.id.themeDay, true)
    }

    private fun applyTabVisibility() {
        val tab = currentTab
        when (tab) {
            HomeTab.CONNECT -> {
                headerTitle.text = "连接设备"
            }
            HomeTab.AUDIO -> {
                headerTitle.text = "声控"
            }
            HomeTab.EDGEING -> {
                headerTitle.text = "寸止模式"
            }
            HomeTab.TRADITIONAL -> {
                headerTitle.text = "控制台"
            }
            HomeTab.GAME -> {
                headerTitle.text = "小游戏"
            }
            HomeTab.RECORD -> {
                headerTitle.text = "数据中心"
            }
        }
        modeRow.visibility = if (tab == HomeTab.CONNECT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.appearanceRow).visibility = modeRow.visibility
        cardCapture.visibility = if (tab == HomeTab.AUDIO) View.VISIBLE else View.GONE
        cardLive.visibility = if (tab == HomeTab.AUDIO) View.VISIBLE else View.GONE
        cardMapping.visibility = if (tab == HomeTab.AUDIO) View.VISIBLE else View.GONE
        cardHowTo.visibility = if (tab == HomeTab.AUDIO) View.VISIBLE else View.GONE
        pageGame.visibility = if (tab == HomeTab.GAME) View.VISIBLE else View.GONE
        gameMenu.visibility = if (gameSubView == GameSubView.MENU) View.VISIBLE else View.GONE
        pageMole.visibility = if (gameSubView == GameSubView.MOLE) View.VISIBLE else View.GONE
        pageSnake.visibility = if (gameSubView == GameSubView.SNAKE) View.VISIBLE else View.GONE
        pageMatch3.visibility = if (gameSubView == GameSubView.MATCH3) View.VISIBLE else View.GONE
        pageFlap.visibility = if (gameSubView == GameSubView.FLAP) View.VISIBLE else View.GONE
        pageJump.visibility = if (gameSubView == GameSubView.JUMP) View.VISIBLE else View.GONE
        pageTraditional.visibility = if (tab == HomeTab.TRADITIONAL) View.VISIBLE else View.GONE
        pageEdgeing.visibility = if (tab == HomeTab.EDGEING) View.VISIBLE else View.GONE
        pageRecord.visibility = if (tab == HomeTab.RECORD) View.VISIBLE else View.GONE
        if (tab == HomeTab.CONNECT) {
            val local = app.controlMode.value == ControlMode.LOCAL
            cardLocal.visibility = if (local) View.VISIBLE else View.GONE
            cardRemote.visibility = if (local) View.GONE else View.VISIBLE
        } else {
            cardLocal.visibility = View.GONE
            cardRemote.visibility = View.GONE
        }
        val accent = ContextCompat.getColor(this, R.color.accent)
        val muted = ContextCompat.getColor(this, R.color.muted)
        fun styleNav(label: TextView, indicator: View, selected: Boolean) {
            label.setTextColor(if (selected) accent else muted)
            indicator.backgroundTintList = ColorStateList.valueOf(if (selected) accent else muted)
        }
        styleNav(navLabelConnect, navIndConnect, tab == HomeTab.CONNECT)
        styleNav(navLabelAudio, navIndAudio, tab == HomeTab.AUDIO)
        styleNav(navLabelEdgeing, navIndEdgeing, tab == HomeTab.EDGEING)
        styleNav(navLabelTraditional, navIndTraditional, tab == HomeTab.TRADITIONAL)
        styleNav(navLabelGame, navIndGame, tab == HomeTab.GAME)
        styleNav(navLabelRecord, navIndRecord, tab == HomeTab.RECORD)
    }

    // ============================================================ 模式切换 / 蓝牙权限
    private fun switchMode(newMode: ControlMode) {
        val cap = app.captureState.value
        if (cap.running || cap.starting) {
            toast("声控进行中，请先停止采集再切换模式")
            render(app.controlSnapshot.value, app.captureState.value)
            return
        }
        val current = app.controlMode.value
        if (current == newMode) return
        if (traditionalActive) stopTraditional("切换连接模式，控制台输出已归零")
        if (edgeingActive) stopEdgeing("切换连接模式，寸止模式输出已归零")
        app.setControlMode(newMode)
        if (newMode == ControlMode.LOCAL) {
            client.disconnect()
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            toast("已切换到直连本机：点击“扫描蓝牙设备”后自己选择啵啵贝")
        } else {
            app.ble.stopScan()
            app.ble.stopAll()
            toast("被控方创建邀请，控制方输入邀请码")
        }
    }

    private fun withBleReady(action: () -> Unit) {
        if (app.controlMode.value != ControlMode.LOCAL) return
        if (!BoboBleManager.hasBlePermissions(this)) {
            pendingBleAction = action
            blePermissionLauncher.launch(BoboBleManager.requiredBlePermissions())
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            toast("这台设备不支持蓝牙")
            return
        }
        if (!adapter.isEnabled) {
            pendingBleAction = action
            try {
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (e: Exception) {
                pendingBleAction = null
                toast("请先在系统设置中打开蓝牙")
            }
            return
        }
        if (Build.VERSION.SDK_INT < 31) {
            val lm = getSystemService(LocationManager::class.java)
            if (lm != null && !lm.isLocationEnabled) {
                toast("Android 10/11 扫描 BLE 需要打开系统定位开关")
                return
            }
        }
        action()
    }

    // ============================================================ 监听器
    private fun setupListeners() {
        btnModeLocal.setOnClickListener { switchMode(ControlMode.LOCAL) }
        btnModeRemote.setOnClickListener { switchMode(ControlMode.REMOTE) }
        navConnect.setOnClickListener { switchTab(HomeTab.CONNECT) }
        navAudio.setOnClickListener { switchTab(HomeTab.AUDIO) }
        navEdgeing.setOnClickListener { switchTab(HomeTab.EDGEING) }
        navTraditional.setOnClickListener { switchTab(HomeTab.TRADITIONAL) }
        navGame.setOnClickListener { switchTab(HomeTab.GAME) }
        navRecord.setOnClickListener { switchTab(HomeTab.RECORD) }
        findViewById<MaterialButton>(R.id.btnHeart).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("危险提示")
                .setIcon(R.drawable.ic_heart_warning)
                .setMessage("高血压、心脑血管疾病以及其他基础病患者请勿使用此模式。")
                .setCancelable(false)
                .setNegativeButton("退出", null)
                .setPositiveButton("已了解，继续") { _, _ ->
                    if (currentTab == HomeTab.GAME && gameSubView == GameSubView.MENU && !isFinishing) {
                        heartDialog = HeartDialog(this, app) { time, outcome ->
                            addRecord("心动模式", time, outcome)
                        }.also { it.show() }
                    }
                }.show()
        }
        findViewById<View>(R.id.btnPulse).setOnClickListener {
            pulse = PulseDialog(this,app) {
                !traditionalActive && !edgeingActive && !gameActive && !snakeActive &&
                !match3Active && !flapActive && !jumpActive && penaltyRemainingSeconds()==0L &&
                !app.captureState.value.running && !app.captureState.value.starting &&
                client.state.value.conn==ConnState.DISCONNECTED && app.controlMode.value==ControlMode.LOCAL
            }.also { it.show() }
        }
        findViewById<View>(R.id.btnTug).setOnClickListener {
            tug = TugDialog(this,app) {
                !traditionalActive && !edgeingActive && !gameActive && !snakeActive &&
                !match3Active && !flapActive && !jumpActive && penaltyRemainingSeconds()==0L &&
                !app.captureState.value.running && !app.captureState.value.starting &&
                client.state.value.conn==ConnState.DISCONNECTED && app.controlMode.value==ControlMode.LOCAL
            }.also { it.show() }
        }
        btnGameMole.setOnClickListener { showGameSubView(GameSubView.MOLE) }
        btnGameSnake.setOnClickListener { showGameSubView(GameSubView.SNAKE) }
        btnGameMatch3.setOnClickListener { showGameSubView(GameSubView.MATCH3) }
        btnGameFlap.setOnClickListener { showGameSubView(GameSubView.FLAP) }
        btnGameJump.setOnClickListener { showGameSubView(GameSubView.JUMP) }
        btnMoleBack.setOnClickListener { showGameSubView(GameSubView.MENU) }
        btnSnakeBack.setOnClickListener { showGameSubView(GameSubView.MENU) }
        btnMatch3Back.setOnClickListener { showGameSubView(GameSubView.MENU) }
        btnFlapBack.setOnClickListener { showGameSubView(GameSubView.MENU) }
        btnJumpBack.setOnClickListener { showGameSubView(GameSubView.MENU) }

        btnBleScan.setOnClickListener {
            withBleReady {
                if (app.ble.state.value.scanning) app.ble.stopScan() else app.ble.startScan()
            }
        }

        btnBleDisconnect.setOnClickListener {
            if (traditionalActive) stopTraditional("正在断开蓝牙，控制台已归零")
            if (edgeingActive) stopEdgeing("正在断开蓝牙，寸止模式已归零")
            app.ble.disconnect()
        }

        fun host(lan:Boolean) {
            if(app.ble.state.value.conn != BleConnState.READY) { toast("请先在直连本机中连接蓝牙设备"); return }
            val code=runCatching { PhoneLink.invite(lan) }.getOrNull()
            if(code==null) toast("请先连接 Wi-Fi 或开启热点") else client.connect(code,true)
        }
        findViewById<MaterialButton>(R.id.scanInvite).setOnClickListener {
            requestQrCamera.launch(android.Manifest.permission.CAMERA)
        }
        findViewById<MaterialButton>(R.id.pickInvite).setOnClickListener { pickInvite.launch("image/*") }
        findViewById<MaterialButton>(R.id.hostNet).setOnClickListener { host(false) }
        findViewById<MaterialButton>(R.id.hostLan).setOnClickListener { host(true) }
        findViewById<MaterialButton>(R.id.approvePhone).setOnClickListener {
            if(Settings.canDrawOverlays(this)) approveControl()
            else MaterialAlertDialogBuilder(this)
                .setTitle("后台紧急停止")
                .setMessage("开启悬浮窗后，切到后台可继续受控。未授权时切到后台会自动急停并保留联机。")
                .setPositiveButton("去授权") { _,_ -> openOverlaySettings() }
                .setNeutralButton("仅前台受控") { _,_ -> approveControl() }
                .setNegativeButton("取消",null).show()
        }
        findViewById<TextView>(R.id.invitation).setOnClickListener {
            client.invite?.let {
                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("联机邀请",it))
                toast("邀请码已复制")
            }
        }
        btnConnect.setOnClickListener {
            if(client.state.value.conn!=ConnState.DISCONNECTED) client.disconnect()
            else {
                client.connect(editToken.text.toString().trim(),false)
                editToken.text.clear()
                hideKeyboard()
            }
        }

        btnOverlayPerm.setOnClickListener { openOverlaySettings() }

        btnSystemCapture.setOnClickListener {
            val c = app.captureState.value
            if (c.running || c.starting) {
                stopCaptureService(AudioCaptureService.ACTION_STOP, toastText = "正在停止声控并归零…")
            } else {
                if (traditionalActive) { toast("控制台运行中，请先停止控制台再开始声控采集"); return@setOnClickListener }
                if (edgeingActive) { toast("寸止模式运行中，请先停止寸止模式再开始声控采集"); return@setOnClickListener }
                beginCapture(CaptureMode.SYSTEM)
            }
        }

        btnMicCapture.setOnClickListener {
            val c = app.captureState.value
            if (c.running || c.starting) {
                stopCaptureService(AudioCaptureService.ACTION_STOP, toastText = null)
            } else {
                if (traditionalActive) { toast("控制台运行中，请先停止控制台再开始声控采集"); return@setOnClickListener }
                if (edgeingActive) { toast("寸止模式运行中，请先停止寸止模式再开始声控采集"); return@setOnClickListener }
                beginCapture(CaptureMode.MIC)
            }
        }

        btnStopAll.setOnClickListener {
            if (traditionalActive) stopTraditional("已发送全部停止", toast = false)
            if (edgeingActive) stopEdgeing("已发送全部停止")
            val c = app.captureState.value
            if (c.running || c.starting) {
                stopCaptureService(AudioCaptureService.ACTION_STOP_ALL, toastText = null)
                return@setOnClickListener
            }
            val s = app.controlSnapshot.value
            when {
                s.mode == ControlMode.LOCAL && s.linkConnected -> {
                    app.ble.stopAll()
                    toast("已发送全部停止")
                }
                s.mode == ControlMode.REMOTE && s.linkConnected -> {
                    client.stopAll()
                    toast("已发送全部停止")
                }
                else -> toast(if (s.mode == ControlMode.LOCAL) "蓝牙设备未连接" else "尚未联机")
            }
        }
    }

    // ============================================================ 启动采集流程
    private fun beginCapture(mode: CaptureMode) {
        val c = app.captureState.value
        if (c.running || c.starting) return
        val s = app.controlSnapshot.value
        if (!s.linkConnected) {
            toast(if (s.mode == ControlMode.LOCAL) "请先在上方扫描并连接啵啵贝蓝牙设备" else "请先作为控制方加入联机")
            return
        }
        if (!s.deviceReady) {
            toast(if (s.mode == ControlMode.LOCAL) "蓝牙设备尚未就绪，请重新连接" else "请等待被控方授权")
            return
        }
        if (s.audioActive && !s.audioMine) {
            toast("正在由 ${s.audioBy ?: "对方"} 进行声控，请先停止对方的声控")
            return
        }
        pendingMode = mode
        if (!Settings.canDrawOverlays(this)) {
            toast("需要“显示在其他应用上层”权限，授权后会自动继续")
            openOverlaySettings()
            return
        }
        ensurePermissionsAndLaunch()
    }

    private fun ensurePermissionsAndLaunch() {
        val mode = pendingMode ?: return
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) {
            pendingMode = null
            launchCapture(mode)
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun launchCapture(mode: CaptureMode) {
        if (mode == CaptureMode.SYSTEM) {
            startActivity(
                Intent(this, CapturePermissionActivity::class.java)
                    .putExtra(CapturePermissionActivity.EXTRA_MODE, CaptureMode.SYSTEM.name)
            )
        } else {
            val svc = Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_START_MIC)
            ContextCompat.startForegroundService(this, svc)
        }
    }

    private fun stopCaptureService(action: String, toastText: String?) {
        try {
            startService(Intent(this, AudioCaptureService::class.java).setAction(action))
            if (toastText != null) toast(toastText)
        } catch (e: Exception) {
            toast("停止采集失败：${e.message}")
        }
    }

    private fun openOverlaySettings() {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            overlayLauncher.launch(intent)
        } catch (e: Exception) {
            toast("无法打开悬浮窗授权页：${e.message}")
        }
    }

    private fun updateOverlayStatus() {
        if (!::overlayStatus.isInitialized) return
        val ok = Settings.canDrawOverlays(this)
        overlayStatus.text = if (ok) "悬浮窗权限：已授予" else "悬浮窗权限：未授予（开始采集前需授权）"
        overlayStatus.setTextColor(ContextCompat.getColor(this, if (ok) R.color.ok else R.color.vibration))
        btnOverlayPerm.text = if (ok) "查看" else "去授权"
    }

    // ============================================================ 渲染：控制快照
    private fun render(s: ControlSnapshot, c: CaptureUiState) {
        renderControlled()
        val remoteStop=s.deviceMode=="estop" && !client.hosting
        if(remoteStop && !lastRemoteStop) toast("对方已紧急停止，联机保留")
        lastRemoteStop=remoteStop
        // ----- 模式按钮 -----
        val localSel = s.mode == ControlMode.LOCAL
        val accent = ContextCompat.getColor(this, R.color.accent)
        val inactiveBg = ContextCompat.getColor(this, R.color.control_surface)
        val selectedText = ContextCompat.getColor(this, R.color.on_accent)
        val muted = ContextCompat.getColor(this, R.color.muted)
        btnModeLocal.backgroundTintList = ColorStateList.valueOf(if (localSel) accent else inactiveBg)
        btnModeRemote.backgroundTintList = ColorStateList.valueOf(if (!localSel) accent else inactiveBg)
        btnModeLocal.setTextColor(if (localSel) selectedText else muted)
        btnModeRemote.setTextColor(if (!localSel) selectedText else muted)
        if (currentTab == HomeTab.CONNECT) {
            cardLocal.visibility = if (localSel) View.VISIBLE else View.GONE
            cardRemote.visibility = if (localSel) View.GONE else View.VISIBLE
        }

        // ----- 徽章 -----
        when (s.mode) {
            ControlMode.LOCAL -> when (s.bleConn) {
                BleConnState.READY -> setBadge(badgeConn, "蓝牙已连接", getColor(R.color.ok))
                BleConnState.CONNECTING -> setBadge(badgeConn, "蓝牙连接中…", getColor(R.color.vibration))
                else -> setBadge(badgeConn, "蓝牙未连接", ContextCompat.getColor(this, R.color.muted))
            }
            ControlMode.REMOTE -> when (s.remoteConn) {
                ConnState.CONNECTED -> setBadge(badgeConn, "已连接", getColor(R.color.ok))
                ConnState.CONNECTING -> setBadge(badgeConn, "连接中…", getColor(R.color.vibration))
                else -> setBadge(badgeConn, "未连接", ContextCompat.getColor(this, R.color.muted))
            }
        }
        if (s.deviceReady) {
            val text = when {
                s.mode == ControlMode.LOCAL -> "设备已就绪"
                s.deviceMode == "simulate" -> "模拟设备"
                else -> "设备已连接"
            }
            setBadge(badgeDevice, text, if (s.deviceMode == "simulate") getColor(R.color.vibration) else getColor(R.color.ok))
        } else {
            if(remoteStop) setBadge(badgeDevice,"对方已紧急停止",getColor(R.color.danger))
            else setBadge(badgeDevice, if(client.hosting) "本机被控" else "设备离线", ContextCompat.getColor(this, R.color.muted))
        }
        when {
            c.running -> setBadge(badgeCapture, if (c.mode == CaptureMode.MIC) "采集：麦克风" else "采集：系统音频", getColor(R.color.ok))
            c.starting -> setBadge(badgeCapture, "采集启动中…", getColor(R.color.vibration))
            else -> setBadge(badgeCapture, "采集待机", ContextCompat.getColor(this, R.color.muted))
        }

        // ----- 警告横幅 -----
        val warning = s.warning
        if (!warning.isNullOrBlank()) {
            warningBanner.visibility = View.VISIBLE
            warningBanner.text = "⚠ $warning"
        } else {
            warningBanner.visibility = View.GONE
        }

        // ----- 联机卡 -----
        if (!localSel) {
            val editable = s.remoteConn == ConnState.DISCONNECTED
            val waiting=client.hosting && !client.authorized && s.remoteConn==ConnState.CONNECTING
            if(s.remoteConn==ConnState.CONNECTED || client.authorized) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            for(id in listOf(R.id.hostLan,R.id.hostNet,R.id.editToken,R.id.qrActions))
                findViewById<View>(id).visibility=if(editable) View.VISIBLE else View.GONE
            val showQr=waiting && s.clients==0 && client.invite?.startsWith("NET/")==true
            findViewById<android.widget.ImageView>(R.id.inviteQr).apply {
                val code=client.invite?.takeIf { showQr }
                if(tag!=code) {
                    setImageBitmap(code?.let { InviteQr.render(it) })
                    tag=code
                }
                visibility=if(showQr) View.VISIBLE else View.GONE
            }
            findViewById<TextView>(R.id.invitation).apply {
                visibility=if(waiting) View.VISIBLE else View.GONE
                text=if(waiting) (if(showQr) "扫码或截图私发 · 两分钟有效 · " else "") + "点击复制邀请码\n${client.invite}" else ""
            }
            findViewById<View>(R.id.approvePhone).visibility=if(waiting && s.clients==1 && !client.authorized) View.VISIBLE else View.GONE
            btnConnect.text=if(editable) "控制方 · 加入联机" else "停止并断开"
            btnConnect.backgroundTintList=ColorStateList.valueOf(if(editable) accent else getColor(R.color.danger))
            connDetail.text=s.statusText
            if(waiting && s.clients==1 && !client.authorized) {
                cardRemote.removeView(connDetail)
                cardRemote.addView(connDetail,cardRemote.indexOfChild(findViewById<View>(R.id.approvePhone)))
            }
        }

        // ----- 实时输出 -----
        liveSuction.text = "${s.levels.suction}%"
        liveVibration.text = "${s.levels.vibration}%"
        liveElectric.text = "${s.levels.electric}%"
        barSuction.progress = s.levels.suction.coerceIn(0, 100)
        barVibration.progress = s.levels.vibration.coerceIn(0, 100)
        barElectric.progress = s.levels.electric.coerceIn(0, 100)

        // ----- 采集按钮 -----
        val captureActive = c.running || c.starting
        val otherAudio = s.audioActive && !s.audioMine
        if (captureActive) {
            btnSystemCapture.visibility = View.VISIBLE
            btnMicCapture.visibility = View.GONE
            btnSystemCapture.text = if (c.running) "停止声控并归零" else "正在启动…"
            btnSystemCapture.isEnabled = c.running
            btnSystemCapture.alpha = if (c.running) 1f else 0.6f
            btnSystemCapture.setTextColor(Color.WHITE)
            btnSystemCapture.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.danger))
        } else {
            btnSystemCapture.visibility = View.VISIBLE
            btnMicCapture.visibility = View.VISIBLE
            val canStart = s.linkConnected && s.deviceReady && !otherAudio && !traditionalActive && !edgeingActive
            btnSystemCapture.text = "开始系统音频采集"
            btnSystemCapture.setTextColor(ContextCompat.getColor(this, R.color.on_accent))
            btnSystemCapture.backgroundTintList = ColorStateList.valueOf(accent)
            btnSystemCapture.isEnabled = canStart
            btnSystemCapture.alpha = if (canStart) 1f else 0.42f
            btnMicCapture.isEnabled = canStart
            btnMicCapture.alpha = if (canStart) 1f else 0.42f
        }
        captureStatus.text = when {
            c.starting -> "正在启动采集…若出现系统授权弹窗请确认。"
            c.running && c.mode == CaptureMode.MIC -> "麦克风拾音中 · 悬浮窗已显示；把手机靠近外放音源。"
            c.running -> "系统音频采集中 · 悬浮窗已显示；切到音乐 App 播放即可跟随。"
            otherAudio -> "正在由 ${s.audioBy ?: "对方"} 进行声控，本机暂不可开始；可点下方“全部停止”。"
            !s.linkConnected -> if (s.mode == ControlMode.LOCAL) "采集未启动。请先在上方连接啵啵贝蓝牙设备。" else "采集未启动。请先加入联机。"
            !s.deviceReady -> if (s.mode == ControlMode.LOCAL) "采集未启动。蓝牙设备尚未就绪，请重新连接。" else "采集未启动。请作为控制方联机。"
            c.message != null -> "采集未启动（${c.message}）。"
            else -> "采集未启动。"
        }
        btnStopAll.isEnabled = true

        // ----- 小游戏安全联动：任一条件失效立即结束本局并归零 -----
        val invalidGameReason = when {
            currentTab != HomeTab.GAME -> "已离开小游戏，本局已结束"
            s.mode != ControlMode.LOCAL || !s.linkConnected || !s.deviceReady -> "蓝牙连接已断开，本局已结束"
            c.running || c.starting -> "声控采集已开始，本局已结束"
            else -> null
        }
        val penaltyActiveNow = SystemClock.elapsedRealtime() < gamePenaltyUntilElapsed
        if ((gameActive || penaltyActiveNow) && invalidGameReason != null) endGameDueToNative(invalidGameReason)
        // 即使桥回调缺失，惩罚到期后的下一次渲染也会自动解锁滑杆（与 startBtn 解锁一致）。
        val shouldEnableGameControls = !gameActive && penaltyRemainingSeconds() == 0L
        if (shouldEnableGameControls != gameControlsEnabledState) {
            updateGameControlsEnabled(shouldEnableGameControls)
        }
        updateGameReadiness(s, c)

        // ----- 贪吃蛇安全联动：离开子页 / 断链 / 开始采集立即归零并中止本局 -----
        val invalidSnakeReason = when {
            currentTab != HomeTab.GAME || gameSubView != GameSubView.SNAKE -> "已离开贪吃蛇页面，本局已中止"
            s.mode != ControlMode.LOCAL || !s.linkConnected || !s.deviceReady -> "蓝牙连接已断开，本局已中止"
            c.running || c.starting -> "声控采集已开始，本局已中止"
            else -> null
        }
        if (snakeActive && invalidSnakeReason != null) resetSnakeOnLeave(invalidSnakeReason)
        val shouldEnableSnakeControls = !snakeActive
        if (shouldEnableSnakeControls != snakeControlsEnabledState) {
            updateSnakeControlsEnabled(shouldEnableSnakeControls)
        }
        updateSnakeReadiness(s, c)

        // ----- 消消乐安全联动：离开子页 / 断链 / 开始采集立即归零并中止本局 -----
        val invalidMatch3Reason = when {
            currentTab != HomeTab.GAME || gameSubView != GameSubView.MATCH3 -> "已离开消消乐页面，本局已中止"
            s.mode != ControlMode.LOCAL || !s.linkConnected || !s.deviceReady -> "蓝牙连接已断开，本局已中止"
            c.running || c.starting -> "声控采集已开始，本局已中止"
            else -> null
        }
        if (match3Active && invalidMatch3Reason != null) resetMatch3OnLeave(invalidMatch3Reason)
        val shouldEnableMatch3Controls = !match3Active
        if (shouldEnableMatch3Controls != match3ControlsEnabledState) {
            updateMatch3ControlsEnabled(shouldEnableMatch3Controls)
        }
        updateMatch3Readiness(s, c)

        // ----- 扑翅安全联动：离开子页 / 断链 / 开始采集立即归零并中止本局 -----
        val invalidFlapReason = when {
            currentTab != HomeTab.GAME || gameSubView != GameSubView.FLAP -> "已离开扑翅页面，本局已中止"
            s.mode != ControlMode.LOCAL || !s.linkConnected || !s.deviceReady -> "蓝牙连接已断开，本局已中止"
            c.running || c.starting -> "声控采集已开始，本局已中止"
            else -> null
        }
        if (flapActive && invalidFlapReason != null) resetFlapOnLeave(invalidFlapReason)
        val shouldEnableFlapControls = !flapActive
        if (shouldEnableFlapControls != flapControlsEnabledState) {
            updateFlapControlsEnabled(shouldEnableFlapControls)
        }
        updateFlapReadiness(s, c)

        // ----- 跳一跳安全联动：离开子页 / 断链 / 开始采集立即归零并中止本局 -----
        val invalidJumpReason = when {
            currentTab != HomeTab.GAME || gameSubView != GameSubView.JUMP -> "已离开跳一跳页面，本局已中止"
            s.mode != ControlMode.LOCAL || !s.linkConnected || !s.deviceReady -> "蓝牙连接已断开，本局已中止"
            c.running || c.starting -> "声控采集已开始，本局已中止"
            else -> null
        }
        if (jumpActive && invalidJumpReason != null) resetJumpOnLeave(invalidJumpReason)
        val shouldEnableJumpControls = !jumpActive
        if (shouldEnableJumpControls != jumpControlsEnabledState) {
            updateJumpControlsEnabled(shouldEnableJumpControls)
        }
        updateJumpReadiness(s, c)

        // ----- 控制台安全联动：离开页签 / 切换模式 / 断链 / 采集启动立即归零 -----
        val invalidTraditionalReason = when {
            currentTab != HomeTab.TRADITIONAL -> "已离开控制台，输出已归零"
            !s.linkConnected || !s.deviceReady -> "连接已断开，控制台已归零"
            c.running || c.starting -> "声控采集已开始，控制台已归零"
            gameActive || snakeActive || match3Active || flapActive || jumpActive -> "小游戏运行中，控制台已归零"
            edgeingActive -> "寸止模式运行中，控制台已归零"
            else -> null
        }
        if (traditionalActive && invalidTraditionalReason != null) {
            stopTraditional(invalidTraditionalReason)
        }
        if (currentTab == HomeTab.TRADITIONAL || traditionalActive) {
            refreshTraditionalUi()
            if (traditionalActive) {
                traditionalLiveOut.text = "实时输出　吮吸 ${s.levels.suction}% / 震动 ${s.levels.vibration}% / 微电流 ${s.levels.electric}%"
            }
        }
        // ----- 寸止模式安全联动：离开页签 / 断链 / 开始采集 / 其他模式互斥立即归零并中止本局 -----
        val invalidEdgeingReason = edgeingInvalidReason()
        if (edgeingActive && invalidEdgeingReason != null) {
            stopEdgeing(invalidEdgeingReason)
        }
        if (currentTab == HomeTab.EDGEING) {
            updateEdgeingUi()
        }
        updateOverlayStatus()
    }

    // ============================================================ 渲染：本机蓝牙卡
    private fun renderBleUi(b: BleState) {
        if (!::localPill.isInitialized) return
        when (b.conn) {
            BleConnState.READY -> setBadge(localPill, "已就绪", getColor(R.color.ok))
            BleConnState.CONNECTING -> setBadge(localPill, "连接中…", getColor(R.color.vibration))
            BleConnState.DISCONNECTED -> setBadge(localPill, "未连接", ContextCompat.getColor(this, R.color.muted))
        }
        localStatus.text = when (b.conn) {
            BleConnState.READY -> buildString {
                append("已连接并已归零：")
                append(b.deviceName ?: "SOSEXY")
                b.address?.let { append("\n"); append(it) }
                append("\n现在可以开始音频声控；离开时点“归零并断开”。")
            }
            BleConnState.CONNECTING -> b.statusText.ifBlank { "正在连接…" }
            BleConnState.DISCONNECTED -> if (b.statusText.isBlank() || b.statusText == "未连接") {
                "请打开设备电源，并断开其他应用或手机的蓝牙连接。"
            } else {
                b.statusText
            }
        }
        // 导航栏正中央：玩具电量（renderBleUi 直接收集 ble.state，ee02 状态通知一到就刷新）
        val battery = b.batteryPercent
        val batteryReady = b.conn == BleConnState.READY
        val batteryText = when {
            !batteryReady && b.conn == BleConnState.CONNECTING -> "连接中"
            !batteryReady -> "未连接"
            battery == null -> "电量 --"
            else -> "$battery%"
        }
        if (::navBatteryText.isInitialized) {
            if (navBatteryText.text.toString() != batteryText) navBatteryText.text = batteryText
            val batteryColor = ContextCompat.getColor(
                this,
                when {
                    !batteryReady -> R.color.faint
                    battery != null && battery <= 20 -> R.color.low_battery
                    else -> R.color.accent
                },
            )
            if (navBatteryText.currentTextColor != batteryColor) navBatteryText.setTextColor(batteryColor)
            if (::navBatteryIcon.isInitialized) navBatteryIcon.imageTintList = ColorStateList.valueOf(batteryColor)
        }
        val showScan = b.conn == BleConnState.DISCONNECTED && !b.recovering
        btnBleScan.visibility = if (showScan) View.VISIBLE else View.GONE
        btnBleDisconnect.visibility = if (showScan) View.GONE else View.VISIBLE
        if (showScan) {
            btnBleScan.isEnabled = true
            btnBleScan.alpha = 1f
            btnBleScan.text = if (b.scanning) "停止扫描" else "扫描蓝牙设备"
        } else {
            btnBleDisconnect.isEnabled = true
            btnBleDisconnect.alpha = 1f
            btnBleDisconnect.text = if(b.recovering) "取消自动重连" else if (b.conn == BleConnState.CONNECTING) "取消连接" else "归零并断开"
        }
        // 扫描结果列表（只在内容变化时重建，避免音频刷新引起列表闪动）
        // 不把 RSSI 纳入签名：设备很多时只刷新条目集合/顺序，避免 250ms 一次整表重建造成闪动
        val signature = b.conn.name + "|" + b.recovering + "|" + b.scanning + "|" + b.devices.joinToString(";") { "${it.address}:${it.name}:${it.likely}" }
        if (signature == scanListSignature) return
        scanListSignature = signature
        scanList.removeAllViews()
        if (b.conn != BleConnState.DISCONNECTED || b.recovering) return
        if (b.devices.isEmpty() && b.scanning) {
            scanList.addView(makeScanInfo("正在扫描附近蓝牙设备（约 8 秒）…"))
            return
        }
        if (b.devices.isNotEmpty()) {
            scanList.addView(makeScanInfo("请选择你要连接的蓝牙设备。带“疑似啵啵贝”的通常优先；其他蓝牙设备也都列出，可手动点选。"))
        }
        for (dev in b.devices) {
            val tv = TextView(this).apply {
                val rssi = dev.rssi?.let { "  ·  $it dBm" } ?: ""
                val hint = if (dev.likely) "疑似啵啵贝 · 点击连接" else "其他蓝牙设备 · 点击连接"
                text = "${dev.name}$rssi\n${dev.address}  ·  $hint"
                setTextColor(getColor(R.color.text))
                textSize = 13f
                setLineSpacing(0f, 1.25f)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(this@MainActivity.getColor(R.color.scan_bg))
                    setStroke(dp(1), Color.argb(110, 255, 127, 168))
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnClickListener {
                    withBleReady { app.ble.connect(dev.address) }
                }
            }
            scanList.addView(tv)
        }
    }

    private fun makeScanInfo(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
        textSize = 12f
        setPadding(dp(8), dp(10), dp(8), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun setBadge(view: TextView, text: String, color: Int) {
        view.text = text
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * resources.displayMetrics.density
            setColor(Color.argb(38, Color.red(color), Color.green(color), Color.blue(color)))
        }
        view.background = bg
        view.setTextColor(if (resources.getBoolean(R.bool.day_ui)) color else Color.argb(255, minOf(255, Color.red(color) + 16), minOf(255, Color.green(color) + 16), minOf(255, Color.blue(color) + 16)))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(currentFocus?.windowToken, 0)
        currentFocus?.clearFocus()
    }
}
