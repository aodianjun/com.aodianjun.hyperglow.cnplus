package com.eza.hyperglow.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eza.hyperglow.BuildConfig
import com.eza.hyperglow.R
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「本次更新」页面与启动提示的数据与偏好。
 *
 * 每次发版（含本机构建的 pN 包）更新 [UpdateNoticeCatalog.CURRENT_UPDATE_ID] 与 [points]；
 * 启动时只要用户此前使用过应用、且 last seen id 与当前 id 不同，就弹一次本次更新提示。
 * 全新安装不弹（新手引导优先），并把当前 id 记为已读，避免引导结束后误弹。
 */
internal object UpdateNoticeCatalog {
    const val CURRENT_UPDATE_ID = "2026-12-26-0.4.3-r3"

    val points: List<UpdatePoint> = listOf(
        UpdatePoint(
            titleRes = R.string.update_notice_feature_title,
            summaryRes = R.string.update_notice_feature_summary
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_hmc_title,
            summaryRes = R.string.update_notice_hmc_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_hmc,
                    UpdateQuickJumpTarget.LOCKSCREEN_HMC
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_lyric_look_title,
            summaryRes = R.string.update_notice_lyric_look_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_lyric_look,
                    UpdateQuickJumpTarget.LYRIC_APPEARANCE
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_transition_title,
            summaryRes = R.string.update_notice_transition_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_aod_behavior,
                    UpdateQuickJumpTarget.AOD_BEHAVIOR
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_song_spectrum_title,
            summaryRes = R.string.update_notice_song_spectrum_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_lock_song_info,
                    UpdateQuickJumpTarget.LOCKSCREEN_SONG_INFO
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_lyric_source_title,
            summaryRes = R.string.update_notice_lyric_source_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_lyric_source,
                    UpdateQuickJumpTarget.LYRIC_SOURCE
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_source_plugins_title,
            summaryRes = R.string.update_notice_source_plugins_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_provider_packs,
                    UpdateQuickJumpTarget.PROVIDER_PACKS
                ),
                UpdateQuickJump(
                    R.string.update_notice_jump_plugins,
                    UpdateQuickJumpTarget.PLUGINS
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_ui_compat_title,
            summaryRes = R.string.update_notice_ui_compat_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_app_appearance,
                    UpdateQuickJumpTarget.APP_APPEARANCE
                )
            )
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_fixes_title,
            summaryRes = R.string.update_notice_fixes_summary
        ),
        UpdatePoint(
            titleRes = R.string.update_notice_cloud_upload_title,
            summaryRes = R.string.update_notice_cloud_upload_summary,
            jumps = listOf(
                UpdateQuickJump(
                    R.string.update_notice_jump_cloud_upload,
                    UpdateQuickJumpTarget.CLOUD_PRESET_UPLOAD
                )
            )
        )
    )

    /** 快捷跳转按出现顺序去重（包含重复目标只保留首个文案）。 */
    val quickJumps: List<UpdateQuickJump>
        get() = points.flatMap { it.jumps }.distinctBy { it.target }
}

internal data class UpdatePoint(
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val jumps: List<UpdateQuickJump> = emptyList()
)

internal data class UpdateQuickJump(
    @param:StringRes val labelRes: Int,
    val target: UpdateQuickJumpTarget
)

internal enum class UpdateQuickJumpTarget {
    LOCKSCREEN_HMC,
    LYRIC_APPEARANCE,
    AOD_BEHAVIOR,
    LOCKSCREEN_SONG_INFO,
    LYRIC_SOURCE,
    PROVIDER_PACKS,
    PLUGINS,
    APP_APPEARANCE,
    CLOUD_PRESET_UPLOAD
}

/** 从「本次更新」页返回主页后的定位目标；由 MainActivity 暂存、HomeScreen 消费。 */
internal sealed interface HomeDeepLink {
    data object OpenSearch : HomeDeepLink

