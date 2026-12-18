package com.trulysuite.friends

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.pm.ShortcutManagerCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * Truly Suite Friends (the user asked, 2026-10-22: our flagship): no phone
 * code of its own. Everything is the packages' plugins (truly_account,
 * truly_notifications, truly_camera, truly_device...), none of which brings
 * an SMS or phone permission.
 *
 * One thing of its own (the user asked, 2026-10-24: a Truly call rings with
 * the app closed or away): opened by a call's notification (its full-screen
 * intent, Answer or a tap; flutter_local_notifications' "payload" or
 * "actionId" starting "call:"), the app shows over the lock screen and turns
 * the screen on, as a calling app's call screen does. Only then: the Dart
 * side turns it off again when the call is over ([CHANNEL]
 * `overLockScreen`), so the app is never left open over the lock screen.
 */
class MainActivity : FlutterActivity() {
    /**
     * Where the share just received was aimed (the user asked, 2026-10-28:
     * friends and Truly Broadcast right in Android's share sheet): a sharing
     * shortcut's id, or [ShareShortcuts.BROADCAST_ID] when shared to the
     * "Truly Broadcast" entry (the ShareToBroadcast alias); null when Truly
     * One itself was picked. Noted before receive_sharing_intent hands the
     * share to Dart, which asks for it once ("takeShareTarget").
     */
    private var shareTarget: String? = null

    /** A shortcut tapped on the app icon's long-press, until Dart takes it. */
    private var openShortcut: String? = null

    private var shortcutsChannel: MethodChannel? = null

    /**
     * A trulyone:// link that opened the app (the user asked, 2026-11-22:
     * trulysuite.com's "Open in Truly One": trulyone://add/T401,
     * trulyone://join?code=...), until Dart takes it ([LINKS_CHANNEL]
     * "takeLink"; one arriving later is handed over as "link"). Only Truly
     * One's manifest claims the scheme; in Truly Suite Chat none comes.
     */
    private var openLink: String? = null

    private var linksChannel: MethodChannel? = null

    /**
     * A Truly call (the user asked, 2026-10-28): its ongoing-call service
     * (TrulyCallService) and picture-in-picture, over [TrulyCallService.CHANNEL].
     */
    private var callChannel: MethodChannel? = null

    /**
     * Picture-in-picture allowed now (a connected video call, its call screen
     * showing), and the shape of their picture.
     */
    private var pipAllowed = false
    private var pipWidth = 9
    private var pipHeight = 16

    override fun onCreate(savedInstanceState: Bundle?) {
        noteShare(intent)
        super.onCreate(savedInstanceState)
        if (isCall(intent)) overLockScreen(true)
    }

    override fun onNewIntent(intent: Intent) {
        noteShare(intent)
        super.onNewIntent(intent)
        if (isCall(intent)) overLockScreen(true)
        if (intent.action == ShareShortcuts.OPEN_ACTION) {
            val id = openShortcut
            openShortcut = null
            if (id != null) shortcutsChannel?.invokeMethod("open", id)
        }
        val link = openLink
        val links = linksChannel
        if (link != null && links != null && isLink(intent)) {
            openLink = null
            links.invokeMethod("link", link)
        }
        // The ongoing call's notification tapped: back to the call screen.
        if (intent.action == TrulyCallService.ACTION_OPEN) callChannel?.invokeMethod("open", null)
    }

