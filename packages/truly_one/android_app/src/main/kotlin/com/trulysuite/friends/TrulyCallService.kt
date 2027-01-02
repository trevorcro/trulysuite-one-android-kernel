package com.trulysuite.friends

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import io.flutter.plugin.common.MethodChannel

/**
 * A Truly call going on with the app in the background (the user asked,
 * 2026-10-28): while a call is placed, connecting or connected, this
 * foreground service runs, so Android keeps the app, its microphone and
 * (in a video call) its camera going with the app put away or the screen
 * off. Its notification is Android's call style (CallStyle.forOngoingCall):
 * the other person's name and picture, the call's time counting up, Hang up
 * and Mute; a tap opens the call screen again.
 *
 * Its types are microphone, and camera while this phone sends video, not
 * phoneCall: phoneCall would need Truly One to be a calling app of
 * Android's (a self-managed ConnectionService with MANAGE_OWN_CALLS), a
 * later step. Android 14 lets a microphone or camera service start only
 * while the app is on screen, which it is: a call is placed or answered
 * from the app (or from the ringing notification, which opens it).
 *
 * Driven from Dart (lib/call_service_link.dart) over [CHANNEL]:
 *   update({name, video, camera, connectedAt, status, muted}): started, or
 *     its notification brought up to date
 *   picture(bytes): their profile picture, for the notification
 *   stop(): the call is over
 * and telling Dart, over the same channel ([dart], set by MainActivity
 * while its engine lives): hangUp, mute, open.
 */
class TrulyCallService : Service() {
    /** What the notification shows. */
    data class CallState(
        val name: String,
        val video: Boolean,
        val camera: Boolean,
        val connectedAt: Long,
        val status: String,
        val muted: Boolean,
    )

