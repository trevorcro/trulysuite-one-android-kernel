package com.trulysuite.friends

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.trulysuite.truly_dnd_override.DndOverride
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The notifications [TrulyPushReceiver] puts up straight from a push (the
 * user asked, 2026-10-28), each a copy of what the Dart side shows, so that
 * either one replaces the other and a tap means the same:
 *
 *  - a call ringing: TrulyNotifications.showIncomingCall as
 *    TrulyCallAlerts.showFromPush calls it (truly_notifications,
 *    truly_chat_advanced): channel "truly_calls", id
 *    TrulyCallAlerts.notificationId(callId), payloads
 *    "call:<open|answer|decline>:<caller>:<callId>";
 *  - a chat line: ChatNotifications.showFromPush / showLine
 *    (truly_chat_simple): channel "chat" (or its silenced and own-sound
 *    channels), id 100000 + caller % 900000, payload "chat:<caller>", the
 *    words of ChatNotifications.wordsOf.
 *
 * Taps go through flutter_local_notifications exactly as its own do: the
 * same intents (SELECT_NOTIFICATION, and SELECT_FOREGROUND_NOTIFICATION for
 * Answer and, since 2026-12-25, Decline, which opens the app and its menu)
 * with the same extras, so the app's TrulyNotifications.onTap (main.dart
 * _openChatFrom) hears them as before, the app closed or open.
 *
 * What the Dart side keeps in the phone's preferences is read from
 * FlutterSharedPreferences (shared_preferences' file, keys "flutter.<key>",
 * string lists as JSON after its list prefix): calls settled
 * (truly_calls.settled), chats muted (truly_chat.muted, mute_ends) and
 * their sounds (truly_chat.sounds). Anything unreadable: nothing shown
 * here, and the Dart handler shows it as before.
 */
object TrulyNativeNotifications {
    // flutter_local_notifications 19.5.0's own names (FlutterLocalNotificationsPlugin).
    private const val SELECT_NOTIFICATION = "SELECT_NOTIFICATION"
    private const val SELECT_FOREGROUND_NOTIFICATION = "SELECT_FOREGROUND_NOTIFICATION"
    private const val PAYLOAD = "payload"
    private const val NOTIFICATION_ID = "notificationId"
    private const val NOTIFICATION_TAG = "notificationTag"
    private const val ACTION_ID = "actionId"
    private const val CANCEL_NOTIFICATION = "cancelNotification"

    // shared_preferences' file and its string list prefix (JSON_LIST_PREFIX).
    private const val PREFS = "FlutterSharedPreferences"
    private const val LIST_PREFIX = "VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu!"
    private const val SETTLED = "flutter.truly_calls.settled"
    /** An auto-redial try's call id → its caller (native only, 2026-12-17). */
    private const val REDIAL_PREFIX = "truly_native.redial."
    private const val SHOWN = "flutter.truly_native.shown"
    private const val MUTED = "flutter.truly_chat.muted"
    private const val MUTE_ENDS = "flutter.truly_chat.mute_ends"
    private const val SOUNDS = "flutter.truly_chat.sounds"

    /** As TrulyCallAlerts._remember (and TrulyNotifications.shownNatively). */
    private const val REMEMBER_MS = 10 * 60 * 1000L

    /**
     * A chat line shown here ("m<id>") is remembered 14 days, not ten minutes,
     * so the app's own poll never shows it again however late it comes (the
     * user asked, 2026-11-18: re-notified on closing and opening the app). As
     * TrulyNotifications.shownNatively.
     */
    private const val MESSAGE_REMEMBER_MS = 14 * 24 * 60 * 60 * 1000L

    private fun rememberFor(tag: String): Long =
        if (tag.startsWith("m")) MESSAGE_REMEMBER_MS else REMEMBER_MS

    private const val CALL_CHANNEL = "truly_calls"
    private const val CALL_CHANNEL_NAME = "Incoming calls"
    private const val CALL_CHANNEL_DESCRIPTION = "Truly calls ringing"

    /** TrulyNotifications.callChannelSilentId / Name (truly_notifications). */
    private const val QUIET_CALL_CHANNEL = "truly_calls_quiet"
    private const val QUIET_CALL_CHANNEL_NAME = "Incoming calls (silenced)"
    private const val RINGTONE = "content://settings/system/ringtone"
    private val CALL_VIBRATION = longArrayOf(0, 1000, 1000, 1000)

    /** As showIncomingCall's timeout: it stops ringing after a minute. */
    private const val CALL_TIMEOUT_MS = 60_000L

