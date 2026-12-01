package com.eza.hyperglow.hmc

import android.content.Context
import android.content.res.Resources
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.app.KeyguardManager
import android.os.PowerManager
import android.view.View

/**
 * The slice of HyperMusicCover's Main the island sources reach. HMC keeps these on its app-wide
 * Main (card views, screen state, density); here each is answered from the arguments or the
 * system resources, so the island code stays untouched.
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

    @JvmStatic
    fun onKeyguardNow(): Boolean = keyguardLocked()

    @JvmStatic
    fun bouncerShown(): Boolean = false

    @JvmStatic
    fun miniPlayerCanShow(): Boolean = true

    @JvmStatic
    fun miniPlayerIslandsCanShow(): Boolean = true

    @JvmStatic
    fun miniPlayerPresentable(): Boolean = true

    @JvmStatic
    fun miniPlayerIslandsPresentable(): Boolean = true

    @JvmStatic
    fun miniPlayerControlCenterUp(): Boolean = false

    @JvmStatic
    fun miniPlayerMorphAllowed(): Boolean = true

    @JvmStatic
    fun miniPlayerMorphWhy(): String = "hmc-island: always allowed here"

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
    @JvmStatic
    fun fullAodOn(): Boolean = false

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

    /** HMC's global SystemUI view lookup; none here, callers fall back. */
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

    /** HMC's per-frame morph guard: the view is still attached, shown and on the lock screen. */
    @JvmStatic
    fun islandMorphStillEligible(v: View?): Boolean {
        if (v == null || !v.isAttachedToWindow) return false
        val p = v.parent
        return p is View && p.isShown
    }

    @JvmStatic
    fun morphGateWhy(v: View?): String = "attached=${v?.isAttachedToWindow} shown=${v?.isShown}"

}