    companion object {
        const val CHANNEL = "trulysuite/call_service"
        private const val TAG = "TrulyCallService"
        private const val NOTIFICATION_CHANNEL = "truly_call_ongoing"
        private const val NOTIFICATION_ID = 7413
        const val ACTION_HANG_UP = "com.trulysuite.friends.CALL_HANG_UP"
        const val ACTION_MUTE = "com.trulysuite.friends.CALL_MUTE"
        const val ACTION_OPEN = "com.trulysuite.friends.CALL_OPEN"

        /** The channel to Dart while the app's engine lives (MainActivity). */
        var dart: MethodChannel? = null

        private var state: CallState? = null
        private var picture: Bitmap? = null
        private var running: TrulyCallService? = null

        /** The foreground types in use, to see when video adds the camera's. */
        private var types = 0

        /** Started, or its notification brought up to date (from Dart). */
        fun update(context: Context, args: Map<*, *>) {
            val next = CallState(
                name = (args["name"] as? String).orEmpty().ifBlank { "Truly member" },
                video = args["video"] == true,
                camera = args["camera"] == true,
                connectedAt = (args["connectedAt"] as? Number)?.toLong() ?: 0L,
                status = (args["status"] as? String).orEmpty(),
                muted = args["muted"] == true,
            )
            state = next
            val service = running
            if (service != null) {
                service.refresh()
                return
            }
            try {
                ContextCompat.startForegroundService(context, Intent(context, TrulyCallService::class.java))
            } catch (e: Exception) {
                // Android 12 and later refuse it with the app in the
                // background: the call goes on as before, without it.
                Log.w(TAG, "not started: $e")
            }
        }

        /** Their profile picture (PNG or JPEG bytes), or none. */
        fun picture(bytes: ByteArray?) {
            picture = try {
                bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { scaled(it) }
            } catch (e: Exception) {
                null
            }
            running?.refresh()
        }

        /** The call is over: the service and its notification go. */
        fun stop(context: Context) {
            state = null
            picture = null
            try {
                context.stopService(Intent(context, TrulyCallService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "stop: $e")
            }
        }

        private fun scaled(b: Bitmap): Bitmap {
            val side = 256
            if (b.width <= side && b.height <= side) return b
            val k = side.toFloat() / maxOf(b.width, b.height)
            return Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val now = state
        // Brought into the foreground every time it is started, as Android
        // asks of startForegroundService, even when it then stops at once.
        if (!goForeground(build(now ?: CallState("Truly call", false, false, 0L, "", false)))) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (now == null) stopSelf()
        return START_NOT_STICKY
    }

    /** Swiped away from Recents: the app's engine, and the call, go with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        state = null
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (running === this) running = null
        types = 0
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            // Already gone.
        }
        super.onDestroy()
    }

    /** The notification redrawn; the camera's type added when video went on. */
    fun refresh() {
        val now = state ?: return
        val wanted = typesFor(now)
        if (wanted != types && goForeground(build(now))) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            manager.notify(NOTIFICATION_ID, build(now))
        } catch (e: Exception) {
            // Some Androids refuse a call-style notification that is not
            // posted by startForeground itself: the plain one instead.
            Log.w(TAG, "call style refused: $e")
            try {
                manager.notify(NOTIFICATION_ID, build(now, callStyle = false))
            } catch (e2: Exception) {
                Log.w(TAG, "notification: $e2")
            }
        }
    }

    /**
     * startForeground with the microphone's type (and the camera's while
     * this phone sends video), whichever of them Android allows now; false
     * when it allows none.
     */
    private fun goForeground(notification: Notification): Boolean {
        val wanted = typesFor(state)
        val tries = if (wanted == micType()) listOf(wanted) else listOf(wanted, micType())
        for (type in tries) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                types = type
                return true
            } catch (e: Exception) {
                Log.w(TAG, "startForeground($type): $e")
            }
        }
        // The plain notification, in case the call style was what failed.
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(state, callStyle = false), micType())
            types = micType()
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground: $e")
            false
        }
    }

    private fun micType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0

    /** Only types whose permission is granted (Android 14 refuses the rest). */
    private fun typesFor(s: CallState?): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        var t = 0
        if (granted(Manifest.permission.RECORD_AUDIO)) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (s?.camera == true && granted(Manifest.permission.CAMERA)) {
            t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return if (t == 0) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else t
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun build(s: CallState?, callStyle: Boolean = true): Notification {
        ensureChannel()
        val call = s ?: CallState("Truly call", false, false, 0L, "", false)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            immutable(),
        )
        val hangUp = PendingIntent.getBroadcast(
            this, 1, Intent(this, TrulyCallActionReceiver::class.java).setAction(ACTION_HANG_UP), immutable(),
        )
        val mute = PendingIntent.getBroadcast(
            this, 2, Intent(this, TrulyCallActionReceiver::class.java).setAction(ACTION_MUTE), immutable(),
        )
        val words = call.status.ifBlank { if (call.video) "Truly video call" else "Truly call" }
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_truly_note)
            .setColor(TrulyNativeNotifications.LOGO_COLOUR)
            .setContentTitle(call.name)
            .setContentText(words)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (call.connectedAt > 0) {
            builder.setWhen(call.connectedAt).setShowWhen(true).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }
        val muteAction = NotificationCompat.Action.Builder(
            0, if (call.muted) "Unmute" else "Mute", mute,
        ).build()
        if (callStyle) {
            val person = Person.Builder().setName(call.name).setImportant(true)
            picture?.let { person.setIcon(IconCompat.createWithBitmap(it)) }
            builder.setStyle(
                NotificationCompat.CallStyle.forOngoingCall(person.build(), hangUp).setIsVideo(call.video),
            )
            builder.addAction(muteAction)
        } else {
            picture?.let { builder.setLargeIcon(it) }
            builder.addAction(muteAction)
            builder.addAction(NotificationCompat.Action.Builder(0, "Hang up", hangUp).build())
        }
        return builder.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL) != null) return
        // Quiet: it only shows the call going on (no sound, no buzz).
        val channel = NotificationChannel(NOTIFICATION_CHANNEL, "Ongoing calls", NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = "A Truly call going on"
        channel.setSound(null, null)
        channel.enableVibration(false)
        channel.enableLights(false)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun immutable(): Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}

/**
 * The ongoing call notification's Hang up and Mute (the user asked,
 * 2026-10-28): handed to Dart's TrulyCalls (hangUp, setMuted) while the
 * app's engine lives, the app on screen or not. With no engine there is no
 * call left either: the service and its notification just go.
 */
class TrulyCallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dart = TrulyCallService.dart
        when (intent.action) {
            TrulyCallService.ACTION_HANG_UP ->
                if (dart != null) dart.invokeMethod("hangUp", null) else TrulyCallService.stop(context)
            TrulyCallService.ACTION_MUTE ->
                if (dart != null) dart.invokeMethod("mute", null) else TrulyCallService.stop(context)
        }
    }
}
