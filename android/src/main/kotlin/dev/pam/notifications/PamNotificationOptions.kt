package dev.pam.notifications

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Plugin options the app turned on in pam-native.json (`plugins.notifications.<flag>`).
 * Each enabled flag merges a manifest fragment that adds its `<meta-data>` entry
 * to `<application>`; without it the feature refuses to run, as on iOS, where
 * its code is not even compiled.
 */
internal object PamNotificationOptions {
    /** Conversations, inline reply and mark-as-read: `plugins.notifications.conversation`. */
    const val CONVERSATION = "dev.pam.notifications.conversation"
    const val CONVERSATION_OFF = "Needs \"plugins\": {\"notifications\": {\"conversation\": true}} in pam-native.json"

    fun conversation(context: Context): Boolean = enabled(context, CONVERSATION)

    fun requireConversation(context: Context) {
        require(conversation(context)) { CONVERSATION_OFF }
    }

    private fun enabled(context: Context, name: String): Boolean = runCatching {
        val packageManager = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getApplicationInfo(
                context.packageName,
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        }
        info.metaData?.getBoolean(name, false) == true
    }.getOrDefault(false)
}