    private const val CHAT_CHANNEL = "chat"
    private const val CHAT_CHANNEL_NAME = "Messages"

    /** ChatSignals.controlPrefixes (truly_chat_simple). */
    private val CONTROL_PREFIXES = listOf(
        "TMCALL1 ", "TMREAD1 ", "TMREADTO1 ", "TMREACT1 ", "TMMISSED1 ", "TMCMD1 ",
        "TMDLVR1 ", "TMEDIT1 ", "TMDEL1 ", "TMXSCR1 ", "TMFRQ1 ", "TMGRP1 ",
        "TMGRPINV1 ", "TMGRPOUT1 ", "TMLOGIN1 ", "TMSPING1 ", "TMSPONG1 ", "TMSYS1 ",
        "TMPIN1 ",
        // A note changed: Truly One fetches its notes, nothing shown (2026-12-14).
        "TMNOTES1 ",
    )
    private val CONTROL = Regex("""^TM[A-Z]+[0-9]+\b""")

    /** FriendRequestSignal.prefix: a friend request card, announced (2026-12-08). */
    private const val FRIEND_REQUEST = "TMFRQ1 "
    private const val FRIEND_REQUEST_WORDS = "Sent you a friend request"

    /** TrulyChat._sessionCode: a sharing session's code. */
    private val SESSION_CODE = Regex("""(^|\s)mc1:[A-Za-z0-9+/=_-]{20,}|JoinSession\?id=""")

    // ----------------------------------------------------------- calls

    /**
     * A "call" push: {"event": "offer" | "end", "callId", "caller", "video",
     * "userId"} (serverws FcmPush.CallSignalledAsync). As
     * TrulyCallAlerts.showFromPush: an end settles the call and takes its
     * ringing away; an offer from someone else, not settled here, rings.
     */
    fun callPush(context: Context, extras: Bundle) {
        val callId = extras.getString("callId").orEmpty()
        if (callId.isEmpty()) return
        var id = callNotificationId(callId)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        when (extras.getString("event")) {
            "end" -> {
                settle(context, callId, "done")
                // A hammer call's retry (2026-12-17): its one notice for the
                // caller stays, quiet, "Trevor set hammer call to 4 more
                // times", updated in place by the next try.
                val redialFrom = prefs(context).getLong(REDIAL_PREFIX + callId, 0L)
                if (redialFrom > 0) {
                    prefs(context).edit().remove(REDIAL_PREFIX + callId).apply()
                    val notice = redialNotificationId(redialFrom)
                    manager.cancel(notice)
                    manager.notify(notice, redialNotice(context, manager, notice, redialFrom, callId))
                } else {
                    manager.cancel(id)
                }
                // Its ring through Do Not Disturb stops with it.
                DndOverride.stop(context)
            }
            "offer" -> {
                // "caller" only: Android gives the push's sender id as "from".
                val from = extras.getString("caller")?.toLongOrNull() ?: return
                val me = extras.getString("userId")?.toLongOrNull() ?: 0L
                if (from <= 0 || from == me) return
                if (settled(context, callId)) return
                if (!manager.areNotificationsEnabled()) return
                // Their calls silenced for a while (Decline's "Temporarily
                // Silence Them", the user asked, 2026-12-18; the mute of
                // "calls-u<id>", ChatNotifications.callsKey): shown, with
                // Answer and Decline, but no ringtone, no vibration and no
                // ring through Do Not Disturb. Unreadable: left to Dart.
                val quiet = (mutedChats(context) ?: return).contains("calls-u$from")
                if (quiet) ensureQuietCallChannel(manager) else ensureCallChannel(manager)
                val video = extras.getString("video") == "true"
                // An auto-redial try: rung in the caller's one notice, in
                // place (2026-12-17), remembered so its end leaves it quiet.
                val redial = extras.getString("redial") == "true"
                if (redial) {
                    id = redialNotificationId(from)
                    prefs(context).edit().putLong(REDIAL_PREFIX + callId, from).apply()
                }
                // Someone chosen to ring through Do Not Disturb (the user
                // asked, 2026-11-12). With Do Not Disturb access it is lifted
                // first, so this very notification shows who is calling and
                // rings (the user saw a loud ring but not who, 2026-11-12).
                val lifted = !quiet && DndOverride.liftFor(context, from, DndOverride.CALL_MS)
                manager.notify(id, callNotification(context, id, from, callId, video, redial, quiet))
                markShown(context, "c$callId")
                // Without the access: the loud ring, with its own notification
                // saying who, opening the call.
                if (!quiet && !lifted) {
                    DndOverride.ringCall(
                        context, from, labelOf(context, from),
                        if (video) "Truly video call" else "Truly voice call",
                        contentIntent(context, id, "call:open:$from:$callId"),
                    )
                }
            }
        }
    }

