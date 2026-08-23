package com.uxspace.privileged

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.uxspace.R

/**
 * The notification UxSpace posts while pairing is needed, with a `RemoteInput` text field so
 * the user can type the 6-digit code straight from the notification shade — over the still-
 * open Wireless Debugging pair dialog, which keeps the mDNS pairing service alive long
 * enough for libadb to look it up.
 *
 * This is the trick Shizuku uses, and it sidesteps the catch-22 of "to enter the code into
 * the app, you have to leave the dialog, and the moment you do the mDNS service is gone".
 */
object PairingNotifier {

    /** Channel id — created lazily on first post. */
    private const val CHANNEL_ID = "uxspace_pairing"

    /** Notification id; one at a time. */
    private const val NOTIFICATION_ID = 1

    /** RemoteInput bundle key for the typed code; read by [PairingInputReceiver]. */
    const val KEY_PAIRING_CODE = "pairing_code"

    /** Broadcast action [PairingInputReceiver] listens for. */
    const val ACTION_SUBMIT_CODE = "com.uxspace.privileged.SUBMIT_PAIRING_CODE"

    /**
     * Posts the pairing notification, and says whether it got there.
     *
     * This notification is not a convenience — it is the only way to enter the
     * code. Typing it into the app instead would mean leaving the Wireless
     * Debugging dialog, and the moment that dialog closes the mDNS pairing
     * service disappears with it. So the shade is pulled down *over* the still-
     * open dialog and answered there.
     *
     * Which makes a refused notification permission a dead end rather than a
     * degraded experience: the wizard goes on saying "type the code into the
     * notification" and there is no notification, and nothing anywhere says
     * why. It used to fail exactly that quietly — the post was wrapped in a
     * `runCatching` that swallowed the refusal.
     *
     * Returns false when the notification could not be posted, so the caller
     * can say so.
     */
    fun showPairingPrompt(context: Context): Boolean {
        ensureChannel(context)
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel(context.getString(R.string.privilege_pairing_hint))
            .build()
        val replyIntent = Intent(ACTION_SUBMIT_CODE)
            .setPackage(context.packageName)
            .setClass(context, PairingInputReceiver::class.java)
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val action = NotificationCompat.Action.Builder(
            R.drawable.ic_keyboard,
            context.getString(R.string.privilege_action_pair),
            replyPendingIntent,
        ).addRemoteInput(remoteInput).build()

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.privilege_notification_title))
            .setContentText(context.getString(R.string.privilege_notification_text))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.privilege_notification_text)),
            )
            .addAction(action)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

        val manager = NotificationManagerCompat.from(context)
        // Both, because they fail differently: the runtime permission is
        // refused on Android 13 and later, and notifications can be switched
        // off for the app on any version.
        val allowed = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!allowed || !manager.areNotificationsEnabled()) {
            Log.w(TAG, "cannot post the pairing prompt — notifications are off for UxSpace")
            return false
        }
        return runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrElse {
            Log.w(TAG, "the pairing prompt was refused", it)
            false
        }
    }

    /**
     * Whether a notification would get through, without posting one.
     *
     * Lets the wizard send someone to the right settings screen rather than to
     * Wireless Debugging, which is where the pair step normally points and
     * which would be no help at all when the obstacle is notifications.
     */
    fun canPost(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    private const val TAG = "UxSpace/Pairing"

    /** Take the notification down — call when state moves out of NEEDS_PAIRING. */
    fun cancel(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }

    private fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.privilege_notification_channel),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.privilege_notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }
}
