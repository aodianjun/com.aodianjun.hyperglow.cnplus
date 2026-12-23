package com.eza.hyperglow.hmc

import android.content.Context
import android.graphics.drawable.Drawable

/** 通知未带图标时回落到应用图标,避免通知胶囊/胶囊小岛左侧图标空白。 */
internal fun fallbackAppIcon(context: Context, packageName: String?): Drawable? {
    val pkg = packageName?.takeIf { it.isNotBlank() } ?: return null
    return runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
}

/**
 * The picture a notification island should show. [LockIslands.groupedNote] hands the multi-app
 * stack an [AppsIcon], whose draw() is a deliberate no-op for the super-island path; here it
 * must resolve to a real app icon or the small island / note pill is an empty glass circle.
 */
internal fun noteDisplayIcon(context: Context, note: LockIslands.Note): Drawable? {
    val icon = note.icon
    if (icon is AppsIcon) {
        return icon.icons.firstOrNull { it != null } ?: fallbackAppIcon(context, note.pkg)
    }
    return icon ?: fallbackAppIcon(context, note.pkg)
}
