package com.laserdroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.laserdroid.communication.network.LiveStreamPage
import com.laserdroid.communication.network.LiveStreamServer
import com.laserdroid.communication.network.PreviewJson
import com.laserdroid.communication.network.ServerState
import com.laserdroid.MainActivity
import com.laserdroid.R
import com.laserdroid.communication.usb.UsbSerialConnection
import com.laserdroid.communication.usb.UsbSerialTransport
import com.laserdroid.controllers.api.CommandResult
import com.laserdroid.controllers.api.ControllerEvent
import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.controllers.api.MachineState
import com.laserdroid.controllers.grbl.GrblController
import com.laserdroid.core.streaming.StreamingMode
import com.laserdroid.core.gcode.FileGCodeSource
import com.laserdroid.core.gcode.GCodeAnalysis
import com.laserdroid.core.gcode.MachineProfile
import com.laserdroid.core.gcode.GCodeBounds
import com.laserdroid.core.jobs.JobManager
import com.laserdroid.core.jobs.LaserStatistics
import com.laserdroid.core.jobs.MachineLimits
import com.laserdroid.core.jobs.JobSnapshot
import com.laserdroid.core.jobs.JobState
import com.laserdroid.core.jobs.WorkshopCommands
import com.laserdroid.core.machine.MachineEvent
import com.laserdroid.core.machine.MachineManager
import com.laserdroid.core.machine.MachineOperationResult
import com.laserdroid.core.machine.MachineSnapshot
import com.laserdroid.core.remote.CapturedProgram
import com.laserdroid.core.remote.MachineInfoProvider
import com.laserdroid.core.remote.MachineRelay
import com.laserdroid.core.remote.RawMachineLink
import com.laserdroid.core.remote.RemoteConfig
import com.laserdroid.core.remote.RemoteManager
import com.laserdroid.core.remote.RemoteStatus
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service owning the machine backend:
 * USB transport, GRBL controller, MachineManager, JobManager,
 * logs, sounds, settings and job history.
 *
 * Survives Activity recreation and keeps running screen off.
 * Never reconnects or resumes a job automatically.
 */
class MachineService : Service() {

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "laserdroid_machine"
        private const val NOTIFICATION_CHANNEL_NAME = "LaserDroid machine connection"
        private const val NOTIFICATION_ID = 1001
        private const val JOB_CHANNEL_ID = "laserdroid_job_end"
        private const val JOB_NOTIFICATION_ID = 1002
        private const val LIBRARY_DIRECTORY = "library"
        /** Names of library files received from the web page (JOB menu, Received from remote). */
        private const val RECEIVED_NAMES_FILE = "received_names.txt"
        /** Programs captured from LaserGRBL. */
        private const val LASERGRBL_PREFIX = "lasergrbl_"
        private const val LOG_DIRECTORY = "logs"
        /** GRBL output still counted as the answer to a MACHINE tab request. */
        private const val CONSOLE_ANSWER_GRACE_MILLIS = 2_000L
        private const val STATUS_REPORT_TIMEOUT_MILLIS = 2_000L
        private val STATUS_REPORT = Regex("<[^<>\r\n]+>")
        private const val WAKE_LOCK_TAG = "LaserDroid:job"
        private const val REMOTE_WAKE_LOCK_TAG = "LaserDroid:remote-client"

        /*
         * CPU wakelocks always carry a timeout, so the OS reclaims
         * them if the service dies without releasing. While still
         * needed they are renewed well before expiry.
         */
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 30 * 60_000L
        private const val WAKE_LOCK_REFRESH_MILLIS = 10 * 60_000L
        private const val NOTIFICATION_MIN_INTERVAL_MILLIS = 1_000L
        private val PERCENT_SUFFIX = Regex(" [0-9.]+%$")

        /* The LASER button never stays on longer than this. */
        private const val POINTER_MAX_MILLIS = 30_000L

        /* LaserGRBL over Wi-Fi (ports >= 1024: no root needed). */
        const val TELNET_PORT = 2323
        const val WEBSOCKET_PORT = 8181

        /* Live camera page / MJPEG stream. */
        const val LIVE_PORT = 8080
        private const val CAMERA_IDLE_STOP_MILLIS = 5_000L
        private const val REMOTE_DIRECTORY = "remote"

