package com.eza.hyperglow.root.lockscreen

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.symbols.SymbolResolver
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

/**
 * What the row does with the gestures the router takes: whether a sideways pull belongs to the
 * islands, which one is the small circle, and what a tap on it means.
 *
 * HyperMusicCover's rule ("sideways on a row of islands, the pull is the islands'; alone, it is
 * a skip") lives behind [rowGesturesActive].
 */
internal interface IslandRowHost {
    fun rowGesturesActive(): Boolean
    fun isSmallIsland(view: View): Boolean
    fun onIslandTap(view: View)
    fun onRowSwipeStart()
    fun onRowSwipeMove(dx: Float)
    fun onRowSwipeEnd(dx: Float, vx: Float, cancelled: Boolean)
    /** The notification island is expanded as the OEM list. */
    fun notesExpanded(): Boolean
    fun notesAreaContains(rawX: Float, rawY: Float): Boolean
    fun onNotesPullUp()
    fun onNotesPullDown()
}

/**
 * Routes a gesture that starts on the music island from the shade window's dispatch.
 *
 * A clickable view added over the keyguard swallows its ACTION_DOWN, and swipe-to-unlock is a
 * drag that begins with exactly that DOWN - the same reason HyperMusicCover's LockTaps and
 * MiniPlayerRuntime hook `NotificationShadeWindowView.dispatchTouchEvent` instead of a child.
 * When the DOWN lands inside the pill the whole gesture is handed to it and consumed; every
 * other gesture proceeds untouched.
 *
 * [routing] must be set on the DOWN that is taken: without it the pill saw its DOWN but never
 * the UP, so every tap (the play/pause button above all) did nothing and a swipe starting on
 * the pill was left to the keyguard half way through.
 *
 * The notification disc is the second island in the same row, so it is routed too: a sideways
 * pull on either of them is the row's (when there are two), a tap on the small circle hands it
 * the big place.
 */
internal object IslandTouchRouter {

    private const val FEATURE_ID = "island-touch"
    private const val TAG = "IslandTouch"
    private const val CLS_SHADE = "com.android.systemui.shade.NotificationShadeWindowView"

    @Volatile private var target: WeakReference<HmcMiniPlayerView>? = null
    @Volatile private var notes: WeakReference<View>? = null
    @Volatile private var rowHost: IslandRowHost? = null

    /**
     * The expanded media card, when it is the pill's card. A downward drag on it folds it back
     * into the pill. The card belongs to the OEM notification stack, whose own drag handling
     * wins over a child OnTouchListener; routing at the window dispatch is the only reliable
     * place (HMC's CardTouch does the same).
     */
    @Volatile private var cardProvider: (() -> View?)? = null

    @Volatile private var onCardCollapse: (() -> Unit)? = null

    /** The pill a touch can belong to; null takes it out of the route. */
    fun bind(view: HmcMiniPlayerView?) {
        target = view?.let(::WeakReference)
    }

    /** The notification disc beside the pill; it is an island of the same row. */
    fun bindNotes(view: View?) {
        notes = view?.let(::WeakReference)
    }

    fun bindRow(host: IslandRowHost?) {
        rowHost = host
    }

    fun bindCard(provider: (() -> View?)?, onCollapse: (() -> Unit)?) {
        cardProvider = provider
        onCardCollapse = onCollapse
    }


