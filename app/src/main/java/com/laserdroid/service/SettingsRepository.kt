package com.laserdroid.service

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.laserdroid.core.jobs.LaserStatistics
import com.laserdroid.core.remote.RemoteMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Application settings (DataStore, specification 2).
 */
data class AppSettings(
    /**
     * Low laser power, % of $30: job frame (FRAME) and
     * hold-to-fire LASER button share the same value.
     */
    val lowPowerPercent: Double = 2.0,
    /** FRAME and CENTER speed, mm/min. */
    val framingFeedRate: Double = 3_000.0,
    /** Optional Z axis: Z+ / Z- buttons, Z in SET ZERO and status. */
    val zAxisEnabled: Boolean = false,
    /**
     * Character-counting streaming (fills the 128-byte GRBL buffer)
     * instead of send/response. Smoother raster engraving.
     */
    val characterCounting: Boolean = false,
    /** Refuse START / FRAME / CENTER outside the machine travel ($130/$131). */
    val checkMachineLimits: Boolean = true,
    /** Cumulated laser time and maintenance counters. */
    val statistics: LaserStatistics = LaserStatistics(),
    /** Start the service and the screen when the phone boots. */
    val startOnBoot: Boolean = false,
    /** Try to connect to the CNC once when LaserDroid is launched. */
    val autoConnect: Boolean = false,
    val soundsEnabled: Boolean = true,
    val logLevel: LogLevel = LogLevel.INFO,
    /** LaserGRBL over Wi-Fi (Telnet 2323). */
    val remoteEnabled: Boolean = false,
    val remoteMode: RemoteMode = RemoteMode.RECEPTION,
    /** Also accept LaserGRBL "LaserWebESP8266" (WebSocket 8181). */
    val remoteWebSocket: Boolean = true,
    /** Relay $J= / jog cancel / $X from LaserGRBL (RECEPTION). */
    val remoteRelay: Boolean = true,
    /** BRIDGE: feed hold if the PC disappears while moving. */
    val remotePauseOnLoss: Boolean = true,
    /** Live camera stream on http://phone:8080/?key=... */
    val cameraEnabled: Boolean = false,
    val cameraBack: Boolean = true,
    /** false: 640x480, true: 1280x720. */
    val cameraHd: Boolean = false,
    val cameraFps: Int = 10,
    /** Display rotation in the browser: 0, 90, 180, 270. */
    val cameraRotation: Int = 0,
    /** Exposure compensation in EV (-2..+2), laser glare. */
    val cameraExposure: Int = 0,
    /** Send G-code files from the web page (same server as the camera). */
    val webUploadEnabled: Boolean = false,
    /** System statistics (RAM, CPU, temperatures, camera) on the web page. */
    val webStatsEnabled: Boolean = false,
    /** Web page on without camera: job progress, preview, state, counters. */
    val webMonitorEnabled: Boolean = false,
    /** Live followup without camera (camera choice NONE). */
    val cameraNone: Boolean = false,
    /** Access key required by the web page (generated). */
    val cameraKey: String = "",
    /**
     * Shut the phone down after this many minutes without CNC
     * connection (0 = never). Needs root (su).
     */
    val autoShutdownMinutes: Int = 0
)

