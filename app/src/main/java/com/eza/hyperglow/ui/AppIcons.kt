package com.eza.hyperglow.ui

import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album1
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.HomeButton
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Location
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Photos
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Sidebar
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * 0.9.5-rc03 移除了 legacy `miuix-icons`，这里把应用用到的图标集中映射到
 * `miuix-icons-symbol` 的可变符号，并转成旧代码需要的静态 [ImageVector]。
 */
internal object AppIcons {
    val ArrowRight: ImageVector = MiuixIcons.Symbol.ChevronForward.toImageVector()
    val Album: ImageVector = MiuixIcons.Symbol.Album1.toImageVector()
    val Back: ImageVector = MiuixIcons.Symbol.Back.toImageVector()
    val Close: ImageVector = MiuixIcons.Symbol.Close1.toImageVector()
    val Copy: ImageVector = MiuixIcons.Symbol.Copy.toImageVector()
    val ExpandMore: ImageVector = MiuixIcons.Symbol.ExpandMore1.toImageVector()
    val Home: ImageVector = MiuixIcons.Symbol.HomeButton.toImageVector()
    val Info: ImageVector = MiuixIcons.Symbol.Info.toImageVector()
    val Layers: ImageVector = MiuixIcons.Symbol.Layers.toImageVector()
    val Location: ImageVector = MiuixIcons.Symbol.Location.toImageVector()
    val Lock: ImageVector = MiuixIcons.Symbol.Lock.toImageVector()
    val Music: ImageVector = MiuixIcons.Symbol.Music1.toImageVector()
    val Notes: ImageVector = MiuixIcons.Symbol.Notes.toImageVector()
    val Photos: ImageVector = MiuixIcons.Symbol.Photos.toImageVector()
    val Refresh: ImageVector = MiuixIcons.Symbol.Refresh.toImageVector()
    val Search: ImageVector = MiuixIcons.Symbol.Search.toImageVector()
    val Settings: ImageVector = MiuixIcons.Symbol.Settings.toImageVector()
    val Sidebar: ImageVector = MiuixIcons.Symbol.Sidebar.toImageVector()
    val Theme: ImageVector = MiuixIcons.Symbol.Theme.toImageVector()
    val Tune: ImageVector = MiuixIcons.Symbol.Tune.toImageVector()
}