    /**
     * TrulyCallAlerts.notificationId: FNV-1a over the UTF-16 code units,
     * kept to 31 bits, in 1000000..1999999. Dart's 64-bit ints and these
     * Longs agree: only the low 31 bits are kept, and no product overflows.
     */
    fun callNotificationId(callId: String): Int {
        var hash = 0x811c9dc5L
        for (unit in callId) {
            hash = ((hash xor unit.code.toLong()) * 0x01000193L) and 0x7fffffffL
        }
        return (1000000L + hash % 1000000L).toInt()
    }

    /** The one notice of a caller's auto-redial tries (TrulyCallAlerts.redialNotificationId). */
    fun redialNotificationId(from: Long): Int = callNotificationId("redial:$from")

    /** CallSignal.hammerLeftOf: how many more tries come after this one, in its call id. */
    private val HAMMER_LEFT = Regex("-l([0-9]{1,2})-h[1-9][0-9]?$")

    /**
     * "Trevor set hammer call to 4 more times" (CallSignal.hammerWords; the
     * user, 2026-12-25: "the key is how many MORE times are left in the
     * hammering"): the words of a retry, call [callId].
     */
    private fun redialWords(context: Context, from: Long, callId: String): String {
        val set = "${labelOf(context, from)} set hammer call"
        return when (val left = HAMMER_LEFT.find(callId)?.groupValues?.get(1)?.toIntOrNull()) {
            null -> set
            0 -> "$set: this is the last time"
            1 -> "$set to 1 more time"
            else -> "$set to $left more times"
        }
    }

