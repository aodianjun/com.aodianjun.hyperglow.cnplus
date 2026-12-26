package com.eza.hyperglow.hmc

import android.hardware.display.DisplayManager
import android.os.Handler
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.Choreographer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.view.View
import android.view.ViewTreeObserver
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The slice of HyperMusicCover's Gen that the island sources reach: frame callbacks and display
 * listeners. HMC posts through its app's main handler; here the Choreographer and the caller's
 * handler are used directly.
 */
internal object HmcGen {
    private val main = Handler(android.os.Looper.getMainLooper())

    @JvmStatic
    fun handler(): Handler = main

    @JvmStatic
    fun post(r: Runnable): Boolean = main.post(r)

    @JvmStatic
    fun postDelayed(r: Runnable, ms: Long): Boolean = main.postDelayed(r, ms)

    @JvmStatic
    fun removeCallbacks(r: Runnable) {
        main.removeCallbacks(r)
    }

    @JvmStatic
    fun executor(name: String, priority: Int, keepAlive: Boolean): java.util.concurrent.ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { this.priority = priority }
        }

    @JvmStatic
    fun live(): Boolean = true

    @JvmStatic
    fun attachState(view: View, listener: View.OnAttachStateChangeListener) {
        view.addOnAttachStateChangeListener(listener)
    }

    @JvmStatic
    fun unattachState(view: View, listener: View.OnAttachStateChangeListener?) {
        listener ?: return
        view.removeOnAttachStateChangeListener(listener)
    }

    @JvmStatic
    fun weakAttachState(view: View, listener: View.OnAttachStateChangeListener) {
        view.addOnAttachStateChangeListener(listener)
    }

    @JvmStatic
    fun receiver(ctx: Context, r: BroadcastReceiver, f: IntentFilter): Intent? =
        runCatching { ctx.registerReceiver(r, f) }.getOrNull()

    @JvmStatic
    fun receiver(ctx: Context, r: BroadcastReceiver, f: IntentFilter, flags: Int): Intent? =
        runCatching { ctx.registerReceiver(r, f, flags) }.getOrNull()

    @JvmStatic
    fun receiver(
        ctx: Context,
        r: BroadcastReceiver,
        f: IntentFilter,
        permission: String?,
        handler: Handler?
    ): Intent? = runCatching { ctx.registerReceiver(r, f, permission, handler) }.getOrNull()

    @JvmStatic
    fun ownView(host: View, view: View) {}

    @JvmStatic
    fun activeSessionsListener(
        manager: MediaSessionManager,
        listener: MediaSessionManager.OnActiveSessionsChangedListener,
        handler: Handler
    ) {
        manager.addOnActiveSessionsChangedListener(listener, null, handler)
    }

    @JvmStatic
    fun unactiveSessionsListener(
        manager: MediaSessionManager,
        listener: MediaSessionManager.OnActiveSessionsChangedListener
    ) {
        manager.removeOnActiveSessionsChangedListener(listener)
    }

    @JvmStatic
    fun sessionCallback(controller: MediaController, listener: MediaController.Callback, handler: Handler) {
        controller.registerCallback(listener, handler)
    }

    @JvmStatic
    fun unsessionCallback(controller: MediaController, listener: MediaController.Callback) {
        controller.unregisterCallback(listener)
    }

    @JvmStatic
    fun unprefListener(prefs: android.content.SharedPreferences, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @JvmStatic
    fun prefListener(prefs: android.content.SharedPreferences, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    @JvmStatic
    fun observer(
        cr: android.content.ContentResolver,
        uri: android.net.Uri,
        descendants: Boolean,
        observer: android.database.ContentObserver
    ) {
        cr.registerContentObserver(uri, descendants, observer)
    }

    @JvmStatic
    fun unlayoutChange(v: View, listener: View.OnLayoutChangeListener) {
        v.removeOnLayoutChangeListener(listener)
    }

    @JvmStatic
    fun removeCallbacksOn(v: View, r: Runnable) {
        v.removeCallbacks(r)
    }

    @JvmStatic
    fun postOnAnimation(v: View, r: Runnable) {
        v.postOnAnimation(r)
    }

    @JvmStatic
    fun layoutChange(v: View, listener: View.OnLayoutChangeListener) {
        v.addOnLayoutChangeListener(listener)
    }

    @JvmStatic
    fun handlerThread(name: String, priority: Int): android.os.HandlerThread =
        android.os.HandlerThread(name, priority).apply { start() }

    fun frame(cb: Choreographer.FrameCallback) {
        Choreographer.getInstance().postFrameCallback(cb)
    }

    @JvmStatic
    fun unframe(cb: Choreographer.FrameCallback?) {
        if (cb != null) Choreographer.getInstance().removeFrameCallback(cb)
    }

    @JvmStatic
    fun preDraw(view: View, listener: ViewTreeObserver.OnPreDrawListener) {
        view.viewTreeObserver.addOnPreDrawListener(listener)
    }

    @JvmStatic
    fun unpreDraw(view: View, listener: ViewTreeObserver.OnPreDrawListener) {
        runCatching { view.viewTreeObserver.removeOnPreDrawListener(listener) }
    }

    @JvmStatic
    fun displayListener(dm: DisplayManager, l: DisplayManager.DisplayListener, handler: Handler) {
        dm.registerDisplayListener(l, handler)
    }

    @JvmStatic
    fun undisplayListener(dm: DisplayManager, l: DisplayManager.DisplayListener) {
        dm.unregisterDisplayListener(l)
    }
}

/** A named section in a system trace (perfetto); free when none is recording. */
internal inline fun <T> traced(name: String, block: () -> T): T {
    android.os.Trace.beginSection(name)
    try {
        return block()
    } finally {
        android.os.Trace.endSection()
    }
}
