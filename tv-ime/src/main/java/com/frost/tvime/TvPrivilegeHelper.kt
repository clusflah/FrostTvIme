package com.frost.tvime

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

object TvPrivilegeHelper {

    private const val PREFS_NAME = "frost_tv_prefs"
    private const val KEY_AUTO_GUARD_IME = "auto_guard_default_ime"

    fun imeComponentId(context: Context): String =
        ComponentName(context, TvImeService::class.java).flattenToShortString()

    fun a11yComponentId(context: Context): String =
        ComponentName(context, TvAccessibilityService::class.java).flattenToShortString()

    fun a11yComponentFullId(context: Context): String =
        ComponentName(context, TvAccessibilityService::class.java).flattenToString()

    fun hasWriteSecureSettings(context: Context): Boolean {
        return context.checkPermission(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Process.myPid(),
            Process.myUid()
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isImeEnabled(context: Context): Boolean {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imm != null && imm.enabledInputMethodList.any { it.packageName == context.packageName }) {
            return true
        }
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_INPUT_METHODS
        ) ?: return false
        return raw.split(':').any { it.startsWith("${context.packageName}/") }
    }

    fun isImeSelected(context: Context): Boolean {
        val def = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD
        ) ?: ""
        return def.startsWith("${context.packageName}/")
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (TvAccessibilityService.activeInstance != null) return true
        val enabledFlag = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        }.getOrDefault(0)
        if (enabledFlag != 1) return false

        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val shortId = a11yComponentId(context)
        val fullId = a11yComponentFullId(context)
        return raw.split(':').any {
            it.equals(shortId, ignoreCase = true) || it.equals(fullId, ignoreCase = true)
        }
    }

    fun isAutoGuardEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_GUARD_IME, true)
    }

    fun setAutoGuardEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_GUARD_IME, enabled)
            .apply()
    }

    /**
     * 利用 WRITE_SECURE_SETTINGS 一键启用并设为系统默认输入法
     */
    fun enableAndSelectImeWithSecureSettings(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        return runCatching {
            val cr = context.contentResolver
            val myIme = imeComponentId(context)
            val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_INPUT_METHODS)
                ?.split(':')
                ?.filter { it.isNotBlank() }
                ?.toMutableList()
                ?: mutableListOf()

            if (existing.none { it.startsWith("${context.packageName}/") }) {
                existing.add(myIme)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_INPUT_METHODS,
                    existing.joinToString(":")
                )
            }
            Settings.Secure.putString(cr, Settings.Secure.DEFAULT_INPUT_METHOD, myIme)
            isImeSelected(context)
        }.getOrDefault(false)
    }

    /**
     * 利用 WRITE_SECURE_SETTINGS 一键启用无障碍增强服务
     */
    fun enableAccessibilityWithSecureSettings(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        return runCatching {
            val cr = context.contentResolver
            val fullId = a11yComponentFullId(context)
            val shortId = a11yComponentId(context)
            val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')
                ?.filter { it.isNotBlank() }
                ?.toMutableList()
                ?: mutableListOf()

            val alreadyIn = existing.any {
                it.equals(fullId, ignoreCase = true) || it.equals(shortId, ignoreCase = true)
            }
            if (!alreadyIn) {
                existing.add(fullId)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    existing.joinToString(":")
                )
            }
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        }.getOrDefault(false)
    }

    /**
     * 开机、亮屏或检测到流氓固件重置默认输入法时自动夺回
     */
    fun enforceDefaultImeIfPermitted(context: Context): Boolean {
        if (!hasWriteSecureSettings(context) || !isAutoGuardEnabled(context)) return false
        var changed = false
        if (!isImeSelected(context)) {
            changed = enableAndSelectImeWithSecureSettings(context)
        }
        return changed
    }
}
