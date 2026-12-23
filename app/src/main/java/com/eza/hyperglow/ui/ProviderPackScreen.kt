package com.eza.hyperglow.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.DisposableEffect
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
import com.eza.hyperglow.provider.InstalledProviderPack
import com.eza.hyperglow.provider.OfficialProviderCatalog
import com.eza.hyperglow.provider.OfficialProviderDownloadItem
import com.eza.hyperglow.provider.OfficialProviderDownloader
import com.eza.hyperglow.provider.ProviderPackScopeManager
import com.eza.hyperglow.provider.ProviderPackStore
import com.eza.hyperglow.provider.ProviderScopeSnapshot
import com.eza.hyperglow.provider.ProviderServiceBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val MAX_PROVIDER_PACK_IMPORT_BYTES = 16 * 1024 * 1024

/**
 * 官方 Provider Pack 管理页：从本地 ZIP 安装已签名包、启停/删除、查看目标播放器并
 * 诊断/请求缺失的 LSPosed 作用域。Pack 安装后由目标音乐 App 进程的模块运行时加载。
 */
@Composable
internal fun ProviderPackScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf(0) }
    var installed by remember { mutableStateOf<List<InstalledProviderPack>?>(null) }
    var scopeSnapshot by remember { mutableStateOf<ProviderScopeSnapshot?>(null) }
    var serviceBound by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<InstalledProviderPack?>(null) }
    var officialItems by remember { mutableStateOf<List<OfficialProviderDownloadItem>?>(null) }
    var officialError by remember { mutableStateOf<String?>(null) }
    var officialRevision by remember { mutableStateOf(0) }
    var downloadingId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(officialRevision) {
        officialError = null
        val result = withContext(Dispatchers.IO) {
            runCatching { OfficialProviderDownloader.load(context) }
        }
        result.onSuccess {
            officialItems = it
            officialError = null
        }.onFailure {
            officialItems = emptyList()
            officialError = it.message ?: it.javaClass.simpleName
        }
    }

    LaunchedEffect(revision) {
        val snapshot = withContext(Dispatchers.IO) {
            Triple(
                ProviderPackStore.listInstalled(context),
                ProviderPackScopeManager.snapshot(context),
                ProviderServiceBridge.isBound(),
            )
        }
        installed = snapshot.first
        scopeSnapshot = snapshot.second
        serviceBound = snapshot.third
    }

    DisposableEffect(Unit) {
        val cancel = ProviderServiceBridge.addListener { scope.launch { revision++ } }
        onDispose { cancel() }
    }

    val pickPackLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (busy) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选文件")
                    require(bytes.size <= MAX_PROVIDER_PACK_IMPORT_BYTES) { "Provider Pack 超过大小限制" }
                    ProviderPackStore.install(context, bytes)
                }
            }
            busy = false
            result.onSuccess { manifest ->
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.provider_pack_install_success,
                        manifest.displayName,
                        manifest.versionName
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { error ->
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.provider_pack_install_failed,
                        error.message ?: error.javaClass.simpleName
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
            revision++
        }
    }

    Scaffold(
        containerColor = appSurfaceColor(),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.provider_pack_title),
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
                    stringResource(R.string.provider_pack_summary),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                )
            }

            item {
                val snapshot = scopeSnapshot
                val scopeSummary = when {
                    !serviceBound ->
                        stringResource(R.string.provider_pack_scope_service_missing)
                    snapshot == null ->
                        stringResource(R.string.about_content_loading)
                    snapshot.neededScopes.isEmpty() ->
                        stringResource(R.string.provider_pack_scope_none)
                    snapshot.missingScopes.isEmpty() ->
                        stringResource(
                            R.string.provider_pack_scope_ok,
                            snapshot.neededScopes.sorted().joinToString(", ")
                        )
                    else -> stringResource(
                        R.string.provider_pack_scope_missing,
                        snapshot.missingScopes.sorted().joinToString(", ")
                    )
                }
                SettingsCard {
                    ArrowPreference(
                        title = stringResource(R.string.provider_pack_install_title),
                        summary = if (busy) {
                            stringResource(R.string.provider_pack_busy)
                        } else {
                            stringResource(R.string.provider_pack_install_summary)
                        },
                        onClick = {
                            if (!busy) pickPackLauncher.launch(arrayOf("*/*"))
                        }
                    )
                    ArrowPreference(
                        title = stringResource(R.string.provider_pack_scope_title),
                        summary = scopeSummary,
                        onClick = {
                            if (!serviceBound) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.provider_pack_scope_service_missing),
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                ProviderPackScopeManager.requestMissingScopes(context)
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.provider_pack_scope_requested),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    )
                }
            }

            item {
                SmallTitle(text = stringResource(R.string.provider_pack_installed_title))
            }
            val current = installed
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
                            BasicComponent(
                                title = stringResource(R.string.provider_pack_none),
                                summary = stringResource(R.string.provider_pack_none_summary)
                            )
                        }
                    }
                }
                else -> {
                    items(current, key = { "installed:${it.manifest.pluginId}" }) { pack ->
                        SettingsCard {
                            val targets = pack.manifest.targetPackages.joinToString(", ") { pkg ->
                                OfficialProviderCatalog.definitionForPackage(pkg)
                                    ?.displayNameForPackage(pkg) ?: pkg
                            }
                            val summary = buildString {
                                append(
                                    stringResource(
                                        R.string.provider_pack_installed_summary,
                                        pack.manifest.versionName,
                                        pack.manifest.versionCode,
                                        targets
                                    )
                                )
                                if (!pack.filePresent) {
                                    append(' ')
                                    append(stringResource(R.string.provider_pack_file_missing))
                                }
                            }
                            SwitchPreference(
                                pack.enabled,
                                { enabled ->
                                    ProviderPackStore.setEnabled(
                                        context,
                                        pack.manifest.pluginId,
                                        enabled
                                    )
                                    revision++
                                },
                                pack.manifest.displayName,
                                summary = summary
                            )
                            ArrowPreference(
                                title = stringResource(R.string.provider_pack_delete_title),
                                summary = stringResource(
                                    R.string.provider_pack_delete_summary,
                                    pack.manifest.pluginId
                                ),
                                onClick = { pendingDelete = pack }
                            )
                        }
                    }
                }
            }

            item {
                SmallTitle(text = stringResource(R.string.provider_pack_official_title))
            }
            val catalog = officialItems
            when {
                catalog == null -> {
                    item {
                        SettingsCard {
                            BasicComponent(
                                title = stringResource(R.string.provider_pack_official_loading),
                                summary = stringResource(R.string.provider_pack_official_failed, officialError.orEmpty())
                                    .takeIf { officialError != null }
                            )
                        }
                    }
                }
                officialError != null -> {
                    item {
                        SettingsCard {
                            BasicComponent(
                                title = stringResource(R.string.provider_pack_official_failed, officialError.orEmpty()),
                                summary = stringResource(R.string.provider_pack_official_failed_hint)
                            )
                            ArrowPreference(
                                title = stringResource(R.string.action_retry),
                                onClick = { officialRevision++ }
                            )
                        }
                    }
                }
                catalog.isEmpty() -> {
                    item {
                        SettingsCard {
                            BasicComponent(
                                title = stringResource(R.string.provider_pack_official_empty),
                                summary = stringResource(R.string.provider_pack_official_empty_summary)
                            )
                        }
                    }
                }
                else -> {
                    items(catalog, key = { "official:${it.pluginId}" }) { item ->
                        SettingsCard {
                            val installing = downloadingId == item.pluginId
                            val summary = when {
                                installing -> stringResource(R.string.provider_pack_downloading)
                                item.updateAvailable -> stringResource(
                                    R.string.provider_pack_download_update_summary,
                                    item.installedVersionName ?: item.installedVersionCode.toString(),
                                    "${item.versionName} (${item.versionCode})"
                                )
                                item.installed -> stringResource(
                                    R.string.provider_pack_download_installed_summary,
                                    item.installedVersionName ?: "${item.versionCode}"
                                )
                                else -> stringResource(
                                    R.string.provider_pack_download_summary,
                                    item.versionName,
                                    item.versionCode
                                )
                            }
                            ArrowPreference(
                                title = item.displayName,
                                summary = summary,
                                onClick = {
                                    if (downloadingId == null) {
                                        scope.launch {
                                            downloadingId = item.pluginId
                                            val result = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    OfficialProviderDownloader.downloadAndInstall(context, item)
                                                }
                                            }
                                            downloadingId = null
                                            result.onSuccess { manifest ->
                                                Toast.makeText(
                                                    context,
                                                    context.getString(
                                                        R.string.provider_pack_download_success,
                                                        manifest.displayName,
                                                        manifest.versionName
                                                    ),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                                officialRevision++
                                                revision++
                                            }.onFailure { error ->
                                                Toast.makeText(
                                                    context,
                                                    context.getString(
                                                        R.string.provider_pack_download_failed,
                                                        error.message ?: error.javaClass.simpleName
                                                    ),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }

            item {
                SmallTitle(text = stringResource(R.string.provider_pack_catalog_title))
            }
            item {
                SettingsCard {
                    BasicComponent(
                        title = stringResource(R.string.provider_pack_catalog_item),
                        summary = stringResource(
                            R.string.provider_pack_catalog_summary,
                            OfficialProviderCatalog.definitions
                                .filter { it.showInDownloadList }
                                .joinToString(" / ") { it.displayName }
                        )
                    )
                }
            }
        }
    }

    pendingDelete?.let { pack ->
        AppDialog(
            motion = appDialogMotion,
            title = stringResource(R.string.provider_pack_delete_title),
            summary = stringResource(R.string.provider_pack_delete_confirm),
            show = true,
            onDismissRequest = { pendingDelete = null }
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    modifier = Modifier.weight(1f),
                    onClick = { pendingDelete = null }
                )
                Spacer(Modifier.width(16.dp))
                TextButton(
                    text = stringResource(R.string.plugin_cache_delete_entry),
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = {
                        val name = pack.manifest.displayName
                        pendingDelete = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                ProviderPackStore.delete(context, pack.manifest.pluginId)
                            }
                            revision++
                            Toast.makeText(
                                context,
                                context.getString(R.string.provider_pack_deleted, name),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }
        }
    }
}
