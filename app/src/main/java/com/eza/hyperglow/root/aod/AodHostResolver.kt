package com.eza.hyperglow.root.aod

import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.symbols.SymbolResolver
import com.eza.hyperglow.root.utils.PlatformVersion
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * Resolves the Xiaomi AOD root host class.
 *
 * HyperOS 3 / early HyperOS 4 declare it as `com.miui.aod.AODView`. Some HyperOS 4 builds move
 * the host to a different class (the capability census saw aod/doze classes without AODView);
 * the fixed name then disables AOD surface, position, brightness, lifetime, wake and display
 * hooks at once. Keep the exact name first and, only when it is missing on HyperOS 4+, fall back
 * to a structural match in the AOD dex: a concrete ViewGroup declaring attach/detach methods
 * and carrying `mTableModeContainer` (or an AODView/AODRoot-style class name).
 *
 * The resolved class is cached per class loader and shared by [AodSurfaceHook] and
 * [com.eza.hyperglow.root.capability.XiaomiCapabilityResolver] so the hook and the capability
 * probe always agree on which host is active.
 */
internal object AodHostResolver {
    private const val TAG = "AodHostResolver"
    private const val FEATURE_ID = "aod-host"
    private const val EXACT_CLASS = "com.miui.aod.AODView"
    private const val TABLE_MODE_CONTAINER_FIELD = "mTableModeContainer"
    private const val CENSUS_LIMIT = 80

    private val resolved = Collections.synchronizedMap(
        WeakHashMap<ClassLoader, WeakReference<Class<*>>>()
    )
    private val missing = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    fun resolve(classLoader: ClassLoader): Class<*>? {
        resolved[classLoader]?.get()?.let { return it }
        if (missing.contains(classLoader)) return null
        val exact = SymbolResolver.resolveClass(classLoader, FEATURE_ID, EXACT_CLASS)
        if (exact != null) {
            resolved[classLoader] = WeakReference(exact)
            return exact
        }
        // OS3 does not have a relocated host; don't spend a DexKit scan on it.
        if (!PlatformVersion.isHyperOs4OrNewer) {
            missing.add(classLoader)
            return null
        }
        // ClassLoaderHooker calls this for every dynamic loader SystemUI creates (hundreds on
        // boot). Only a loader that can actually see the AOD package deserves a DexKit census;
        // otherwise a single boot would run hundreds of identical scans and log floods.
        if (!looksLikeAodLoader(classLoader)) {
            missing.add(classLoader)
            return null
        }
        val fallback = findByStructure(classLoader)
        if (fallback == null) {
            missing.add(classLoader)
            return null
        }
        resolved[classLoader] = WeakReference(fallback)
        HookLogger.i(
            TAG,
            "AOD host resolved structurally: ${fallback.name} " +
                "loader=${classLoader.javaClass.simpleName}"
        )
        return fallback
    }

    private fun looksLikeAodLoader(classLoader: ClassLoader): Boolean =
        AOD_LOADER_MARKERS.any { marker ->
            runCatching { Class.forName(marker, false, classLoader) }.isSuccess
        }

    private val AOD_LOADER_MARKERS = arrayOf(
        "com.miui.aod.AODApplication",
        "com.miui.aod.DozeHost",
        "com.miui.aod.AODUpdatePositionController",
        "com.miui.aod.doze.DozeMachine"
    )

    private fun findByStructure(classLoader: ClassLoader): Class<*>? {
        val names = runCatching {
            SymbolResolver.classNamesContaining(classLoader, "aod", CENSUS_LIMIT)
        }.getOrDefault(emptyList())
        val candidates = ArrayList<Class<*>>()
        for (name in names) {
            val cls = runCatching { Class.forName(name, false, classLoader) }.getOrNull() ?: continue
            if (isAodHostCandidate(cls)) candidates += cls
        }
        return candidates.firstOrNull { hasFieldNamed(it, TABLE_MODE_CONTAINER_FIELD) }
            ?: candidates.firstOrNull {
                it.simpleName.contains("AODView", ignoreCase = true) ||
                    it.simpleName.contains("AODRoot", ignoreCase = true)
            }
    }

    /** Structural predicate, exposed for JVM tests. */
    internal fun isAodHostCandidate(cls: Class<*>): Boolean {
        if (!ViewGroup::class.java.isAssignableFrom(cls)) return false
        if (cls.isInterface || Modifier.isAbstract(cls.modifiers)) return false
        val methods = cls.declaredMethods
        if (methods.none { it.name == "onAttachedToWindow" && it.parameterCount == 0 }) return false
        if (methods.none { it.name == "onDetachedFromWindow" && it.parameterCount == 0 }) return false
        if (hasFieldNamed(cls, TABLE_MODE_CONTAINER_FIELD)) return true
        val name = cls.simpleName
        return name.contains("AODView", ignoreCase = true) ||
            name.contains("AODRoot", ignoreCase = true)
    }

    private fun hasFieldNamed(cls: Class<*>, name: String): Boolean {
        var type: Class<*>? = cls
        while (type != null && type != Any::class.java) {
            if (type.declaredFields.any { it.name == name }) return true
            type = type.superclass
        }
        return false
    }
}
