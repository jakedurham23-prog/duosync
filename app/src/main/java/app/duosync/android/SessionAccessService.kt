package app.duosync.android

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Exists only so the user can grant "notification access", which is Android's gate for seeing and
 * controlling other apps' media sessions. Notifications themselves are never read.
 */
class SessionAccessService : NotificationListenerService() {
    override fun onListenerConnected() {
        // Access was just granted: let the running sync service attach to Nuvio right away.
        SyncService.instance?.onAccessChanged()
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, SessionAccessService::class.java)
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }

        /** One-time command for Android TV / Shield, which has no settings screen for this. */
        fun adbCommand(context: Context): String =
            "adb shell cmd notification allow_listener ${context.packageName}/${SessionAccessService::class.java.name}"
    }
}
