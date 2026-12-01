package com.eza.hyperglow.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.DpSize
import kotlinx.coroutines.flow.collect
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldColors
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Miuix 0.9.5 的 state-based TextField 包装:保留应用现有的 value/onValueChange 用法,
 * 同时把输入过滤交给 [transform],避免过滤后父状态和输入框内容不一致。
 */
@Composable
internal fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    insideMargin: DpSize = TextFieldDefaults.InsideMargin,
    colors: TextFieldColors = TextFieldDefaults.textFieldColors(),
    label: String = "",
    useLabelAsPlaceholder: Boolean = false,
    enabled: Boolean = true,
    textStyle: TextStyle = MiuixTheme.textStyles.main,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    cursorBrush: Brush = SolidColor(MiuixTheme.colorScheme.primary),
    transform: (String) -> String = { it },
    onDone: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
) {
    val state = rememberTextFieldState(initialText = value)
    // 收集器只跟随 state 启动一次;外部 value/transform 通过 updatedState 读取最新值,
    // 避免父级每次重组都重启 snapshotFlow(每次重启都会重发当前文本)。
    val currentValue by rememberUpdatedState(value)
    val currentTransform by rememberUpdatedState(transform)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(value) {
        if (state.text.toString() != value) {
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { raw ->
            val accepted = currentTransform(raw)
            if (accepted != raw) {
                state.setTextAndPlaceCursorAtEnd(accepted)
            }
            if (accepted != currentValue) {
                currentOnValueChange(accepted)
            }
        }
    }

    val lineLimits = if (singleLine) {
        TextFieldLineLimits.SingleLine
    } else {
        TextFieldLineLimits.MultiLine(
            minHeightInLines = minLines,
            maxHeightInLines = maxLines
        )
    }
    val currentOnDone by rememberUpdatedState(onDone)
    val currentOnSearch by rememberUpdatedState(onSearch)
    val currentOnNext by rememberUpdatedState(onNext)
    val imeAction = keyboardOptions.imeAction
    val keyboardAction = remember(imeAction) {
        KeyboardActionHandler { performDefaultAction ->
            when (imeAction) {
                ImeAction.Done -> currentOnDone?.invoke() ?: performDefaultAction()
                ImeAction.Search -> currentOnSearch?.invoke() ?: performDefaultAction()
                ImeAction.Next -> currentOnNext?.invoke() ?: performDefaultAction()
                else -> performDefaultAction()
            }
        }
    }

    TextField(
        state = state,
        modifier = modifier,
        insideMargin = insideMargin,
        colors = colors,
        label = label,
        useLabelAsPlaceholder = useLabelAsPlaceholder,
        enabled = enabled,
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = keyboardAction,
        lineLimits = lineLimits,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        cursorBrush = cursorBrush,
    )
}
