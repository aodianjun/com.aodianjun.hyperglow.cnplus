package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import com.eza.hyperglow.root.HookLogger
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * The islands' glass, copied from HyperMusicCover's `MiniPlayerRuntime.material` plus the
 * `island_recipe_v2/...GLASS_DARK` recipes it recorded on this build (202602260):
 *
 * 1. `NotificationUtil.applyContainerViewBlur` + `View.setMiGlassBlurRadius` +
 *    `MiuiBlurUtils.setMiBlurWinType` on the pill's own container.
 * 2. On the material `ImageView`: `MiGlassCompat.setMiViewMaterialTypeCompat(0)`,
 *    `NotificationUtil.applyElementViewBlend(...)`, `...Compat(1)`,
 *    `MiGlassCompat.setMiGlassCompat(view, KEYGUARD_GLASS)`.
 *
 * The recipes are the two "OnKeyguard" ones (media view and notification row): the same glass
 * parameters, different blend colours. Without the island the module falls back to HMC's plain
 * `0x9E1F2324` plate.
 */
internal object IslandGlass {

    private const val TAG = "IslandGlass"
    private const val CLS_GLASS = "com.miui.systemui.util.MiGlassCompat"
    private const val CLS_NOTIFICATION_UTIL =
        "com.android.systemui.statusbar.notification.utils.NotificationUtil"
    private const val CLS_BLUR = "miuix.core.util.MiuiBlurUtils"

    /** The 42 parameters recorded for both keyguard islands (`...GLASS_DARK`). */
    private val KEYGUARD_GLASS = floatArrayOf(
        0f, 2f, 0.3f, 0.4f, 0.15f, 1.4f, 0.08f, 0.2f, 0.6f, 1f, 0.03f, 1f, 1f, 1f,
        0.15f, 0.15f, 0.4f, 1.2f, 1f, 72f, 3.8f, 80f, 1000f, 1f, 0.8f, -0.4f, 0.6f,
        -0.8f, 1.3f, 0.6f, 0.8f, 1.15f, 3f, 2.4f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f
    )

    /** `media:MediaViewGlassOnKeyguardEffect/GLASS_DARK`. */
    private val MEDIA_BLEND = intArrayOf(-8750470, 100, -15568128, 106, 2046820352, 3)

    /** `NotificationRowGlassOnKeyguardEffect/GLASS_DARK`. */
    private val ROW_BLEND = intArrayOf(-9211021, 107, -15560960, 106)

    private val blendMedia = ConcurrentHashMap<Class<*>, Method>()
    private val blendRow = ConcurrentHashMap<Class<*>, Method>()
    private val blendContainer = ConcurrentHashMap<Class<*>, Method>()
    private val setType = ConcurrentHashMap<Class<*>, Method>()
    private val setGlass = ConcurrentHashMap<Class<*>, Method>()

    private val logged = java.util.Collections.synchronizedSet(HashSet<Boolean>())

    /** Returns true when the real glass went on; false leaves the plain fallback plate. */
    fun apply(material: ImageView, container: View, media: Boolean): Boolean {
        val ctx: Context = material.context
        val ok = runCatching {
            val loader = ctx.classLoader
            val glass = Class.forName(CLS_GLASS, false, loader)
            val util = Class.forName(CLS_NOTIFICATION_UTIL, false, loader)
            val type = setType.getOrPut(glass) {
                glass.getMethod(
                    "setMiViewMaterialTypeCompat",
                    Int::class.javaPrimitiveType, View::class.java
                )
            }
            type.invoke(null, 0, material)
            if (media) {
                val blend = blendMedia.getOrPut(util) {
                    util.getMethod(
                        "applyElementViewBlend",
                        Context::class.java, View::class.java,
                        Boolean::class.javaPrimitiveType, IntArray::class.java,
                        Boolean::class.javaPrimitiveType
                    )
                }
                blend.invoke(null, ctx, material, false, MEDIA_BLEND, false)
            } else {
                val blend = blendRow.getOrPut(util) {
                    util.getMethod(
                        "applyElementViewBlend",
                        Context::class.java, View::class.java,
                        Boolean::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                }
                blend.invoke(
                    null, ctx, material, false,
                    ROW_BLEND[0], ROW_BLEND[1], ROW_BLEND[2], ROW_BLEND[3], false
                )
            }
            type.invoke(null, 1, material)
            val compat = setGlass.getOrPut(glass) {
                glass.getMethod("setMiGlassCompat", View::class.java, FloatArray::class.java)
            }
            compat.invoke(null, material, KEYGUARD_GLASS)

            val blur = blendContainer.getOrPut(util) {
                util.getMethod(
                    "applyContainerViewBlur",
                    Context::class.java, View::class.java,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
            }
            blur.invoke(null, ctx, container, 0, 0, false)
            val res = ctx.resources
            val small = res.getDimensionPixelSize(
                res.getIdentifier(
                    "notification_glass_small_blur_max_radius", "dimen", "com.android.systemui"
                )
            )
            val big = res.getDimensionPixelSize(
                res.getIdentifier(
                    "notification_glass_big_blur_max_radius", "dimen", "com.android.systemui"
                )
            )
            View::class.java.getMethod(
                "setMiGlassBlurRadius",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).invoke(container, small, big)
            runCatching {
                Class.forName(CLS_BLUR, false, loader)
                    .getMethod("setMiBlurWinType", View::class.java)
                    .invoke(null, container)
            }
            true
        }.getOrElse { error ->
            HookLogger.w(TAG, "island glass unavailable, plain plate instead", error)
            false
        }
        if (!ok) {
            material.setImageDrawable(GradientDrawable().apply { setColor(0x9E1F2324.toInt()) })
        } else if (logged.add(media)) {
            HookLogger.w(TAG, "glass applied media=$media")
        }
        return ok
    }
}
