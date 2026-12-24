package com.eza.hyperglow.hmc

import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The slice of HyperMusicCover's Xp the island sources reach: reflection and hooks. HMC owns a
 * generation-aware hook ledger; here HookRegistry is that ledger, and the module is the one the
 * island installer was given.
 */
internal object HmcXp {
    private const val TAG = "HmcIsland"

    @Volatile
    var module: XposedModule? = null

    private val methodCache = ConcurrentHashMap<Class<*>, List<Method>>()
    // Optional, not Field?: ConcurrentHashMap forbids null values, so caching a missing field
    // via getOrPut { ...getOrNull() } threw NPE from putIfAbsent (same bug as issue #276).
    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Field>>()

    @JvmStatic
    fun log(message: String) {
        HookLogger.w(TAG, message)
    }

    @JvmStatic
    fun d(message: String) {
        HookLogger.i(TAG, message)
    }

    @JvmStatic
    fun w(message: String) {
        HookLogger.w(TAG, message)
    }

    /** Non-null like HMC's: callers decide with runCatching whether a miss is fatal. */
    @JvmStatic
    fun findClass(name: String, loader: ClassLoader): Class<*> =
        Class.forName(name, false, loader)

    @JvmStatic
    fun hook(id: String, target: Executable, hooker: Hooker): HookHandle? {
        val module = module ?: return null
        return HookRegistry.hook(module, id, target, hooker)
    }

    /** Every declared overload of [name], id per overload (HMC's XposedBridge.hookAllMethods). */
    @JvmStatic
    fun hookAll(id: String, cls: Class<*>, name: String, hooker: Hooker) {
        val module = module ?: return
        var found = false
        for (m in cls.declaredMethods) {
            if (m.name != name) continue
            found = true
            HookRegistry.hook(module, id + "#" + signature(m), m, hooker)
        }
        if (!found) throw IllegalArgumentException("no method ${cls.name}.$name")
    }

    @JvmStatic
    fun slug(name: String): String {
        val b = StringBuilder(name.length + 8)
        for (c in name) {
            if (c.isUpperCase()) {
                if (b.isNotEmpty()) b.append('_')
                b.append(c.lowercaseChar())
            } else {
                b.append(c)
            }
        }
        return b.toString()
    }

    @JvmStatic
    fun signature(e: Executable): String =
        e.parameterTypes.joinToString(",") { it.simpleName }.ifEmpty { "()" }

    @JvmStatic
    fun getObjectField(obj: Any?, name: String): Any? {
        val found = findCachedField(obj, name) ?: return null
        return runCatching { found.get(obj) }.getOrNull()
    }

    @JvmStatic
    fun setObjectField(obj: Any?, name: String, value: Any?) {
        obj ?: return
        val field = findField(obj, name) ?: return
        runCatching { field.set(obj, value) }
    }

    @JvmStatic
    fun setBooleanField(obj: Any?, name: String, value: Boolean) {
        obj ?: return
        val field = findField(obj, name) ?: return
        runCatching { field.setBoolean(obj, value) }
    }

    @JvmStatic
    fun callMethod(owner: Any?, name: String, vararg args: Any?): Any? {
        owner ?: return null
        val methods = methodCache.getOrPut(owner.javaClass) { owner.javaClass.methods.toList() }
        val method = methods.firstOrNull {
            it.name == name && it.parameterCount == args.size
        } ?: return null
        runCatching { method.isAccessible = true }
        return runCatching { method.invoke(owner, *args) }.getOrNull()
    }

    @JvmStatic
    fun hookChain(id: String, cls: Class<*>, name: String, block: (Chain) -> Any?) {
        hookAll(id, cls, name, object : Hooker {
            override fun intercept(chain: Chain): Any? = block(chain)
        })
    }

    private fun findField(obj: Any?, name: String): Field? = findCachedField(obj, name)

    private fun findCachedField(obj: Any?, name: String): Field? {
        obj ?: return null
        var type: Class<*>? = obj.javaClass
        while (type != null && type != Any::class.java) {
            val current = type
            val found = fieldCache.getOrPut(current to name) {
                Optional.ofNullable(
                    runCatching {
                        current.getDeclaredField(name).apply { isAccessible = true }
                    }.getOrNull()
                )
            }.orElse(null)
            if (found != null) return found
            type = current.superclass
        }
        return null
    }
}