    private fun viewRect(view: View): String {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return "${loc[0]},${loc[1]}..${loc[0] + view.width},${loc[1] + view.height}" +
            " vis=${view.visibility} alpha=${view.alpha}"
    }

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val cls = SymbolResolver.resolveClass(classLoader, FEATURE_ID, CLS_SHADE)
        if (cls == null) {
            HookLogger.w(TAG, "shade window unresolved: $CLS_SHADE")
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == "dispatchTouchEvent" && it.parameterCount == 1 &&
                it.parameterTypes[0] == MotionEvent::class.java
        }
        if (method == null) {
            HookLogger.w(TAG, "no dispatchTouchEvent(MotionEvent) on $CLS_SHADE")
            return
        }
        HookRegistry.hook(module, FEATURE_ID, method, RouteHooker)
        HookLogger.w(TAG, "shade dispatch touch router installed")
    }

    private fun route(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val pill = target?.get()
        val note = notes?.get()

        if (action == MotionEvent.ACTION_DOWN) {
            cardRouting = false
            cardConsumed = false
            cardView = null
            routing = false
            routedPill = null
            routedNotes = null
            rowDrag = false
            slopPassed = false
            downX = event.rawX
            downY = event.rawY
            velocity?.recycle()
            velocity = null
            if (pill != null && pill.containsRaw(event.rawX, event.rawY)) {
                routing = true
                handledDownTime = event.downTime
                routedPill = pill
                velocity = VelocityTracker.obtain().apply { addMovement(event) }
                HookLogger.w(TAG, "down on pill ${event.rawX.toInt()},${event.rawY.toInt()}")
                return pill.handleTouch(action, event.rawX, event.rawY, event.eventTime)
            }
            if (pill != null || note != null) {
                val loc = IntArray(2)
                pill?.getLocationOnScreen(loc)
                HookLogger.w(
                    TAG,
                    "down missed ${event.rawX.toInt()},${event.rawY.toInt()} " +
                        "pill=${if (pill == null) "null" else "${loc[0]},${loc[1]} " +
                            "${pill.width}x${pill.height} vis=${pill.visibility} " +
                            "attached=${pill.isAttachedToWindow}"} " +
                        "notes=${note?.let { "${it.visibility}/${it.width}x${it.height}" }}"
                )
            }
            if (note != null && containsWithin(
                    note, event.rawX, event.rawY, 10f * note.resources.displayMetrics.density
                )
            ) {
                routing = true
                handledDownTime = event.downTime
                routedNotes = note
                velocity = VelocityTracker.obtain().apply { addMovement(event) }
                HookLogger.w(TAG, "down on notes ${event.rawX.toInt()},${event.rawY.toInt()}")
                return true
            }
            val card = cardProvider?.invoke()
            if (card != null && containsRaw(card, event.rawX, event.rawY)) {
                // Take the DOWN: leaving it to MIUI let the stack claim the gesture with its
                // own swipe-dismiss, and the card flew to the top before folding. Taps are
                // replayed to the card on UP instead (2026-11-28).
                cardRouting = true
                cardView = WeakReference(card)
                cardDownX = event.rawX
                cardDownY = event.rawY
                cardSlop = ViewConfiguration.get(card.context).scaledTouchSlop.toFloat()
                HookLogger.w(
                    TAG,
                    "card down watching ${event.rawX.toInt()},${event.rawY.toInt()} " +
                        "rect=${viewRect(card)}"
                )
                return false
            }
            if (card != null) {
                HookLogger.w(
                    TAG,
                    "card down outside ${event.rawX.toInt()},${event.rawY.toInt()} " +
                        "rect=${viewRect(card)}"
                )
            }
            val host = rowHost
            if (host != null && host.notesExpanded() &&
                host.notesAreaContains(event.rawX, event.rawY)
            ) {
                // Only watch: the list must scroll. A long downward pull that ends folds it
                // back into the notification island (HMC folds the stack the same way).
                notesPullWatch = true
                notesPullDownY = event.rawY
                notesPullDownX = event.rawX
                HookLogger.w(TAG, "notes list pull watch ${event.rawX.toInt()},${event.rawY.toInt()}")
            }
            return false
        }

        if (notesPullWatch) {
            when (action) {
                MotionEvent.ACTION_MOVE -> return false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = event.rawX - notesPullDownX
                    val dy = event.rawY - notesPullDownY
                    notesPullWatch = false
                    val d = target?.get()?.resources?.displayMetrics?.density ?: 3f
                    if (action == MotionEvent.ACTION_UP && dy > NOTES_PULL_DP * d &&
                        kotlin.math.abs(dy) > kotlin.math.abs(dx)
                    ) {
                        rowHost?.onNotesPullDown()
                    }
                    return false
                }
            }
            return false
        }

        if (cardRouting) {
            when (action) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - cardDownX
                    val dy = event.rawY - cardDownY
                    // Take every downward move from the first pixel: MIUI saw the DOWN and a
                    // tap still reaches it (no move consumed), but a downward drag never
                    // becomes its swipe-dismiss. Upward moves stay untouched - the keyguard's
                    // swipe-up to unlock must keep working (2026-11-28).
                    if (!cardConsumed && dy > 2f && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                        cardConsumed = true
                    }
                    if (cardConsumed) {
                        // HMC's card drag is a finger-followed morph, not a threshold switch:
                        // the card goes with the finger (rubbered) and either lands in the pill
                        // or springs back. One owner - this route; the card's own listener is
                        // not set any more, so nothing fights the stack's layout.
                        cardView?.get()?.let { card ->
                            val travel = (dy - cardSlop).coerceAtLeast(0f)
                            card.translationY = travel * 0.8f
                            card.alpha = 1f - (travel / card.height.coerceAtLeast(1))
                                .coerceIn(0f, 1f) * 0.25f
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dy = event.rawY - cardDownY
                    val card = cardView?.get()
                    val density = card?.resources?.displayMetrics?.density ?: 3f
                    val trigger = action == MotionEvent.ACTION_UP && cardConsumed &&
                        dy > maxOf(CARD_COLLAPSE_DP * cardSlop, CARD_COLLAPSE_MIN_DP * density)
                    cardRouting = false
                    cardConsumed = false
                    cardView = null
                            card?.let {
                        if (trigger) {
                            onCardCollapse?.invoke()
                        } else {
                            it.animate().translationY(0f).alpha(1f).setDuration(140L).start()
                        }
                    }
                    if (trigger) return true
                }
            }
            return false
        }

        if (!routing) return false
        return continueGesture(event)
    }

    /** The routed gesture's MOVE/UP half, shared by the window hook and the views' own listeners. */
    private fun continueGesture(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val routed = routedPill
        val routedNote = routedNotes
        val tracker = velocity
        when (action) {
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                val ctx = routed?.context ?: routedNote?.context
                val slop = ctx?.let { ViewConfiguration.get(it).scaledTouchSlop.toFloat() } ?: 8f
                if (!slopPassed && kotlin.math.hypot(dx, dy) > slop) {
                    slopPassed = true
                    val host = rowHost
                    if (host != null && host.rowGesturesActive() &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy)
                    ) {
                        rowDrag = true
                        // The pill hears no more of it: its own sideways pull is a skip, and
                        // this one is the row's.
                        routed?.handleTouch(
                            MotionEvent.ACTION_CANCEL, event.rawX, event.rawY, event.eventTime
                        )
                        host.onRowSwipeStart()
                        HookLogger.w(TAG, "row swipe start dx=${dx.toInt()} dy=${dy.toInt()}")
                    }
                }
                if (rowDrag) {
                    rowHost?.onRowSwipeMove(dx)
                    return true
                }
                if (routed != null) {
                    return routed.handleTouch(action, event.rawX, event.rawY, event.eventTime)
                }
                // The disc has no gesture grammar of its own yet: the pull is watched only.
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker?.addMovement(event)
                val dx = event.rawX - downX
                val cancelled = action == MotionEvent.ACTION_CANCEL
                if (rowDrag) {
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    HookLogger.w(
                        TAG,
                        "row swipe end dx=${dx.toInt()} vx=${vx.toInt()} cancelled=$cancelled"
                    )
                    rowHost?.onRowSwipeEnd(dx, vx, cancelled)
                    routed?.handleTouch(
                        MotionEvent.ACTION_CANCEL, event.rawX, event.rawY, event.eventTime
                    )
                    endRoute()
                    return true
                }
                if (routed != null) {
                    val host = rowHost
                    if (!cancelled && !slopPassed && host != null &&
                        host.rowGesturesActive() && host.isSmallIsland(routed)
                    ) {
                        // A tap on the small circle hands it the big place (HMC's
                        // selectSmallIsland), not a play/pause.
                        host.onIslandTap(routed)
                        routed.handleTouch(
                            MotionEvent.ACTION_CANCEL, event.rawX, event.rawY, event.eventTime
                        )
                    } else {
                        routed.handleTouch(action, event.rawX, event.rawY, event.eventTime)
                    }
                    endRoute()
                    return true
                }
                if (routedNote != null) {
                    val dy = event.rawY - downY
                    val dx = event.rawX - downX
                    val density = routedNote.resources.displayMetrics.density
                    if (!cancelled && -dy >= NOTES_PULL_DP * density &&
                        kotlin.math.abs(dy) > kotlin.math.abs(dx)
                    ) {
                        // Pull up on the notification disc: the OEM rows come out of it.
                        rowHost?.onNotesPullUp()
                    } else if (!cancelled && !slopPassed) {
                        rowHost?.onIslandTap(routedNote)
                    }
                    endRoute()
                    return true
                }
                endRoute()
                return true
            }
        }
        return false
    }

    /**
     * The same gesture when the window's dispatch is not the one that sees it (the keyguard's
     * magazine theme can route touches through a modal window): the island views install this
     * as their own listener. A DOWN already taken by the window hook is not taken twice.
     */
    fun handleDirect(view: View, event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (event.downTime == handledDownTime) return true
            handledDownTime = event.downTime
            cardRouting = false
            cardConsumed = false
            rowDrag = false
            slopPassed = false
            downX = event.rawX
            downY = event.rawY
            velocity?.recycle()
            velocity = VelocityTracker.obtain().apply { addMovement(event) }
            routing = true
            routedPill = view as? HmcMiniPlayerView
            routedNotes = if (routedPill == null) view else null
            routedPill?.handleTouch(action, event.rawX, event.rawY, event.eventTime)
            return true
        }
        if (!routing) return false
        return continueGesture(event)
    }

    /** Sends this view's touches through the island gesture machine, bypassing the window hook. */
    fun attach(view: View?) {
        view?.setOnTouchListener { v, event ->
            handleDirect(v, event)
            true
        }
    }

    private fun endRoute() {
        routing = false
        rowDrag = false
        slopPassed = false
        routedPill = null
        routedNotes = null
        velocity?.recycle()
        velocity = null
    }

    private fun containsRaw(view: View, rawX: Float, rawY: Float): Boolean =
        containsWithin(view, rawX, rawY, 0f)

    /** [slop]: HMC's small island takes a tap a little outside its circle (smallIslandAt). */
    private fun containsWithin(view: View, rawX: Float, rawY: Float, slop: Float): Boolean {
        if (view.visibility != View.VISIBLE || !view.isAttachedToWindow ||
            view.width <= 0 || view.height <= 0
        ) {
            return false
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] - slop && rawX < loc[0] + view.width + slop &&
            rawY >= loc[1] - slop && rawY < loc[1] + view.height + slop
    }

    @Volatile private var routing = false
    @Volatile private var cardRouting = false
    @Volatile private var cardConsumed = false
    @Volatile private var cardDownX = 0f
    @Volatile private var cardDownY = 0f
    @Volatile private var cardSlop = 8f
    /** Downward travel that folds the card back into the pill, in touch slops and at least dp. */
    private const val CARD_COLLAPSE_DP = 3f
    private const val CARD_COLLAPSE_MIN_DP = 72f
    /** A vertical pull on the notification island/list commits past this. */
    private const val NOTES_PULL_DP = 64f

    private var routedPill: HmcMiniPlayerView? = null
    private var routedNotes: View? = null
    private var rowDrag = false
    private var slopPassed = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null
    /** The card the current downward drag belongs to. */
    private var cardView: WeakReference<View>? = null
    private var notesPullWatch = false
    private var notesPullDownX = 0f
    private var notesPullDownY = 0f
    /** The last DOWN taken, so the window hook and a view listener never both take it. */
    private var handledDownTime = 0L

    private object RouteHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val event = chain.args.firstOrNull() as? MotionEvent ?: return chain.proceed()
            if (route(event)) return true
            if (event.actionMasked == MotionEvent.ACTION_DOWN) routing = false
            return chain.proceed()
        }
    }
}