private val Context.laserDroidSettings: DataStore<Preferences> by
preferencesDataStore(
    name = "laserdroid_settings",
    // A damaged file (e.g. power cut while writing) resets the settings
    // instead of crashing the app at every start.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/**
 * Persists [AppSettings] in DataStore and exposes them as a StateFlow
 * (defaults until the first read completes).
 */
class SettingsRepository(
    context: Context,
    scope: CoroutineScope
) {

    private object Keys {
        val FRAMING_POWER = doublePreferencesKey("framing_power_percent")
        val FRAMING_FEED = doublePreferencesKey("framing_feed_rate")
        val Z_AXIS = booleanPreferencesKey("z_axis_enabled")
        val CHARACTER_COUNTING = booleanPreferencesKey("character_counting")
        val CHECK_LIMITS = booleanPreferencesKey("check_machine_limits")
        val STAT_LASER = longPreferencesKey("stat_laser_millis")
        val STAT_JOB = longPreferencesKey("stat_job_millis")
        val STAT_JOBS = intPreferencesKey("stat_jobs_completed")
        val STAT_LENS = longPreferencesKey("stat_lens_serviced_at")
        val STAT_BELTS = longPreferencesKey("stat_belts_serviced_at")
        val START_ON_BOOT = booleanPreferencesKey("start_on_boot")
        val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val SOUNDS = booleanPreferencesKey("sounds_enabled")
        val LOG_LEVEL = stringPreferencesKey("log_level")
        val REMOTE_ENABLED = booleanPreferencesKey("remote_enabled")
        val REMOTE_MODE = stringPreferencesKey("remote_mode")
        val REMOTE_WEBSOCKET = booleanPreferencesKey("remote_websocket")
        val REMOTE_RELAY = booleanPreferencesKey("remote_relay")
        val REMOTE_PAUSE = booleanPreferencesKey("remote_pause_on_loss")
        val CAMERA_ENABLED = booleanPreferencesKey("camera_enabled")
        val CAMERA_BACK = booleanPreferencesKey("camera_back")
        val CAMERA_HD = booleanPreferencesKey("camera_hd")
        val CAMERA_FPS = intPreferencesKey("camera_fps")
        val CAMERA_ROTATION = intPreferencesKey("camera_rotation")
        val CAMERA_EXPOSURE = intPreferencesKey("camera_exposure")
        val CAMERA_KEY = stringPreferencesKey("camera_key")
        val WEB_UPLOAD = booleanPreferencesKey("web_upload_enabled")
        val WEB_STATS = booleanPreferencesKey("web_stats_enabled")
        val WEB_MONITOR = booleanPreferencesKey("web_monitor_enabled")
        val CAMERA_NONE = booleanPreferencesKey("camera_none")
        val AUTO_SHUTDOWN = intPreferencesKey("auto_shutdown_minutes")
    }

    private val dataStore = context.applicationContext.laserDroidSettings

    val settings: StateFlow<AppSettings> =
        dataStore.data
            .map { preferences -> fromPreferences(preferences) }
            .catch { emit(AppSettings()) }
            .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    /** Stored settings; unlike [settings], never the defaults before the first read. */
    suspend fun load(): AppSettings =
        dataStore.data
            .map { preferences -> fromPreferences(preferences) }
            .catch { emit(AppSettings()) }
            .first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        dataStore.edit { preferences ->
            val updated = transform(fromPreferences(preferences))
            preferences[Keys.FRAMING_POWER] = updated.lowPowerPercent
            preferences[Keys.FRAMING_FEED] = updated.framingFeedRate
            preferences[Keys.Z_AXIS] = updated.zAxisEnabled
            preferences[Keys.CHARACTER_COUNTING] = updated.characterCounting
            preferences[Keys.CHECK_LIMITS] = updated.checkMachineLimits
            preferences[Keys.STAT_LASER] = updated.statistics.laserMillis
            preferences[Keys.STAT_JOB] = updated.statistics.jobMillis
            preferences[Keys.STAT_JOBS] = updated.statistics.jobsCompleted
            preferences[Keys.STAT_LENS] = updated.statistics.lensServicedAtMillis
            preferences[Keys.STAT_BELTS] = updated.statistics.beltsServicedAtMillis
            preferences[Keys.START_ON_BOOT] = updated.startOnBoot
            preferences[Keys.AUTO_CONNECT] = updated.autoConnect
            preferences[Keys.SOUNDS] = updated.soundsEnabled
            preferences[Keys.LOG_LEVEL] = updated.logLevel.name
            preferences[Keys.REMOTE_ENABLED] = updated.remoteEnabled
            preferences[Keys.REMOTE_MODE] = updated.remoteMode.name
            preferences[Keys.REMOTE_WEBSOCKET] = updated.remoteWebSocket
            preferences[Keys.REMOTE_RELAY] = updated.remoteRelay
            preferences[Keys.REMOTE_PAUSE] = updated.remotePauseOnLoss
            preferences[Keys.CAMERA_ENABLED] = updated.cameraEnabled
            preferences[Keys.CAMERA_BACK] = updated.cameraBack
            preferences[Keys.CAMERA_HD] = updated.cameraHd
            preferences[Keys.CAMERA_FPS] = updated.cameraFps
            preferences[Keys.CAMERA_ROTATION] = updated.cameraRotation
            preferences[Keys.CAMERA_EXPOSURE] = updated.cameraExposure
            preferences[Keys.CAMERA_KEY] = updated.cameraKey
            preferences[Keys.WEB_UPLOAD] = updated.webUploadEnabled
            preferences[Keys.WEB_STATS] = updated.webStatsEnabled
            preferences[Keys.WEB_MONITOR] = updated.webMonitorEnabled
            preferences[Keys.CAMERA_NONE] = updated.cameraNone
            preferences[Keys.AUTO_SHUTDOWN] = updated.autoShutdownMinutes
        }
    }

    private fun fromPreferences(preferences: Preferences): AppSettings {
        val defaults = AppSettings()
        return AppSettings(
            lowPowerPercent = (preferences[Keys.FRAMING_POWER] ?: defaults.lowPowerPercent)
                .takeIf { it > 0.0 } ?: defaults.lowPowerPercent,
            framingFeedRate = preferences[Keys.FRAMING_FEED] ?: defaults.framingFeedRate,
            zAxisEnabled = preferences[Keys.Z_AXIS] ?: defaults.zAxisEnabled,
            characterCounting = preferences[Keys.CHARACTER_COUNTING]
                ?: defaults.characterCounting,
            checkMachineLimits = preferences[Keys.CHECK_LIMITS] ?: defaults.checkMachineLimits,
            statistics = LaserStatistics(
                laserMillis = preferences[Keys.STAT_LASER] ?: 0L,
                jobMillis = preferences[Keys.STAT_JOB] ?: 0L,
                jobsCompleted = preferences[Keys.STAT_JOBS] ?: 0,
                lensServicedAtMillis = preferences[Keys.STAT_LENS] ?: 0L,
                beltsServicedAtMillis = preferences[Keys.STAT_BELTS] ?: 0L
            ),
            startOnBoot = preferences[Keys.START_ON_BOOT] ?: defaults.startOnBoot,
            autoConnect = preferences[Keys.AUTO_CONNECT] ?: defaults.autoConnect,
            soundsEnabled = preferences[Keys.SOUNDS] ?: defaults.soundsEnabled,
            logLevel = preferences[Keys.LOG_LEVEL]
                ?.let { name -> LogLevel.entries.firstOrNull { it.name == name } }
                ?: defaults.logLevel,
            remoteEnabled = preferences[Keys.REMOTE_ENABLED] ?: defaults.remoteEnabled,
            remoteMode = preferences[Keys.REMOTE_MODE]
                ?.let { name -> RemoteMode.entries.firstOrNull { it.name == name } }
                ?: defaults.remoteMode,
            remoteWebSocket = preferences[Keys.REMOTE_WEBSOCKET] ?: defaults.remoteWebSocket,
            remoteRelay = preferences[Keys.REMOTE_RELAY] ?: defaults.remoteRelay,
            remotePauseOnLoss = preferences[Keys.REMOTE_PAUSE] ?: defaults.remotePauseOnLoss,
            cameraEnabled = preferences[Keys.CAMERA_ENABLED] ?: defaults.cameraEnabled,
            cameraBack = preferences[Keys.CAMERA_BACK] ?: defaults.cameraBack,
            cameraHd = preferences[Keys.CAMERA_HD] ?: defaults.cameraHd,
            cameraFps = preferences[Keys.CAMERA_FPS] ?: defaults.cameraFps,
            cameraRotation = preferences[Keys.CAMERA_ROTATION] ?: defaults.cameraRotation,
            cameraExposure = preferences[Keys.CAMERA_EXPOSURE] ?: defaults.cameraExposure,
            cameraKey = preferences[Keys.CAMERA_KEY] ?: defaults.cameraKey,
            webUploadEnabled = preferences[Keys.WEB_UPLOAD] ?: defaults.webUploadEnabled,
            webStatsEnabled = preferences[Keys.WEB_STATS] ?: defaults.webStatsEnabled,
            webMonitorEnabled = preferences[Keys.WEB_MONITOR] ?: defaults.webMonitorEnabled,
            cameraNone = preferences[Keys.CAMERA_NONE] ?: defaults.cameraNone,
            autoShutdownMinutes = (preferences[Keys.AUTO_SHUTDOWN] ?: defaults.autoShutdownMinutes)
                .coerceAtLeast(0)
        )
    }
}
