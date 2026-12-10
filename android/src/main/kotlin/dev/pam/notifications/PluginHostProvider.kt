package dev.pam.notifications

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import dev.pam.nativeapp.HostEvents
import dev.pam.nativeapp.HostEventListener

class PluginHostProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = requireNotNull(context).applicationContext
        PamPushNotifications.attach(app)
        PamNotificationActions.attach(app)
        PamPushTokenRegistration.resume(app)
        HostEvents.register(object : HostEventListener {
            // Runs on the main thread right before PHP boots (PamActivity):
            // a tap that cold-starts the runtime is exported for
            // PushNotifications::takeLaunchNotification(). PamActivity is
            // exported (launcher, deep links), so only extras signed by this
            // plugin's own notifications are read; any others are dropped.
            override fun initialIntent(context: android.content.Context, intent: android.content.Intent?) {
                if (intent == null || !PamNotificationLaunch.opened(context, intent)) {
                    PamPushNotifications.clearLaunch()
                    return
                }
                PamNotificationButtons.handleOpen(context, intent)
                PamPushNotifications.captureLaunch(
                    intent.getStringExtra(PamNotificationLaunch.ID).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.TITLE).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.BODY).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.DATA).orEmpty().ifEmpty { "{}" },
                    intent.getStringExtra(PamNotificationLaunch.DEEP_LINK).orEmpty(),
                    intent.getBooleanExtra(PamNotificationLaunch.MISSED, false),
                )
                intent.removeExtra(PamNotificationLaunch.OPENED)
            }
            override fun openedIntent(context: android.content.Context, intent: android.content.Intent?) {
                if (intent == null || !PamNotificationLaunch.opened(context, intent)) return
                PamNotificationButtons.handleOpen(context, intent)
                PamPushNotifications.reportOpened(
                    intent.getStringExtra(PamNotificationLaunch.ID).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.TITLE).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.BODY).orEmpty(),
                    intent.getStringExtra(PamNotificationLaunch.DATA).orEmpty().ifEmpty { "{}" },
                    intent.getStringExtra(PamNotificationLaunch.DEEP_LINK).orEmpty(),
                    intent.getBooleanExtra(PamNotificationLaunch.MISSED, false),
                )
                intent.removeExtra(PamNotificationLaunch.OPENED)
            }
            override fun foreground(active: Boolean) {
                PamActiveRoute.setForeground(active)
                if (active) PamPushTokenRegistration.resume(app)
            }
            override fun prepareReload() {
                PamPushNotifications.prepareReload()
                PamNotificationActions.prepareReload()
            }
        })
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
