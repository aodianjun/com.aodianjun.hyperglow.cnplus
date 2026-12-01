package com.eza.hyperglow.ui

import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 对话框统一入口:玻璃材质开启且 backdrop 可用时走 [GlassDialog](材质沿用项目的
 * 四套玻璃与压暗调参),否则保持原来的 [WindowDialog] 窗口实现。
 *
 * 调用点的参数集合与 WindowDialog 一致(title/summary/show/motion),便于逐处替换。
 */
@Composable
internal fun AppDialog(
    onDismissRequest: () -> Unit,
    title: String? = null,
    summary: String? = null,
    show: Boolean = true,
    motion: DialogMotion = appDialogMotion,
    content: @Composable () -> Unit,
) {
    val glassStyle = rememberAppGlassComponentStyle()
    val backdrop = LocalAppLayerBackdrop.current
    if (glassStyle != null && backdrop != null) {
        GlassDialog(
            onDismissRequest = onDismissRequest,
            show = show,
            backdrop = backdrop,
            title = title,
            summary = summary,
            material = glassStyle.material,
            stroke = glassStyle.stroke,
            content = content
        )
    } else {
        WindowDialog(
            show = show,
            title = title,
            summary = summary,
            motion = motion,
            onDismissRequest = onDismissRequest,
            content = content
        )
    }
}
