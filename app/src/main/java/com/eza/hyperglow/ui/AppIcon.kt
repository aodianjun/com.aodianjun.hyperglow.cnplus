package com.eza.hyperglow.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.LocalContentColor

/**
 * 可变字重 symbol 的通用渲染入口。
 *
 * 字重由 [weight] 驱动并做弹簧动画；只在绘制期读取动画值，连续变字重不会逐帧重组。
 * 需要强调/选中态时直接改 [weight]（例如 [SymbolWeights.Regular] →
 * [SymbolWeights.Medium]），无需替换图标资源。
 */
@Composable
internal fun AppIcon(
    symbol: VariableSymbol,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    weight: Float = SymbolWeights.Regular,
) {
    val animatedWeight = animateFloatAsState(
        targetValue = weight,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "appIconWeight"
    )
    Icon(
        painter = rememberSymbolPainter(
            symbol = symbol,
            weight = { animatedWeight.value }
        ),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint
    )
}
