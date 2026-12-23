package com.laserdroid

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.laserdroid.communication.usb.isUsbSerialAdapter
import com.laserdroid.controllers.api.CommandResult
import com.laserdroid.controllers.api.JogRequest
import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.controllers.api.MachineState
import com.laserdroid.controllers.grbl.GrblMessages
import com.laserdroid.core.jobs.JobSnapshot
import com.laserdroid.core.jobs.LaserStatistics
import com.laserdroid.core.jobs.MachineLimits
import com.laserdroid.core.jobs.JobStartResult
import com.laserdroid.core.jobs.RecoveryAssessment
import com.laserdroid.core.jobs.RecoveryMode
import com.laserdroid.core.machine.MachineManager
import com.laserdroid.core.machine.MachineOperationResult
import com.laserdroid.core.machine.MachineSnapshot
import com.laserdroid.core.remote.RemoteMode
import com.laserdroid.core.remote.RemoteStatus
import com.laserdroid.kiosk.Kiosk
import com.laserdroid.service.AppSettings
import com.laserdroid.service.LogLevel
import com.laserdroid.service.MachineService
import com.laserdroid.service.MachineServiceConnection
import com.laserdroid.ui.common.ChoiceChipsView
import com.laserdroid.ui.common.IconOnlyMode
import com.laserdroid.ui.job.JobPanelView
import com.laserdroid.ui.jog.JogDirection
import com.laserdroid.ui.jog.JogPanelView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Main screen: status bar (connection, state, position, job, overrides),
 * machine banner (ALARM / HOLD actions), five pages (JOG, JOB, REMOTE,
 * MACHINE, SETTINGS) and a navigation bar (bottom in portrait, rail in
 * landscape).
 *
 * The Activity only displays and forwards commands: the machine
 * backend lives in [MachineService] and survives rotations.
 */
class MainActivity : Activity() {

    companion object {

        private const val ACTION_USB_PERMISSION =
            "com.laserdroid.USB_PERMISSION"

        private const val CONTINUOUS_JOG_INTERVAL_MS = 150L

        /* JOB menu items. */
        private const val MENU_LIBRARY = 1
        private const val MENU_RECENT = 2
        private const val MENU_IMPORT = 3
        private const val MENU_RECEIVED = 4
        private const val MENU_RECENT_FIRST = 100
        private const val MAX_RECENT_FILES = 8

        private const val SAVED_JOG_SPEED = "laserdroid.saved.jog.speed"
        private const val SAVED_JOG_STEP = "laserdroid.saved.jog.step"
        private const val SAVED_PAGE = "laserdroid.saved.page"
        private const val SAVED_LASER_OFF = "laserdroid.saved.laser.off"

        private const val MAX_LOG_CHARACTERS = 60_000

        private const val REQUEST_OPEN_GCODE = 4201
        private const val REQUEST_CAMERA = 4202
        private const val CAMERA_NONE = 0.0
        private const val CAMERA_BACK = 1.0
        private const val CAMERA_FRONT = 2.0
        private const val REQUEST_NOTIFICATIONS = 4203

        private const val JOB_DISPLAY_REFRESH_MS = 1_000L
        private const val JOB_RENDER_INTERVAL_MS = 200L

        private const val PAGE_JOG = 0
        private const val PAGE_JOB = 1
        private const val PAGE_REMOTE = 2
        private const val PAGE_MACHINE = 3
        private const val PAGE_SETTINGS = 4

        /* Screen kept on during a job, dimmed after this inactivity. */
        private const val DIM_AFTER_MILLIS = 60_000L
        private const val DIM_BRIGHTNESS = 0.05f

        private val LOW_POWER_VALUES = listOf(1.0, 2.0, 5.0, 10.0)
        private val FRAMING_FEED_VALUES = listOf(1_000.0, 2_000.0, 3_000.0, 6_000.0)
        private val LOG_LEVEL_VALUES = listOf(1.0, 2.0, 3.0, 4.0, 5.0)
        private val AUTO_SHUTDOWN_VALUES = listOf(0.0, 5.0, 15.0, 30.0, 60.0)

        private val ALARM_PATTERN = Regex("ALARM:(\\d+)")


        /*
         * Sculpfun S10: CH340, VID 0x1A86 (6790) / PID 0x7523 (29987).
         */
        private const val SCULPFUN_VENDOR_ID = 6790
        private const val SCULPFUN_PRODUCT_ID = 29987

        /* Connection at launch: the adapter may appear late (boot). */
        private const val AUTO_CONNECT_WAIT_MS = 15_000L
        private const val AUTO_CONNECT_POLL_MS = 500L

        /*
         * One attempt per launch. Static: a rotation during the
         * attempt restarts it, a rotation afterwards does not.
         */
        private var autoConnectPending = true
    }

    private val activityScope = MainScope()

    /* Views */
    private lateinit var connectButton: ImageView
    private lateinit var machineStateText: TextView
    private lateinit var positionText: TextView
    private lateinit var jobBadgeText: TextView
    private lateinit var overrideBadgeText: TextView
    private lateinit var machineBanner: View
    private lateinit var bannerText: TextView
    private lateinit var bannerUnlockButton: View
    private lateinit var bannerHomeButton: View
    private lateinit var bannerResumeButton: View
    private lateinit var webAddressText: TextView
    private lateinit var jogPanel: JogPanelView
    private lateinit var jobPanelView: JobPanelView
    private lateinit var consolePanel: View
    private lateinit var settingsPanel: View
    private lateinit var lowPowerChips: ChoiceChipsView
    private lateinit var serverPanel: View
    private lateinit var autoConnectSwitch: CompoundButton
    private lateinit var zAxisSwitch: CompoundButton
    private lateinit var characterCountingSwitch: CompoundButton
    private lateinit var checkLimitsSwitch: CompoundButton
    private lateinit var startOnBootSwitch: CompoundButton
    private lateinit var homeAppSwitch: CompoundButton
    private lateinit var bootHelpText: TextView
    private lateinit var kioskLockSwitch: CompoundButton
    private lateinit var kioskHelpText: TextView
    private lateinit var framingFeedChips: ChoiceChipsView
    private lateinit var logLevelChips: ChoiceChipsView
    private lateinit var autoShutdownChips: ChoiceChipsView
    private lateinit var autoShutdownHelpText: TextView
    private lateinit var soundsSwitch: CompoundButton
    private lateinit var iconOnlySwitch: CompoundButton
    private lateinit var aboutText: TextView
    private lateinit var remoteSwitch: CompoundButton
    private lateinit var remoteModeChips: ChoiceChipsView
    private lateinit var remoteModeHelp: TextView
    private lateinit var remoteWebSocketSwitch: CompoundButton
    private lateinit var remoteRelaySwitch: CompoundButton
    private lateinit var remotePauseSwitch: CompoundButton
    private lateinit var remoteInfoText: TextView
    private lateinit var remoteBadgeText: TextView
    private lateinit var cameraSwitch: CompoundButton
    private lateinit var webUploadSwitch: CompoundButton
    private lateinit var webStatsSwitch: CompoundButton
    private lateinit var cameraFacingChips: ChoiceChipsView
    private lateinit var cameraQualityChips: ChoiceChipsView
    private lateinit var cameraFpsChips: ChoiceChipsView
    private lateinit var cameraRotationChips: ChoiceChipsView
    private lateinit var cameraExposureChips: ChoiceChipsView
    private lateinit var cameraInfoText: TextView
    private lateinit var logText: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var commandInput: EditText
    private lateinit var tabs: List<TextView>

    private lateinit var usbManager: UsbManager

    private var pendingUsbDevice: UsbDevice? = null
    private var machineService: MachineService? = null
    private var serviceBound = false
    private lateinit var machineServiceConnection: MachineServiceConnection

    private var currentPage = PAGE_JOG

    /* Optional Z axis (SETTINGS). */
    private var zAxisEnabled = false

    /* Screen policy: kept on during a job, dimmed when inactive. */
    private val screenHandler = Handler(Looper.getMainLooper())
    private var keepScreenOn = false
    private var dimmed = false
    private val dimRunnable = Runnable { setScreenDimmed(true) }
    private var lastMachineSnapshot: MachineSnapshot = MachineSnapshot.initial()

    /* Coroutines bound to the Activity */
    private var serviceObserverJob: Job? = null
    private var jobObserverJob: Job? = null
    private var jobTickerJob: Job? = null
    private var managerSettingsJob: Job? = null
    private var continuousJogJob: Job? = null
    private var logJob: Job? = null
    private var settingsJob: Job? = null
    private var framingStateJob: Job? = null
    private var overridesJob: Job? = null
    private var remoteJob: Job? = null
    private var cameraJob: Job? = null
    private var autoConnectJob: Job? = null

    /* Suppresses listeners while settings are displayed. */
    private var displayingSettings = false

    /*
     * ----------------------------------------------------
     * USB PERMISSION RECEIVER
     * ----------------------------------------------------
     */

    private val usbPermissionReceiver =
        object : BroadcastReceiver() {

            override fun onReceive(context: Context, intent: Intent) {

                if (intent.action != ACTION_USB_PERMISSION) {
                    return
                }

                val device = getUsbDeviceFromIntent(intent) ?: pendingUsbDevice
                pendingUsbDevice = null

                /*
                 * Check the real permission too: some ROMs do not
                 * fill EXTRA_PERMISSION_GRANTED reliably.
                 */
                val granted =
                    intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                            (device != null && usbManager.hasPermission(device))

                if (!granted || device == null) {
                    appendLog("USB permission denied.")
                    return
                }

                appendLog("USB permission granted.")
                connectAuthorizedDevice(device)
            }
        }

    /*
     * ----------------------------------------------------
     * ACTIVITY LIFECYCLE
     * ----------------------------------------------------
     */

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        /*
         * Normal screen timeout when nothing runs; kept on (and dimmed
         * when inactive) during a job: see updateScreenPolicy().
         */

        setContentView(R.layout.activity_main)

        bindViews()
        requestNotificationPermission()
        usbManager = getSystemService(USB_SERVICE) as UsbManager
        registerUsbPermissionReceiver()

        configureStatusBar()
        configureTabs()
        configureConsole()
        configureJogPanel()
        configureJobPanel()
        configureSettings()
        applyIconOnly(IconOnlyMode.isEnabled(this))

        restoreUiState(savedInstanceState)

        renderMachine(MachineSnapshot.initial())