    data class TabTarget(
        val tab: SettingsTab,
        val anchor: String,
        val rowAnchor: String? = null
    ) : HomeDeepLink

    data class AppearanceTarget(
        val section: Int,
        val anchor: String,
        val rowAnchor: String? = null,
        val multiLine: Boolean? = null
    ) : HomeDeepLink
}

internal object UpdateNoticePreferences {
    private const val PREFS = "hyperglow_update_notice"
    private const val KEY_SEEN_UPDATE_ID = "seen_update_id"
    private const val KEY_LAST_VERSION_NAME = "last_version_name"
    private const val KEY_LAST_VERSION_CODE = "last_version_code"

    data class RecordedVersion(val name: String, val code: Int)

    /**
     * 是否在本次启动显示更新提示。老用户（有引导完成标记或已写入过配置）升级后显示；
     * 全新安装直接记已读并返回 false（首次启动由 Onboarding 覆盖）。
     */
    fun shouldShowOnLaunch(context: Context): Boolean {
        if (UpdateNoticeCatalog.points.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getString(KEY_SEEN_UPDATE_ID, null)
        if (seen == UpdateNoticeCatalog.CURRENT_UPDATE_ID) return false
        if (seen == null && !OnboardingPreferences.hasPriorUse(context)) {
            markSeen(context)
            return false
        }
        return true
    }

    fun markSeen(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SEEN_UPDATE_ID, UpdateNoticeCatalog.CURRENT_UPDATE_ID)
            .putString(KEY_LAST_VERSION_NAME, BuildConfig.VERSION_NAME)
            .putInt(KEY_LAST_VERSION_CODE, BuildConfig.VERSION_CODE)
            .commit()
    }

    /** 上一次已读这版更新时记录的版本，用于提示「上次安装 → 当前」。 */
    fun lastRecordedVersion(context: Context): RecordedVersion? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val name = prefs.getString(KEY_LAST_VERSION_NAME, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val code = prefs.getInt(KEY_LAST_VERSION_CODE, -1)
        return RecordedVersion(name, code)
    }
}

/** 弹窗与详情页共用:版本对比摘要文案。 */
@Composable
internal fun updateNoticeSummaryText(
    previous: UpdateNoticePreferences.RecordedVersion?
): String {
    return if (
        previous != null &&
        (previous.name != BuildConfig.VERSION_NAME || previous.code != BuildConfig.VERSION_CODE)
    ) {
        stringResource(
            R.string.update_notice_versions,
            previous.name,
            previous.code,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
    } else {
        stringResource(
            R.string.update_notice_summary,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
    }
}

@Composable
internal fun UpdateNoticeDialog(
    onDismiss: () -> Unit,
    onOpenDetails: () -> Unit
) {
    val context = LocalContext.current
    val previous = UpdateNoticePreferences.lastRecordedVersion(context)
    AppDialog(
        motion = appDialogMotion,
        title = stringResource(R.string.update_notice_title),
        summary = updateNoticeSummaryText(previous),
        show = true,
        onDismissRequest = onDismiss
    ) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.dialogScrollable()) {
                UpdatePointColumn(UpdateNoticeCatalog.points)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                TextButton(
                    text = stringResource(R.string.update_notice_action_dismiss),
                    modifier = Modifier.weight(1f),
                    onClick = onDismiss
                )
                Spacer(Modifier.width(20.dp))
                TextButton(
                    text = stringResource(R.string.update_notice_action_details),
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = onOpenDetails
                )
            }
        }
    }
}

@Composable
internal fun UpdatePointColumn(points: List<UpdatePoint>) {
    points.forEachIndexed { index, point ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = if (index == points.lastIndex) 0.dp else 12.dp)
        ) {
            Row {
                Text(
                    text = "•",
                    color = MiuixTheme.colorScheme.primary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(end = 8.dp)
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(point.titleRes),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(point.summaryRes),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MiuixTheme.colorScheme.onSurfaceContainerVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}
