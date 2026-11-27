package com.frost.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

class RemoteInputReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val bundle = RemoteInput.getResultsFromIntent(intent) ?: return
        val text = bundle.getCharSequence(NotificationInputHelper.KEY_REMOTE_TEXT)?.toString() ?: ""
        val doAction = intent.getBooleanExtra(NotificationInputHelper.EXTRA_DO_ACTION, true)

        TvCompanionService.dispatchManualOrNotificationCommit(context, text, doAction)
        NotificationInputHelper.cancel(context)
    }
}
