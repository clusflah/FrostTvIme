package com.frost.tvime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            TvPrivilegeHelper.enforceDefaultImeIfPermitted(context)
            if (TvPrivilegeHelper.hasWriteSecureSettings(context) &&
                TvPrivilegeHelper.isAutoGuardEnabled(context) &&
                TvPrivilegeHelper.isAccessibilityEnabled(context)
            ) {
                TvPrivilegeHelper.enableAccessibilityWithSecureSettings(context)
            }
            TvLanServer.pokeWakeup(context.applicationContext)
        }
    }
}
