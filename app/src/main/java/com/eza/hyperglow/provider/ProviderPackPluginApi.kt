/*
 * Copyright 2026 juren233 (HyperLyrics Enhanced)
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted for HyperGlow CN+ provider/ProviderPackPluginApi.kt. This project is distributed under GPL-3.0; this file
 * retains the original Apache-2.0 notice.
 */
/*
 * The Pack DEX deliberately contains no libxposed types; every Xposed call is owned by the
 * host in this module.
 */
package com.eza.hyperglow.provider

import android.app.Application
import java.lang.reflect.Executable

/** Entry point implemented by the class named in `manifest.json`'s `entryClass`. */
interface ProviderPackPlugin {
    fun install(host: ProviderPackHost)
}

/**
 * The limited surface a Provider Pack may use inside a target music app process.
 * Pack code is loaded with [InMemoryDexClassLoader][dalvik.system.InMemoryDexClassLoader] by the module
 * classloader, so all interfaces here resolve from the host APK.
 */
interface ProviderPackHost {
    val packageName: String
    val processName: String
    val pluginVersionCode: Int
    /** The target app's class loader captured from the package-loaded callback. */
    val targetClassLoader: ClassLoader

    /** Hooks one method/constructor. The callback runs in [XposedInterface exception-protective mode][io.github.libxposed.api.XposedInterface]. */
    fun hook(executable: Executable, hooker: ProviderPackHooker): ProviderPackHookHandle

    /** Hooks several methods with the same interceptor. */
    fun hookAll(
        executables: Collection<Executable>,
        hooker: ProviderPackHooker,
    ): List<ProviderPackHookHandle>

    /** The live target application, if the Application has already been created. */
    fun currentApplicationOrNull(): Application?

    /** Writes one line to the module log. */
    fun log(message: String)
}

fun interface ProviderPackHooker {
    fun intercept(call: ProviderPackCall): Any?
}

fun interface ProviderPackHookHandle {
    fun unhook()
}

/**
 * One intercepted invocation. Only valid during [ProviderPackHooker.intercept]; the host may
 * reuse the object, so packs must not retain it or use it across threads.
 */
interface ProviderPackCall {
    val executable: Executable
    val thisObject: Any?
    val args: List<Any?>
    fun proceed(): Any?
    fun proceed(newArgs: Array<out Any?>): Any?
    fun proceedWith(thisObject: Any): Any?
    fun proceedWith(thisObject: Any, newArgs: Array<out Any?>): Any?
}
