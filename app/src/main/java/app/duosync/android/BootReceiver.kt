package app.duosync.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts sync after a reboot (if it was on), so the TV is ready without opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).enabled) {
            runCatching { SyncService.start(context) }
        }
    }
}
