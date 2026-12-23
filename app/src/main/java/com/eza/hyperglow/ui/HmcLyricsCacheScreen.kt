package com.eza.hyperglow.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eza.hyperglow.R
import com.eza.hyperglow.hmc.lyrics.HmcLyricsCache
import com.eza.hyperglow.hmc.lyrics.HmcLyricsCacheEntry
import com.eza.hyperglow.hmc.lyrics.HmcLyricsCacheLimits
import com.eza.hyperglow.hmc.lyrics.HmcLyricsCacheSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * HMC 在线取词缓存管理页：列出持久缓存（歌名/歌手/来源/大小/时间/命中次数），
 * 可单条删除、一键全清，并调整条数上限（超出按最久未用淘汰）。
 */
@Composable
internal fun HmcLyricsCacheScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf(0) }
    var entries by remember { mutableStateOf<List<HmcLyricsCacheEntry>?>(null) }
    var totalBytes by remember { mutableStateOf(0L) }
    var totalCount by remember { mutableStateOf(0) }
    var limit by remember { mutableStateOf(HmcLyricsCacheLimits.DEFAULT_MAX_ENTRIES) }
    var detailEntry by remember { mutableStateOf<HmcLyricsCacheEntry?>(null) }
    var showClearAll by remember { mutableStateOf(false) }
    var showLimitDialog by remember { mutableStateOf(false) }

    LaunchedEffect(revision) {
        entries = null
        val snapshot = withContext(Dispatchers.IO) {
            Triple(
                HmcLyricsCache.listEntries(context),
                HmcLyricsCache.totalBytes(context),
                HmcLyricsCacheSettings.readMaxEntries(context)
            )
        }
        entries = snapshot.first
        totalBytes = snapshot.second
        limit = snapshot.third
        totalCount = snapshot.first.size
    }

    Scaffold(
        containerColor = appSurfaceColor(),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.hmc_cache_title),
                onBack = onBack
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 12.dp,
                bottom = innerPadding.calculateBottomPadding() + 20.dp
            )
        ) {
            item {
                Text(
                    stringResource(R.string.hmc_cache_total, totalCount, formatBytes(totalBytes), limit),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                )
            }

            item {
                SettingsCard {
                    ArrowPreference(
                        title = stringResource(R.string.hmc_cache_limit_title),
                        summary = stringResource(R.string.hmc_cache_limit_summary, limit),
                        onClick = { showLimitDialog = true }
                    )
                }
            }

            val current = entries
            when {
                current == null -> {
                    item {
                        Text(
                            stringResource(R.string.about_content_loading),
                            fontSize = 14.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp)
                        )
                    }
                }
                current.isEmpty() -> {
                    item {
                        SettingsCard {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                                Text(
                                    stringResource(R.string.hmc_cache_empty),
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                            }
                        }
                    }
                }
                else -> {
                    item { SmallTitle(text = stringResource(R.string.plugin_cache_section_entries)) }
                    items(current, key = { it.playbackKey }) { entry ->
                        SettingsCard {
                            ArrowPreference(
                                title = hmcCacheEntryTitle(entry),
                                summary = hmcCacheEntrySummary(entry),
                                onClick = { detailEntry = entry }
                            )
                        }
                    }
                    item {
                        SettingsCard {
                            ArrowPreference(
                                title = stringResource(R.string.plugin_cache_clear_all),
                                summary = formatBytes(totalBytes),
                                onClick = { showClearAll = true }
                            )
                        }
                    }
                }
            }
        }
    }

    detailEntry?.let { entry ->
        AppDialog(
            motion = appDialogMotion,
            title = hmcCacheEntryTitle(entry),
            summary = hmcCacheEntrySummary(entry),
            show = true,
            onDismissRequest = { detailEntry = null }
        ) {
            Column(Modifier.dialogScrollable()) {
                CacheDetailLine(
                    stringResource(R.string.hmc_cache_field_artist),
                    entry.artist.ifBlank { "—" }
                )
                if (entry.album.isNotBlank()) {
                    CacheDetailLine(stringResource(R.string.hmc_cache_field_album), entry.album)
                }
                CacheDetailLine(stringResource(R.string.hmc_cache_field_source), entry.source)
                if (entry.detail.isNotBlank()) {
                    CacheDetailLine(stringResource(R.string.hmc_cache_field_detail), entry.detail)
                }
                CacheDetailLine(
                    stringResource(R.string.plugin_cache_field_size),
                    formatBytes(entry.sizeBytes)
                )
                CacheDetailLine(
                    stringResource(R.string.plugin_cache_field_updated),
                    formatHmcCacheTimestamp(entry.updatedAtEpochMs)
                        ?: stringResource(R.string.plugin_cache_unknown_time)
                )
                CacheDetailLine(
                    stringResource(R.string.hmc_cache_field_hits),
                    stringResource(R.string.hmc_cache_hits, entry.hitCount)
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    TextButton(
                        text = stringResource(R.string.action_cancel),
                        modifier = Modifier.weight(1f),
                        onClick = { detailEntry = null }
                    )
                    Spacer(Modifier.width(16.dp))
                    TextButton(
                        text = stringResource(R.string.plugin_cache_delete_entry),
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            detailEntry = null
                            scope.launch {
                                val removed = withContext(Dispatchers.IO) {
                                    HmcLyricsCache.remove(context, entry.playbackKey)
                                }
                                revision++
                                Toast.makeText(
                                    context,
                                    context.getString(
                                        if (removed) R.string.plugin_cache_toast_entry_deleted
                                        else R.string.plugin_cache_toast_entry_missing
                                    ),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    )
                }
            }
        }
    }

    if (showLimitDialog) {
        AppDialog(
            motion = appDialogMotion,
            title = stringResource(R.string.hmc_cache_limit_title),
            summary = stringResource(R.string.hmc_cache_limit_dialog_summary),
            show = true,
            onDismissRequest = { showLimitDialog = false }
        ) {
            Column(Modifier.dialogScrollable()) {
                val options = if (limit in HmcLyricsCacheLimits.UI_OPTIONS) {
                    HmcLyricsCacheLimits.UI_OPTIONS
                } else {
                    (HmcLyricsCacheLimits.UI_OPTIONS + limit).sorted()
                }
                options.forEach { option ->
                    RadioButtonPreference(
                        stringResource(R.string.hmc_cache_limit_option, option),
                        limit == option,
                        {
                            showLimitDialog = false
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    HmcLyricsCacheSettings.writeMaxEntries(context, option)
                                    HmcLyricsCache.prune(context)
                                }
                                revision++
                            }
                        }
                    )
                }
            }
        }
    }

    if (showClearAll) {
        AppDialog(
            motion = appDialogMotion,
            title = stringResource(R.string.plugin_cache_clear_confirm_title),
            summary = stringResource(R.string.hmc_cache_clear_confirm_summary),
            show = true,
            onDismissRequest = { showClearAll = false }
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    modifier = Modifier.weight(1f),
                    onClick = { showClearAll = false }
                )
                Spacer(Modifier.width(16.dp))
                TextButton(
                    text = stringResource(R.string.plugin_cache_clear_all),
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = {
                        showClearAll = false
                        scope.launch {
                            withContext(Dispatchers.IO) { HmcLyricsCache.clear(context) }
                            revision++
                            Toast.makeText(
                                context,
                                context.getString(R.string.plugin_toast_cache_cleared),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }
        }
    }
}

private fun hmcCacheEntryTitle(entry: HmcLyricsCacheEntry): String =
    entry.title.ifBlank { entry.playbackKey }

private fun hmcCacheEntrySummary(entry: HmcLyricsCacheEntry): String = buildList {
    if (entry.artist.isNotBlank()) add(entry.artist)
    add(entry.source)
    add(formatBytes(entry.sizeBytes))
    formatHmcCacheTimestamp(entry.updatedAtEpochMs)?.let { add(it) }
}.joinToString(" · ")

@Composable
private fun CacheDetailLine(title: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(
            title,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
        Text(value, fontSize = 15.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

private fun formatHmcCacheTimestamp(epochMs: Long?): String? {
    val value = epochMs ?: return null
    if (value <= 0L) return null
    return runCatching {
        SimpleDateFormat("yyyy/M/d HH:mm", Locale.getDefault()).format(Date(value))
    }.getOrNull()
}
