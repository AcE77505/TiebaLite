package com.huanchengfly.tieba.post.ui.page.backup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.toastShort
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.page.destinations.BackupSettingsPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ForumBackupThreadListPageDestination
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.ConfirmDialog
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.TitleCentredToolbar
import com.huanchengfly.tieba.post.ui.widgets.compose.rememberDialogState
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupStorage
import com.huanchengfly.tieba.post.utils.forumbackup.ThreadCountCalculator
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 整吧备份列表。
 *
 * 展示工作目录下的全部备份任务：吧名、时间、状态、进度统计。
 * 支持继续/暂停、打开离线浏览、删除。
 */
@OptIn(ExperimentalMaterialApi::class)
@Destination
@Composable
fun ForumBackupListPage(
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val runningBackupId by ForumBackupManager.running.collectAsState()
    var backups by remember { mutableStateOf<List<BackupMeta>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<BackupMeta?>(null) }
    val deleteDialogState = rememberDialogState()

    suspend fun reload() {
        loading = true
        backups = ForumBackupManager.listAll(context)
        loading = false
    }

    LaunchedEffect(Unit) { reload() }

    // 有任务结束时刷新一次列表状态。
    //
    // 必须等一下：引擎在 NonCancellable 里落盘 manifest，而 running 变 null
    // 可能早于落盘完成。立刻读会拿到「暂停前」的旧状态，
    // 表现为「结束原因/完整性」要退出重进才更新。
    LaunchedEffect(runningBackupId) {
        if (runningBackupId != null) return@LaunchedEffect
        delay(300)
        reload()
    }

    ConfirmDialog(
        dialogState = deleteDialogState,
        onConfirm = {
            val target = pendingDelete ?: return@ConfirmDialog
            coroutineScope.launch {
                ForumBackupManager.delete(context, target.id)
                pendingDelete = null
                context.toastShort(R.string.toast_forum_backup_deleted)
                reload()
            }
        },
        onCancel = { pendingDelete = null },
        confirmText = stringResource(id = R.string.button_sure_default),
        cancelText = stringResource(id = R.string.button_cancel),
        title = { Text(text = stringResource(id = R.string.title_delete_forum_backup)) },
    ) {
        Text(
            text = stringResource(
                id = R.string.msg_delete_forum_backup,
                pendingDelete?.forumName.orEmpty()
            )
        )
    }

    MyScaffold(
        backgroundColor = Color.Transparent,
        topBar = {
            TitleCentredToolbar(
                title = {
                    Text(
                        text = stringResource(id = R.string.title_forum_backup_list),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.h6,
                    )
                },
                navigationIcon = {
                    BackNavigationIcon(onBackPressed = { navigator.navigateUp() })
                },
                actions = {
                    IconButton(onClick = { navigator.navigate(BackupSettingsPageDestination) }) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(id = R.string.title_backup_settings),
                            tint = ExtendedTheme.colors.onTopBar,
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        when {
            loading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            backups.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Backup,
                        contentDescription = null,
                        tint = ExtendedTheme.colors.textSecondary,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(id = R.string.msg_forum_backup_empty),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = ExtendedTheme.colors.text,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(id = R.string.msg_forum_backup_hint),
                        fontSize = 14.sp,
                        color = ExtendedTheme.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            else -> LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
            ) {
                items(backups, key = { it.id }) { meta ->
                    ForumBackupItem(
                        meta = meta,
                        isRunning = runningBackupId == meta.id,
                        onOpen = {
                            navigator.navigate(ForumBackupThreadListPageDestination(backupId = meta.id))
                        },
                        onToggleRun = {
                            if (runningBackupId == meta.id) {
                                ForumBackupManager.pause()
                            } else {
                                ForumBackupManager.start(context, meta.id)
                            }
                            coroutineScope.launch { reload() }
                        },
                        onDelete = {
                            pendingDelete = meta
                            deleteDialogState.show()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ForumBackupItem(
    meta: BackupMeta,
    isRunning: Boolean,
    onOpen: () -> Unit,
    onToggleRun: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val dateText = remember(meta.createdAt) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(meta.createdAt * 1000L))
    }
    // 目录大小要遍历 SAF，属于 IO 操作，异步取，避免卡住列表滚动
    var sizeText by remember(meta.id) { mutableStateOf("") }
    LaunchedEffect(meta.id) {
        val bytes = ForumBackupStorage.sizeBytes(context, meta.id)
        sizeText = when {
            bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
            bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
            bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = meta.forumName,
                style = MaterialTheme.typography.subtitle1,
                fontWeight = FontWeight.Bold,
                color = ExtendedTheme.colors.text,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            StateChip(meta = meta, isRunning = isRunning)
        }

        Text(
            text = "$dateText · $sizeText",
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )

        Text(
            text = stringResource(id = R.string.forum_backup_phase, ForumBackupManager.phaseLabel(meta.phase)),
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )

        Text(
            text = listOf(
                stringResource(id = R.string.forum_backup_stat_threads, meta.threadDone),
                stringResource(id = R.string.forum_backup_stat_posts, meta.postDone),
                stringResource(id = R.string.forum_backup_stat_replies, meta.replyDone),
                stringResource(id = R.string.forum_backup_stat_media, meta.mediaDone),
            ).joinToString("  "),
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )

        // 帖子数三口径对照：服务端两个字段都可能失真，并排显示才看得清。
        // 未扫完时给出「已收集 → 最终预计」的区间，而不是把当前值当结论。
        val countReport = remember(meta.forumThreadNum, meta.expectedThreads, meta.threadTotal, meta.listComplete) {
            ThreadCountCalculator.report(meta)
        }
        if (countReport.serverMax > 0) {
            Text(
                text = if (countReport.isFinalKnown) {
                    stringResource(
                        id = R.string.forum_backup_thread_count_detail_final,
                        countReport.forumThreadNum,
                        countReport.pageTotalCount,
                        countReport.finalAtLeast,
                    )
                } else {
                    stringResource(
                        id = R.string.forum_backup_thread_count_detail_pending,
                        countReport.forumThreadNum,
                        countReport.pageTotalCount,
                        countReport.finalAtLeast,
                        countReport.finalAtMost,
                    )
                },
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }

        // 索引诊断：续传失效时靠这一行定位是哪一环（读回条数 / 有效条数 / 重建数）
        meta.indexDiagnostic?.let { diag ->
            Text(
                text = diag,
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        meta.lastError?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.caption,
                color = Color(0xFFE53935),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (meta.state != BackupState.COMPLETED) {
                IconButton(onClick = onToggleRun) {
                    Icon(
                        imageVector = if (isRunning) Icons.Rounded.Pause else Icons.Outlined.PlayArrow,
                        contentDescription = stringResource(
                            id = if (isRunning) R.string.btn_pause_backup else R.string.btn_resume_backup
                        ),
                        tint = ExtendedTheme.colors.primary,
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(id = R.string.title_delete_forum_backup),
                    tint = ExtendedTheme.colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun StateChip(meta: BackupMeta, isRunning: Boolean) {
    val (text, color) = when {
        isRunning -> stringResource(id = R.string.forum_backup_state_running) to
            ExtendedTheme.colors.primary
        meta.state == BackupState.COMPLETED ->
            stringResource(id = R.string.forum_backup_state_completed) to Color(0xFF43A047)
        meta.state == BackupState.PAUSED ->
            stringResource(id = R.string.forum_backup_state_paused) to ExtendedTheme.colors.textSecondary
        meta.state == BackupState.AUTO_PAUSED ->
            stringResource(id = R.string.forum_backup_state_auto_paused) to Color(0xFFFB8C00)
        meta.state == BackupState.FAILED ->
            stringResource(id = R.string.forum_backup_state_failed) to Color(0xFFE53935)
        else -> stringResource(id = R.string.forum_backup_state_idle) to ExtendedTheme.colors.textSecondary
    }
    Text(
        text = text,
        style = MaterialTheme.typography.caption,
        color = color,
        fontWeight = FontWeight.Medium,
    )
}