        if (savedInstanceState == null) autoConnectPending = true
        initializeMachineService()

        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        renderBootHelp()
        Kiosk.enforce(this)
        renderKiosk()
        // Camera in background needs the service promoted while visible.
        machineService?.refreshCameraForeground()
    }

    override fun onPause() {
        // Safety: the LASER button never stays on in background.
        jogPanel.releaseLaser()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterFullScreen()
        }
    }

    /*
     * Immersive mode: system bars hidden, a swipe from the
     * edge shows them temporarily.
     */
    private fun enterFullScreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /*
     * ----------------------------------------------------
     * VIEWS
     * ----------------------------------------------------
     */

    private fun bindViews() {
        connectButton = findViewById(R.id.buttonConnect)
        machineStateText = findViewById(R.id.textMachineState)
        positionText = findViewById(R.id.textPosition)
        jobBadgeText = findViewById(R.id.textJobBadge)
        overrideBadgeText = findViewById(R.id.textOverrideBadge)
        machineBanner = findViewById(R.id.machineBanner)
        bannerText = findViewById(R.id.textBanner)
        bannerUnlockButton = findViewById(R.id.buttonBannerUnlock)
        bannerHomeButton = findViewById(R.id.buttonBannerHome)
        bannerResumeButton = findViewById(R.id.buttonBannerResume)
        webAddressText = findViewById(R.id.textWebAddress)
        jogPanel = findViewById(R.id.jogPanel)
        jobPanelView = findViewById(R.id.jobPanelView)
        consolePanel = findViewById(R.id.consolePanel)
        settingsPanel = findViewById(R.id.settingsPanel)
        lowPowerChips = findViewById(R.id.chipsLowPower)
        serverPanel = findViewById(R.id.serverPanel)
        autoConnectSwitch = findViewById(R.id.switchAutoConnect)
        zAxisSwitch = findViewById(R.id.switchZAxis)
        characterCountingSwitch = findViewById(R.id.switchCharacterCounting)
        checkLimitsSwitch = findViewById(R.id.switchCheckLimits)
        startOnBootSwitch = findViewById(R.id.switchStartOnBoot)
        homeAppSwitch = findViewById(R.id.switchHomeApp)
        bootHelpText = findViewById(R.id.textBootHelp)
        kioskLockSwitch = findViewById(R.id.switchKioskLock)
        kioskHelpText = findViewById(R.id.textKioskHelp)
        framingFeedChips = findViewById(R.id.chipsFramingFeed)
        logLevelChips = findViewById(R.id.chipsLogLevel)
        autoShutdownChips = findViewById(R.id.chipsAutoShutdown)
        autoShutdownHelpText = findViewById(R.id.textAutoShutdownHelp)
        soundsSwitch = findViewById(R.id.switchSounds)
        iconOnlySwitch = findViewById(R.id.switchIconOnly)
        aboutText = findViewById(R.id.textAbout)
        remoteSwitch = findViewById(R.id.switchRemote)
        remoteModeChips = findViewById(R.id.chipsRemoteMode)
        remoteModeHelp = findViewById(R.id.textRemoteModeHelp)
        remoteWebSocketSwitch = findViewById(R.id.switchRemoteWebSocket)
        remoteRelaySwitch = findViewById(R.id.switchRemoteRelay)
        remotePauseSwitch = findViewById(R.id.switchRemotePause)
        remoteInfoText = findViewById(R.id.textRemoteInfo)
        remoteBadgeText = findViewById(R.id.textRemoteBadge)
        cameraSwitch = findViewById(R.id.switchCamera)
        webUploadSwitch = findViewById(R.id.switchWebUpload)
        webStatsSwitch = findViewById(R.id.switchWebStats)
        cameraFacingChips = findViewById(R.id.chipsCameraFacing)
        cameraQualityChips = findViewById(R.id.chipsCameraQuality)
        cameraFpsChips = findViewById(R.id.chipsCameraFps)
        cameraRotationChips = findViewById(R.id.chipsCameraRotation)
        cameraExposureChips = findViewById(R.id.chipsCameraExposure)
        cameraInfoText = findViewById(R.id.textCameraInfo)
        logText = findViewById(R.id.textLog)
        logScrollView = findViewById(R.id.logScrollView)
        commandInput = findViewById(R.id.editCommand)
        tabs = listOf(
            findViewById(R.id.tabJog),
            findViewById(R.id.tabJob),
            findViewById(R.id.tabServer),
            findViewById(R.id.tabConsole),
            findViewById(R.id.tabSettings)
        )
    }

    private fun configureStatusBar() {

        connectButton.setOnClickListener {
            if (lastMachineSnapshot.isConnected) {
                confirmDisconnect()
            } else {
                connectUsbSerial()
            }
        }

        /* Tap on the state: ALARM -> unlock ($X), HOLD of a paused job -> resume. */
        machineStateText.setOnClickListener {
            when {
                lastMachineSnapshot.machineState == MachineState.Alarm -> unlockMachine()
                lastMachineSnapshot.machineState == MachineState.Hold && canResumeJob() ->
                    runJobCommand("Resume") { it.jobManager.resume() }
            }
        }

        bannerUnlockButton.setOnClickListener { unlockMachine() }
        bannerHomeButton.setOnClickListener { runHoming() }
        bannerResumeButton.setOnClickListener {
            runJobCommand("Resume") { it.jobManager.resume() }
        }
        findViewById<View>(R.id.buttonBannerReset).setOnClickListener { confirmSoftReset() }
    }

    /*
     * ----------------------------------------------------
     * MACHINE BANNER (ALARM / HOLD), VISIBLE ON EVERY PAGE
     * ----------------------------------------------------
     */

    /* Last ALARM:N code seen in the log, cleared when the alarm ends. */
    private var lastAlarmCode: Int? = null
    private var bannerWasAlarm = false

    private fun canResumeJob(): Boolean =
        machineService?.jobSnapshot?.value?.state?.canResume == true

    /* $22=1: homing cycle enabled, HOME ($H) is offered. */
    private fun homingEnabled(): Boolean =
        machineService?.manager?.settings?.value?.get(22)?.trim() == "1"

    private fun noteAlarmFromLog(line: String) {
        val code = ALARM_PATTERN.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return
        lastAlarmCode = code
        renderBanner()
    }

    private fun renderBanner() {
        val state = lastMachineSnapshot.machineState
        val alarm = state == MachineState.Alarm
        if (bannerWasAlarm && !alarm) {
            lastAlarmCode = null
        }
        bannerWasAlarm = alarm

        when {
            alarm -> {
                machineBanner.visibility = View.VISIBLE
                machineBanner.setBackgroundColor(ContextCompat.getColor(this, R.color.ld_state_alarm))
                bannerText.text = lastAlarmCode?.let { GrblMessages.describeAlarm(it) }
                    ?: "ALARM: machine locked. UNLOCK, or HOME if the position is lost."
                bannerUnlockButton.visibility = View.VISIBLE
                bannerHomeButton.visibility = if (homingEnabled()) View.VISIBLE else View.GONE
                bannerResumeButton.visibility = View.GONE
            }
            state == MachineState.Hold -> {
                val resumable = canResumeJob()
                machineBanner.visibility = View.VISIBLE
                machineBanner.setBackgroundColor(ContextCompat.getColor(this, R.color.ld_state_hold))
                bannerText.text =
                    if (resumable) "HOLD: job paused." else "HOLD: feed hold or door open."
                bannerUnlockButton.visibility = View.GONE
                bannerHomeButton.visibility = View.GONE
                bannerResumeButton.visibility = if (resumable) View.VISIBLE else View.GONE
            }
            else -> machineBanner.visibility = View.GONE
        }
    }

    private fun runHoming() {
        val manager = requireMachineManager() ?: return
        activityScope.launch {
            runCatching {
                appendLog("TX: \$H")
                val result = manager.sendCommand("\$H")
                appendLog(
                    if (result == CommandResult.Acknowledged) "Homing done."
                    else "Homing result: ${describeResult(result)}"
                )
            }.onFailure { appendLog("Homing error: ${describe(it)}") }
        }
    }

    private fun configureTabs() {
        tabs.forEachIndexed { index, tab ->
            tab.setOnClickListener { showPage(index) }
        }
    }

    private fun showPage(page: Int) {
        currentPage = page
        jogPanel.visibility = if (page == PAGE_JOG) View.VISIBLE else View.GONE
        jobPanelView.visibility = if (page == PAGE_JOB) View.VISIBLE else View.GONE
        consolePanel.visibility = if (page == PAGE_MACHINE) View.VISIBLE else View.GONE
        settingsPanel.visibility = if (page == PAGE_SETTINGS) View.VISIBLE else View.GONE
        serverPanel.visibility = if (page == PAGE_REMOTE) View.VISIBLE else View.GONE
        if (page != PAGE_JOG) {
            jogPanel.releaseLaser()
        }
        tabs.forEachIndexed { index, tab -> tab.isSelected = index == page }

        if (page != PAGE_MACHINE) {
            hideKeyboard()
        } else {
            scrollLogToBottom()
        }
    }

    private fun configureConsole() {

        findViewById<View>(R.id.buttonDetectUsb).setOnClickListener { detectUsbDevices() }
        findViewById<View>(R.id.buttonStatus).setOnClickListener { requestGrblStatus() }
        findViewById<View>(R.id.buttonSettings).setOnClickListener { requestGrblSettings() }
        findViewById<View>(R.id.buttonBuildInfo).setOnClickListener { requestGrblBuildInfo() }
        findViewById<View>(R.id.buttonUnlock).setOnClickListener { unlockMachine() }
        findViewById<View>(R.id.buttonReset).setOnClickListener { confirmSoftReset() }
        findViewById<View>(R.id.buttonClearLog).setOnClickListener { clearLog() }
        findViewById<View>(R.id.buttonStatistics).setOnClickListener { showStatisticsDialog() }
        findViewById<View>(R.id.buttonSendCommand).setOnClickListener { sendConsoleCommand() }

        commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendConsoleCommand()
                true
            } else {
                false
            }
        }
    }

    private fun hideKeyboard() {
        val inputManager =
            getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        inputManager.hideSoftInputFromWindow(commandInput.windowToken, 0)
    }

    /*
     * ----------------------------------------------------
     * MACHINE DISPLAY
     * ----------------------------------------------------
     */

    private fun renderMachine(snapshot: MachineSnapshot) {

        lastMachineSnapshot = snapshot
        val state = snapshot.machineState

        val (label, colorRes) = when (state) {
            MachineState.Disconnected -> "OFFLINE" to R.color.ld_state_offline
            MachineState.Connecting -> "CONNECT…" to R.color.ld_state_hold
            MachineState.Idle -> "IDLE" to R.color.ld_state_idle
            MachineState.Running -> "RUN" to R.color.ld_state_run
            MachineState.Jog -> "JOG" to R.color.ld_state_run
            MachineState.Hold -> "HOLD" to R.color.ld_state_hold
            MachineState.Alarm -> "ALARM" to R.color.ld_state_alarm
            is MachineState.Error -> "ERROR" to R.color.ld_state_alarm
        }
        machineStateText.text = label
        machineStateText.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))

        val connectColor = when {
            snapshot.isConnected -> R.color.ld_state_idle
            state == MachineState.Connecting -> R.color.ld_state_hold
            else -> R.color.ld_text_secondary
        }
        connectButton.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, connectColor))

        val offline = state == MachineState.Disconnected || state == MachineState.Connecting
        val offset = machineService?.workCoordinateOffset ?: MachinePosition.ZERO
        /* Work coordinates (origin set with SET ZERO). */
        positionText.text = when {
            offline && zAxisEnabled -> "X ---.--- Y ---.--- Z --.---"
            offline -> "X ---.--- Y ---.---"
            zAxisEnabled -> String.format(
                Locale.US,
                "X%8.3f Y%8.3f Z%7.3f",
                snapshot.position.x - offset.x,
                snapshot.position.y - offset.y,
                snapshot.position.z - offset.z
            )
            else -> String.format(
                Locale.US,
                "X%8.3f Y%8.3f",
                snapshot.position.x - offset.x,
                snapshot.position.y - offset.y
            )
        }

        jogPanel.updateMachineState(state)
        jobPanelView.updateMachineState(state)
        renderBanner()

        if (offline) {
            jobPanelView.updateHeadPosition(null)
        } else {
            jobPanelView.updateHeadPosition(
                MachinePosition(
                    x = snapshot.position.x - offset.x,
                    y = snapshot.position.y - offset.y,
                    z = snapshot.position.z - offset.z
                )
            )
        }
    }

    /*
     * ----------------------------------------------------
     * MACHINE SERVICE
     * ----------------------------------------------------
     */

    private fun initializeMachineService() {

        machineServiceConnection =
            MachineServiceConnection(
                onConnected = { service ->
                    machineService = service
                    serviceBound = true
                    observeMachineService(service)
                },
                onDisconnected = {
                    serviceBound = false
                    machineService = null
                    cancelBackendObservers()
                    renderMachine(MachineSnapshot.initial())
                    appendLog("Machine service disconnected.")
                }
            )

        val serviceIntent = Intent(this, MachineService::class.java)

        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, machineServiceConnection, BIND_AUTO_CREATE)
    }

    private fun observeMachineService(service: MachineService) {

        serviceObserverJob?.cancel()
        serviceObserverJob =
            activityScope.launch {
                service.snapshot.collect { snapshot ->
                    renderMachine(snapshot)
                }
            }

        observeJob(service)
        observeServiceLog(service)
        observeSettings(service)
        observeRemote(service)
        observeCamera(service)
        service.refreshCameraForeground()

        /*
         * After a rotation the backend already exists:
         * attach to it immediately.
         */
        service.manager?.let { manager ->
            observeMachineManager(manager)
        }

        autoConnectAtLaunch(service)
    }

    private fun observeMachineManager(manager: MachineManager) {

        managerSettingsJob?.cancel()
        managerSettingsJob =
            activityScope.launch {
                manager.settings.collect { settings ->
                    jobPanelView.setMachineTravel(
                        settings[130]?.toDoubleOrNull(),
                        settings[131]?.toDoubleOrNull()
                    )
                }
            }

        overridesJob?.cancel()
        overridesJob =
            activityScope.launch {
                manager.overrides.collect { values ->
                    jobPanelView.updateOverrides(values)
                    val modified = values.feedPercent != 100 || values.spindlePercent != 100
                    overrideBadgeText.visibility = if (modified) View.VISIBLE else View.GONE
                    overrideBadgeText.text =
                        "F${values.feedPercent}% P${values.spindlePercent}%"
                }
            }

        framingStateJob?.cancel()
        framingStateJob =
            activityScope.launch {
                manager.framingActive.collect { active ->
                    jobPanelView.setFramingActive(active)
                    updateScreenPolicy(
                        active || machineService?.jobSnapshot?.value?.state?.isActive == true
                    )
                }
            }
    }

    private fun cancelBackendObservers() {
        serviceObserverJob?.cancel()
        serviceObserverJob = null
        managerSettingsJob?.cancel()
        managerSettingsJob = null
        jobObserverJob?.cancel()
        jobObserverJob = null
        jobTickerJob?.cancel()
        jobTickerJob = null
        logJob?.cancel()
        logJob = null
        settingsJob?.cancel()
        settingsJob = null
        framingStateJob?.cancel()
        framingStateJob = null
        overridesJob?.cancel()
        overridesJob = null
        remoteJob?.cancel()
        remoteJob = null
        cameraJob?.cancel()
        cameraJob = null
        autoConnectJob?.cancel()
        autoConnectJob = null
    }

    private fun requireMachineManager(
        report: (String) -> Unit = ::appendLog
    ): MachineManager? {
        val manager = machineService?.manager
        if (manager == null) {
            report("Machine is not connected.")
        }
        return manager
    }

    /*
     * ----------------------------------------------------
     * USB: DETECTION, PERMISSION, CONNECTION
     * ----------------------------------------------------
     */

    private fun registerUsbPermissionReceiver() {
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun getUsbDeviceFromIntent(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /*
     * The Activity declares USB_DEVICE_ATTACHED (device_filter.xml).
     * When the user accepts "use by default" in the system dialog,
     * Android keeps the USB permission for this device: no more
     * permission request at each launch.
     *
     * Plugging never connects by itself: the user presses Connect,
     * or the attempt at launch is still waiting (SETTINGS).
     */
    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            return
        }
        val device = getUsbDeviceFromIntent(intent) ?: return
        appendLog(
            "USB device attached: ${device.vendorId}:${device.productId} " +
                    if (usbManager.hasPermission(device)) "(permission granted)"
                    else "(no permission)"
        )
    }

    private fun findSupportedUsbDevice(serialOnly: Boolean = false): UsbDevice? {
        val devices = usbManager.deviceList.values
            .filter { !serialOnly || isUsbSerialAdapter(it) }
        return devices.firstOrNull {
            it.vendorId == SCULPFUN_VENDOR_ID && it.productId == SCULPFUN_PRODUCT_ID
        } ?: devices.firstOrNull()
    }

    private fun detectUsbDevices() {

        val devices = usbManager.deviceList.values.toList()

        if (devices.isEmpty()) {
            appendConsole("No USB device detected.")
            return
        }

        appendConsole("${devices.size} USB device(s) detected")
        devices.forEachIndexed { index, device ->
            val manufacturer = runCatching { device.manufacturerName }.getOrNull() ?: "Unknown"
            val product = runCatching { device.productName }.getOrNull() ?: "Unknown"
            val permission = if (usbManager.hasPermission(device)) "granted" else "not granted"
            appendConsole(
                "  ${index + 1}: ${device.deviceName} " +
                        "VID=${device.vendorId} PID=${device.productId} " +
                        "$manufacturer / $product, permission $permission"
            )
        }
    }

    /*
     * SETTINGS option: one connection attempt per launch. Only a
     * serial adapter is tried (never a keyboard or a hub), and
     * pressing Connect meanwhile replaces the attempt.
     */
    private fun autoConnectAtLaunch(service: MachineService) {
        if (!autoConnectPending) return

        autoConnectJob?.cancel()
        autoConnectJob =
            activityScope.launch {
                if (service.settingsRepository.load().autoConnect && isOffline(service)) {
                    appendLog("Connection at launch: looking for the CNC...")
                    val device = withTimeoutOrNull(AUTO_CONNECT_WAIT_MS) {
                        var found = findSupportedUsbDevice(serialOnly = true)
                        while (found == null) {
                            delay(AUTO_CONNECT_POLL_MS)
                            found = findSupportedUsbDevice(serialOnly = true)
                        }
                        found
                    }
                    when {
                        device == null -> appendLog("Connection at launch: no CNC detected.")
                        !isOffline(service) -> Unit
                        usbManager.hasPermission(device) -> connectDevice(service, device)
                        else -> requestUsbPermission(device)
                    }
                }
                // Not reached when the Activity is destroyed meanwhile.
                ensureActive()
                autoConnectPending = false
            }
    }

    private fun isOffline(service: MachineService): Boolean =
        service.snapshot.value.machineState == MachineState.Disconnected

    private fun connectUsbSerial() {

        val service = machineService
        if (service == null) {
            appendLog("Machine service is not ready.")
            return
        }

        if (service.isMachineConnected) {
            appendLog("Machine is already connected.")
            return
        }

        if (service.snapshot.value.machineState == MachineState.Connecting) {
            appendLog("Connection already in progress.")
            return
        }

        autoConnectJob?.cancel()
        autoConnectPending = false

        val device = findSupportedUsbDevice()
        if (device == null) {
            appendLog("No compatible USB device detected.")
            return
        }

        if (usbManager.hasPermission(device)) {
            connectAuthorizedDevice(device)
            return
        }

        requestUsbPermission(device)
    }

    private fun requestUsbPermission(device: UsbDevice) {

        pendingUsbDevice = device

        /*
         * The PendingIntent MUST be mutable: the system adds
         * EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED to it.
         * An immutable one arrives without extras, which made
         * the first Connect fail.
         */
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }

        val permissionIntent =
            PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                flags
            )

        appendLog("Requesting USB permission...")
        usbManager.requestPermission(device, permissionIntent)
    }

    private fun connectAuthorizedDevice(device: UsbDevice) {

        val service = machineService
        if (service == null) {
            appendLog("Machine service is not available.")
            return
        }

        activityScope.launch { connectDevice(service, device) }
    }

    private suspend fun connectDevice(service: MachineService, device: UsbDevice) {

        appendLog("Connecting...")

        /* Short stabilization delay for CH34x. */
        delay(200.milliseconds)

        service.connect(device)
            .onSuccess {
                service.manager?.let { observeMachineManager(it) }
                if (service.jobSnapshot.value.isRecoverable) {
                    // Let the first status reports arrive (position, WCO).
                    delay(1_500.milliseconds)
                    showPage(PAGE_JOB)
                    showRecoveryDialog()
                }
            }
            .onFailure { /* Logged by the service. */ }
    }

    private fun confirmDisconnect() {

        val service = machineService ?: return
        val jobActive = service.jobSnapshot.value.state.isActive

        AlertDialog.Builder(this)
            .setTitle("Disconnect")
            .setMessage(
                if (jobActive) {
                    "A job is running. Disconnecting stops streaming " +
                            "and the job will NOT be resumed."
                } else {
                    "Close the USB connection?"
                }
            )
            .setPositiveButton("Disconnect") { _, _ ->
                activityScope.launch {
                    service.disconnect()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /*
     * ----------------------------------------------------
     * CONSOLE COMMANDS
     * ----------------------------------------------------
     */

    private fun requestGrblStatus() {
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return
        activityScope.launch {
            runCatching {
                appendConsole("TX: ?")
                appendConsole(service.readStatusReport(manager) ?: "Status: no answer.")
            }.onFailure { appendConsole("Status error: ${describe(it)}") }
        }
    }

    private fun requestGrblSettings() {
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return
        activityScope.launch {
            runCatching {
                appendConsole("TX: \$\$")
                appendConsole("Settings result: ${service.consoleRequest { manager.requestSettings() }}")
            }.onFailure { appendConsole("Settings error: ${describe(it)}") }
        }
    }

    private fun requestGrblBuildInfo() {
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return
        activityScope.launch {
            runCatching {
                appendConsole("TX: \$I")
                appendConsole("Identification result: ${service.consoleRequest { manager.requestBuildInfo() }}")
            }.onFailure { appendConsole("Identification error: ${describe(it)}") }
        }
    }

    private fun unlockMachine() {
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return
        activityScope.launch {
            runCatching {
                appendConsole("TX: \$X")
                appendConsole("Unlock result: ${service.consoleRequest { manager.unlock() }}")
            }.onFailure { appendConsole("Unlock error: ${describe(it)}") }
        }
    }

    private fun confirmSoftReset() {
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return

        AlertDialog.Builder(this)
            .setTitle("Soft reset (Ctrl-X)")
            .setMessage("Immediate stop of GRBL. A running job is aborted.")
            .setPositiveButton("Reset") { _, _ ->
                activityScope.launch {
                    runCatching {
                        service.consoleRequest {
                            if (service.jobSnapshot.value.state.isActive) {
                                service.jobManager.stop(immediate = true)
                            } else {
                                manager.softReset()
                            }
                        }
                        appendConsole("TX: Ctrl-X (soft reset)")
                    }.onFailure { appendConsole("Reset error: ${describe(it)}") }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sendConsoleCommand() {
        val command = commandInput.text?.toString()?.trim().orEmpty()
        if (command.isEmpty()) return
        val service = machineService ?: return
        val manager = requireMachineManager(::appendConsole) ?: return

        commandInput.setText("")
        activityScope.launch {
            runCatching {
                appendConsole("TX: $command")
                val result = service.consoleRequest { manager.sendCommand(command) }
                if (result != CommandResult.Acknowledged) {
                    appendConsole("Result: ${describeResult(result)}")
                } else {
                    appendConsole("ok")
                }
            }.onFailure { appendConsole("Command error: ${describe(it)}") }
        }
    }

    /*
     * ----------------------------------------------------
     * JOG
     * ----------------------------------------------------
     */

    private fun configureJogPanel() {
        jogPanel.onJogClick = { direction, step, speed ->
            executeDirectionalJog(direction, step, speed)
        }
        jogPanel.onContinuousJogStart = { direction, step, speed ->
            startContinuousJog(direction, step, speed)
        }
        jogPanel.onContinuousJogStop = { stopContinuousJog() }
        /* Center button: X0 Y0 at the selected speed, step ignored. */
        jogPanel.onHomeRequested = { speed -> executeJogHome(speed) }
        jogPanel.onCancelRequested = { cancelJog() }
        jogPanel.onSetZeroRequested = { confirmSetZero() }
        jogPanel.onCenterHint = {
            Toast.makeText(this, "Hold the center to go to X0 Y0", Toast.LENGTH_SHORT).show()
        }
        jogPanel.onLaserPointer = { on -> machineService?.laserPointer(on) }
    }

    private fun confirmSetZero() {
        val service = machineService ?: return
        AlertDialog.Builder(this)
            .setTitle("Set work zero")
            .setMessage(
                "The current head position becomes the work origin " +
                        (if (zAxisEnabled) "X0 Y0 Z0" else "X0 Y0") +
                        " (G10 L20 P1, stored by GRBL)."
            )
            .setPositiveButton("Set zero") { _, _ ->
                activityScope.launch { service.setWorkZero(includeZ = zAxisEnabled) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createJogRequest(
        direction: JogDirection,
        step: Double,
        speed: Double
    ): JogRequest {
        return when (direction) {
            JogDirection.NORTH -> JogRequest(y = step, feedRate = speed)
            JogDirection.NORTH_EAST -> JogRequest(x = step, y = step, feedRate = speed)
            JogDirection.EAST -> JogRequest(x = step, feedRate = speed)
            JogDirection.SOUTH_EAST -> JogRequest(x = step, y = -step, feedRate = speed)
            JogDirection.SOUTH -> JogRequest(y = -step, feedRate = speed)
            JogDirection.SOUTH_WEST -> JogRequest(x = -step, y = -step, feedRate = speed)
            JogDirection.WEST -> JogRequest(x = -step, feedRate = speed)
            JogDirection.NORTH_WEST -> JogRequest(x = -step, y = step, feedRate = speed)
            JogDirection.Z_UP -> JogRequest(z = step, feedRate = zFeedRate(speed))
            JogDirection.Z_DOWN -> JogRequest(z = -step, feedRate = zFeedRate(speed))
        }
    }

    /* Z is usually much slower: limited to $112 when known. */
    private fun zFeedRate(speed: Double): Double {
        val maxZ = machineService?.manager?.settings?.value?.get(112)
            ?.toDoubleOrNull()
            ?.takeIf { it > 0.0 }
            ?: return speed
        return minOf(speed, maxZ)
    }

    private fun executeDirectionalJog(direction: JogDirection, step: Double, speed: Double) {
        val manager = requireMachineManager() ?: return
        val request = createJogRequest(direction, step, speed)
        activityScope.launch {
            runCatching {
                logOperationResult("Jog $direction", manager.executeJog(request))
            }.onFailure { appendLog("Jog failed: ${describe(it)}") }
        }
    }

    private fun startContinuousJog(direction: JogDirection, step: Double, speed: Double) {
        val manager = requireMachineManager() ?: return

        continuousJogJob?.cancel()
        appendLog(
            "Continuous jog: $direction step=${formatNumber(step)} mm " +
                    "speed=${formatNumber(speed)} mm/min"
        )

        continuousJogJob =
            activityScope.launch {
                while (isActive) {
                    val result =
                        manager.startContinuousJog(createJogRequest(direction, step, speed))
                    if (result != CommandResult.Acknowledged) {
                        appendLog("Continuous jog stopped: $result")
                        break
                    }
                    delay(CONTINUOUS_JOG_INTERVAL_MS.milliseconds)
                }
            }
    }

    private fun stopContinuousJog() {
        continuousJogJob?.cancel()
        continuousJogJob = null
        val manager = requireMachineManager() ?: return
        activityScope.launch {
            runCatching { manager.cancelJog() }
                .onFailure { appendLog("Jog stop error: ${describe(it)}") }
        }
    }

    private fun executeJogHome(speed: Double) {
        val manager = requireMachineManager() ?: return
        activityScope.launch {
            runCatching {
                logOperationResult("X0 Y0", manager.goToZero(feedRate = speed))
            }.onFailure { appendLog("X0 Y0 failed: ${describe(it)}") }
        }
    }

    private fun cancelJog() {
        continuousJogJob?.cancel()
        continuousJogJob = null
        val manager = requireMachineManager() ?: return
        activityScope.launch {
            runCatching { manager.cancelJog() }
                .onFailure { appendLog("Jog cancel error: ${describe(it)}") }
        }
    }

    private fun describeResult(result: CommandResult): String =
        when (result) {
            is CommandResult.Rejected ->
                if (result.code == null) {
                    "refused (machine busy or job running)"
                } else {
                    GrblMessages.describeError(result.code)
                }
            is CommandResult.Alarm -> GrblMessages.describeAlarm(result.code)
            else -> result.toString()
        }

    private fun logOperationResult(operationName: String, result: MachineOperationResult) {
        when (result) {
            is MachineOperationResult.Completed -> appendLog(
                "$operationName completed: X=${formatCoordinate(result.finalPosition.x)}, " +
                        "Y=${formatCoordinate(result.finalPosition.y)}"
            )
            is MachineOperationResult.CommandRejected ->
                appendLog("$operationName rejected: ${describeResult(result.result)}")
            is MachineOperationResult.Interrupted ->
                appendLog("$operationName interrupted: ${formatMachineState(result.machineState)}")
            is MachineOperationResult.Timeout -> appendLog(
                "$operationName timeout after ${result.timeoutMillis / 1_000L}s. " +
                        "Last position: X=${formatCoordinate(result.lastPosition.x)}, " +
                        "Y=${formatCoordinate(result.lastPosition.y)}"
            )
            is MachineOperationResult.Failed ->
                appendLog("$operationName failed: ${result.message}")
        }
    }

    /*
     * ----------------------------------------------------
     * JOB
     * ----------------------------------------------------
     */

    private fun configureJobPanel() {
        jobPanelView.onMenuRequested = { anchor -> showJobMenu(anchor) }
        jobPanelView.onCenterRequested = { moveToJobCenter() }
        jobPanelView.onFrameRequested = { startFraming() }
        jobPanelView.onStartRequested = { laserOff ->
            when {
                machineService?.jobSnapshot?.value?.isRecoverable == true -> showRecoveryDialog()
                laserOff -> startJob(laserOff = true)
                else -> confirmLaserOn { startJob(laserOff = false) }
            }
        }
        jobPanelView.onOverrideRequested = { command ->
            val manager = requireMachineManager()
            if (manager != null) {
                activityScope.launch {
                    runCatching { manager.applyOverride(command) }
                        .onFailure { appendLog("Override error: ${describe(it)}") }
                }
            }
        }
        jobPanelView.onPauseRequested = {
            runJobCommand("Pause") { it.jobManager.pause() }
        }
        jobPanelView.onResumeRequested = {
            runJobCommand("Resume") { it.jobManager.resume() }
        }
        jobPanelView.onStopRequested = {
            val service = machineService
            if (service != null && service.isFraming) {
                service.stopFraming()
            } else {
                runJobCommand("Stop") { it.jobManager.stop() }
            }
        }
    }

    private fun observeJob(service: MachineService) {

        jobObserverJob?.cancel()
        jobObserverJob =
            activityScope.launch {
                /*
                 * The snapshot changes at every sent / acknowledged
                 * line (hundreds per second): each render redraws the
                 * whole preview (up to 200 000 segments) on the main
                 * and render threads, competing with the streaming.
                 * While a job runs, render at most every
                 * JOB_RENDER_INTERVAL_MS: the StateFlow keeps only the
                 * latest value meanwhile, nothing is lost.
                 */
                service.jobSnapshot.collect { job ->
                    renderJob(job)
                    if (job.state.isActive) {
                        delay(JOB_RENDER_INTERVAL_MS.milliseconds)
                    }
                }
            }

        /*
         * Elapsed / remaining time also move while no line is
         * acknowledged (pause, long moves).
         */
        jobTickerJob?.cancel()
        jobTickerJob =
            activityScope.launch {
                while (isActive) {
                    delay(JOB_DISPLAY_REFRESH_MS.milliseconds)
                    val job = service.jobSnapshot.value
                    if (job.state.isActive) {
                        renderJob(job)
                    }
                }
            }
    }

    private fun renderJob(job: JobSnapshot) {
        updateScreenPolicy(job.state.isActive || machineService?.isFraming == true)
        jobPanelView.updateJob(snapshot = job, nowMillis = System.currentTimeMillis())

        if (job.state.isActive) {
            jobBadgeText.visibility = View.VISIBLE
            val remaining = job.remainingMillis(System.currentTimeMillis())
            jobBadgeText.text =
                if (remaining == null) String.format(Locale.US, "%.0f%%", job.percent)
                else String.format(Locale.US, "%.0f%% %s", job.percent, formatDuration(remaining))
        } else {
            jobBadgeText.visibility = View.GONE
        }
        renderBanner()
    }

    private fun openGCodeFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            /* .nc / .gcode / .tap have no reliable MIME type. */
            type = "*/*"
        }
        runCatching {
            startActivityForResult(intent, REQUEST_OPEN_GCODE)
        }.onFailure {
            appendLog("Cannot open the file picker: ${it.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {

        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode != REQUEST_OPEN_GCODE || resultCode != RESULT_OK) {
            return
        }

        val uri = data?.data ?: return
        val service = machineService
        if (service == null) {
            appendLog("Machine service is not ready.")
            return
        }

        showPage(PAGE_JOB)

        activityScope.launch {
            // Result and warnings are logged by the service.
            service.importAndLoad(uri)
        }
    }

    private fun confirmLaserOn(onConfirmed: () -> Unit) {

        /*
         * $32=0: GRBL is not in laser mode, the laser is not
         * switched off automatically during a feed hold.
         */
        val laserModeOff =
            machineService?.manager?.settings?.value?.get(32)?.trim() == "0"

        val warning =
            if (laserModeOff) "\n\nWARNING: GRBL laser mode is OFF (\$32=0)." else ""

        AlertDialog.Builder(this)
            .setTitle("Laser ON")
            .setMessage(
                "The laser will fire.\n\n" +
                        "Eye protection on, material in place, " +
                        "air assist and fire safety ready?" + warning
            )
            .setPositiveButton("Start with laser") { _, _ -> onConfirmed() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startJob(laserOff: Boolean) {
        val service = machineService
        if (service == null) {
            appendLog("Machine service is not ready.")
            return
        }
        activityScope.launch {
            when (
                val result = service.jobManager.start(
                    laserOff = laserOff,
                    airAssist = jobPanelView.isAirAssistChecked
                )
            ) {
                JobStartResult.Started ->
                    appendLog(if (laserOff) "Job started (LASER OFF)." else "Job started (LASER ON).")
                is JobStartResult.Rejected -> {
                    appendLog("Job not started: ${result.reason}")
                    showRefusal("START refused", result.reason)
                }
            }
        }
    }

    private fun runJobCommand(
        name: String,
        command: suspend (MachineService) -> Boolean
    ) {
        val service = machineService
        if (service == null) {
            appendLog("Machine service is not ready.")
            return
        }
        activityScope.launch {
            runCatching { command(service) }
                .onSuccess { accepted ->
                    if (!accepted) {
                        appendLog("$name refused in state ${service.jobSnapshot.value.state.name}")
                    }
                }
                .onFailure { appendLog("$name error: ${describe(it)}") }
        }
    }

    private fun startFraming() {
        val service = machineService ?: return
        val refusal = service.startFraming()
        if (refusal != null) {
            appendLog("Framing refused: $refusal")
            showRefusal("FRAME refused", refusal)
        }
    }

    /* Out-of-limits refusals are shown in a dialog: the log line is easy to miss. */
    /*
     * Android 13+: notifications (job end, machine state) are off
     * until the user grants POST_NOTIFICATIONS. Android shows the
     * prompt at most twice; a refusal is kept.
     */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }
    }

    private fun showRefusal(title: String, reason: String) {
        if (!MachineLimits.isRefusal(reason)) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(reason)
            .setPositiveButton("OK", null)
            .show()
    }

    /* MACHINE > STATS: laser hours and maintenance counters. */
    private fun showStatisticsDialog() {
        val service = machineService ?: return
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        // Title bar with a close (X) button on the right.
        val closeButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.ld_text))
            contentDescription = "Close"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            isFocusable = true
        }
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(8), dp(8), 0)
            addView(
                TextView(context).apply {
                    text = "Statistics"
                    textSize = 20f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(context, R.color.ld_text))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(closeButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        }

        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(titleBar)
            .setMessage(formatStatistics(service.settings.value.statistics))
            .setPositiveButton("LENS CLEANED") { _, _ ->
                confirmMaintenance("Lens cleaned?") { service.recordMaintenance(lens = true) }
            }
            .setNeutralButton("BELTS CHECKED") { _, _ ->
                confirmMaintenance("Belts and wheels checked?") {
                    service.recordMaintenance(lens = false)
                }
            }
            .create()
        closeButton.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun confirmMaintenance(question: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Maintenance")
            .setMessage("$question The counter restarts at 0 h.")
            .setPositiveButton("YES") { _, _ -> action() }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun formatStatistics(stats: LaserStatistics): String {
        fun hours(millis: Long) = String.format(Locale.US, "%.1f h", millis / 3_600_000.0)
        val lensDue = if (stats.lensDue) "  << DUE" else ""
        val beltsDue = if (stats.beltsDue) "  << DUE" else ""
        return "Laser time     ${hours(stats.laserMillis)}\n" +
                "Job time       ${hours(stats.jobMillis)}\n" +
                "Jobs completed ${stats.jobsCompleted}\n" +
                "Lens  ${hours(stats.laserSinceLensMillis)} / " +
                "${hours(LaserStatistics.LENS_INTERVAL_MILLIS)}$lensDue\n" +
                "Belts ${hours(stats.laserSinceBeltsMillis)} / " +
                "${hours(LaserStatistics.BELTS_INTERVAL_MILLIS)}$beltsDue"
    }

    /*
     * ----------------------------------------------------
     * RECOVERY OF AN INTERRUPTED JOB
     * ----------------------------------------------------
     */

    private fun showRecoveryDialog() {
        val service = machineService ?: return
        activityScope.launch {
            val assessment = service.jobManager.assessRecovery()
            if (assessment == null) {
                appendLog("Connect the machine to recover the interrupted job.")
                return@launch
            }
            val laserOff = jobPanelView.isLaserOffChecked

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Interrupted job")
                .setMessage(recoveryMessage(assessment, laserOff))
                .setPositiveButton("Resume") { _, _ ->
                    recoverJob(RecoveryMode.RESUME, laserOff)
                }
                .setNeutralButton("Restart") { _, _ ->
                    recoverJob(RecoveryMode.RESTART, laserOff)
                }
                .setNegativeButton("Cancel job") { _, _ ->
                    if (service.jobManager.cancelRecovery()) {
                        appendLog("Interrupted job cancelled.")
                    }
                }
                .show()
        }
    }

    private fun recoveryMessage(assessment: RecoveryAssessment, laserOff: Boolean): String {
        val percent =
            if (assessment.totalCommands > 0) {
                assessment.commandsDone * 100.0 / assessment.totalCommands
            } else {
                0.0
            }
        return buildString {
            append(
                String.format(
                    Locale.US,
                    "Stopped after line %d (%.1f%%, %d/%d commands).\n\n",
                    assessment.lineNumber,
                    percent,
                    assessment.commandsDone,
                    assessment.totalCommands
                )
            )
            val expected =
                if (assessment.canResynchronize) {
                    String.format(
                        Locale.US,
                        "X %.3f Y %.3f",
                        assessment.expectedX,
                        assessment.expectedY
                    )
                } else {
                    "unknown"
                }
            if (assessment.positionTrusted) {
                append("Position verified: $expected.\n")
            } else {
                append("Position NOT verified: GRBL lost its position (reset).\n")
                append("The current head position will become $expected ")
                append("(last executed point) with G10 L20.\n")
                append("Do not move the head before choosing.\n")
            }
            if (assessment.positionUncertain) {
                append("\nWARNING: the program uses G10/G28/G92: the expected point may be wrong.\n")
            }
            append("\nResume: continue after line ${assessment.lineNumber}.")
            append("\nRestart: run again from the first line, same origin.")
            append("\nCancel job: keep the program, forget the progress.")
            append(if (laserOff) "\n\nLaser OFF (dry run)." else "\n\nLASER ON.")
        }
    }

    private fun recoverJob(mode: RecoveryMode, laserOff: Boolean) {
        val service = machineService ?: return
        val run = {
            activityScope.launch {
                when (
                    val result = service.jobManager.recover(
                        mode,
                        laserOff,
                        airAssist = jobPanelView.isAirAssistChecked
                    )
                ) {
                    JobStartResult.Started -> appendLog("Recovery started: $mode.")
                    is JobStartResult.Rejected -> appendLog("Recovery refused: ${result.reason}")
                }
            }
            Unit
        }
        if (laserOff) run() else confirmLaserOn(run)
    }

    /*
     * ----------------------------------------------------
     * LIBRARY AND HISTORY
     * ----------------------------------------------------
     */

    /*
     * JOB menu: Library, Import from phone, Received from remote and,
     * when there are some, recent library files.
     */
    private fun showJobMenu(anchor: View) {
        val service = machineService
        val files = service?.libraryFiles().orEmpty()
        val received = service?.receivedFiles().orEmpty()
        val recent = files.sortedByDescending { it.lastModified() }.take(MAX_RECENT_FILES)

        val popup = PopupMenu(this, anchor)
        if (service != null) {
            popup.menu.add(0, MENU_LIBRARY, 0, "Library (${files.size})")
        }
        popup.menu.add(0, MENU_IMPORT, 1, "Import from phone…")
        if (service != null) {
            popup.menu.add(0, MENU_RECEIVED, 2, "Received from remote (${received.size})")
        }
        if (recent.isNotEmpty() && service != null) {
            val sub = popup.menu.addSubMenu(0, MENU_RECENT, 3, "Recent files")
            recent.forEachIndexed { index, file ->
                sub.add(0, MENU_RECENT_FIRST + index, index, file.name)
            }
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_LIBRARY -> showFileListDialog("Library", files)
                MENU_IMPORT -> openGCodeFile()
                MENU_RECEIVED -> showFileListDialog("Received from remote", received)
                MENU_RECENT -> return@setOnMenuItemClickListener false
                else -> {
                    val file = recent.getOrNull(item.itemId - MENU_RECENT_FIRST)
                    if (file != null && service != null) loadLibraryFile(service, file)
                }
            }
            true
        }
        popup.show()
    }

    private fun moveToJobCenter() {
        machineService?.moveToJobCenter()?.let {
            appendLog("Move to center refused: $it")
            showRefusal("CENTER refused", it)
        }
    }

    private fun showFileListDialog(title: String, files: List<File>) {
        val service = machineService ?: return
        if (files.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("No file.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(files.map { describeFile(it) }.toTypedArray()) { _, which ->
                loadLibraryFile(service, files[which])
            }
            .setNeutralButton("Delete…") { _, _ -> showDeleteDialog(files) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadLibraryFile(service: MachineService, file: File) {
        activityScope.launch { service.loadLibraryFile(file) }
        showPage(PAGE_JOB)
    }

    private fun showDeleteDialog(files: List<File>) {
        val service = machineService ?: return
        if (files.isEmpty()) {
            appendLog("Library is empty.")
            return
        }
        val checked = BooleanArray(files.size)
        AlertDialog.Builder(this)
            .setTitle("Delete from library")
            .setMultiChoiceItems(files.map { it.name }.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Delete") { _, _ ->
                service.deleteLibraryFiles(files.filterIndexed { index, _ -> checked[index] })
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun describeFile(file: File): String {
        val size = file.length()
        val sizeText = when {
            size < 1_024 -> "$size B"
            size < 1_048_576 -> String.format(Locale.US, "%.1f KB", size / 1_024.0)
            else -> String.format(Locale.US, "%.1f MB", size / 1_048_576.0)
        }
        val date = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(file.lastModified()))
        return "${file.name}\n   $sizeText · $date"
    }

    private fun formatDuration(millis: Long): String {
        val seconds = (millis / 1_000L).coerceAtLeast(0L)
        return if (seconds >= 3_600L) {
            String.format(Locale.US, "%d:%02d:%02d", seconds / 3_600L, (seconds % 3_600L) / 60L, seconds % 60L)
        } else {
            String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L)
        }
    }

    /*
     * ----------------------------------------------------
     * SCREEN: KEPT ON DURING A JOB, DIMMED WHEN INACTIVE
     * ----------------------------------------------------
     */

    private fun updateScreenPolicy(jobRunning: Boolean) {
        if (jobRunning == keepScreenOn) return
        keepScreenOn = jobRunning
        if (jobRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            scheduleDim()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            screenHandler.removeCallbacks(dimRunnable)
            setScreenDimmed(false)
        }
    }

    private fun scheduleDim() {
        screenHandler.removeCallbacks(dimRunnable)
        if (keepScreenOn) {
            screenHandler.postDelayed(dimRunnable, DIM_AFTER_MILLIS)
        }
    }

    private fun setScreenDimmed(dim: Boolean) {
        if (dim == dimmed) return
        dimmed = dim
        val attributes = window.attributes
        attributes.screenBrightness =
            if (dim) DIM_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attributes
    }

    /* Any touch restores the brightness and restarts the delay. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        setScreenDimmed(false)
        scheduleDim()
    }

    /*
     * ----------------------------------------------------
     * KIOSK: START ON BOOT, HOME SCREEN
     * ----------------------------------------------------
     */

    private val homeAlias: ComponentName
        get() = ComponentName(this, "com.laserdroid.HomeAlias")

    private fun isHomeAppEnabled(): Boolean =
        packageManager.getComponentEnabledSetting(homeAlias) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun setHomeAppEnabled(enabled: Boolean) {
        packageManager.setComponentEnabledSetting(
            homeAlias,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        if (enabled) {
            // Lets the user choose LaserDroid as the default home app.
            startSettingsScreen(
                Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun requestOverlayPermission() {
        startSettingsScreen(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:$packageName".toUri()
            )
        )
    }

    /* Some ROMs do not provide every system settings screen. */
    private fun startSettingsScreen(intent: Intent) {
        try {
            startActivity(intent)
        } catch (exception: ActivityNotFoundException) {
            Toast.makeText(this, "Settings screen not available on this phone", Toast.LENGTH_LONG).show()
        }
    }

    private fun renderBootHelp() {
        bootHelpText.text = when {
            isHomeAppEnabled() ->
                "Home screen mode: choose LaserDroid as default home app. " +
                        "Android then opens it at every boot."
            Settings.canDrawOverlays(this) ->
                "Start on boot ready (display over other apps granted)."
            else ->
                "Start on boot opens the screen only with \"Display over other apps\" " +
                        "(asked when enabled) or in home screen mode. The service always starts."
        }
    }

    /*
     * Dedicated mode (device owner): switch = lock task on/off,
     * long press = remove device owner (back to a normal phone).
     */
    private fun configureKiosk() {
        kioskLockSwitch.setOnCheckedChangeListener { _, checked ->
            if (Kiosk.isDeviceOwner(this) && checked != Kiosk.isLockWanted(this)) {
                Kiosk.setLockWanted(this, checked)
                renderKiosk()
            }
        }
        kioskLockSwitch.setOnLongClickListener {
            if (!Kiosk.isDeviceOwner(this)) return@setOnLongClickListener false
            AlertDialog.Builder(this)
                .setTitle("Leave dedicated mode")
                .setMessage(
                    "Remove LaserDroid as device owner? The phone becomes a normal phone " +
                            "again. Making it dedicated again needs a PC (adb)."
                )
                .setPositiveButton("Remove") { _, _ ->
                    Kiosk.removeDeviceOwner(this)
                    renderKiosk()
                }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }
        renderKiosk()
    }

    private fun isKioskMode(): Boolean = Kiosk.isDeviceOwner(this) && Kiosk.isLockWanted(this)

    private fun renderKiosk() {
        findViewById<TextView>(R.id.buttonQuit).text =
            if (isKioskMode()) "SHUT DOWN PHONE" else getString(R.string.settings_quit_laserdroid)
        val owner = Kiosk.isDeviceOwner(this)
        kioskLockSwitch.isEnabled = owner
        kioskLockSwitch.isChecked = owner && Kiosk.isLockWanted(this)
        kioskHelpText.text = if (owner) {
            "Locked: no status bar, no lock screen, no other app. Power menu stays " +
                    "available. Long press to remove the dedicated mode."
        } else {
            "Needs a PC once: adb shell dpm set-device-owner " +
                    "com.laserdroid/.kiosk.KioskAdminReceiver (phone without account)."
        }
    }

    /*
     * ----------------------------------------------------
     * SETTINGS
     * ----------------------------------------------------
     */

    private fun configureSettings() {
        val percentLabel: (Double) -> String = { value ->
            if (value == 0.0) "OFF" else formatNumber(value) + "%"
        }
        lowPowerChips.setChoices(LOW_POWER_VALUES, 2.0, percentLabel)
        framingFeedChips.setChoices(FRAMING_FEED_VALUES, 3_000.0) { formatNumber(it) }
        logLevelChips.setChoices(LOG_LEVEL_VALUES, LogLevel.INFO.ordinal.toDouble()) { value ->
            when (value.toInt()) {
                1 -> "ERR"
                2 -> "WARN"
                3 -> "INFO"
                4 -> "DEBUG"
                else -> "TRACE"
            }
        }

        autoShutdownChips.setChoices(AUTO_SHUTDOWN_VALUES, 0.0) { value ->
            if (value == 0.0) "OFF" else formatNumber(value)
        }
        autoShutdownChips.onValueSelected = { value ->
            val minutes = value.toInt()
            machineService?.let { service ->
                service.updateSettings { it.copy(autoShutdownMinutes = minutes) }
                if (minutes > 0) {
                    autoShutdownHelpText.text = "Checking root access..."
                    activityScope.launch {
                        val granted = service.checkRootAccess()
                        autoShutdownHelpText.text = if (granted) {
                            "Root OK: phone shuts down $minutes min after the CNC disconnects " +
                                    "(warning 1 min before)."
                        } else {
                            "Root refused or missing: the phone cannot be shut down automatically."
                        }
                    }
                }
            }
        }

        lowPowerChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(lowPowerPercent = value) }
        }
        framingFeedChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(framingFeedRate = value) }
        }
        autoConnectSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(autoConnect = checked) }
            }
        }
        zAxisSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(zAxisEnabled = checked) }
            }
        }
        characterCountingSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(characterCounting = checked) }
            }
        }
        checkLimitsSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(checkMachineLimits = checked) }
            }
        }
        startOnBootSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(startOnBoot = checked) }
                if (checked && !Settings.canDrawOverlays(this) && !isHomeAppEnabled()) {
                    requestOverlayPermission()
                }
            }
        }
        homeAppSwitch.isChecked = isHomeAppEnabled()
        homeAppSwitch.setOnCheckedChangeListener { _, checked ->
            setHomeAppEnabled(checked)
            renderBootHelp()
        }
        renderBootHelp()
        configureKiosk()
        logLevelChips.onValueSelected = { value ->
            val level = LogLevel.entries[value.toInt().coerceIn(0, LogLevel.entries.lastIndex)]
            machineService?.updateSettings { it.copy(logLevel = level) }
        }
        iconOnlySwitch.isChecked = IconOnlyMode.isEnabled(this)
        iconOnlySwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                IconOnlyMode.setEnabled(this, checked)
                applyIconOnly(checked)
            }
        }
        webStatsSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(webStatsEnabled = checked) }
            }
        }
        webUploadSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(webUploadEnabled = checked) }
            }
        }
        soundsSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(soundsEnabled = checked) }
            }
        }
        findViewById<View>(R.id.buttonTestSound).setOnClickListener {
            machineService?.playTestSound()
        }
        remoteModeChips.setChoices(listOf(0.0, 1.0), 0.0) { value ->
            if (value == 0.0) "RECEIVE" else "BRIDGE"
        }
        remoteModeChips.onValueSelected = { value ->
            val mode = if (value == 0.0) RemoteMode.RECEPTION else RemoteMode.BRIDGE
            machineService?.updateSettings { it.copy(remoteMode = mode) }
        }
        remoteSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(remoteEnabled = checked) }
            }
        }
        remoteWebSocketSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(remoteWebSocket = checked) }
            }
        }
        remoteRelaySwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(remoteRelay = checked) }
            }
        }
        remotePauseSwitch.setOnCheckedChangeListener { _, checked ->
            if (!displayingSettings) {
                machineService?.updateSettings { it.copy(remotePauseOnLoss = checked) }
            }
        }
        findViewById<View>(R.id.buttonRemoteDisconnect).setOnClickListener {
            machineService?.disconnectRemoteClient()
        }
        remoteBadgeText.setOnClickListener { showPage(PAGE_REMOTE) }
        configureCamera()

        configureRemoteSections()
        findViewById<View>(R.id.buttonQuit).setOnClickListener { confirmQuit() }
    }

    /**
     * Quits the application: stops the service (USB, GRBL server,
     * camera) and closes the activity. Refused while a job or a
     * framing runs, so that the machine is never left unattended.
     */
    private fun confirmQuit() {
        val service = machineService
        val kiosk = isKioskMode()
        val title = if (kiosk) "Shut down the phone" else "Quit LaserDroid"
        val busy = service != null && (
                service.jobSnapshot.value.state.isActive || service.isFraming ||
                        service.snapshot.value.machineState.let {
                            it == MachineState.Running || it == MachineState.Jog || it == MachineState.Hold
                        } ||
                        service.remoteStatus.value.let {
                            it.mode == RemoteMode.BRIDGE && it.clientAddress != null
                        })
        if (busy) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("The machine is busy (job, motion or PC bridge). Stop it first.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        if (kiosk && service != null) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("Kiosk mode: the phone will be switched off.")
                .setPositiveButton("Shut down") { _, _ -> shutDownPhone(service) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Quit LaserDroid")
            .setMessage(
                "The machine will be disconnected and the GRBL server and live camera stopped."
            )
            .setPositiveButton("Quit") { _, _ -> quitApplication() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /* Kiosk: power off through root, else the power button is the way. */
    private fun shutDownPhone(service: MachineService) {
        service.logBook.info("Phone shutdown requested by the user (kiosk).")
        activityScope.launch {
            if (!service.shutdownPhone()) {
                service.logBook.error("Phone shutdown failed: root (su) refused or missing.")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Shut down the phone")
                    .setMessage("Shutdown needs root. Hold the power button to switch the phone off.")
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun quitApplication() {
        machineService?.let { it.logBook.info("Application closed by the user.") }
        stopService(Intent(this, MachineService::class.java))
        // onDestroy() unbinds: the service is then destroyed.
        finishAndRemoveTask()
    }

    private fun observeSettings(service: MachineService) {
        settingsJob?.cancel()
        settingsJob =
            activityScope.launch {
                service.settings.collect { settings -> renderSettings(service, settings) }
            }
    }

    private fun renderSettings(service: MachineService, settings: AppSettings) {
        displayingSettings = true
        lowPowerChips.selectValue(settings.lowPowerPercent)
        autoConnectSwitch.isChecked = settings.autoConnect
        zAxisSwitch.isChecked = settings.zAxisEnabled
        characterCountingSwitch.isChecked = settings.characterCounting
        checkLimitsSwitch.isChecked = settings.checkMachineLimits
        startOnBootSwitch.isChecked = settings.startOnBoot
        framingFeedChips.selectValue(settings.framingFeedRate)
        logLevelChips.selectValue(settings.logLevel.ordinal.toDouble())
        autoShutdownChips.selectValue(settings.autoShutdownMinutes.toDouble())
        soundsSwitch.isChecked = settings.soundsEnabled
        remoteSwitch.isChecked = settings.remoteEnabled
        remoteModeChips.selectValue(if (settings.remoteMode == RemoteMode.RECEPTION) 0.0 else 1.0)
        remoteWebSocketSwitch.isChecked = settings.remoteWebSocket
        remoteRelaySwitch.isChecked = settings.remoteRelay
        remotePauseSwitch.isChecked = settings.remotePauseOnLoss
        cameraSwitch.isChecked = settings.webMonitorEnabled || settings.cameraEnabled
        webUploadSwitch.isChecked = settings.webUploadEnabled
        webStatsSwitch.isChecked = settings.webStatsEnabled
        val noCamera = settings.cameraNone || (settings.webMonitorEnabled && !settings.cameraEnabled)
        cameraFacingChips.selectValue(
            when {
                noCamera -> CAMERA_NONE
                settings.cameraBack -> CAMERA_BACK
                else -> CAMERA_FRONT
            }
        )
        // Followup off: every option greyed out. Camera NONE: camera settings.
        val followup = settings.webMonitorEnabled || settings.cameraEnabled
        val followupViews = listOf(
            cameraFacingChips, webUploadSwitch, webStatsSwitch,
            findViewById<View>(R.id.buttonCameraNewKey)
        )
        val cameraViews = listOf(cameraQualityChips, cameraFpsChips, cameraRotationChips, cameraExposureChips)
        followupViews.forEach { setUsable(it, followup) }
        cameraViews.forEach { setUsable(it, followup && !noCamera) }
        cameraQualityChips.selectValue(if (settings.cameraHd) 1.0 else 0.0)
        cameraFpsChips.selectValue(settings.cameraFps.toDouble())
        cameraRotationChips.selectValue(settings.cameraRotation.toDouble())
        cameraExposureChips.selectValue(settings.cameraExposure.toDouble())
        displayingSettings = false
        renderCamera(service, service.cameraStatus.value)

        remoteModeHelp.text =
            if (settings.remoteMode == RemoteMode.RECEPTION) {
                "RECEIVE: LaserGRBL sends the program, LaserDroid stores it (JOB, READY). " +
                        "You start and follow the job on the phone."
            } else {
                "BRIDGE: LaserGRBL drives the machine through the phone. " +
                        "Phone controls are locked while the PC is connected."
            }
        // GRBL server off: its options greyed out (relay / pause per mode).
        val server = settings.remoteEnabled
        setUsable(remoteModeChips, server)
        setUsable(remoteModeHelp, server)
        setUsable(remoteWebSocketSwitch, server)
        setUsable(remoteRelaySwitch, server && settings.remoteMode == RemoteMode.RECEPTION)
        setUsable(remotePauseSwitch, server && settings.remoteMode == RemoteMode.BRIDGE)
        setUsable(findViewById(R.id.buttonRemoteDisconnect), server)

        jogPanel.setLaserPointerPercent(settings.lowPowerPercent)
        if (zAxisEnabled != settings.zAxisEnabled) {
            zAxisEnabled = settings.zAxisEnabled
            jogPanel.setZAxisEnabled(zAxisEnabled)
            renderMachine(lastMachineSnapshot)
        }
        aboutText.text = "LaserDroid ${service.appVersion}\n" +
                "Log file: ${service.logBook.currentFile.absolutePath}\n" +
                "Library: ${File(filesDir, "library").absolutePath}"
    }

    /*
     * ----------------------------------------------------
     * LASERGRBL OVER WI-FI
     * ----------------------------------------------------
     */

    private var programsReceivedSeen = -1

    private fun observeRemote(service: MachineService) {
        remoteJob?.cancel()
        remoteJob =
            activityScope.launch {
                service.remoteStatus.collect { status ->
                    renderRemote(service, status)
                    // New program from LaserGRBL: show it.
                    if (programsReceivedSeen >= 0 && status.programsReceived > programsReceivedSeen) {
                        showPage(PAGE_JOB)
                    }
                    programsReceivedSeen = status.programsReceived
                }
            }
    }

    private fun renderRemote(service: MachineService, status: RemoteStatus) {
        if (!status.enabled) {
            remoteBadgeText.visibility = View.GONE
            remoteInfoText.text = "Server off."
            return
        }

        val (label, color) = when {
            status.receiving -> "RX ${status.linesReceived}" to R.color.ld_accent
            status.clientConnected -> (if (status.mode == RemoteMode.BRIDGE) "PC BRIDGE" else "PC") to
                    R.color.ld_state_idle
            else -> "PC" to R.color.ld_state_offline
        }
        remoteBadgeText.visibility = View.VISIBLE
        remoteBadgeText.text = label
        remoteBadgeText.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, color))

        val addresses = service.localIpAddresses().ifEmpty { listOf("(no Wi-Fi)") }
        remoteInfoText.text = buildString {
            append("In LaserGRBL, connection type:\n")
            addresses.forEach { address ->
                status.telnetPort?.let { append("  Telnet          $address:$it\n") }
                status.webSocketPort?.let { append("  LaserWebESP8266 ws://$address:$it/\n") }
            }
            status.error?.let { append("Error: $it\n") }
            append("\n")
            if (status.clientConnected) {
                append("PC: ${status.clientAddress} (${status.clientProtocol})\n")
                append("Received: ${status.bytesReceived / 1024} KB")
                if (status.receiving) append(", ${status.linesReceived} lines in progress")
            } else {
                append("Waiting for LaserGRBL...")
            }
            if (status.programsReceived > 0) {
                append("\nPrograms received: ${status.programsReceived}")
            }
        }
    }

    /*
     * ----------------------------------------------------
     * LIVE CAMERA
     * ----------------------------------------------------
     */

    private fun configureCamera() {
        cameraFacingChips.setChoices(listOf(CAMERA_NONE, CAMERA_BACK, CAMERA_FRONT), CAMERA_BACK) {
            when (it) {
                CAMERA_NONE -> "NONE"
                CAMERA_BACK -> "BACK"
                else -> "FRONT"
            }
        }
        cameraQualityChips.setChoices(listOf(0.0, 1.0), 0.0) { if (it == 0.0) "640x480" else "1280x720" }
        cameraFpsChips.setChoices(listOf(5.0, 10.0, 15.0), 10.0) { formatNumber(it) }
        cameraRotationChips.setChoices(listOf(0.0, 90.0, 180.0, 270.0), 0.0) { formatNumber(it) + "°" }
        cameraExposureChips.setChoices(listOf(-2.0, -1.0, 0.0, 1.0, 2.0), 0.0) { value ->
            if (value > 0.0) "+" + formatNumber(value) else formatNumber(value)
        }

        // Live followup: web page on, with the chosen camera or none.
        cameraSwitch.setOnCheckedChangeListener { _, checked ->
            if (displayingSettings) return@setOnCheckedChangeListener
            val service = machineService ?: return@setOnCheckedChangeListener
            service.updateSettings { it.copy(webMonitorEnabled = checked) }
            if (!checked) {
                enableCamera(false)
            } else if (!service.settings.value.cameraNone) {
                requestCamera()
            }
        }
        cameraFacingChips.onValueSelected = { value ->
            val service = machineService
            if (service != null) {
                if (value == CAMERA_NONE) {
                    service.updateSettings { it.copy(cameraNone = true) }
                    if (service.settings.value.cameraEnabled) enableCamera(false)
                } else {
                    service.updateSettings { it.copy(cameraNone = false, cameraBack = value == CAMERA_BACK) }
                    val followup = service.settings.value.let { it.webMonitorEnabled || it.cameraEnabled }
                    if (followup && !service.settings.value.cameraEnabled) requestCamera()
                }
            }
        }
        cameraQualityChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(cameraHd = value == 1.0) }
        }
        cameraFpsChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(cameraFps = value.toInt()) }
        }
        cameraRotationChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(cameraRotation = value.toInt()) }
        }
        cameraExposureChips.onValueSelected = { value ->
            machineService?.updateSettings { it.copy(cameraExposure = value.toInt()) }
        }
        findViewById<View>(R.id.buttonCameraNewKey).setOnClickListener {
            machineService?.regenerateCameraKey()
        }
    }

    private fun setUsable(view: View, usable: Boolean) {
        view.isEnabled = usable
        view.alpha = if (usable) 1f else 0.35f
    }

    /* Camera on, after the permission if needed (onRequestPermissionsResult). */
    private fun requestCamera() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), REQUEST_CAMERA)
        } else {
            enableCamera(true)
        }
    }

    private fun enableCamera(enabled: Boolean) {
        val service = machineService ?: return
        service.updateSettings { it.copy(cameraEnabled = enabled) }
        activityScope.launch {
            // Let the setting reach the service, then promote it (visible app).
            delay(300.milliseconds)
            service.refreshCameraForeground()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA) return
        val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            enableCamera(true)
        } else {
            appendLog("Camera permission refused: live followup without camera.")
            machineService?.updateSettings { it.copy(cameraNone = true, webMonitorEnabled = true) }
        }
    }

    private fun observeCamera(service: MachineService) {
        cameraJob?.cancel()
        cameraJob =
            activityScope.launch {
                service.cameraStatus.collect { status ->
                    renderCamera(service, status)
                }
            }
    }

    /* REMOTE page: GRBL server and camera sections fold on a tap of their header. */
    private fun configureRemoteSections() {
        listOf(
            Triple(R.id.headerServer, R.id.sectionServer, "GRBL SERVER (LaserGRBL, LightBurn)"),
            Triple(R.id.headerCamera, R.id.sectionCamera, "LIVE FOLLOWUP (BROWSER)")
        ).forEach { (headerId, sectionId, title) ->
            val header = findViewById<TextView>(headerId)
            val section = findViewById<View>(sectionId)
            fun render() {
                header.text = (if (section.visibility == View.VISIBLE) "▾  " else "▸  ") + title
            }
            header.setOnClickListener {
                section.visibility =
                    if (section.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                render()
            }
            render()
        }
    }

    /* Browser address of the phone, large, at the top of REMOTE. */
    private fun renderWebAddress(service: MachineService, status: MachineService.CameraStatus) {
        val address = service.localIpAddresses().firstOrNull()
        val port = status.port ?: MachineService.LIVE_PORT
        webAddressText.text = when {
            address == null -> "No Wi-Fi"
            status.webPageOn -> "http://$address:$port"
            else -> "$address  (web page off)"
        }
    }

    private val MachineService.CameraStatus.webPageOn: Boolean
        get() = enabled || webMonitor

    private fun renderCamera(service: MachineService, status: MachineService.CameraStatus) {
        renderWebAddress(service, status)
        cameraInfoText.text = buildString {
            if (!status.webPageOn) {
                append("Live followup off.")
                return@buildString
            }
            status.error?.let {
                append("Error: $it")
                return@buildString
            }
            val port = status.port ?: MachineService.LIVE_PORT
            val key = service.settings.value.cameraKey
            append("Open in a browser (same Wi-Fi):\n")
            service.localIpAddresses().ifEmpty { listOf("(no Wi-Fi)") }.forEach { address ->
                append("  http://$address:$port/?key=$key\n")
            }
            if (status.enabled) {
                append("\nViewers: ${status.viewers}")
                append(if (status.running) "  · camera running" else "  · camera idle")
                if (!status.permission) append("\nCamera permission missing.")
            } else {
                append("\nCamera off: job, preview and counters only.")
            }
            if (status.webUpload) append("\nG-code upload on: drop a .nc file on the page.")
        }
    }

    /*
     * ----------------------------------------------------
     * LOG AND UI STATE
     * ----------------------------------------------------
     */

    private fun restoreUiState(savedInstanceState: Bundle?) {

        if (savedInstanceState == null) {
            setLog("LaserDroid ready.")
            showPage(PAGE_JOG)
            return
        }

        jogPanel.setSelectedSpeed(savedInstanceState.getDouble(SAVED_JOG_SPEED, 1_000.0))
        jogPanel.setSelectedStep(savedInstanceState.getDouble(SAVED_JOG_STEP, 1.0))
        jobPanelView.isLaserOffChecked = savedInstanceState.getBoolean(SAVED_LASER_OFF, true)
        showPage(savedInstanceState.getInt(SAVED_PAGE, PAGE_JOG))
    }

    /*
     * Icons-only option: icon buttons and tabs without text (larger,
     * centred icons), smaller navigation bar / rail and JOB buttons.
     */
    private fun applyIconOnly(enabled: Boolean) {
        /* JOG and MACHINE buttons keep their text. */
        val keepText = setOfNotNull(
            findViewById<View?>(R.id.jogPanel),
            findViewById<View?>(R.id.consolePanel)
        )
        IconOnlyMode.apply(window.decorView, enabled, keepText)
        jobPanelView.setIconOnly(enabled)
        val density = resources.displayMetrics.density
        val navigation = findViewById<View>(R.id.tabJob).parent as? View ?: return
        val params = navigation.layoutParams
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            params.width = ((if (enabled) 56 else 72) * density).toInt()
        } else {
            params.height = ((if (enabled) 44 else 58) * density).toInt()
        }
        navigation.layoutParams = params
    }

    /*
     * After a rotation Android restores the switches' checked state,
     * which fires their listeners (e.g. "Start on boot" then opened the
     * "Display over other apps" screen). Settings come back from the
     * service anyway: ignore these restored changes.
     */
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        displayingSettings = true
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } finally {
            displayingSettings = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putDouble(SAVED_JOG_SPEED, jogPanel.getSelectedSpeed())
        outState.putDouble(SAVED_JOG_STEP, jogPanel.getSelectedStep())
        outState.putInt(SAVED_PAGE, currentPage)
        outState.putBoolean(SAVED_LASER_OFF, jobPanelView.isLaserOffChecked)
        super.onSaveInstanceState(outState)
    }

    private fun setLog(message: String) {
        runOnUiThread {
            logText.text = message.takeLast(MAX_LOG_CHARACTERS)
            scrollLogToBottom()
        }
    }

    /*
     * The log lives in the service (LogBook): Activity messages go
     * there and come back through observeServiceLog().
     */
    private fun appendLog(message: String) {
        val service = machineService
        if (service != null) {
            service.logBook.info(message)
        } else {
            displayLogLine(message)
        }
    }

    /* Result of a MACHINE tab button: shown whatever the log level. */
    private fun appendConsole(message: String) {
        val service = machineService
        if (service != null) {
            service.logBook.log(LogLevel.INFO, message, alwaysShown = true)
        } else {
            displayLogLine(message)
        }
    }

    private fun observeServiceLog(service: MachineService) {
        logJob?.cancel()
        logJob =
            activityScope.launch {
                setLog(service.logBook.snapshot().joinToString("\n"))
                service.logBook.entries.collect { line ->
                    displayLogLine(line)
                    noteAlarmFromLog(line)
                }
            }
    }

    private fun displayLogLine(message: String) {
        runOnUiThread {
            val editable = logText.editableText
            if (editable != null) {
                appendToEditable(editable, message)
            } else {
                logText.append("\n$message")
            }
            scrollLogToBottom()
        }
    }

    /*
     * Append in place and drop the oldest characters: no full
     * copy of the log on every line.
     */
    private fun appendToEditable(editable: Editable, message: String) {
        if (editable.isNotEmpty()) {
            editable.append('\n')
        }
        editable.append(message)
        val excess = editable.length - MAX_LOG_CHARACTERS
        if (excess > 0) {
            val cut = editable.indexOf('\n', excess).let { if (it < 0) excess else it + 1 }
            editable.delete(0, cut)
        }
    }

    private fun clearLog() {
        machineService?.logBook?.clearMemory()
        setLog("")
    }

    private fun scrollLogToBottom() {
        if (currentPage != PAGE_MACHINE) return
        logScrollView.post { logScrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /*
     * ----------------------------------------------------
     * FORMATTING
     * ----------------------------------------------------
     */

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable.javaClass.simpleName

    private fun formatMachineState(state: MachineState): String {
        return when (state) {
            MachineState.Disconnected -> "DISCONNECTED"
            MachineState.Connecting -> "CONNECTING"
            MachineState.Idle -> "IDLE"
            MachineState.Running -> "RUNNING"
            MachineState.Jog -> "JOG"
            MachineState.Hold -> "HOLD"
            MachineState.Alarm -> "ALARM"
            is MachineState.Error -> "ERROR: ${state.message}"
        }
    }

    private fun formatCoordinate(value: Double): String =
        String.format(Locale.US, "%.3f", value)

    private fun formatNumber(value: Double): String =
        String.format(Locale.US, "%.3f", value).trimEnd('0').trimEnd('.')

    /*
     * ----------------------------------------------------
     * DESTRUCTION
     * ----------------------------------------------------
     */

    override fun onDestroy() {

        continuousJogJob?.cancel()
        continuousJogJob = null

        cancelBackendObservers()
        activityScope.cancel()
        screenHandler.removeCallbacks(dimRunnable)

        try {
            unregisterReceiver(usbPermissionReceiver)
        } catch (exception: IllegalArgumentException) {
            // Receiver not registered (activity closed early).
        }

        if (serviceBound) {
            unbindService(machineServiceConnection)
            serviceBound = false
        }
        machineService = null

        /*
         * Do not close USB, do not disconnect the machine:
         * MachineService owns the backend.
         */
        super.onDestroy()
    }
}
