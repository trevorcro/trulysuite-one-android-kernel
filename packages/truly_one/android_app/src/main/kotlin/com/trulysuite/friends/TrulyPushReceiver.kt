package com.trulysuite.friends

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * A push shown the moment it comes, with no Dart (the user asked,
 * 2026-10-28). On the user's Motorola a Truly call never rang with Truly One
 * closed: its process, cached from an earlier push, was frozen
 * (moto_freezer) and only thawed for a few seconds for the push, too short
 * for Flutter's background engine to start and run the Dart handler; and a
 * thawed one took 17 s to show a chat line.
 *
 * Android hands Firebase's push broadcast to every receiver of it in the
 * app: this one, and firebase_messaging's FlutterFirebaseMessagingReceiver,
 * which still starts the Dart handler as before. This one puts up, at once:
 *  - a call's ringing notification ("call" push, event "offer"), or takes it
 *    away ("end"): [TrulyNativeNotifications.ringCall], [endCall];
 *  - a chat line's notification ("sync" push carrying the line):
 *    [TrulyNativeNotifications.showLine].
 * Each is the very notification the Dart side shows (same channel, id,
 * payload and wording), and is written down so the Dart handler, when it
 * runs later, does not show it again (TrulyNotifications.shownNatively).
 *
 * Only when firebase_messaging hands the push to the background handler
 * (the app not on screen, or the phone locked): with the app on screen the
 * app rings and shows lines itself.
 */
class TrulyPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val extras = intent.extras ?: return
            if (inForeground(context)) return
            when (extras.getString("type")) {
                "call" -> TrulyNativeNotifications.callPush(context, extras)
                "sync" -> TrulyNativeNotifications.syncPush(context, extras)
            }
        } catch (e: Exception) {
            // Never in the way of firebase_messaging's own receiver: the Dart
            // handler still shows it when it runs.
            Log.w("TrulyPush", "native notification: $e")
        }
    }

    /**
     * firebase_messaging's own test (FlutterFirebaseMessagingUtils
     * .isApplicationForeground): on screen and the phone unlocked.
     */
    private fun inForeground(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager?
        if (keyguard != null && keyguard.isKeyguardLocked) return false
        val activities = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager?
            ?: return false
        val processes = activities.runningAppProcesses ?: return false
        return processes.any {
            it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
                it.processName == context.packageName
        }
    }
}
