package com.trulysuite.friends

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/**
 * Truly One's people right in Android's share sheet (the user asked,
 * 2026-10-28): the friends last chatted with (then groups) and "Broadcast to
 * your friends", as Android's sharing shortcuts. Long-lived dynamic
 * shortcuts whose categories match res/xml/shortcuts.xml's share targets;
 * Android orders the row itself by use, which [reportUsed] feeds (each line
 * sent, each broadcast posted). The Dart side (lib/services/
 * share_shortcuts.dart) says who, over MainActivity's [CHANNEL].
 *
 * Their ids, in the order the user set (2026-10-28): `self_device` (Yourself,
 * On This Device), `self_all` (Yourself, To Your Other Devices),
 * [BROADCAST_ID], then `chat_u<id>` (a friend) and `chat_g<id>` (a group).
 * A share made to one comes to MainActivity with that id in
 * ShortcutManagerCompat.EXTRA_SHORTCUT_ID; the same shortcut tapped on the
 * app icon's long-press opens MainActivity with [OPEN_ACTION].
 */
object ShareShortcuts {
    const val CHANNEL = "trulysuite/share_shortcuts"
    const val OPEN_ACTION = "com.trulysuite.friends.OPEN_SHORTCUT"
    const val EXTRA_ID = "shortcut"
    const val BROADCAST_ID = "broadcast"

    /** Yourself's On This Device (kept on this phone only) and To Your Other Devices. */
    private const val THIS_DEVICE_ID = "self_device"
    private const val ALL_DEVICES_ID = "self_all"

    /** The share targets' categories, as res/xml/shortcuts.xml names them. */
    private const val CHAT_CATEGORY = "com.trulysuite.friends.category.SHARE_CHAT"
    private const val BROADCAST_CATEGORY = "com.trulysuite.friends.category.SHARE_BROADCAST"

    /**
     * Copy (the user asked, 2026-11-03): truly_share_copy's CopyActivity as a
     * sharing shortcut too, so it shows in the share sheet's top row with an
     * icon of its own (the Truly "t" with a copy badge), beside the app row's
     * "Copy · Truly", which Android draws with the app's icon. Always there,
     * after Broadcast; not on the app icon's long-press.
     */
    private const val COPY_ID = "copy"
    private const val COPY_CATEGORY = "com.trulysuite.friends.category.SHARE_COPY"
    private const val TRULY_MAGENTA = 0xFFC21CDA.toInt()

    /** An icon's side in pixels: an adaptive icon's 108dp, of which the middle 72dp shows. */
    private const val SIZE = 216

    /** Behind initials, picked by the shortcut's id so a person keeps theirs. */
    private val COLOURS = intArrayOf(
        0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(), 0xFFE53935.toInt(),
        0xFF00897B.toInt(), 0xFFF4511E.toInt(), 0xFF3949AB.toInt(), 0xFF6D4C41.toInt(),
    )
    private const val BROADCAST_COLOUR = 0xFFFF6F00.toInt()
    private const val YOURSELF_COLOUR = 0xFF546E7A.toInt()

