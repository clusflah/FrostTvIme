package com.frost.companion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.inputmethod.EditorInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput

object NotificationInputHelper {
    const val CHANNEL_PROMPT_ID = "tv_ime_heads_up_v1"
    const val PROMPT_NOTIF_ID = 2002
    const val KEY_REMOTE_TEXT = "key_tv_remote_text"
    const val EXTRA_DO_ACTION = "extra_do_action"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_PROMPT_ID,
                "TV 弹出输入横幅",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "电视唤起输入框时弹出可内联打字的横幅通知"
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 35)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun showHeadsUpInput(context: Context, existingText: String, hint: String, imeAction: Int) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val actionLabel = when (imeAction) {
            EditorInfo.IME_ACTION_SEARCH -> "发送并搜索"
            EditorInfo.IME_ACTION_GO -> "发送并前往"
            EditorInfo.IME_ACTION_SEND -> "发送"
            else -> "上屏并确认"
        }

        val inputPlaceholder = hint.ifEmpty { "输入要发往电视的内容..." }
        val remoteInputPrimary = RemoteInput.Builder(KEY_REMOTE_TEXT)
            .setLabel(inputPlaceholder)
            .build()
        val remoteInputCommitOnly = RemoteInput.Builder(KEY_REMOTE_TEXT)
            .setLabel("输入仅上屏内容（不触发回车）...")
            .build()

        val mutablePiFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val submitAndActionPi = PendingIntent.getBroadcast(
            context,
            201,
            Intent(context, RemoteInputReceiver::class.java).putExtra(EXTRA_DO_ACTION, true),
            mutablePiFlags
        )
        val commitOnlyPi = PendingIntent.getBroadcast(
            context,
            202,
            Intent(context, RemoteInputReceiver::class.java).putExtra(EXTRA_DO_ACTION, false),
            mutablePiFlags
        )

        val primaryAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            actionLabel,
            submitAndActionPi
        ).addRemoteInput(remoteInputPrimary)
            .setShowsUserInterface(false)
            .build()

        val secondaryAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_edit,
            "仅上屏",
            commitOnlyPi
        ).addRemoteInput(remoteInputCommitOnly)
            .setShowsUserInterface(false)
            .build()

        val clipIntent = Intent(context, ClipboardSendActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ClipboardSendActivity.EXTRA_IME_ACTION, imeAction)
        }
        val clipPi = PendingIntent.getActivity(
            context,
            203,
            clipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val clipboardAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_agenda,
            "发剪贴板",
            clipPi
        ).build()

        val openBigRemoteIntent = Intent(context, RemoteControlActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(RemoteControlActivity.EXTRA_AUTO_FOCUS_INPUT, true)
        }
        val openBigRemotePi = PendingIntent.getActivity(
            context,
            204,
            openBigRemoteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = if (existingText.isNotEmpty()) {
            "电视当前已有：$existingText"
        } else {
            inputPlaceholder
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_PROMPT_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("电视等待输入（点此打开大屏遥控器）")
            .setContentText(subtitle)
            .setContentIntent(openBigRemotePi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .addAction(primaryAction)
            .addAction(secondaryAction)
            .addAction(clipboardAction)
            .build()

        nm.notify(PROMPT_NOTIF_ID, notification)
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(PROMPT_NOTIF_ID)
    }
}
