package com.laserdroid.kiosk

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.edit

/**
 * Device admin component. Made device owner once, from a PC:
 *   adb shell dpm set-device-owner com.laserdroid/.kiosk.KioskAdminReceiver
 * (needs a phone without any account).
 */
class KioskAdminReceiver : DeviceAdminReceiver()

/**
 * Dedicated appliance mode (lock task), only when LaserDroid is
 * device owner. The power menu stays available to shut down.
 * Leaving: SETTINGS switch (stops the lock), long press on it
 * (removes the device owner: back to a normal phone).
 */
object Kiosk {

    private const val PREFS = "kiosk"
    private const val KEY_LOCKED = "locked"

    /* Packages a job may need while locked: file picker, USB permission dialog. */
    private val ALLOWED_PACKAGES = arrayOf(
        "com.android.documentsui",
        "com.android.systemui"
    )

    private fun admin(context: Context) = ComponentName(context, KioskAdminReceiver::class.java)

    private fun dpm(context: Context) =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

    fun isLockWanted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LOCKED, true)

    fun isLocked(activity: Activity): Boolean {
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    /** Called from onResume: applies the policies and locks the task. */
    fun enforce(activity: Activity) {
        if (!isDeviceOwner(activity) || !isLockWanted(activity)) return
        applyPolicies(activity, locked = true)
        if (!isLocked(activity)) {
            runCatching { activity.startLockTask() }
        }
    }

    fun setLockWanted(activity: Activity, locked: Boolean) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_LOCKED, locked) }
        if (!isDeviceOwner(activity)) return
        if (locked) {
            enforce(activity)
        } else {
            applyPolicies(activity, locked = false)
            if (isLocked(activity)) runCatching { activity.stopLockTask() }
        }
    }

    /** Back to a normal phone: policies removed, device owner cleared. */
    fun removeDeviceOwner(activity: Activity) {
        if (!isDeviceOwner(activity)) return
        val dpm = dpm(activity)
        val admin = admin(activity)
        applyPolicies(activity, locked = false)
        if (isLocked(activity)) runCatching { activity.stopLockTask() }
        dpm.clearPackagePersistentPreferredActivities(admin, activity.packageName)
        dpm.setLockTaskPackages(admin, emptyArray())
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(activity.packageName)
    }

    private fun applyPolicies(activity: Activity, locked: Boolean) {
        val dpm = dpm(activity)
        val admin = admin(activity)
        runCatching {
            dpm.setLockTaskPackages(admin, arrayOf(activity.packageName, *ALLOWED_PACKAGES))
            dpm.setLockTaskFeatures(
                admin,
                DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                        DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
            )
            dpm.setKeyguardDisabled(admin, locked)
            dpm.setStatusBarDisabled(admin, locked)
            if (locked) {
                dpm.setGlobalSetting(
                    admin,
                    Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                    STAY_ON_AC_USB_WIRELESS
                )
                setHome(activity, dpm, admin)
            }
        }
    }

    /* LaserDroid stays the home app, whatever is installed later. */
    private fun setHome(activity: Activity, dpm: DevicePolicyManager, admin: ComponentName) {
        val home = ComponentName(activity, "com.laserdroid.HomeAlias")
        activity.packageManager.setComponentEnabledSetting(
            home,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        dpm.addPersistentPreferredActivity(admin, filter, home)
    }

    private const val STAY_ON_AC_USB_WIRELESS = "7"
}
