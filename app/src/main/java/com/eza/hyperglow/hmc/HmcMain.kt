package com.eza.hyperglow.hmc

import android.content.Context
import android.content.res.Resources
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.KeyguardManager
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * The slice of HyperMusicCover's Main the island sources reach. HMC keeps these on its app-wide
 * Main (card views, screen state, density); here each is answered from the arguments or the system
 * resources, so the island code stays untouched.
 *
 * The scene gates (can the row be shown, touched, morphed) are HMC's own rules and live in
 * [IslandScenePolicy]; this object only reads the scene for them.
 */
internal object HmcMain {
    const val TAG = "HmcIsland"

    /** HMC's app-wide context; the module's controllers own their hosts instead. */
    @JvmField
    @Volatile
    var sAppCtx: Context? = null

    /** The notification centre is expanded: HMC's header hide must step aside there. */
    @JvmField
    @Volatile
    var panelExpandedFlag = false

    /**
     * The keyguard's shade is expanded (the lock screen controller's own reading). Kept apart
     * from [panelExpandedFlag] because the centre's expansion is driven from the shade side and
     * the two must not overwrite each other; either one means "the centre is what is showing".
     */
    @JvmField
    @Volatile
    var shadeExpandedFlag = false

    /** The OEM media header our lock-screen controller last found. */
    @JvmField
    @Volatile
    var mediaHeaderView: View? = null

    /**
     * The island layout changed in a way the lyric block must follow: a media card opened or
     * folded, a focus notification came or went. The lock-screen controller re-runs its layout
     * (the lyric frames stop while paused, so nothing else would move the block).
     */
    @JvmField
    @Volatile
    var onIslandLayoutChanged: (() -> Unit)? = null

    @JvmStatic
    fun panelExpanded(): Boolean =
        HmcPanelState.expanded() || panelExpandedFlag || shadeExpandedFlag

    @JvmStatic
    fun miniPlayerMediaHeader(): View? = mediaHeaderView

    @JvmStatic
    fun miniPlayerMediaBg(header: View): View? = null

    @JvmStatic
    fun miniPairArt(): View? = mediaHeaderView?.let { h ->
        val id = h.resources.getIdentifier("album_art", "id", "com.android.systemui")
        if (id == 0) null else h.findViewById(id)
    }

    @JvmStatic
    fun miniPairTitle(): View? = mediaHeaderView?.let { h ->
        val id = h.resources.getIdentifier("header_title", "id", "com.android.systemui")
        if (id == 0) null else h.findViewById(id)
    }

    @JvmStatic
    fun miniPairArtist(): View? = mediaHeaderView?.let { h ->
        val id = h.resources.getIdentifier("header_artist", "id", "com.android.systemui")
        if (id == 0) null else h.findViewById(id)
    }

    /** The keyguard root HMC keeps; the module's controllers own their hosts instead. */
    @JvmField
    @Volatile
    var sContainer: View? = null

    @JvmStatic
    fun main(): Handler = Handler(Looper.getMainLooper())

    @JvmStatic
    fun appContext(): Context? = sAppCtx

    @JvmStatic
    fun density(): Float =
        sAppCtx?.resources?.displayMetrics?.density ?: Resources.getSystem().displayMetrics.density

    @JvmStatic
    fun screenOnCached(): Boolean = runCatching {
        sAppCtx?.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }.getOrDefault(true)

    /** Whether the lock screen is what is on the screen now (HMC: its clock container shown). */
    @JvmStatic
    fun onKeyguardNow(): Boolean = keyguardLocked()

    private const val BOUNCER_VIEW_ID = "keyguard_bouncer_container"
    private const val BOUNCER_RELOOK_MS = 1000L

    private var bouncerView: WeakReference<View>? = null
    private var bouncerLookedAt = 0L

    /**
     * The PIN pad is up. MIUI keeps its container INVISIBLE - not GONE - until the pad is
     * summoned, so isShown() is exactly "the pad is up". The view is kept rather than looked up
     * through the whole window each time, and looked up again only once the keyguard is rebuilt
     * - and on a build without it, at most once a second. Not found answers false: a build that
     * renamed it loses the gate, not the island.
     */
    @JvmStatic
    fun bouncerShown(): Boolean {
        var bouncer = bouncerView?.get()
        if (bouncer == null || !bouncer.isAttachedToWindow) {
            val now = SystemClock.uptimeMillis()
            if (now - bouncerLookedAt < BOUNCER_RELOOK_MS) return false
            bouncerLookedAt = now
            bouncer = findInIslandWindow(BOUNCER_VIEW_ID)
            bouncerView = bouncer?.let(::WeakReference)
        }
        return bouncer != null && bouncer.isShown
    }

    /** HMC's findSysuiView, for the island's own window only: by resource id, else by name. */
    private fun findInIslandWindow(id: String): View? {
        val root = MiniPlayerRuntime.currentRootView()?.rootView ?: return null
        return runCatching {
            val resId = root.resources.getIdentifier(id, "id", "com.android.systemui")
            (if (resId == 0) null else root.findViewById<View>(resId)) ?: findByName(root, id)
        }.getOrNull()
    }

