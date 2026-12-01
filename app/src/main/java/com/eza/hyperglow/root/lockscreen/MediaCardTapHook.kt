package com.eza.hyperglow.root.lockscreen

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import com.eza.hyperglow.root.HookLogger
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * The media card's title as a play/pause button, on the lock screen only.
 *
 * A touch listener, not an OnClickListener: the card is the same view in the notification
 * shade, and replacing its click would lose whatever the OEM bound there. While the keyguard is
 * locked the listener owns the whole gesture on the title; while it is not, every event falls
 * through to the OEM's own handling.
 *
 * HyperMusicCover takes this at the window's dispatch because the title view is wider than its
 * words; this first cut keeps it on the view, with a touch-slop and hold-time check so a scroll
 * ending over the title does not toggle playback.
 *
 * The card is found by the OEM's own ids (`mi_media_controls`, `header_title`); a build that
 * renames them logs once and leaves the card alone.
 */
internal object MediaCardTapHook {

    private const val TAG = "MediaCardTap"
    private const val SYSUI = "com.android.systemui"

    private val armed = Collections.synchronizedMap(WeakHashMap<View, Boolean>())
    @Volatile private var loggedMissing = false

    fun arm(root: View, onToggle: () -> Unit) {
        val card = findCard(root) ?: return
        val titleId = id(root, "header_title")
        if (titleId == 0) {
            if (!loggedMissing) {
                loggedMissing = true
                HookLogger.w(TAG, "media card title id missing; title tap unavailable")
            }
            return
        }
        val title = card.findViewById<TextView>(titleId) ?: return
        if (armed.containsKey(title)) return
        armed[title] = true
        title.setOnTouchListener(TitleTouch(title, onToggle))
        HookLogger.i(TAG, "media card title tap armed")
    }

    /** The OEM media card in this view tree, or null. Used by the island gesture. */
    fun findCard(root: View): View? {
        val cardId = id(root, "mi_media_controls")
        if (cardId == 0) {
            if (!loggedMissing) {
                loggedMissing = true
                HookLogger.w(TAG, "media card id missing; title tap unavailable")
            }
            return null
        }
        return root.findViewById(cardId)
    }

    private class TitleTouch(
        private val title: TextView,
        private val onToggle: () -> Unit,
    ) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(title.context).scaledTouchSlop.toFloat()
        private var downAt = 0L
        private var downX = 0f
        private var downY = 0f

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (!keyguardLocked(v.context)) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = SystemClock.uptimeMillis()
                    downX = event.x
                    downY = event.y
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val brief = SystemClock.uptimeMillis() - downAt < TAP_MS
                    val inside = abs(event.x - downX) <= slop && abs(event.y - downY) <= slop
                    if (brief && inside) onToggle()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> return true
                else -> return true
            }
        }
    }

    private fun id(root: View, name: String): Int =
        root.resources.getIdentifier(name, "id", SYSUI)

    private fun keyguardLocked(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
    }.getOrDefault(false)

    private const val TAP_MS = 500L
}
