package com.laserdroid.ui.job

import android.app.AlertDialog
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.laserdroid.R
import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.controllers.api.MachineState
import com.laserdroid.controllers.api.OverrideCommand
import com.laserdroid.controllers.api.OverrideValues
import com.laserdroid.core.gcode.GCodeAnalysis
import com.laserdroid.core.jobs.JobSnapshot
import com.laserdroid.core.jobs.JobState
import com.laserdroid.ui.common.IconOnlyMode
import java.util.Locale

/**
 * Job panel: open, preview, start, pause, resume, stop.
 *
 * Pure view: every action is forwarded through callbacks, the
 * job logic lives in JobManager (core-jobs).
 */
class JobPanelView @JvmOverloads constructor(
    context: Context,
    attributes: AttributeSet? = null,
    defaultStyleAttribute: Int = 0
) : FrameLayout(context, attributes, defaultStyleAttribute) {

    /** Job menu (open, recent files), shown by the caller anchored on [anchor]. */
    var onMenuRequested: ((anchor: View) -> Unit)? = null
    var onCenterRequested: (() -> Unit)? = null
    var onStartRequested: ((laserOff: Boolean) -> Unit)? = null
    var onPauseRequested: (() -> Unit)? = null
    var onResumeRequested: (() -> Unit)? = null
    var onStopRequested: (() -> Unit)? = null
    var onFrameRequested: (() -> Unit)? = null

    /** Realtime speed / laser power override (also during a job). */
    var onOverrideRequested: ((OverrideCommand) -> Unit)? = null

    private val preview: GCodePreviewView
    private val infoText: TextView
    private val statusText: TextView
    private val progressBar: ProgressBar
    /* Dry run: the job runs with the laser off. */
    private val laserOffCheck: CompoundButton
    private val menuButton: View
    private val centerButton: View
    private val startButton: TextView
    private val frameButton: View
    private val airSwitch: CompoundButton
    /* Air switch label and icon outside icons-only mode. */
    private var airText: CharSequence = ""
    private var airIcons: Array<android.graphics.drawable.Drawable?> = arrayOfNulls(4)
    /*
     * PAUSE and RESUME share one toggle button. Without it (landscape),
     * START itself becomes START / PAUSE / RESUME.
     */
    private val pauseButton: TextView?
    private var pauseShowsResume = false
    private var startAction = StartAction.START
    private val stopButton: View
    private val feedResetButton: TextView?
    private val powerResetButton: TextView?
    private val overrideButtons: List<View>

    private var displayedAnalysis: GCodeAnalysis? = null
    private var jobSnapshot: JobSnapshot = JobSnapshot.EMPTY
    private var machineState: MachineState = MachineState.Disconnected
    private var machineTravelX: Double? = null
    private var machineTravelY: Double? = null
    private var framingActive = false

    init {
        LayoutInflater.from(context).inflate(R.layout.view_job_panel, this, true)

        preview = findViewById(R.id.jobPreview)
        infoText = findViewById(R.id.textJobInfo)
        statusText = findViewById(R.id.textJobStatus)
        progressBar = findViewById(R.id.progressJob)
        laserOffCheck = findViewById(R.id.checkJobLaserOff)
        menuButton = findViewById(R.id.buttonJobMenu)
        centerButton = findViewById(R.id.buttonJobCenter)
        startButton = findViewById(R.id.buttonJobStart)
        frameButton = findViewById(R.id.buttonJobFrame)
        airSwitch = findViewById(R.id.switchJobAir)
        pauseButton = findViewById(R.id.buttonJobPause)
        stopButton = findViewById(R.id.buttonJobStop)
        feedResetButton = findViewById(R.id.buttonFeedReset)
        powerResetButton = findViewById(R.id.buttonPowerReset)

        /* id, tap command, long press command (back to 100 %). */
        val overrideActions = listOf(
            Triple(R.id.buttonFeedMinus, OverrideCommand.FEED_MINUS_10, OverrideCommand.FEED_RESET),
            Triple(R.id.buttonFeedReset, OverrideCommand.FEED_RESET, OverrideCommand.FEED_RESET),
            Triple(R.id.buttonFeedPlus, OverrideCommand.FEED_PLUS_10, OverrideCommand.FEED_RESET),
            Triple(R.id.buttonPowerMinus, OverrideCommand.SPINDLE_MINUS_10, OverrideCommand.SPINDLE_RESET),
            Triple(R.id.buttonPowerReset, OverrideCommand.SPINDLE_RESET, OverrideCommand.SPINDLE_RESET),
            Triple(R.id.buttonPowerPlus, OverrideCommand.SPINDLE_PLUS_10, OverrideCommand.SPINDLE_RESET)
        )
        /* Optional views: landscape has no 100 % buttons (long press -10 / +10). */
        overrideButtons = overrideActions.mapNotNull { (id, command, reset) ->
            findViewById<View?>(id)?.also { button ->
                button.setOnClickListener { onOverrideRequested?.invoke(command) }
                button.setOnLongClickListener {
                    onOverrideRequested?.invoke(reset)
                    true
                }
            }
        }

        /* Landscape shows one info line over the preview: tap to expand. */
        if (infoText.maxLines == 1) {
            infoText.setOnClickListener {
                infoText.maxLines = if (infoText.maxLines == 1) Int.MAX_VALUE else 1
            }
        }

        menuButton.setOnClickListener { anchor -> onMenuRequested?.invoke(anchor) }
        centerButton.setOnClickListener { onCenterRequested?.invoke() }
        frameButton.setOnClickListener { onFrameRequested?.invoke() }
        startButton.setOnClickListener {
            when (startAction) {
                StartAction.START -> onStartRequested?.invoke(isLaserOffChecked)
                StartAction.PAUSE -> onPauseRequested?.invoke()
                StartAction.RESUME -> confirmResume()
            }
        }
        pauseButton?.setOnClickListener {
            if (pauseShowsResume) confirmResume() else onPauseRequested?.invoke()
        }
        stopButton.setOnClickListener { onStopRequested?.invoke() }

        updateButtons()
    }

    /** Dry run selected: the job runs with the laser off. */
    var isLaserOffChecked: Boolean
        get() = laserOffCheck.isChecked
        set(value) {
            laserOffCheck.isChecked = value
        }

    /** Air assist (M8/M9) during the next job. */
    var isAirAssistChecked: Boolean
        get() = airSwitch.isChecked
        set(value) {
            airSwitch.isChecked = value
        }

    /** Machine travel ($130/$131) for the preview frame. */
    fun setMachineTravel(travelX: Double?, travelY: Double?) {
        if (travelX == machineTravelX && travelY == machineTravelY) return
        machineTravelX = travelX
        machineTravelY = travelY
        preview.setProgram(displayedAnalysis, travelX, travelY)
    }

    fun updateJob(snapshot: JobSnapshot, nowMillis: Long) {
        jobSnapshot = snapshot

        if (snapshot.analysis !== displayedAnalysis) {
            displayedAnalysis = snapshot.analysis
            preview.setProgram(snapshot.analysis, machineTravelX, machineTravelY)
            infoText.text = formatAnalysis(snapshot)
        }

        preview.setExecutedLine(
            if (snapshot.state == JobState.COMPLETED) Long.MAX_VALUE
            else snapshot.currentLine ?: 0L
        )

        progressBar.progress = (snapshot.percent * 10.0).toInt()
        statusText.text = formatStatus(snapshot, nowMillis)
        updateButtons()
    }

    /** Frame tracing in progress: STOP stays available. */
    fun setFramingActive(active: Boolean) {
        framingActive = active
        updateButtons()
    }

    /** Overrides reported by the controller (Ov: field). */
    fun updateOverrides(values: OverrideValues) {
        feedResetButton?.text = "SPEED\n${values.feedPercent}%"
        powerResetButton?.text = "POWER\n${values.spindlePercent}%"
    }

    fun updateMachineState(state: MachineState) {
        machineState = state
        updateButtons()
    }

    /** Head position in work coordinates. */
    fun updateHeadPosition(position: MachinePosition?) {
        preview.setHeadPosition(position?.x, position?.y)
    }

    private fun updateButtons() {
        val state = jobSnapshot.state
        val connected = machineState != MachineState.Disconnected &&
                machineState != MachineState.Connecting &&
                machineState !is MachineState.Error

        val idle = machineState == MachineState.Idle && !framingActive

        menuButton.isEnabled = !state.isActive && state != JobState.LOADING && !framingActive
        val canStartJob = connected &&
                state.canStart &&
                jobSnapshot.analysis != null &&
                idle
        val action = when {
            pauseButton != null -> StartAction.START
            state.canPause -> StartAction.PAUSE
            state.canResume -> StartAction.RESUME
            else -> StartAction.START
        }
        startButton.isEnabled = if (action == StartAction.START) canStartJob else connected
        val startText = when (action) {
            StartAction.PAUSE -> "PAUSE"
            StartAction.RESUME -> "RESUME"
            StartAction.START -> if (jobSnapshot.isRecoverable) "RECOVER" else "START"
        }
        if (startButton.text != startText) startButton.text = startText
        if (action != startAction) {
            startAction = action
            startButton.setCompoundDrawablesRelativeWithIntrinsicBounds(
                0,
                if (action == StartAction.PAUSE) R.drawable.ic_pause else R.drawable.ic_play,
                0,
                0
            )
            IconOnlyMode.refresh(startButton)
        }
        frameButton.isEnabled = connected &&
                idle &&
                !state.isActive &&
                jobSnapshot.analysis != null
        centerButton.isEnabled = frameButton.isEnabled
        airSwitch.isEnabled = !state.isActive
        val pause = pauseButton
        val showResume = state.canResume
        if (pause != null && showResume != pauseShowsResume) {
            pauseShowsResume = showResume
            pause.text = if (showResume) "RESUME" else "PAUSE"
            pause.setCompoundDrawablesRelativeWithIntrinsicBounds(
                0,
                if (showResume) R.drawable.ic_play else R.drawable.ic_pause,
                0,
                0
            )
            IconOnlyMode.refresh(pause)
        }
        pause?.isEnabled = connected && (state.canPause || state.canResume)
        stopButton.isEnabled = connected && (state.isActive || framingActive)
        laserOffCheck.isEnabled = !state.isActive
        overrideButtons.forEach { it.isEnabled = connected }
    }

    /*
     * Icons-only option (SETTINGS): narrower columns in landscape,
     * shorter labels where a button has no icon. Icon buttons
     * themselves are handled by IconOnlyMode.
     */
    fun setIconOnly(enabled: Boolean) {
        if (enabled == iconOnly) return
        iconOnly = enabled
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val left = findViewById<View?>(R.id.jobLeftColumn)
        val right = findViewById<View?>(R.id.jobRightColumn)
        if (left != null && right != null) {
            val leftWidth = dp(if (enabled) 88 else 104)
            val rightWidth = dp(if (enabled) 92 else 128)
            left.layoutParams = left.layoutParams.apply { width = leftWidth }
            right.layoutParams = right.layoutParams.apply { width = rightWidth }
            preview.setPaddingRelative(
                leftWidth + dp(4), preview.paddingTop, rightWidth + dp(4), preview.paddingBottom
            )
            listOfNotNull(findViewById<View?>(R.id.jobStatusOverlay), infoText).forEach { overlay ->
                val params = overlay.layoutParams as ViewGroup.MarginLayoutParams
                params.marginStart = leftWidth + dp(4)
                params.marginEnd = rightWidth + dp(if (overlay === infoText) 68 else 4)
                overlay.layoutParams = params
            }
            laserOffCheck.text = if (enabled) "Dry run" else context.getString(R.string.job_dry_run)
            val labels = mapOf(
                R.id.buttonFeedMinus to (if (enabled) "SPD\n-10" else context.getString(R.string.override_speed_minus)),
                R.id.buttonFeedPlus to (if (enabled) "SPD\n+10" else context.getString(R.string.override_speed_plus)),
                R.id.buttonPowerMinus to (if (enabled) "PWR\n-10" else context.getString(R.string.override_power_minus)),
                R.id.buttonPowerPlus to (if (enabled) "PWR\n+10" else context.getString(R.string.override_power_plus))
            )
            labels.forEach { (id, label) -> findViewById<TextView?>(id)?.text = label }
        }

        /* Air switch kept: its icon replaces the text. */
        if (enabled) {
            airText = airSwitch.text
            airIcons = airSwitch.compoundDrawablesRelative.copyOf()
            airSwitch.text = ""
            airSwitch.contentDescription = airText
            airSwitch.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_air, 0, 0, 0)
            airSwitch.compoundDrawableTintList =
                android.content.res.ColorStateList.valueOf(context.getColor(R.color.ld_text))
        } else {
            airSwitch.text = airText
            airSwitch.setCompoundDrawablesRelative(airIcons[0], airIcons[1], airIcons[2], airIcons[3])
        }

        /* Portrait: lower button rows. */
        findViewById<View?>(R.id.jobActionRow)?.let { row ->
            row.layoutParams = row.layoutParams.apply { height = dp(if (enabled) 44 else 58) }
        }
        findViewById<View?>(R.id.jobRunRow)?.let { row ->
            row.layoutParams = row.layoutParams.apply { height = dp(if (enabled) 52 else 68) }
        }
    }

    private var iconOnly = false

    /* Leaving pause restarts the laser: ask first (no accidental restart). */
    private fun confirmResume() {
        AlertDialog.Builder(context)
            .setTitle("Resume job")
            .setMessage("Resume the job? The laser restarts where it stopped.")
            .setPositiveButton("RESUME") { _, _ -> onResumeRequested?.invoke() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private enum class StartAction { START, PAUSE, RESUME }

    /*
     * ------------------------------------------------------------
     * Formatting
     * ------------------------------------------------------------
     */

    private fun formatAnalysis(snapshot: JobSnapshot): String {
        val analysis = snapshot.analysis ?: return snapshot.message
            ?: (snapshot.name ?: "No program loaded")

        return buildString {
            append(analysis.name)
            append("  ")
            append(formatSize(analysis.sizeBytes))
            append("  ")
            append(analysis.executableCommands)
            append(" cmd\n")

            val bounds = analysis.workBounds ?: analysis.totalBounds
            if (bounds != null) {
                append(
                    String.format(
                        Locale.US,
                        "%.1f x %.1f mm  X[%.1f..%.1f] Y[%.1f..%.1f]\n",
                        bounds.width, bounds.height,
                        bounds.minX, bounds.maxX,
                        bounds.minY, bounds.maxY
                    )
                )
            }

            append("Estimated ")
            append(formatDuration(analysis.estimatedDurationMillis))
            append(
                String.format(
                    Locale.US,
                    "  Fmax %.0f  Smax %.0f",
                    analysis.maxFeedRate,
                    analysis.maxPower
                )
            )
            if (!analysis.usesLaser) {
                append("  (no laser)")
            }
            if (analysis.preview.truncated) {
                append("  preview simplified")
            }

            if (analysis.errorCount > 0 || analysis.warningCount > 0) {
                append("\n")
                append("Errors ${analysis.errorCount}, warnings ${analysis.warningCount}")
                analysis.warnings.firstOrNull {
                    it.severity.name != "INFO"
                }?.let { first ->
                    append(" - L${first.lineNumber}: ${first.message}")
                }
            }
        }
    }

    private fun formatStatus(snapshot: JobSnapshot, nowMillis: Long): String {
        return buildString {
            append(snapshot.state.name)
            if (snapshot.state.isActive && snapshot.laserOff) {
                append(" [LASER OFF]")
            }
            if (snapshot.totalCommands > 0 && snapshot.state != JobState.READY) {
                append(
                    String.format(
                        Locale.US,
                        "  %.1f%%  %d/%d",
                        snapshot.percent,
                        snapshot.commandsAcknowledged,
                        snapshot.totalCommands
                    )
                )
            }
            if (snapshot.startedAtMillis != null) {
                append("\n")
                append(formatDuration(snapshot.elapsedMillis(nowMillis)))
                snapshot.remainingMillis(nowMillis)?.let { remaining ->
                    append(" / remaining ")
                    append(formatDuration(remaining))
                }
                snapshot.currentLine?.let { line ->
                    append("  line ")
                    append(line)
                }
            }
            if (!snapshot.state.isActive && snapshot.message != null &&
                snapshot.state != JobState.READY
            ) {
                append("\n")
                append(snapshot.message)
            }
        }
    }

    private fun formatDuration(millis: Long): String {
        val totalSeconds = millis / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 0 -> "?"
            bytes < 1_024 -> "$bytes B"
            bytes < 1_048_576 -> String.format(Locale.US, "%.1f KB", bytes / 1_024.0)
            else -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        }
    }
}
