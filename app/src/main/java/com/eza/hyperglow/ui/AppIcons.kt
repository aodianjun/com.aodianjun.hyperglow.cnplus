package com.eza.hyperglow.ui

import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.SmartAlbum
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore
import top.yukonga.miuix.kmp.icon.symbol.HomeButton
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Location
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Music
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Photos
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Sidebar
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * 0.9.5-rc03 移除了 legacy `miuix-icons`，这里把应用用到的图标集中映射到
 * `miuix-icons-symbol` 的可变符号。普通图标走 [AppIcon]，按需在绘制期调整字重；
 * 只有强制要求 [ImageVector] 的 API（底栏/GlassNavigationBar）才用 [AppIcons] 的静态快照。
 */
internal object AppSymbols {
    val ArrowRight: VariableSymbol = MiuixIcons.Symbol.ChevronForward
    val Album: VariableSymbol = MiuixIcons.Symbol.SmartAlbum
    val Back: VariableSymbol = MiuixIcons.Symbol.Back
    val Close: VariableSymbol = MiuixIcons.Symbol.Close
    val Copy: VariableSymbol = MiuixIcons.Symbol.Copy
    val ExpandMore: VariableSymbol = MiuixIcons.Symbol.ExpandMore
    val Home: VariableSymbol = MiuixIcons.Symbol.HomeButton
    val Info: VariableSymbol = MiuixIcons.Symbol.Info
    val Layers: VariableSymbol = MiuixIcons.Symbol.Layers
    val Location: VariableSymbol = MiuixIcons.Symbol.Location
    val Lock: VariableSymbol = MiuixIcons.Symbol.Lock
    val Music: VariableSymbol = MiuixIcons.Symbol.Music
    val Notes: VariableSymbol = MiuixIcons.Symbol.Notes
    val Photos: VariableSymbol = MiuixIcons.Symbol.Photos
    val Refresh: VariableSymbol = MiuixIcons.Symbol.Refresh
    val Search: VariableSymbol = MiuixIcons.Symbol.Search
    val Settings: VariableSymbol = MiuixIcons.Symbol.Settings
    val Sidebar: VariableSymbol = MiuixIcons.Symbol.Sidebar
    val Theme: VariableSymbol = MiuixIcons.Symbol.Theme
    val Tune: VariableSymbol = MiuixIcons.Symbol.Tune
}

/** 兼容只接受 [ImageVector] 的 Miuix 组件；其他场景请直接用 [AppIcon]/[AppSymbols]。 */
internal object AppIcons {
    val ArrowRight: ImageVector = AppSymbols.ArrowRight.toImageVector()
    val Album: ImageVector = AppSymbols.Album.toImageVector()
    val Back: ImageVector = AppSymbols.Back.toImageVector()
    val Close: ImageVector = AppSymbols.Close.toImageVector()
    val Copy: ImageVector = AppSymbols.Copy.toImageVector()
    val ExpandMore: ImageVector = AppSymbols.ExpandMore.toImageVector()
    val Home: ImageVector = AppSymbols.Home.toImageVector()
    val Info: ImageVector = AppSymbols.Info.toImageVector()
    val Layers: ImageVector = AppSymbols.Layers.toImageVector()
    val Location: ImageVector = AppSymbols.Location.toImageVector()
    val Lock: ImageVector = AppSymbols.Lock.toImageVector()
    val Music: ImageVector = AppSymbols.Music.toImageVector()
    val Notes: ImageVector = AppSymbols.Notes.toImageVector()
    val Photos: ImageVector = AppSymbols.Photos.toImageVector()
    val Refresh: ImageVector = AppSymbols.Refresh.toImageVector()
    val Search: ImageVector = AppSymbols.Search.toImageVector()
    val Settings: ImageVector = AppSymbols.Settings.toImageVector()
    val Sidebar: ImageVector = AppSymbols.Sidebar.toImageVector()
    val Theme: ImageVector = AppSymbols.Theme.toImageVector()
    val Tune: ImageVector = AppSymbols.Tune.toImageVector()
}