    /**
     * Publishes [items] ({id, label, icon: picture bytes or null}), the first
     * kept when Android allows fewer; the ones no longer there (unfriended,
     * blocked, gone quiet) are taken away. False when Android refused
     * (rate-limited while the app is in the background).
     */
    fun publish(context: Context, items: List<Map<*, *>>): Boolean {
        val max = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context).coerceAtLeast(1)
        val built = items.mapIndexedNotNull { rank, item -> build(context, item, rank) }.toMutableList()
        // Copy right after Broadcast (else after Yourself), always kept.
        val after = built.indexOfFirst { it.id == BROADCAST_ID }
            .takeIf { it >= 0 } ?: built.indexOfLast { it.id.startsWith("self_") }
        built.add((after + 1).coerceIn(0, built.size), copyShortcut(context, after + 1))
        val shortcuts = built.take(max)
        val keep = shortcuts.map { it.id }.toSet()
        val gone = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.filter { it !in keep }
        if (gone.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, gone)
        return ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }

    /** [id] used: Android ranks it higher in the share sheet. */
    fun reportUsed(context: Context, id: String) {
        ShortcutManagerCompat.reportShortcutUsed(context, id)
    }

    /** Signed out: every one taken away, cached ones too. */
    fun clear(context: Context) {
        val ids = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        if (ids.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
    }

    private fun build(context: Context, item: Map<*, *>, rank: Int): ShortcutInfoCompat? {
        val id = item["id"] as? String ?: return null
        val label = (item["label"] as? String)?.trim().orEmpty().ifEmpty { return null }
        val broadcast = id == BROADCAST_ID
        val icon = when (id) {
            BROADCAST_ID -> symbolIcon(context, R.drawable.ic_megaphone, BROADCAST_COLOUR)
            THIS_DEVICE_ID -> symbolIcon(context, R.drawable.ic_this_device, YOURSELF_COLOUR)
            ALL_DEVICES_ID -> symbolIcon(context, R.drawable.ic_all_devices, YOURSELF_COLOUR)
            else -> personIcon(id, label, item["icon"] as? ByteArray)
        }
        val open = Intent(context, MainActivity::class.java)
            .setAction(OPEN_ACTION)
            .putExtra(EXTRA_ID, id)
        val builder = ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(icon)
            .setIntent(open)
            .setLongLived(true)
            .setRank(rank)
            .setCategories(setOf(if (broadcast) BROADCAST_CATEGORY else CHAT_CATEGORY))
        // A friend is a person to Android (a conversation shortcut).
        if (id.startsWith("chat_u")) {
            builder.setPerson(Person.Builder().setName(label).setKey(id).setIcon(icon).build())
        }
        return builder.build()
    }

    /** The Copy shortcut: shares go to CopyActivity (res/xml/shortcuts.xml). */
    private fun copyShortcut(context: Context, rank: Int): ShortcutInfoCompat {
        // A tap outside the share sheet (none: it is kept off the launcher)
        // would open the app.
        val open = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        return ShortcutInfoCompat.Builder(context, COPY_ID)
            // "Copy to Clipboard" (the user chose it, 2026-11-03).
            .setShortLabel("Copy to Clipboard")
            .setLongLabel("Copy to Clipboard")
            .setIcon(copyIcon(context))
            .setIntent(open)
            .setLongLived(true)
            .setRank(rank)
            .setCategories(setOf(COPY_CATEGORY))
            .setExcludedFromSurfaces(ShortcutInfoCompat.SURFACE_LAUNCHER)
            .build()
    }

    /**
     * The Truly "t" (the app icon's own layers) with a copy badge at the
     * lower right: two sheets, white on Truly's magenta, ringed in white.
     */
    private fun copyIcon(context: Context): IconCompat {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        for (layer in intArrayOf(R.drawable.ic_launcher_background, R.drawable.ic_launcher_foreground)) {
            ContextCompat.getDrawable(context, layer)?.let {
                it.setBounds(0, 0, SIZE, SIZE)
                it.draw(canvas)
            }
        }
        // The badge, inside the middle 72dp that always shows.
        val cx = SIZE * 0.66f
        val cy = SIZE * 0.66f
        val r = SIZE * 0.15f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, r + SIZE * 0.018f, paint)
        paint.color = TRULY_MAGENTA
        canvas.drawCircle(cx, cy, r, paint)
        val u = r / 30f
        val corner = 3f * u
        // The sheet behind: an outline.
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3.4f * u
        canvas.drawRoundRect(cx - 13f * u, cy - 15f * u, cx + 5f * u, cy + 7f * u, corner, corner, paint)
        // The sheet in front: filled, set off from the one behind.
        paint.color = TRULY_MAGENTA
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(cx - 9f * u, cy - 9f * u, cx + 15f * u, cy + 17f * u, corner, corner, paint)
        paint.color = Color.WHITE
        canvas.drawRoundRect(cx - 6f * u, cy - 6f * u, cx + 12f * u, cy + 14f * u, corner, corner, paint)
        return IconCompat.createWithAdaptiveBitmap(bitmap)
    }

    /** Their picture filling the part that shows, else their initials on a colour. */
    private fun personIcon(id: String, label: String, bytes: ByteArray?): IconCompat {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val photo = bytes?.let { decode(it) }
        if (photo != null) {
            val side = minOf(photo.width, photo.height)
            val left = (photo.width - side) / 2
            val top = (photo.height - side) / 2
            val src = Rect(left, top, left + side, top + side)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            // The whole square first, for a phone whose mask reaches further
            // out, then the picture over the middle that always shows.
            canvas.drawBitmap(photo, src, Rect(0, 0, SIZE, SIZE), paint)
            val inset = SIZE * 16 / 108
            canvas.drawBitmap(photo, src, Rect(inset, inset, SIZE - inset, SIZE - inset), paint)
            photo.recycle()
        } else {
            canvas.drawColor(COLOURS[Math.floorMod(id.hashCode(), COLOURS.size)])
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = SIZE * 0.24f
                typeface = Typeface.DEFAULT_BOLD
            }
            val y = SIZE / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(initials(label), SIZE / 2f, y, paint)
        }
        return IconCompat.createWithAdaptiveBitmap(bitmap)
    }

    /** A white symbol (a vector in res/drawable) on [colour]: the megaphone, a phone, devices. */
    private fun symbolIcon(context: Context, symbol: Int, colour: Int): IconCompat {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(colour)
        ContextCompat.getDrawable(context, symbol)?.let {
            val side = SIZE * 36 / 108
            val start = (SIZE - side) / 2
            it.setBounds(start, start, start + side, start + side)
            it.draw(canvas)
        }
        return IconCompat.createWithAdaptiveBitmap(bitmap)
    }

    /** Up to two letters: the first of the first two words. */
    private fun initials(label: String): String {
        val words = label.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val letters = words.take(2).joinToString("") {
            it.substring(0, it.offsetByCodePoints(0, 1)).uppercase()
        }
        return letters.ifEmpty { "?" }
    }

    /** A picture's bytes, made small enough first; null when not a picture. */
    private fun decode(bytes: ByteArray): Bitmap? =
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIZE) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) {
            null
        }
}