    private fun findByName(view: View, name: String): View? {
        if (view.id != View.NO_ID) {
            val entry = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            if (entry == name) return view
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findByName(view.getChildAt(index), name)?.let { return it }
            }
        }
        return null
    }

    /** The scene the gates ask about, read at the moment of the question. */
    private fun scene(): IslandScene {
        val locked = keyguardLocked()
        return IslandScene(
            screenOn = screenOnCached(),
            keyguardShowing = locked,
            keyguardOnScreen = locked,
            bouncerUp = bouncerShown(),
            shadeOpen = panelExpanded(),
        )
    }

    // The gates are HyperMusicCover's Main with its cover scene left out (this module has no
    // cover). The rules are IslandScenePolicy's; only the readings are taken here.

    /**
     * HMC's miniPlayerCanShow. Its media-card term is not asked: the pill is what this lock
     * screen has instead of the OEM card, and the runtime never asks for a pill without a
     * session behind it.
     */
    @JvmStatic
    fun miniPlayerCanShow(): Boolean = IslandScenePolicy.canShow(scene())

    @JvmStatic
    fun miniPlayerIslandsCanShow(): Boolean = miniPlayerCanShow()

    @JvmStatic
    fun miniPlayerPresentable(): Boolean = IslandScenePolicy.presentable(scene())

    @JvmStatic
    fun miniPlayerIslandsPresentable(): Boolean = miniPlayerPresentable()

    /**
     * HMC reads the control centre off its own container view; here the shade state the module
     * already tracks stands in for it (HmcPanelState, MiniPlayerScene, the lyric surface).
     */
    @JvmStatic
    fun miniPlayerControlCenterUp(): Boolean = panelExpanded()

    @JvmStatic
    fun miniPlayerMorphAllowed(): Boolean =
        IslandScenePolicy.morphAllowed(scene(), Looper.myLooper() == Looper.getMainLooper())

    @JvmStatic
    fun miniPlayerMorphWhy(): String =
        "hmc-island: scene=${scene()} main=${Looper.myLooper() == Looper.getMainLooper()}"

    @JvmStatic
    fun keyguardLocked(): Boolean = runCatching {
        sAppCtx?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true
    }.getOrDefault(true)

    // HMC's cover scene / cover mode: not part of this module, so the island runs plain.
    @JvmStatic
    fun coverSceneActive(): Boolean = false
    @JvmStatic
    fun coverModeOn(): Boolean = false
    @JvmStatic
    fun miniPlayerSession(): MediaController? = null
    @JvmStatic
    fun miniPlayerMediaCardPresent(): Boolean = mediaHeaderView != null
    @JvmStatic
    fun miniPlayerEnterCover() {}
    @JvmStatic
    fun miniPlayerLeaveCover() {}
    @JvmStatic
    fun miniPlayerTurnScene(enter: Boolean) {}
    /**
     * HMC's full-screen AOD: the doze that keeps the row (MiniPlayerScene.fullScreenAodActive).
     * HMC first asks MIUI's full-AOD manager through an interface lookup and reads these two
     * settings only as its fallback; the lookup is not made here, the settings are read.
     */
    @JvmStatic
    fun fullAodOn(): Boolean = runCatching {
        val resolver = sAppCtx?.contentResolver ?: return false
        android.provider.Settings.Secure.getInt(resolver, "full_screen_aod_on", 0) == 1 &&
            android.provider.Settings.Secure.getInt(resolver, "full_screen_aod_support", 0) == 1
    }.getOrDefault(false)

    /** The media card's live top edge; the island does not read the OEM card here. */
    @JvmStatic
    fun liveMediaTop(): Float = Float.NaN

    /** The player the lock screen's card follows; the first playing session is the pick. */
    @JvmStatic
    fun pickController(ctx: Context): MediaController? = runCatching {
        val manager = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val sessions = manager.getActiveSessions(null)
        sessions.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: sessions.firstOrNull()
    }.getOrNull()

    /** HMC's global SystemUI view lookup. None here on purpose - callers fall back - because
     *  `mi_media_controls` is declared by three SystemUI layouts and whichever comes first in
     *  the tree need not be the lock screen's card (HMC's findLockScreenView note). */
    @JvmStatic
    fun findSysuiView(id: String): View? = null




    /** The card's own corner: HMC reads media_bg's outline, 24dp on this device. */
    @JvmStatic
    fun miniPlayerCardRadius(header: View): Float {
        val bg = runCatching {
            header.resources.getIdentifier("media_bg", "id", "com.android.systemui")
        }.getOrDefault(0)
        val view = if (bg != 0) header.findViewById<View>(bg) else null
        val radius = runCatching {
            val outline = android.graphics.Outline()
            (view ?: header).outlineProvider?.getOutline(view ?: header, outline)
            if (android.os.Build.VERSION.SDK_INT >= 30) outline.radius else 0f
        }.getOrDefault(0f)
        return if (radius > 0f) radius else 24f * density()
    }

    /** HMC reads the OEM artwork's clip; the 14dp fallback is what a bare view gets. */
    @JvmStatic
    fun coverMorphThumbnailRadius(): Float = 14f * density()

    @JvmStatic
    fun notificationRowRadius(view: View): Float = 24f * density()

    /** HMC's per-frame morph guard: the view is still attached and shown, and the lock screen
     *  is still what is on the screen. */
    @JvmStatic
    fun islandMorphStillEligible(v: View?): Boolean {
        val parent = v?.parent
        val current = scene()
        return IslandScenePolicy.morphStillEligible(
            scene = current,
            viewAttached = v?.isAttachedToWindow == true,
            parentShown = parent is View && parent.isShown,
        )
    }

    @JvmStatic
    fun morphGateWhy(v: View?): String =
        "attached=${v?.isAttachedToWindow} shown=${v?.isShown} scene=${scene()}"

}