    /** A redial try that stopped ringing: the quiet notice, opening their chat. */
    private fun redialNotice(
        context: Context,
        manager: NotificationManager,
        id: Int,
        from: Long,
        callId: String,
    ): Notification {
        val channel = "${CHAT_CHANNEL}_silent"
        ensureChatChannel(manager, channel, true)
        return builder(context, channel)
            .setSmallIcon(R.drawable.ic_truly_note)
            .setContentTitle(labelOf(context, from))
            .setContentText(redialWords(context, from, callId))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(context, id, "chat:$from"))
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            .build()
    }

    private fun callNotification(
        context: Context,
        id: Int,
        from: Long,
        callId: String,
        video: Boolean,
        redial: Boolean = false,
        quiet: Boolean = false,
    ): Notification {
        val open = "call:open:$from:$callId"
        val answer = "call:answer:$from:$callId"
        val decline = "call:decline:$from:$callId"
        val tap = contentIntent(context, id, open)
        // flutter_local_notifications' request codes for actions: id * 16 on.
        // Decline opens the app, as Answer does (showIncomingCall's
        // showsUserInterface, 2026-12-25): the call screen then shows
        // Decline's choices (TrulyCallAlerts.opened).
        val declineIntent = launchIntent(context, SELECT_FOREGROUND_NOTIFICATION)
        actionExtras(declineIntent, id, decline, open)
        val declineTap = PendingIntent.getActivity(context, id * 16, declineIntent, immutable())
        val answerIntent = launchIntent(context, SELECT_FOREGROUND_NOTIFICATION)
        actionExtras(answerIntent, id, answer, open)
        val answerTap = PendingIntent.getActivity(context, id * 16 + 1, answerIntent, immutable())

        val builder = builder(context, if (quiet) QUIET_CALL_CHANNEL else CALL_CHANNEL)
            .setSmallIcon(R.drawable.ic_truly_note)
            .setContentTitle(labelOf(context, from))
            .setContentText(
                if (redial) redialWords(context, from, callId)
                else if (video) "Truly video call" else "Truly voice call",
            )
            .setAutoCancel(false)
            .setOngoing(true)
            .setContentIntent(tap)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(null as Icon?, "Decline", declineTap).build())
            .addAction(Notification.Action.Builder(null as Icon?, "Answer", answerTap).build())
        // Silenced: no full screen over the lock screen, as
        // showIncomingCall(silent: true).
        if (!quiet) builder.setFullScreenIntent(tap, true)
        @Suppress("DEPRECATION")
        builder.setPriority(if (quiet) Notification.PRIORITY_HIGH else Notification.PRIORITY_MAX)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setTimeoutAfter(CALL_TIMEOUT_MS)
        } else if (!quiet) {
            @Suppress("DEPRECATION")
            builder.setSound(Uri.parse(RINGTONE), ringtoneAudio())
            @Suppress("DEPRECATION")
            builder.setVibrate(CALL_VIBRATION)
        }
        val notification = builder.build()
        // The ringtone played until it stops, as showIncomingCall's
        // additionalFlags [4].
        if (!quiet) notification.flags = notification.flags or Notification.FLAG_INSISTENT
        return notification
    }

    /** showIncomingCall(silent: true)'s channel: no sound, no vibration. */
    private fun ensureQuietCallChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(QUIET_CALL_CHANNEL) != null) return
        val channel = NotificationChannel(
            QUIET_CALL_CHANNEL, QUIET_CALL_CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH,
        )
        channel.description = "Truly calls from people you silenced, with no sound"
        channel.setSound(null, null)
        channel.enableVibration(false)
        channel.enableLights(false)
        channel.setShowBadge(true)
        manager.createNotificationChannel(channel)
    }

    private fun ensureCallChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CALL_CHANNEL) != null) return
        // As flutter_local_notifications makes it from showIncomingCall's
        // details, for a phone where the Dart side never rang yet.
        val channel = NotificationChannel(CALL_CHANNEL, CALL_CHANNEL_NAME, NotificationManager.IMPORTANCE_MAX)
        channel.description = CALL_CHANNEL_DESCRIPTION
        channel.setSound(Uri.parse(RINGTONE), ringtoneAudio())
        channel.enableVibration(true)
        channel.vibrationPattern = CALL_VIBRATION
        channel.enableLights(false)
        channel.setShowBadge(true)
        manager.createNotificationChannel(channel)
    }

    private fun ringtoneAudio(): AudioAttributes =
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()

    /** TrulyCallAlerts.settled: settled here in the last ten minutes. */
    private fun settled(context: Context, callId: String): Boolean {
        val now = System.currentTimeMillis()
        val entries = readList(prefs(context), SETTLED) ?: return false
        return entries.any { it.startsWith("$callId ") && fresh(it, now) }
    }

    /** TrulyCallAlerts.settle, the same list in the same form. */
    private fun settle(context: Context, callId: String, how: String) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        // Unreadable: left for the Dart side (it settles an end too).
        val entries = readList(prefs, SETTLED) ?: return
        val kept = entries.filter { fresh(it, now) && !it.startsWith("$callId ") } + "$callId $now $how"
        prefs.edit().putString(SETTLED, LIST_PREFIX + JSONArray(kept).toString()).commit()
    }

    private fun fresh(entry: String, now: Long): Boolean {
        val parts = entry.split(' ')
        val at = if (parts.size == 3) parts[1].toLongOrNull() else null
        return at != null && now - at < REMEMBER_MS
    }

    // ------------------------------------------------------- chat lines

    /**
     * A "sync" push. Only one carrying its line ("message", with "userId"):
     * a bare one (a group's, several lines, one too big) and a call's
     * ("call") are left to the Dart handler, as are lines it would not
     * show: its own, a group's, control lines (receipts, secret pings...),
     * a muted chat's.
     */
    fun syncPush(context: Context, extras: Bundle) {
        if (extras.getString("call") != null) return
        val raw = extras.getString("message") ?: return
        val m = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }
        val me = extras.getString("userId")?.toLongOrNull() ?: 0L
        val from = if (m.isNull("fromUserId")) 0L else m.optLong("fromUserId", 0L)
        val body = text(m, "body")
        if (from <= 0 || from == me) return
        // A friend request card is the one control line announced (the user
        // asked, 2026-12-08: a request gave no notification).
        if (!m.isNull("groupId") || (isControl(body) && !body.startsWith(FRIEND_REQUEST))) return
        val messageId = m.optLong("id", 0L)
        if (messageId <= 0) return
        // The server's say (the user asked, 2026-11-18): another device of
        // the account had it a while ago, or it was read: silent here.
        if (m.has("notify") && !m.optBoolean("notify", true)) return
        if (m.has("readAt") && !m.isNull("readAt")) return
        val key = "u$from"
        val muted = mutedChats(context) ?: return
        if (key in muted) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return
        // ChatNotifications.showLine's sound: "none" silenced, "phone:<uri>"
        // the chat's own (its channel made by the Dart side, named by a Dart
        // hash: found by its sound; none yet, left to the Dart side).
        val tone = sounds(context)[key]
        val silent = tone == "none"
        val uri = if (!silent && tone != null && tone.startsWith("phone:") && tone != "phone:default") {
            tone.substring("phone:".length)
        } else {
            null
        }
        val channel = when {
            silent -> "${CHAT_CHANNEL}_silent"
            uri == null -> CHAT_CHANNEL
            else -> soundChannel(manager, uri) ?: return
        }
        ensureChatChannel(manager, channel, silent)
        val id = (100000L + from % 900000L).toInt()
        val builder = builder(context, channel)
            .setSmallIcon(R.drawable.ic_truly_note)
            .setContentTitle(labelOf(context, from))
            .setContentText(wordsOf(m))
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context, id, "chat:$from"))
        @Suppress("DEPRECATION")
        builder.setPriority(Notification.PRIORITY_HIGH)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && !silent) {
            @Suppress("DEPRECATION")
            builder.setSound(
                if (uri != null) Uri.parse(uri) else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
            )
        }
        // Someone chosen to ring through Do Not Disturb (2026-11-12): with Do
        // Not Disturb access it is lifted first, so this notification shows
        // and sounds; else a few seconds' ring and vibration with a
        // notification saying who (not for a chat whose sound is off).
        val lifted = !silent && DndOverride.liftFor(context, from, DndOverride.CHIME_MS + 6_000L)
        manager.notify(id, builder.build())
        markShown(context, "m$messageId")
        if (!silent && !lifted) {
            DndOverride.chime(context, from, labelOf(context, from), wordsOf(m), contentIntent(context, id, "chat:$from"))
        }
    }

    /** The Dart side's channel for a chat's own sound [uri], or null when it has none yet. */
    private fun soundChannel(manager: NotificationManager, uri: String): String? {
        // No channels before Android 8: the sound goes on the notification.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return CHAT_CHANNEL
        return manager.notificationChannels.firstOrNull {
            it.id.startsWith("${CHAT_CHANNEL}_sound_") && it.sound?.toString() == uri
        }?.id
    }

    private fun ensureChatChannel(manager: NotificationManager, id: String, silent: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(id) != null) return
        // As flutter_local_notifications makes TrulyNotifications.show's.
        val channel = NotificationChannel(
            id,
            if (silent) "$CHAT_CHANNEL_NAME (silenced)" else CHAT_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        )
        if (silent) {
            channel.setSound(null, null)
        } else {
            channel.setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
            )
        }
        channel.enableVibration(true)
        channel.enableLights(false)
        channel.setShowBadge(true)
        manager.createNotificationChannel(channel)
    }

    /** ChatSignals.isControl. */
    private fun isControl(body: String): Boolean =
        CONTROL_PREFIXES.any { body.startsWith(it) } || CONTROL.containsMatchIn(body)

    /** ChatNotifications.wordsOf, word for word. */
    private fun wordsOf(m: JSONObject): String {
        // A Throttling release's one alert (2026-12-21): its newest line
        // says how many came together (ChatNotifications.batchWords).
        val batch = m.optInt("batch", 0)
        if (batch > 1) return "$batch new messages"
        if (m.opt("hidden") == true) return "Sent a Guarantee read message"
        val body = text(m, "body").trim()
        // Locked words are never shown: no previews (2026-11-03, E2E-PLAN.md).
        if (body.startsWith("TME2E1 ")) return "Sent a message"
        if (body.startsWith(FRIEND_REQUEST)) return FRIEND_REQUEST_WORDS
        if (SESSION_CODE.containsMatchIn(body)) return "Sharing session invite"
        if (body.isNotEmpty()) {
            return if (body.length > 300) body.substring(0, 300) + "…" else body
        }
        if (!m.isNull("audio")) return "Sent a voice note"
        if (!m.isNull("location")) return "Shared a location"
        val attachment = m.optJSONObject("attachment")
        if (attachment != null) {
            val mime = text(attachment, "mime").ifEmpty { text(attachment, "mimeType") }
            if (mime.startsWith("image/")) return "Sent a picture"
            if (mime.startsWith("video/")) return "Sent a video"
            return "Sent a file"
        }
        return "Sent a message"
    }

    /**
     * ChatNotifications.mutedChats: muted always, or until a time not yet
     * passed. Null when the list cannot be read (then not shown here).
     */
    private fun mutedChats(context: Context): Set<String>? {
        val prefs = prefs(context)
        val muted = readList(prefs, MUTED) ?: return null
        val ends = HashMap<String, Long>()
        for (x in readList(prefs, MUTE_ENDS) ?: return null) {
            val parts = x.split('|')
            val ms = if (parts.size == 2) parts[1].toLongOrNull() else null
            if (ms != null) ends[parts[0]] = ms
        }
        val now = System.currentTimeMillis()
        return muted.filter { ends[it] == null || ends[it]!! > now }.toSet()
    }

    /** ChatNotifications.sounds: a JSON map kept as a string; {} when unreadable. */
    private fun sounds(context: Context): Map<String, String> {
        return try {
            val raw = prefs(context).getString(SOUNDS, null) ?: return emptyMap()
            val json = JSONObject(raw)
            val out = HashMap<String, String>()
            for (k in json.keys()) {
                val v = json.opt(k)
                if (v is String) out[k] = v
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // ---------------------------------------------------------- shared

    /**
     * TrulyFriends.labelOf as the background handler has it: the friend's
     * name from the list kept on the phone (getApplicationSupportDirectory
     * is the app's files folder), else "Truly member" (MemberName.of).
     */
    private fun labelOf(context: Context, userId: Long): String {
        try {
            val file = File(context.filesDir, "truly_friends.json")
            if (file.exists()) {
                val friends = JSONObject(file.readText()).optJSONArray("friends")
                if (friends != null) {
                    for (i in 0 until friends.length()) {
                        val f = friends.optJSONObject(i) ?: continue
                        if (f.optLong("userId", -1L) != userId) continue
                        val mine = text(f, "displayName").trim()
                        if (mine.isNotEmpty()) return mine
                        val name = text(f, "publicNickname").trim()
                        if (name.isNotEmpty()) return name
                        val pin = text(f, "publicPin").trim()
                        return if (pin.isEmpty()) "Truly member" else "Truly member $pin"
                    }
                }
            }
        } catch (e: Exception) {
            // Unreadable: no name.
        }
        return "Truly member"
    }

    /** A string field, "" when missing or JSON null (optString gives "null"). */
    private fun text(o: JSONObject, key: String): String {
        if (o.isNull(key)) return ""
        val v = o.opt(key)
        return v as? String ?: v.toString()
    }

    /** Written down for TrulyNotifications.shownNatively: "<tag> <ms>" lines. */
    private fun markShown(context: Context, tag: String) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val old = try {
            prefs.getString(SHOWN, null).orEmpty()
        } catch (e: ClassCastException) {
            ""
        }
        val kept = old.split('\n').filter {
            val parts = it.split(' ')
            val at = if (parts.size == 2) parts[1].toLongOrNull() else null
            at != null && now - at < rememberFor(parts[0]) && parts[0] != tag
        } + "$tag $now"
        prefs.edit().putString(SHOWN, kept.joinToString("\n")).commit()
    }

    /** A string list as shared_preferences keeps it; empty when missing, null when unreadable. */
    private fun readList(prefs: SharedPreferences, key: String): List<String>? {
        if (!prefs.contains(key)) return emptyList()
        return try {
            val raw = prefs.getString(key, null) ?: return emptyList()
            if (!raw.startsWith(LIST_PREFIX)) return null
            val array = JSONArray(raw.substring(LIST_PREFIX.length))
            List(array.length()) { array.optString(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The logo's pink, for the small icon (truly_one_app.dart's _logoColour). */
    const val LOGO_COLOUR = 0xFFD61FDB.toInt()

    private fun builder(context: Context, channel: String): Notification.Builder {
        val made = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return made.setColor(LOGO_COLOUR)
    }

    /** flutter_local_notifications' getLaunchIntent: the launcher's intent, its action set. */
    private fun launchIntent(context: Context, action: String): Intent {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent.setAction(action)
    }

    /** A tap on the notification: flutter_local_notifications' content intent. */
    private fun contentIntent(context: Context, id: Int, payload: String): PendingIntent {
        val intent = launchIntent(context, SELECT_NOTIFICATION)
            .putExtra(NOTIFICATION_ID, id)
            .putExtra(PAYLOAD, payload)
        return PendingIntent.getActivity(context, id, intent, immutable())
    }

    private fun actionExtras(intent: Intent, id: Int, actionId: String, payload: String) {
        intent.putExtra(NOTIFICATION_ID, id)
            .putExtra(NOTIFICATION_TAG, null as String?)
            .putExtra(ACTION_ID, actionId)
            .putExtra(CANCEL_NOTIFICATION, true)
            .putExtra(PAYLOAD, payload)
    }

    private fun immutable(): Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}