        /* Automatic phone shutdown after CNC disconnection. */
        private const val SHUTDOWN_WAKE_LOCK_TAG = "LaserDroid:auto-shutdown"
        private const val SHUTDOWN_WARNING_MILLIS = 60_000L
        private const val SU_TIMEOUT_SECONDS = 20L
    }

    inner class LocalBinder : Binder() {
        fun getService(): MachineService = this@MachineService
    }

    private val binder = LocalBinder()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /*
     * ----------------------------------------------------
     * BACKEND
     * ----------------------------------------------------
     */

    private lateinit var usbConnection: UsbSerialConnection
    private var usbTransport: UsbSerialTransport? = null
    private var grblController: GrblController? = null
    private var machineManager: MachineManager? = null
    private var connectedDeviceId: Int? = null

    /* Observers of the current MachineManager. */
    private var backendObserverJobs: List<Job> = emptyList()

    private val _snapshot = MutableStateFlow(MachineSnapshot.initial())
    val snapshot: StateFlow<MachineSnapshot> = _snapshot.asStateFlow()

    val manager: MachineManager?
        get() = machineManager

    val isMachineConnected: Boolean
        get() = snapshot.value.isConnected

    /** Work position = machine position - offset. */
    val workCoordinateOffset: MachinePosition
        get() = grblController?.workCoordinateOffset?.value ?: MachinePosition.ZERO

    /* Firmware identification ([VER:...]) for the history. */
    private var firmwareVersion: String? = null

    /* [VER:...] / [OPT:...] lines, returned to LaserGRBL ($I). */
    @Volatile
    private var cachedBuildInfo: List<String> = emptyList()

    /*
     * ----------------------------------------------------
     * JOBS, LOGS, SOUNDS, SETTINGS, HISTORY
     * ----------------------------------------------------
     */

    val jobManager = JobManager()

    val jobSnapshot: StateFlow<JobSnapshot>
        get() = jobManager.snapshot

    lateinit var logBook: LogBook
        private set

    private val soundPlayer = SoundPlayer()

    lateinit var settingsRepository: SettingsRepository
        private set

    val settings: StateFlow<AppSettings>
        get() = settingsRepository.settings

    private lateinit var historyStore: JobHistoryStore

    /* Guards jobWakeLock and remoteWakeLock. */
    private val wakeLockGuard = Any()
    private var jobWakeLock: PowerManager.WakeLock? = null

    /* LASER button requests, applied in order (latest wins). */
    private val pointerRequests = Channel<Boolean>(Channel.CONFLATED)
    private var pointerWatchdog: Job? = null

    private var framingJob: Job? = null

    /* LaserGRBL over Wi-Fi. */
    private lateinit var remoteManager: RemoteManager
    private var wifiLock: WifiManager.WifiLock? = null
    private var remoteWakeLock: PowerManager.WakeLock? = null

    val remoteStatus: StateFlow<RemoteStatus>
        get() = remoteManager.status

    /* Live camera. */
    data class CameraStatus(
        val enabled: Boolean = false,
        /** G-code upload from the web page allowed. */
        val webUpload: Boolean = false,
        /** System statistics on the web page. */
        val webStats: Boolean = false,
        /** Web page on for following the job (no camera needed). */
        val webMonitor: Boolean = false,
        val port: Int? = null,
        val viewers: Int = 0,
        val running: Boolean = false,
        val permission: Boolean = false,
        val error: String? = null
    )

    private lateinit var cameraStreamer: CameraStreamer
    private lateinit var liveServer: LiveStreamServer
    private lateinit var systemStats: SystemStats
    private var cameraStopJob: Job? = null
    private var appliedCamera: CameraStreamer.Config? = null
    /** Live camera enabled and promoted (foreground type camera). */
    private var cameraApplied = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _cameraStatus = MutableStateFlow(CameraStatus())
    val cameraStatus: StateFlow<CameraStatus> = _cameraStatus.asStateFlow()

    /*
     * ----------------------------------------------------
     * USB DETACH
     * ----------------------------------------------------
     */

    private val usbDetachReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                val device = getUsbDeviceFromIntent(intent) ?: return
                val activeId = connectedDeviceId ?: return
                if (device.deviceId != activeId) return
                serviceScope.launch { handlePhysicalDisconnect(device) }
            }
        }

    /*
     * ----------------------------------------------------
     * LIFECYCLE
     * ----------------------------------------------------
     */

    override fun onCreate() {
        super.onCreate()

        usbConnection = UsbSerialConnection(applicationContext)
        logBook = LogBook(File(filesDir, LOG_DIRECTORY))
        settingsRepository = SettingsRepository(applicationContext, serviceScope)
        historyStore = JobHistoryStore(applicationContext)

        registerUsbDetachReceiver()
        createNotificationChannel()
        startForegroundWithTypes(camera = false)

        remoteManager = RemoteManager(
            info = remoteMachineInfo,
            relay = remoteRelay,
            link = remoteLink,
            captureDirectory = File(cacheDir, REMOTE_DIRECTORY),
            onProgramReceived = { program -> onRemoteProgram(program) },
            log = { message -> logBook.info(message) }
        )

        cameraStreamer = CameraStreamer(applicationContext) { message -> logBook.info(message) }
        systemStats = SystemStats(applicationContext) { message -> logBook.info(message) }
        liveServer = LiveStreamServer(
            port = LIVE_PORT,
            frames = cameraStreamer,
            statusJson = { buildStatusJson() },
            page = { LiveStreamPage.HTML },
            preview = { buildPreviewJson() },
            previewBinary = { buildPreviewBinary() },
            stats = { buildStatsJson() },
            control = { action -> webControl(action) },
            accessKey = { settings.value.cameraKey },
            scope = serviceScope,
            maxFps = { settings.value.cameraFps },
            onViewersChanged = { count -> onCameraViewers(count) },
            cameraEnabled = { settings.value.cameraEnabled },
            uploadEnabled = { settings.value.webUploadEnabled },
            upload = { name, body, length -> onWebUpload(name, body, length) }
        )

        observeSettings()
        observeJob()
        observeRemote()
        processPointerRequests()
        refreshWakeLocks()
        observeAutoShutdown()

        logBook.info("LaserDroid $appVersion service started.")
    }

    /** "0.10.0 (10)", from the installed package (versionName / versionCode). */
    val appVersion: String by lazy {
        runCatching {
            @Suppress("DEPRECATION")
            val info = packageManager.getPackageInfo(packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("?")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        try {
            unregisterReceiver(usbDetachReceiver)
        } catch (exception: IllegalArgumentException) {
            // Not registered: onCreate failed before registration.
        }
        remoteManager.close()
        liveServer.stop()
        cameraStreamer.stop()
        systemStats.close()
        releaseRemoteLocks()
        closeMachineBackend("Service stopped")
        releaseJobWakeLock()
        jobManager.close()
        soundPlayer.close()
        logBook.info("LaserDroid service stopped.")
        logBook.close()
        ignoreFailure { historyStore.close() }
        _snapshot.value = MachineSnapshot.initial()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerUsbDetachReceiver() {
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbDetachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbDetachReceiver, filter)
        }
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
     * ----------------------------------------------------
     * AUTOMATIC PHONE SHUTDOWN
     * ----------------------------------------------------
     */

    /*
     * While the CNC is not connected (laser switched off, USB
     * unplugged, never connected since start) and the delay is set,
     * a countdown runs; any connection or setting change restarts it.
     * A CPU wakelock keeps the countdown exact while the screen is off.
     */
    private fun observeAutoShutdown() {
        serviceScope.launch {
            combine(
                snapshot.map { it.isConnected }.distinctUntilChanged(),
                settings.map { it.autoShutdownMinutes }.distinctUntilChanged()
            ) { connected, minutes -> connected to minutes }
                .collectLatest { (connected, minutes) ->
                    if (connected || minutes <= 0) return@collectLatest
                    val total = minutes * 60_000L
                    val wakeLock = newCpuWakeLock(SHUTDOWN_WAKE_LOCK_TAG)
                        .apply { acquire(total + SHUTDOWN_WARNING_MILLIS) }
                    try {
                        logBook.info("CNC disconnected: phone shutdown in $minutes min.")
                        delay((total - SHUTDOWN_WARNING_MILLIS).coerceAtLeast(0L))
                        logBook.warning("Phone shutdown in 1 min (connect the CNC to cancel).")
                        soundPlayer.play(SoundPlayer.Sound.WARNING)
                        updateNotification("LaserDroid", "Phone shutdown in 1 min (CNC disconnected)")
                        delay(minOf(total, SHUTDOWN_WARNING_MILLIS))
                        if (jobSnapshot.value.state.isActive) {
                            logBook.warning("Shutdown cancelled: a job is active.")
                            return@collectLatest
                        }
                        logBook.warning("Phone shutdown (CNC disconnected for $minutes min).")
                        delay(500L)
                        if (!shutdownPhone()) {
                            logBook.error("Phone shutdown failed: root (su) refused or missing.")
                            soundPlayer.play(SoundPlayer.Sound.ERROR)
                            updateNotification("LaserDroid", "Phone shutdown failed (root needed)")
                        }
                    } finally {
                        wakeLock.releaseQuietly()
                    }
                }
        }
    }

    /* Clean shutdown through the power manager, else kernel power-off. */
    suspend fun shutdownPhone(): Boolean =
        runSu("sync; svc power shutdown") || runSu("sync; reboot -p")

    /**
     * Checks root access (asks Magisk/SuperSU for the grant now,
     * not at shutdown time when nobody answers the prompt).
     */
    suspend fun checkRootAccess(): Boolean {
        val granted = runSu("id", expectRootId = true)
        if (granted) {
            logBook.info("Root access granted: automatic shutdown available.")
        } else {
            logBook.warning("Root access refused: automatic shutdown will not work.")
        }
        return granted
    }

    private suspend fun runSu(command: String, expectRootId: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val process = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                // Short output: waiting first cannot fill the pipe.
                if (!process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroy()
                    return@runCatching false
                }
                val output = process.inputStream.bufferedReader().use { it.readText() }
                process.exitValue() == 0 && (!expectRootId || output.contains("uid=0"))
            }.getOrDefault(false)
        }

    /*
     * ----------------------------------------------------
     * SETTINGS
     * ----------------------------------------------------
     */

    private fun observeSettings() {
        serviceScope.launch {
            settings.collect { value ->
                logBook.level = value.logLevel
                soundPlayer.enabled = value.soundsEnabled
                jobManager.checkMachineLimits = value.checkMachineLimits
                jobManager.streamingMode = if (value.characterCounting) {
                    StreamingMode.CHARACTER_COUNTING
                } else {
                    StreamingMode.SEND_RESPONSE
                }
                // Read by BootReceiver, before DataStore is available.
                BootReceiver.setStartOnBoot(applicationContext, value.startOnBoot)
                remoteManager.apply(
                    RemoteConfig(
                        enabled = value.remoteEnabled,
                        mode = value.remoteMode,
                        telnetPort = TELNET_PORT,
                        webSocketEnabled = value.remoteWebSocket,
                        webSocketPort = WEBSOCKET_PORT,
                        relayEnabled = value.remoteRelay
                    )
                )
                applyCameraSettings(value)
            }
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        serviceScope.launch { settingsRepository.update(transform) }
    }

    fun playTestSound() {
        soundPlayer.play(SoundPlayer.Sound.SUCCESS)
    }

    /*
     * ----------------------------------------------------
     * CONNECTION
     * ----------------------------------------------------
     */

    suspend fun connect(device: UsbDevice): Result<Unit> {

        if (machineManager != null && snapshot.value.isConnected) {
            return Result.success(Unit)
        }

        if (machineManager != null || usbTransport != null || grblController != null) {
            closeMachineBackend("Stale backend")
            _snapshot.value = MachineSnapshot.initial()
        }

        _snapshot.value = MachineSnapshot.initial().copy(machineState = MachineState.Connecting)
        logBook.info("Connecting to ${device.vendorId}:${device.productId}...")

        return runCatching {
            val transport = UsbSerialTransport(connection = usbConnection, device = device)
            val controller = GrblController(transport)
            val manager = MachineManager(controller = controller, statusPollIntervalMillis = 200L)

            usbTransport = transport
            grblController = controller
            controller.onLostAcknowledgements = { count ->
                // Kept whatever the log level: lines assumed executed.
                logBook.error(
                    "Lost ok: $count line(s) assumed executed (GRBL idle), " +
                            "last sent line ${jobSnapshot.value.currentLine ?: "?"}"
                )
            }
            machineManager = manager
            connectedDeviceId = device.deviceId

            observeBackend(manager)
            updateNotification("LaserDroid", "Connecting to CNC...")

            manager.connect()

            jobManager.attachMachine(controller = controller, machine = manager)

            /*
             * Read $$ once: travel, max rates and $30 are used by
             * the analysis and the laser functions. GRBL may answer
             * with its startup banner first (USB reset): retry once.
             */
            var settingsResult = runCatching { manager.requestSettings() }.getOrNull()
            if (settingsResult != CommandResult.Acknowledged) {
                delay(1_500L)
                settingsResult = runCatching { manager.requestSettings() }.getOrNull()
            }
            if (settingsResult != CommandResult.Acknowledged) {
                logBook.warning("GRBL settings not read: $settingsResult")
            }
            // $I: firmware identification (history, LaserGRBL).
            bestEffort { manager.requestBuildInfo() }
        }.onSuccess {
            logBook.info("Machine connected.")
            soundPlayer.play(SoundPlayer.Sound.CONNECT)
            if (jobSnapshot.value.isRecoverable) {
                logBook.warning("Interrupted job found: Resume, Restart or Cancel in JOB.")
            }
            updateNotificationFromSnapshot(snapshot.value)
        }.onFailure { exception ->
            closeMachineBackend("Connection failed")
            _snapshot.value = MachineSnapshot.initial()
            logBook.error("Connection failed: ${exception.message ?: exception.javaClass.simpleName}")
            soundPlayer.play(SoundPlayer.Sound.ERROR)
            updateNotification("LaserDroid", "Machine connection failed")
        }
    }

    suspend fun disconnect() {
        machineManager?.let { manager -> bestEffort { manager.disconnect() } }
        closeMachineBackend("Disconnected by user")
        _snapshot.value = MachineSnapshot.initial()
        logBook.info("Machine disconnected.")
        soundPlayer.play(SoundPlayer.Sound.DISCONNECT)
        updateNotification("LaserDroid", "Machine disconnected")
    }

    private fun handlePhysicalDisconnect(device: UsbDevice) {
        _snapshot.value = MachineSnapshot.initial()

        /*
         * Destroy the whole session. Reconnection always builds a
         * new transport, controller and MachineManager.
         * Never reconnect or resume automatically.
         */
        closeMachineBackend("USB disconnected")

        logBook.error("USB disconnected (${device.vendorId}:${device.productId}).")
        soundPlayer.play(SoundPlayer.Sound.DISCONNECT)
        updateNotification("LaserDroid", "USB disconnected")
    }

    private fun closeMachineBackend(reason: String) {
        // An active job becomes DISCONNECTED, never resumed automatically.
        jobManager.detachMachine(reason)

        // A bridged PC loses its machine.
        if (remoteBridgeActive) {
            remoteManager.disconnectClient()
        }

        pointerWatchdog?.cancel()
        framingJob?.cancel()

        backendObserverJobs.forEach { it.cancel() }
        backendObserverJobs = emptyList()

        machineManager?.close()
        machineManager = null
        grblController?.close()
        grblController = null
        usbTransport = null
        connectedDeviceId = null
        firmwareVersion = null

        // Tolerates a device that already disappeared.
        ignoreFailure { usbConnection.close() }
    }

    /*
     * ----------------------------------------------------
     * BACKEND OBSERVATION: SNAPSHOT, LOGS, SOUNDS
     * ----------------------------------------------------
     */

    private val consoleRequests = AtomicInteger(0)

    @Volatile
    private var consoleAnswersUntil = 0L

    /* True while GRBL output answers a MACHINE tab button or command. */
    private val isConsoleAnswer: Boolean
        get() = consoleRequests.get() > 0 ||
                SystemClock.elapsedRealtime() < consoleAnswersUntil

    /**
     * Runs a MACHINE tab request: the GRBL output it triggers is shown
     * whatever the log level. The events are collected separately and
     * the reset banner comes late, hence the grace period.
     */
    suspend fun <T> consoleRequest(block: suspend () -> T): T {
        consoleRequests.incrementAndGet()
        try {
            return block()
        } finally {
            consoleAnswersUntil = SystemClock.elapsedRealtime() + CONSOLE_ANSWER_GRACE_MILLIS
            consoleRequests.decrementAndGet()
        }
    }

    /**
     * Sends `?` and returns the raw GRBL report (`<Idle|MPos:...>`),
     * or null without answer.
     */
    suspend fun readStatusReport(manager: MachineManager): String? {
        val transport = usbTransport ?: return null
        return withTimeoutOrNull(STATUS_REPORT_TIMEOUT_MILLIS) {
            coroutineScope {
                /* Listening before `?` is sent: the answer cannot be missed. */
                val report = async(start = CoroutineStart.UNDISPATCHED) {
                    val received = StringBuilder()
                    transport.incomingData
                        .mapNotNull { data ->
                            received.append(data.decodeToString())
                            STATUS_REPORT.find(received)?.value
                        }
                        .first()
                }
                manager.requestStatus()
                report.await()
            }
        }
    }

    private fun logGrblOutput(level: LogLevel, message: String) =
        logBook.log(level, message, alwaysShown = isConsoleAnswer)

    private fun observeBackend(manager: MachineManager) {
        backendObserverJobs.forEach { it.cancel() }

        var previousState: MachineState? = null

        val snapshotJob = serviceScope.launch {
            manager.snapshot.collect { value ->
                /*
                 * MachineManager publishes DISCONNECTED before
                 * connect() completes: never destroy the backend
                 * here. Physical removal is handled by the receiver.
                 */
                _snapshot.value = value
                updateNotificationFromSnapshot(value)

                val state = value.machineState
                if (state != previousState) {
                    if (state == MachineState.Alarm && previousState != null) {
                        logBook.error("Machine in ALARM: tap the state or UNLOCK.")
                        if (!jobManager.snapshot.value.state.isActive) {
                            soundPlayer.play(SoundPlayer.Sound.ERROR)
                        }
                    }
                    previousState = state
                }
            }
        }

        val machineEventsJob = serviceScope.launch {
            manager.events.collect { event ->
                when (event) {
                    MachineEvent.Connected -> Unit
                    MachineEvent.Disconnected -> Unit
                    is MachineEvent.JogStarted -> logBook.debug(event.description)
                    is MachineEvent.PositionUpdated -> Unit
                    is MachineEvent.JogCompleted -> logBook.debug(
                        "Move completed: X=${formatCoordinate(event.position.x)}, " +
                                "Y=${formatCoordinate(event.position.y)}"
                    )
                    MachineEvent.JogCancelled -> logBook.debug("Jog cancelled.")
                    is MachineEvent.Error -> logBook.error("Machine error: ${event.message}")
                }
            }
        }

        /* Detailed GRBL output: $0=10, [VER:...], error:..., ALARM:... */
        val controllerEventsJob = serviceScope.launch {
            manager.controllerEvents.collect { event ->
                when (event) {
                    is ControllerEvent.SettingReceived ->
                        logGrblOutput(LogLevel.INFO, "\$${event.number}=${event.value}")
                    is ControllerEvent.MessageReceived -> {
                        if (event.message.startsWith("[VER:")) {
                            firmwareVersion = event.message.removePrefix("[VER:").removeSuffix("]")
                            cachedBuildInfo = listOf(event.message)
                        } else if (event.message.startsWith("[OPT:")) {
                            cachedBuildInfo = cachedBuildInfo.filter { it.startsWith("[VER:") } +
                                    event.message
                        }
                        logGrblOutput(LogLevel.INFO, event.message)
                    }
                    is ControllerEvent.ErrorReceived ->
                        logGrblOutput(LogLevel.ERROR, "GRBL ${event.message}")
                    is ControllerEvent.AlarmReceived ->
                        logGrblOutput(LogLevel.ERROR, "GRBL ${event.message}")
                    is ControllerEvent.ResetDetected ->
                        logGrblOutput(LogLevel.WARNING, "GRBL restarted: ${event.banner}")
                    ControllerEvent.Connected,
                    ControllerEvent.Disconnected -> Unit
                }
            }
        }

        backendObserverJobs = listOf(snapshotJob, machineEventsJob, controllerEventsJob)
    }

    /*
     * ----------------------------------------------------
     * JOB OBSERVATION: WAKE LOCK, NOTIFICATION, LOG, SOUND, HISTORY
     * ----------------------------------------------------
     */

    private fun observeJob() {
        serviceScope.launch {
            var lastState: JobState? = null
            var lastPercent = -1
            var lastSnapshot: JobSnapshot? = null

            jobManager.snapshot.collect { job ->
                updateJobWakeLock(job.state.isActive)

                val previous = lastSnapshot
                if (job.state != lastState) {
                    onJobStateChanged(previous, job)
                }

                val percent = job.percent.toInt()
                if (job.state != lastState || percent != lastPercent) {
                    lastState = job.state
                    lastPercent = percent
                    updateNotificationFromSnapshot(snapshot.value)
                }
                lastSnapshot = job
            }
        }
    }

    private fun onJobStateChanged(previous: JobSnapshot?, job: JobSnapshot) {
        if (previous == null) return

        val message = job.message?.let { ": $it" }.orEmpty()
        when (job.state) {
            JobState.READY -> job.analysis?.let { analysis ->
                logBook.info(
                    "Loaded ${analysis.name}: ${analysis.executableCommands} commands, " +
                            "errors ${analysis.errorCount}, warnings ${analysis.warningCount}"
                )
                analysis.warnings.take(10).forEach { warning ->
                    logBook.log(
                        if (warning.severity.name == "ERROR") LogLevel.ERROR else LogLevel.WARNING,
                        "  L${warning.lineNumber}: ${warning.message}"
                    )
                }
                when {
                    analysis.errorCount > 0 -> soundPlayer.play(SoundPlayer.Sound.ERROR)
                    analysis.warningCount > 0 -> soundPlayer.play(SoundPlayer.Sound.WARNING)
                }
            }
            JobState.RUNNING ->
                if (previous.state == JobState.STARTING) {
                    logBook.info(
                        "Job ${job.name} started" + if (job.laserOff) " (LASER OFF)" else " (LASER ON)"
                    )
                } else {
                    logBook.info("Job running")
                }
            JobState.PAUSED -> {
                logBook.warning("Job paused (feed hold)")
                soundPlayer.play(SoundPlayer.Sound.WARNING)
            }
            JobState.COMPLETED -> {
                logBook.info("JOB COMPLETED$message")
                // Kept whatever the log level: lost "ok" diagnosis.
                grblController?.lostAcknowledgements?.takeIf { it > 0 }?.let {
                    logBook.error("Job completed; lost ok resynced since connection: $it")
                }
                soundPlayer.play(SoundPlayer.Sound.JOB_DONE)
                notifyJobFinished("Job completed", job)
            }
            JobState.ERROR -> {
                logBook.error("JOB ERROR$message")
                // Diagnostic of lost "ok": kept in the log whatever its level.
                logBook.error(
                    "  sent ${job.commandsSent}, acknowledged ${job.commandsAcknowledged}, " +
                            "USB chunks dropped ${usbTransport?.droppedChunks ?: "n/a"}, " +
                            "lost ok resynced ${grblController?.lostAcknowledgements ?: "n/a"}"
                )
                grblController?.recentTraffic()?.forEach { logBook.error("  $it") }
                soundPlayer.play(SoundPlayer.Sound.ERROR)
                notifyJobFinished("Job failed", job)
            }
            JobState.ABORTED -> {
                logBook.warning("JOB ABORTED$message")
                soundPlayer.play(SoundPlayer.Sound.WARNING)
            }
            JobState.DISCONNECTED -> logBook.error("JOB INTERRUPTED$message")
            else -> logBook.debug("Job ${job.state.name}$message")
        }

        if (previous.state.isActive && !job.state.isActive) {
            recordHistory(job)
            recordStatistics(job)
        }
    }

    private fun recordHistory(job: JobSnapshot) {
        val started = job.startedAtMillis ?: return
        val analysis = job.analysis
        val bounds = analysis?.workBounds ?: analysis?.totalBounds
        val entry = JobHistoryEntry(
            name = job.name ?: "?",
            sizeBytes = analysis?.sizeBytes ?: -1L,
            commands = job.totalCommands,
            width = bounds?.width,
            height = bounds?.height,
            estimatedMillis = analysis?.estimatedDurationMillis ?: 0L,
            machine = firmwareVersion,
            startedAt = started,
            endedAt = job.endedAtMillis ?: System.currentTimeMillis(),
            state = job.state.name,
            percent = job.percent,
            laserOff = job.laserOff,
            message = job.message
        )
        serviceScope.launch {
            runCatching { historyStore.insert(entry) }
                .onFailure { logBook.error("History not saved: ${it.message}") }
        }
    }

    /*
     * Laser time and maintenance counters (SETTINGS > STATISTICS).
     */
    private fun recordStatistics(job: JobSnapshot) {
        val started = job.startedAtMillis ?: return
        val duration = (job.endedAtMillis ?: System.currentTimeMillis()) - started
        serviceScope.launch {
            var before = LaserStatistics()
            var after = LaserStatistics()
            runCatching {
                settingsRepository.update { current ->
                    before = current.statistics
                    after = before.withJob(
                        durationMillis = duration,
                        laserOn = !job.laserOff,
                        completed = job.state == JobState.COMPLETED
                    )
                    current.copy(statistics = after)
                }
            }.onFailure {
                logBook.error("Statistics not saved: ${it.message}")
                return@launch
            }
            if (after.lensDue && !before.lensDue) {
                logBook.warning("MAINTENANCE: clean the laser lens (SETTINGS > STATISTICS).")
                soundPlayer.play(SoundPlayer.Sound.WARNING)
            }
            if (after.beltsDue && !before.beltsDue) {
                logBook.warning("MAINTENANCE: check belts and wheels (SETTINGS > STATISTICS).")
                soundPlayer.play(SoundPlayer.Sound.WARNING)
            }
        }
    }

    /** Records a maintenance operation: its counter restarts at 0 h. */
    fun recordMaintenance(lens: Boolean) {
        updateSettings { current ->
            current.copy(
                statistics = if (lens) {
                    current.statistics.withLensServiced()
                } else {
                    current.statistics.withBeltsServiced()
                }
            )
        }
        logBook.info(if (lens) "Lens cleaned." else "Belts checked.")
    }

    /*
     * Refusal message when [bounds] (work coordinates) leave the
     * machine travel at the current work origin, or null.
     */
    private fun limitViolation(manager: MachineManager, bounds: GCodeBounds): String? {
        if (!settings.value.checkMachineLimits) return null
        val controller = grblController ?: return null
        val machineSettings = manager.settings.value
        return MachineLimits.check(
            bounds = bounds,
            workOffset = controller.workCoordinateOffset.value,
            travelX = machineSettings[130]?.toDoubleOrNull(),
            travelY = machineSettings[131]?.toDoubleOrNull(),
            machinePosition = manager.snapshot.value.position
        )
    }

    suspend fun loadHistory(): List<JobHistoryEntry> =
        withContext(Dispatchers.IO) { runCatching { historyStore.recent() }.getOrDefault(emptyList()) }

    suspend fun clearHistory() {
        withContext(Dispatchers.IO) { runCatching { historyStore.clear() } }
        logBook.info("History cleared.")
    }

    private fun updateJobWakeLock(active: Boolean) {
        if (!active) {
            releaseJobWakeLock()
            return
        }
        synchronized(wakeLockGuard) {
            if (jobWakeLock == null) {
                jobWakeLock = newCpuWakeLock(WAKE_LOCK_TAG)
            }
        }
    }

    private fun releaseJobWakeLock() {
        synchronized(wakeLockGuard) {
            jobWakeLock.releaseQuietly()
            jobWakeLock = null
        }
    }

    /*
     * Non reference-counted: acquire() on a held lock only pushes
     * its timeout back, so renewing is safe.
     */
    private fun newCpuWakeLock(tag: String): PowerManager.WakeLock {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        return powerManager
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
            .apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MILLIS)
            }
    }

    private fun PowerManager.WakeLock?.releaseQuietly() {
        ignoreFailure { this?.takeIf { it.isHeld }?.release() }
    }

    /* Renews the CPU wakelocks still wanted before they time out. */
    private fun refreshWakeLocks() {
        serviceScope.launch {
            while (true) {
                delay(WAKE_LOCK_REFRESH_MILLIS)
                synchronized(wakeLockGuard) {
                    jobWakeLock?.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
                    remoteWakeLock?.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
                }
            }
        }
    }

    /*
     * ----------------------------------------------------
     * WORKSHOP: FRAMING, LASER POINTER, WORK ZERO
     * ----------------------------------------------------
     */

    /**
     * Traces the rectangle of the loaded program with the laser at
     * the configured low power. Returns a refusal reason or null.
     */
    fun startFraming(): String? {
        val activeManager = machineManager ?: return "Machine is not connected"
        val job = jobSnapshot.value
        if (job.state.isActive) return "A job is running"
        val analysis = job.analysis ?: return "No program loaded"
        val bounds = analysis.workBounds ?: analysis.totalBounds ?: return "Program has no moves"
        if (!activeManager.snapshot.value.canJog) {
            return "Machine is not Idle"
        }
        if (framingJob?.isActive == true) return "Framing already running"
        limitViolation(activeManager, bounds)?.let { return it }

        val current = settings.value
        val power = WorkshopCommands.powerValue(
            current.lowPowerPercent,
            activeManager.maxLaserPower
        )
        val commands = WorkshopCommands.framing(bounds, current.framingFeedRate, power)

        logBook.info(
            String.format(
                Locale.US,
                "Framing %.1f x %.1f mm, laser %.0f%% (S%s)",
                bounds.width,
                bounds.height,
                current.lowPowerPercent,
                WorkshopCommands.format(power)
            )
        )

        framingJob = serviceScope.launch {
            val result = activeManager.runFraming(
                commands = commands,
                pathLengthMillimeters = WorkshopCommands.framingLength(bounds),
                feedRate = current.framingFeedRate
            )
            when (result) {
                is MachineOperationResult.Completed -> logBook.info("Framing completed.")
                else -> {
                    logBook.warning("Framing interrupted: $result")
                    soundPlayer.play(SoundPlayer.Sound.WARNING)
                }
            }
        }
        return null
    }

    val isFraming: Boolean
        get() = machineManager?.framingActive?.value == true

    fun stopFraming() {
        val activeManager = machineManager ?: return
        serviceScope.launch {
            bestEffort { activeManager.stopFraming() }
            logBook.warning("Framing stopped.")
        }
    }

    /**
     * Hold-to-fire LASER button: on while pressed, at the configured
     * power, with a safety limit of 30 s.
     */
    fun laserPointer(on: Boolean) {
        pointerRequests.trySend(on)
    }

    private fun processPointerRequests() {
        serviceScope.launch {
            for (on in pointerRequests) {
                val activeManager = machineManager ?: continue
                if (on) {
                    val percent = settings.value.lowPowerPercent
                    val result = runCatching { activeManager.laserPointerOn(percent) }.getOrNull()
                    if (result == CommandResult.Acknowledged) {
                        logBook.warning(
                            String.format(Locale.US, "LASER ON %.0f%%", percent)
                        )
                        pointerWatchdog?.cancel()
                        pointerWatchdog = serviceScope.launch {
                            delay(POINTER_MAX_MILLIS)
                            logBook.warning("LASER safety timeout: off.")
                            pointerRequests.trySend(false)
                        }
                    } else {
                        logBook.warning("LASER refused: $result")
                    }
                } else {
                    pointerWatchdog?.cancel()
                    pointerWatchdog = null
                    bestEffort { activeManager.laserPointerOff() }
                    logBook.info("LASER OFF")
                }
            }
        }
    }

    /**
     * Moves the laser (off) to the center of the loaded program,
     * X/Y only. Returns a refusal reason or null.
     */
    fun moveToJobCenter(): String? {
        val activeManager = machineManager ?: return "Machine is not connected"
        val job = jobSnapshot.value
        if (job.state.isActive) return "A job is running"
        val analysis = job.analysis ?: return "No program loaded"
        val bounds = analysis.workBounds ?: analysis.totalBounds ?: return "Program has no moves"
        if (!activeManager.snapshot.value.canJog) return "Machine is not Idle"

        val (x, y) = WorkshopCommands.center(bounds)
        limitViolation(activeManager, GCodeBounds(x, y, x, y))?.let { return it }
        val feed = settings.value.framingFeedRate
        logBook.info(String.format(Locale.US, "Move to job center X%.3f Y%.3f", x, y))
        serviceScope.launch {
            val result = runCatching { activeManager.goTo(x, y, feed) }.getOrNull()
            if (result !is MachineOperationResult.Completed) {
                logBook.warning("Move to center: $result")
            }
        }
        return null
    }

    suspend fun setWorkZero(includeZ: Boolean = false): CommandResult {
        val activeManager = machineManager ?: return CommandResult.Disconnected
        val result = activeManager.setWorkZero(includeZ)
        if (result == CommandResult.Acknowledged) {
            logBook.info(
                "Work origin set: current position = " +
                        (if (includeZ) "X0 Y0 Z0" else "X0 Y0") + " (G10 L20 P1)."
            )
        } else {
            logBook.warning("Set zero refused: $result")
        }
        return result
    }

    /*
     * ----------------------------------------------------
     * LASERGRBL OVER WI-FI
     * ----------------------------------------------------
     */

    @Volatile
    private var remoteBridgeActive = false

    /* Cached real values returned to LaserGRBL (RECEPTION). */
    private val remoteMachineInfo = object : MachineInfoProvider {

        override fun banner(): String {
            // "[VER:1.1h.20190825:]" -> "1.1h"
            val version = cachedBuildInfo
                .firstOrNull { it.startsWith("[VER:") }
                ?.removePrefix("[VER:")
                ?.split('.')
                ?.take(2)
                ?.joinToString(".")
                ?.takeIf { it.isNotEmpty() }
                ?: "1.1h"
            return "Grbl $version ['\$' for help]"
        }

        override fun settingsLines(): List<String> =
            machineManager?.settings?.value
                ?.toSortedMap()
                ?.map { (number, value) -> "\$$number=$value" }
                .orEmpty()

        override fun buildInfoLines(): List<String> =
            cachedBuildInfo.ifEmpty { listOf("[VER:1.1h.LaserDroid:]", "[OPT:V,15,128]") }

        override fun parserStateLine(): String =
            "[GC:G0 G54 G17 G21 G90 G94 M5 M9 T0 F0 S0]"

        override fun parameterLines(): List<String> {
            val offset = workCoordinateOffset
            val zero = "0.000,0.000,0.000"
            return listOf(
                "[G54:${formatTriple(offset)}]",
                "[G55:$zero]", "[G56:$zero]", "[G57:$zero]", "[G58:$zero]", "[G59:$zero]",
                "[G28:$zero]", "[G30:$zero]", "[G92:$zero]", "[TLO:0.000]", "[PRB:$zero:0]"
            )
        }

        override fun statusReport(state: String): String {
            val position = snapshot.value.position
            return "<$state|MPos:${formatTriple(position)}|FS:0,0|WCO:${formatTriple(workCoordinateOffset)}>"
        }
    }

    /* Manual commands from LaserGRBL (RECEPTION, if enabled). */
    private val remoteRelay = object : MachineRelay {

        override suspend fun jog(line: String): String =
            toGrblAnswer(machineManager?.relayJog(line))

        override suspend fun cancelJog() {
            bestEffort { machineManager?.cancelJog() }
        }

        override suspend fun unlock(): String =
            toGrblAnswer(machineManager?.unlock())

        override fun liveState(): String? =
            when (machineManager?.snapshot?.value?.machineState) {
                MachineState.Jog -> "Jog"
                else -> null
            }

        private fun toGrblAnswer(result: CommandResult?): String =
            when (result) {
                CommandResult.Acknowledged -> "ok"
                is CommandResult.Rejected -> "error:${result.code ?: 9}"
                else -> "error:9"
            }
    }

    /* Raw serial access (BRIDGE). */
    private val remoteLink = object : RawMachineLink {

        override val incoming: Flow<ByteArray>
            get() = usbTransport?.incomingData ?: emptyFlow()

        override fun acquire(): String? {
            val activeManager = machineManager ?: return "machine not connected"
            if (jobSnapshot.value.state.isActive) return "a job is running on LaserDroid"
            if (!activeManager.beginRemoteControl()) return "machine busy"
            remoteBridgeActive = true
            logBook.warning("BRIDGE: LaserGRBL drives the machine. Phone controls locked.")
            return null
        }

        override suspend fun write(data: ByteArray) {
            usbTransport?.write(data) ?: throw IllegalStateException("USB not connected")
        }

        override suspend fun release(clientLost: Boolean) {
            val activeManager = machineManager
            val state = activeManager?.snapshot?.value?.machineState
            if (
                clientLost &&
                settings.value.remotePauseOnLoss &&
                (state == MachineState.Running || state == MachineState.Jog)
            ) {
                bestEffort { usbTransport?.write("!".toByteArray()) }
                logBook.warning("PC lost while moving: feed hold sent (RESET or ~ from the console).")
                soundPlayer.play(SoundPlayer.Sound.WARNING)
            }
            remoteBridgeActive = false
            activeManager?.endJob()
            logBook.info("BRIDGE released: phone controls available.")
        }
    }

    private fun observeRemote() {
        serviceScope.launch {
            var wasConnected = false
            remoteManager.status.collect { status ->
                updateRemoteLocks(status)
                if (status.clientConnected != wasConnected) {
                    wasConnected = status.clientConnected
                    soundPlayer.play(
                        if (status.clientConnected) SoundPlayer.Sound.CONNECT
                        else SoundPlayer.Sound.DISCONNECT
                    )
                }
            }
        }
    }

    /*
     * Wi-Fi kept in high performance mode while the servers run,
     * CPU kept awake while a PC is connected.
     */
    private fun updateRemoteLocks(status: RemoteStatus) {
        if (status.enabled) {
            if (wifiLock?.isHeld != true) {
                val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wifiManager
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LaserDroid:remote")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } else {
            ignoreFailure { wifiLock?.takeIf { it.isHeld }?.release() }
            wifiLock = null
        }

        synchronized(wakeLockGuard) {
            if (status.clientConnected) {
                if (remoteWakeLock == null) {
                    remoteWakeLock = newCpuWakeLock(REMOTE_WAKE_LOCK_TAG)
                }
            } else {
                remoteWakeLock.releaseQuietly()
                remoteWakeLock = null
            }
        }
    }

    private fun releaseRemoteLocks() {
        updateRemoteLocks(RemoteStatus())
    }

    /*
     * Program received from LaserGRBL: stored in the library and
     * loaded (READY). Never started automatically.
     */
    private suspend fun onRemoteProgram(program: CapturedProgram) {
        val name = LASERGRBL_PREFIX +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".nc"
        val target = File(libraryDirectory, name)
        val moved = withContext(Dispatchers.IO) {
            program.file.renameTo(target) ||
                    runCatching { program.file.copyTo(target, overwrite = true); program.file.delete() }.isSuccess
        }
        if (!moved) {
            logBook.error("Received program could not be saved.")
            return
        }
        soundPlayer.play(SoundPlayer.Sound.RECEIVED)
        logBook.info("LaserGRBL program saved: $name (${program.lines} lines)")

        if (!canAutoLoadReceived(name)) return
        loadLibraryFile(target)
    }

    /*
     * G-code file sent from the web page: stored in the library under
     * its own name (JOB menu, Received from remote) and loaded (READY)
     * when no job runs. Never started automatically.
     */
    private suspend fun onWebUpload(name: String, body: InputStream, length: Long): String? {
        val directory = libraryDirectory
        var target = File(directory, sanitizeFileName(name))
        val loaded = jobSnapshot.value.takeIf { it.state != JobState.EMPTY }?.name
        if (target.name == loaded) {
            // Never overwrite the file of the loaded job (restart / recovery).
            val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
            val base = target.name.substringBeforeLast('.')
            val extension = target.name.substringAfterLast('.', "")
            target = File(directory, "${base}_$stamp" + if (extension.isEmpty()) "" else ".$extension")
        }
        val temporary = File(directory, target.name + ".part")
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val read = body.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (read < 0) throw IOException("Upload interrupted")
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                }
                if (target.exists() && !target.delete()) throw IOException("Cannot replace ${target.name}")
                if (!temporary.renameTo(target)) throw IOException("Cannot save ${target.name}")
            }.onFailure { temporary.delete() }
        }
        saved.exceptionOrNull()?.let { exception ->
            logBook.error("Web upload failed: ${exception.message}")
            return exception.message ?: "Cannot save the file"
        }
        markReceived(target.name, received = true)
        soundPlayer.play(SoundPlayer.Sound.RECEIVED)
        logBook.info("Web upload saved: ${target.name} ($length bytes)")
        if (canAutoLoadReceived(target.name)) loadLibraryFile(target)
        return null
    }

    /*
     * A received program is loaded only when it cannot replace a job
     * still running or restartable after a lost connection.
     */
    private fun canAutoLoadReceived(name: String): Boolean {
        val state = jobSnapshot.value.state
        val reason = when {
            state.isActive -> "a job is running"
            state == JobState.DISCONNECTED || state == JobState.RECOVERY_REQUIRED ||
                    jobSnapshot.value.isRecoverable ->
                "the current job can still be restarted"
            else -> return true
        }
        logBook.warning("$name kept in the library: $reason.")
        return false
    }

    /** IPv4 addresses of this phone (Wi-Fi, hotspot). */
    fun localIpAddresses(): List<String> {
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { network -> network.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }

    fun disconnectRemoteClient() {
        remoteManager.disconnectClient()
    }

    private fun formatTriple(position: MachinePosition): String =
        String.format(Locale.US, "%.3f,%.3f,%.3f", position.x, position.y, position.z)

    /*
     * ----------------------------------------------------
     * LIVE CAMERA
     * ----------------------------------------------------
     */

    private fun cameraConfig(value: AppSettings) = CameraStreamer.Config(
        backCamera = value.cameraBack,
        width = if (value.cameraHd) 1280 else 640,
        height = if (value.cameraHd) 720 else 480,
        fps = value.cameraFps,
        exposure = value.cameraExposure
    )

    /*
     * The web page server runs while the live followup is on (SERVER),
     * with or without camera. G-code upload and statistics are options
     * of that page.
     */
    private val AppSettings.webPageNeeded: Boolean
        get() = cameraEnabled || webMonitorEnabled

    private fun applyCameraSettings(value: AppSettings) {
        if (!value.cameraEnabled && cameraApplied) {
            cameraApplied = false
            cameraStopJob?.cancel()
            cameraStopJob = null
            cameraStreamer.stop()
            appliedCamera = null
            startForegroundWithTypes(camera = false)
            logBook.info("Live camera off.")
        }

        if (!value.webPageNeeded) {
            if (liveServer.state.value !is ServerState.Stopped) {
                liveServer.stop()
                logBook.info("Web page off.")
            }
            _cameraStatus.value = CameraStatus(permission = cameraStreamer.hasPermission())
            return
        }

        if (value.cameraKey.isEmpty()) {
            // Persisted, the collector is called again with the key.
            updateSettings { it.copy(cameraKey = newAccessKey()) }
            return
        }

        if (value.cameraEnabled && !cameraApplied) {
            cameraApplied = true
            refreshCameraForeground()
        }

        if (liveServer.state.value is ServerState.Stopped) {
            liveServer.start()
            val state = liveServer.state.value
            if (state is ServerState.Failed) {
                logBook.error("Web page server: ${state.message}")
            } else {
                logBook.info("Web page on port $LIVE_PORT.")
            }
        }

        // Settings changed while streaming: restart the camera.
        val config = cameraConfig(value)
        if (cameraStreamer.isRunning && appliedCamera != config) {
            cameraStreamer.stop()
            cameraStreamer.start(config)
            appliedCamera = config
        }
        updateCameraStatus()
    }

    /*
     * The camera runs only while somebody watches (battery, heat).
     */
    private fun onCameraViewers(count: Int) {
        if (count > 0) {
            cameraStopJob?.cancel()
            cameraStopJob = null
            if (!cameraStreamer.isRunning) {
                val config = cameraConfig(settings.value)
                cameraStreamer.start(config)
                appliedCamera = config
                logBook.info("Live camera viewer connected.")
            }
        } else {
            cameraStopJob?.cancel()
            cameraStopJob = serviceScope.launch {
                delay(CAMERA_IDLE_STOP_MILLIS)
                cameraStreamer.stop()
                appliedCamera = null
                updateCameraStatus()
            }
        }
        updateCameraStatus()
    }

    private fun updateCameraStatus() {
        val state = liveServer.state.value
        _cameraStatus.value = CameraStatus(
            enabled = settings.value.cameraEnabled,
            webUpload = settings.value.webUploadEnabled,
            webStats = settings.value.webStatsEnabled,
            webMonitor = settings.value.webMonitorEnabled,
            port = (state as? ServerState.Listening)?.port,
            viewers = liveServer.viewerCount,
            running = cameraStreamer.isRunning,
            permission = cameraStreamer.hasPermission(),
            error = (state as? ServerState.Failed)?.message
        )
    }

    /**
     * Android 11+: camera access in background needs a "camera"
     * foreground service started while the app is visible. Called
     * by the Activity (onResume, permission granted).
     */
    fun refreshCameraForeground() {
        val camera = settings.value.cameraEnabled && cameraStreamer.hasPermission()
        startForegroundWithTypes(camera)
        updateCameraStatus()
    }

    private fun startForegroundWithTypes(camera: Boolean) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        val start = {
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    createNotification("LaserDroid", "Machine service ready"),
                    types
                )
            }.onFailure { exception ->
                if (camera) {
                    logBook.warning("Camera service type refused (open LaserDroid): ${exception.message}")
                    val _ = runCatching {
                        ServiceCompat.startForeground(
                            this,
                            NOTIFICATION_ID,
                            createNotification("LaserDroid", "Machine service ready"),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        )
                    }
                }
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) start() else mainHandler.post { start() }
    }

    fun regenerateCameraKey() {
        updateSettings { it.copy(cameraKey = newAccessKey()) }
        logBook.info("New live camera access key.")
    }

    private fun newAccessKey(): String {
        val random = java.security.SecureRandom()
        return (1..6).map { random.nextInt(10) }.joinToString("")
    }

    /** JSON for the web page: machine, position, job. */
    private fun buildStatusJson(): String {
        val machine = snapshot.value
        val offset = workCoordinateOffset
        val job = jobSnapshot.value
        val now = System.currentTimeMillis()
        val state = when (machine.machineState) {
            MachineState.Disconnected -> "OFFLINE"
            MachineState.Connecting -> "CONNECTING"
            MachineState.Idle -> "IDLE"
            MachineState.Running -> "RUN"
            MachineState.Jog -> "JOG"
            MachineState.Hold -> "HOLD"
            MachineState.Alarm -> "ALARM"
            is MachineState.Error -> "ERROR"
        }
        val number = { value: Double -> String.format(Locale.US, "%.3f", value) }
        val hasJob = job.state != JobState.EMPTY && job.name != null
        return buildString {
            append("{\"machine\":").append(LiveStreamServer.jsonString(state))
            append(",\"x\":").append(number(machine.position.x - offset.x))
            append(",\"y\":").append(number(machine.position.y - offset.y))
            append(",\"z\":").append(number(machine.position.z - offset.z))
            append(",\"zAxis\":").append(settings.value.zAxisEnabled)
            append(",\"jobName\":").append(LiveStreamServer.jsonString(if (hasJob) job.name else null))
            append(",\"jobState\":").append(LiveStreamServer.jsonString(job.state.name))
            append(",\"percent\":").append(String.format(Locale.US, "%.1f", job.percent))
            append(",\"elapsedMs\":").append(if (job.startedAtMillis != null) job.elapsedMillis(now).toString() else "null")
            append(",\"remainingMs\":").append(job.remainingMillis(now)?.toString() ?: "null")
            append(",\"laserOff\":").append(job.laserOff)
            append(",\"rotation\":").append(settings.value.cameraRotation)
            append(",\"camera\":").append(settings.value.cameraEnabled)
            append(",\"upload\":").append(settings.value.webUploadEnabled)
            append(",\"stats\":").append(settings.value.webStatsEnabled)
            // Machine usage and maintenance counters (same as the phone).
            val usage = settings.value.statistics
            append(",\"cnc\":{\"laserMs\":").append(usage.laserMillis)
            append(",\"jobMs\":").append(usage.jobMillis)
            append(",\"jobs\":").append(usage.jobsCompleted)
            append(",\"lensMs\":").append(usage.laserSinceLensMillis)
            append(",\"lensIntervalMs\":").append(LaserStatistics.LENS_INTERVAL_MILLIS)
            append(",\"beltsMs\":").append(usage.laserSinceBeltsMillis)
            append(",\"beltsIntervalMs\":").append(LaserStatistics.BELTS_INTERVAL_MILLIS)
            append("}")
            append(",\"line\":").append(job.currentLine?.toString() ?: "null")
            append(",\"previewId\":").append(
                LiveStreamServer.jsonString(job.analysis?.let { previewIdOf(it) })
            )
            append(",\"framing\":").append(isFraming)
            append(",\"canPause\":").append(job.state.canPause)
            append(",\"canStop\":").append(job.state.isActive || isFraming)
            append("}")
        }
    }

    private fun previewIdOf(analysis: GCodeAnalysis): String =
        Integer.toHexString(System.identityHashCode(analysis))

    /** Reduced preview of the loaded job, cached per analysis. */
    @Volatile
    private var webPreviewCache: Pair<GCodeAnalysis, String>? = null

    private fun buildPreviewJson(): String? {
        val analysis = jobSnapshot.value.analysis ?: return null
        webPreviewCache?.let { (cached, json) -> if (cached === analysis) return json }
        val path = analysis.preview
        val reduced = PreviewJson.reduce(path.segmentCount, path.coordinates, path.types, path.lineNumbers)
        val bounds = analysis.totalBounds
        val json = PreviewJson.encode(
            previewIdOf(analysis), reduced,
            bounds?.minX, bounds?.minY, bounds?.maxX, bounds?.maxY
        )
        webPreviewCache = analysis to json
        return json
    }

    @Volatile
    private var webPreviewBinaryCache: Pair<GCodeAnalysis, ByteArray>? = null

    /* Full-detail preview for the web page (same segments as the phone). */
    private fun buildPreviewBinary(): ByteArray? {
        val analysis = jobSnapshot.value.analysis ?: return null
        webPreviewBinaryCache?.let { (cached, bytes) -> if (cached === analysis) return bytes }
        val path = analysis.preview
        val reduced = PreviewJson.reduce(
            path.segmentCount, path.coordinates, path.types, path.lineNumbers,
            PreviewJson.BINARY_MAX_SEGMENTS
        )
        val bounds = analysis.totalBounds
        val bytes = PreviewJson.encodeBinary(reduced, bounds?.minX, bounds?.minY, bounds?.maxX, bounds?.maxY)
        webPreviewBinaryCache = analysis to bytes
        return bytes
    }

    /* System statistics for the web page (SETTINGS option), null when off. */
    private fun buildStatsJson(): String? {
        if (!settings.value.webStatsEnabled) return null
        val value = settings.value
        return systemStats.json(
            SystemStats.Camera(
                enabled = value.cameraEnabled,
                running = cameraStreamer.isRunning,
                size = cameraStreamer.activeSize,
                mode = cameraStreamer.activeMode,
                viewers = liveServer.viewerCount
            ),
            cameraStreamer.frameNumber()
        )
    }

    /** Web page commands: pause and stop only, resuming stays on the phone. */
    private suspend fun webControl(action: String): String? {
        logBook.warning("Live page: $action requested.")
        return when (action) {
            "pause" -> if (jobManager.pause()) null else "Nothing to pause"
            "stop" -> when {
                isFraming -> {
                    stopFraming()
                    null
                }
                jobManager.stop() -> null
                else -> "Nothing to stop"
            }
            else -> "Unknown action"
        }
    }

    /*
     * ----------------------------------------------------
     * G-CODE LIBRARY
     * ----------------------------------------------------
     */

    private val libraryDirectory: File
        get() = File(filesDir, LIBRARY_DIRECTORY).apply { mkdirs() }

    /** Library files, most recent first. */
    fun libraryFiles(): List<File> {
        return libraryDirectory
            .listFiles { file -> file.isFile && !file.name.endsWith(".part") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    /** Library files received from a PC (LaserGRBL, web page), most recent first. */
    fun receivedFiles(): List<File> {
        val names = synchronized(receivedLock) { readReceivedNames() }
        return libraryFiles().filter { it.name.startsWith(LASERGRBL_PREFIX) || it.name in names }
    }

    private val receivedLock = Any()

    private val receivedNamesFile: File
        get() = File(filesDir, RECEIVED_NAMES_FILE)

    private fun readReceivedNames(): Set<String> =
        runCatching { receivedNamesFile.readLines().filter { it.isNotBlank() }.toSet() }
            .getOrDefault(emptySet())

    /* Keeps the list of received names, without files gone from the library. */
    private fun markReceived(name: String, received: Boolean) {
        synchronized(receivedLock) {
            val existing = libraryDirectory.list()?.toSet().orEmpty()
            val names = readReceivedNames().filter { it in existing }.toMutableSet()
            if (received) names += name else names -= name
            runCatching { receivedNamesFile.writeText(names.joinToString("\n")) }
        }
    }

    fun deleteLibraryFiles(files: List<File>): Int {
        val directory = libraryDirectory.canonicalFile
        var deleted = 0
        files.forEach { file ->
            // Never delete outside the library.
            if (file.canonicalFile.parentFile == directory && file.delete()) {
                deleted++
            }
        }
        logBook.info("$deleted file(s) deleted from the library.")
        return deleted
    }

    /**
     * Copies a document chosen with the Storage Access Framework
     * into the private library, then analyzes it.
     */
    suspend fun importAndLoad(uri: Uri): Result<GCodeAnalysis> {
        val file = runCatching {
            withContext(Dispatchers.IO) { copyToLibrary(uri) }
        }.getOrElse { exception ->
            logBook.error("Import failed: ${exception.message}")
            return Result.failure(exception)
        }
        return loadLibraryFile(file)
    }

    suspend fun loadLibraryFile(file: File): Result<GCodeAnalysis> {
        logBook.info("Loading ${file.name}...")
        val profile = machineManager
            ?.settings
            ?.value
            ?.takeIf { it.isNotEmpty() }
            ?.let { MachineProfile.fromGrblSettings(it) }
        // Touch: most recent first in the library.
        file.setLastModified(System.currentTimeMillis())
        val result = jobManager.load(newSource = FileGCodeSource(file), profile = profile)
        result.onFailure { logBook.error("Load failed: ${it.message}") }
        return result
    }

    private fun copyToLibrary(uri: Uri): File {
        val directory = libraryDirectory
        val target = File(directory, sanitizeFileName(queryDisplayName(uri) ?: "program.nc"))
        val temporary = File(directory, target.name + ".part")

        contentResolver.openInputStream(uri)?.use { input ->
            temporary.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Cannot open the selected file")

        if (target.exists() && !target.delete()) {
            throw IllegalStateException("Cannot replace ${target.name}")
        }
        if (!temporary.renameTo(target)) {
            throw IllegalStateException("Cannot save ${target.name}")
        }
        // Imported on the phone: no longer listed as received.
        markReceived(target.name, received = false)
        return target
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    /* Only a safe file name: no path separators, no hidden files. */
    private fun sanitizeFileName(name: String): String {
        val cleaned = name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim()
            .trimStart('.')
        return cleaned.ifEmpty { "program.nc" }
    }

    /*
     * ----------------------------------------------------
     * NOTIFICATION
     * ----------------------------------------------------
     */

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "LaserDroid CNC connection state"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        // Job end: heads-up notification, LaserDroid plays its own sound.
        val jobChannel = NotificationChannel(
            JOB_CHANNEL_ID,
            "LaserDroid job finished",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Job completed or failed"
            setSound(null, null)
            enableVibration(true)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(jobChannel)
    }

    private fun notifyJobFinished(title: String, job: JobSnapshot) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val duration = job.elapsedMillis(System.currentTimeMillis()) / 1_000L
        val text = String.format(
            Locale.US,
            "%s - %d:%02d:%02d",
            job.name ?: "job",
            duration / 3_600L,
            duration / 60L % 60L,
            duration % 60L
        ) + (job.message?.takeIf { job.state != JobState.COMPLETED }?.let { "\n$it" } ?: "")
        val notification = NotificationCompat.Builder(this, JOB_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        // Notifications refused by the user: nothing else to do.
        ignoreFailure {
            getSystemService(NotificationManager::class.java)
                .notify(JOB_NOTIFICATION_ID, notification)
        }
    }

    private fun createNotification(title: String, content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotificationFromSnapshot(machine: MachineSnapshot) {
        val stateText = when (val state = machine.machineState) {
            MachineState.Disconnected -> "DISCONNECTED"
            MachineState.Connecting -> "CONNECTING"
            MachineState.Idle -> "IDLE"
            MachineState.Running -> "RUNNING"
            MachineState.Jog -> "JOG"
            MachineState.Hold -> "HOLD"
            MachineState.Alarm -> "ALARM"
            is MachineState.Error -> "ERROR ${state.message}"
        }
        val content = "$stateText | X=${formatCoordinate(machine.position.x)} " +
                "Y=${formatCoordinate(machine.position.y)}"

        val job = jobManager.snapshot.value
        val title = if (job.state.isActive) {
            String.format(Locale.US, "LaserDroid job %s %.1f%%", job.state.name, job.percent)
        } else {
            "LaserDroid machine"
        }
        updateNotification(title, content)
    }

    /*
     * Status reports arrive at 5 Hz: the notification is only rebuilt
     * when its text changes, position updates at most once per second
     * (Android drops too frequent updates and it costs CPU on old
     * phones). A machine or job state change is always shown at once.
     */
    private var lastNotificationTitle: String? = null
    private var lastNotificationContent: String? = null
    private var lastNotificationMillis = 0L

    @Synchronized
    private fun updateNotification(title: String, content: String) {
        val now = SystemClock.elapsedRealtime()
        val sameState = title.withoutPercent() == lastNotificationTitle?.withoutPercent() &&
                content.substringBefore(" |") == lastNotificationContent?.substringBefore(" |")
        if (sameState) {
            if (title == lastNotificationTitle && content == lastNotificationContent) return
            if (now - lastNotificationMillis < NOTIFICATION_MIN_INTERVAL_MILLIS) return
        }
        lastNotificationTitle = title
        lastNotificationContent = content
        lastNotificationMillis = now
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, createNotification(title, content))
    }

    /* "LaserDroid job RUNNING 12.3%" -> "LaserDroid job RUNNING". */
    private fun String.withoutPercent(): String = replace(PERCENT_SUFFIX, "")

    private fun formatCoordinate(value: Double): String =
        String.format(Locale.US, "%.3f", value)

    /*
     * Best-effort cleanup (receivers, locks, files): a failure only
     * means the resource is already gone.
     */
    private inline fun ignoreFailure(block: () -> Unit) {
        try {
            block()
        } catch (exception: Exception) {
            // Already released or closed.
        }
    }

    /*
     * Best-effort machine command (stop, laser off, jog cancel...):
     * link errors are ignored, coroutine cancellation is not.
     */
    private suspend inline fun bestEffort(block: () -> Unit) {
        try {
            block()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            // Link lost: reported by the connection state.
        }
    }
}
