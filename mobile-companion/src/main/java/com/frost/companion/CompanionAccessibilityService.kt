package com.frost.companion

import android.accessibilityservice.AccessibilityService
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

class CompanionAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var activeInstance: CompanionAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (activeInstance != null) return true
            val flag = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (flag != 1) return false

            val raw = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val fullId = ComponentName(context, CompanionAccessibilityService::class.java).flattenToString()
            val shortId = ComponentName(context, CompanionAccessibilityService::class.java).flattenToShortString()
            return raw.split(':').any {
                it.equals(fullId, ignoreCase = true) || it.equals(shortId, ignoreCase = true)
            }
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        fun hasBackgroundClipboardOps(context: Context): Boolean {
            return runCatching {
                val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    appOps.unsafeCheckOpNoThrow(
                        "android:read_clipboard_in_background",
                        Process.myUid(),
                        context.packageName
                    )
                } else {
                    AppOpsManager.MODE_ALLOWED
                }
                mode == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        ensureCompanionServiceAlive()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (TvCompanionService.instance == null) {
            ensureCompanionServiceAlive()
        }
    }

    override fun onInterrupt() {}

    private fun ensureCompanionServiceAlive() {
        runCatching {
            val i = Intent(applicationContext, TvCompanionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(i)
            } else {
                applicationContext.startService(i)
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }
}