    /**
     * Home (or Recents) during a video call, before Android 12: into
     * picture-in-picture here. Android 12 and later do it by themselves
     * (setAutoEnterEnabled, [applyPip]).
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!pipAllowed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try {
            enterPictureInPictureMode(pipParams())
        } catch (e: Exception) {
            Log.w("TrulyCall", "picture-in-picture: $e")
        }
    }

    /** In or out of picture-in-picture: the call screen shows only their picture, or all of itself again. */
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        callChannel?.invokeMethod("pipChanged", isInPictureInPictureMode)
    }

    /**
     * Gone for good (not just turned): the app's engine, and so the call, go
     * with it, so its service and notification go too.
     */
    override fun onDestroy() {
        if (!isChangingConfigurations) {
            if (TrulyCallService.dart === callChannel) TrulyCallService.dart = null
            TrulyCallService.stop(applicationContext)
        }
        super.onDestroy()
    }

    private fun setPip(allowed: Boolean, width: Int, height: Int) {
        pipAllowed = allowed
        if (width > 0 && height > 0) {
            pipWidth = width
            pipHeight = height
        }
        applyPip()
    }

    /** Android 12 and later: into picture-in-picture by itself on Home while allowed. */
    private fun applyPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            setPictureInPictureParams(pipParams())
        } catch (e: Exception) {
            Log.w("TrulyCall", "picture-in-picture params: $e")
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(pipRatio())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(pipAllowed)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    /** Their picture's shape, kept within what Android allows (1:2.39 to 2.39:1). */
    private fun pipRatio(): Rational {
        val ratio = (pipWidth.coerceAtLeast(1).toDouble() / pipHeight.coerceAtLeast(1).toDouble())
            .coerceIn(1 / 2.38, 2.38)
        return Rational((ratio * 1000).toInt().coerceAtLeast(1), 1000)
    }

    /** The call over while in picture-in-picture: the small window goes. */
    private fun leavePip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            moveTaskToBack(false)
        }
    }

    private fun noteShare(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                shareTarget =
                    if (intent.component?.className?.endsWith(".ShareToBroadcast") == true) {
                        ShareShortcuts.BROADCAST_ID
                    } else {
                        intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
                    }
            }
            ShareShortcuts.OPEN_ACTION -> openShortcut = intent.getStringExtra(ShareShortcuts.EXTRA_ID)
        }
        if (isLink(intent)) openLink = intent.dataString
    }

    private fun isLink(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_VIEW && intent?.data?.scheme == LINK_SCHEME

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        // Truly One's sharing shortcuts (ShareShortcuts): published off the
        // main thread (pictures are decoded), answered on it.
        shortcutsChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, ShareShortcuts.CHANNEL).also {
            it.setMethodCallHandler { call, result ->
                when (call.method) {
                    "publish" -> {
                        val items = (call.arguments as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
                        val context = applicationContext
                        val main = Handler(Looper.getMainLooper())
                        Thread {
                            val done = try {
                                ShareShortcuts.publish(context, items)
                            } catch (e: Exception) {
                                false
                            }
                            main.post { result.success(done) }
                        }.start()
                    }
                    "used" -> {
                        (call.arguments as? String)?.let {
                            try {
                                ShareShortcuts.reportUsed(applicationContext, it)
                            } catch (e: Exception) {
                                // Nothing to rank.
                            }
                        }
                        result.success(null)
                    }
                    "clear" -> {
                        try {
                            ShareShortcuts.clear(applicationContext)
                        } catch (e: Exception) {
                            // None there.
                        }
                        result.success(null)
                    }
                    "takeShareTarget" -> {
                        result.success(shareTarget)
                        shareTarget = null
                    }
                    "takeOpen" -> {
                        result.success(openShortcut)
                        openShortcut = null
                    }
                    else -> result.notImplemented()
                }
            }
        }
        linksChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, LINKS_CHANNEL).also {
            it.setMethodCallHandler { call, result ->
                when (call.method) {
                    "takeLink" -> {
                        result.success(openLink)
                        openLink = null
                    }
                    else -> result.notImplemented()
                }
            }
        }
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "overLockScreen" -> {
                    overLockScreen(call.arguments == true)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
        // A Truly call going on (the user asked, 2026-10-28): its service and
        // notification, and picture-in-picture (call_service_link.dart).
        callChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, TrulyCallService.CHANNEL).also { channel ->
            TrulyCallService.dart = channel
            channel.setMethodCallHandler { call, result ->
                when (call.method) {
                    "update" -> {
                        (call.arguments as? Map<*, *>)?.let { TrulyCallService.update(applicationContext, it) }
                        result.success(null)
                    }
                    "picture" -> {
                        TrulyCallService.picture(call.arguments as? ByteArray)
                        result.success(null)
                    }
                    "stop" -> {
                        TrulyCallService.stop(applicationContext)
                        setPip(false, 0, 0)
                        leavePip()
                        result.success(null)
                    }
                    "pip" -> {
                        val args = call.arguments as? Map<*, *>
                        setPip(
                            args?.get("allowed") == true,
                            (args?.get("width") as? Number)?.toInt() ?: 0,
                            (args?.get("height") as? Number)?.toInt() ?: 0,
                        )
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
        }
        // The battery card's channel ("trulysuite/battery": Unrestricted,
        // its settings, the charge) is truly_battery's plugin since
        // 2026-11-09, so Truly Locate asks the same way.
    }

    private fun isCall(intent: Intent?): Boolean =
        intent?.getStringExtra("payload")?.startsWith("call:") == true ||
            intent?.getStringExtra("actionId")?.startsWith("call:") == true

    private fun overLockScreen(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        } else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (on) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    companion object {
        const val CHANNEL = "trulysuite/lock_screen"

        /** trulyone:// links to Dart (truly_one's TrulyOneLinks). */
        const val LINKS_CHANNEL = "trulysuite/links"

        /** The scheme Truly One's manifest claims (Truly Suite Chat's does not). */
        const val LINK_SCHEME = "trulyone"
    }
}
