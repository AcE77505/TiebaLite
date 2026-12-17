package com.huanchengfly.tieba.post.ui.page.backup

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.toastShort
import com.huanchengfly.tieba.post.models.backup.FailedThreadInfo
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.widgets.compose.Dialog
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogState
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogNegativeButton
import com.huanchengfly.tieba.post.utils.forumbackup.FailureCapture
import com.huanchengfly.tieba.post.utils.forumbackup.FailedGroup
import com.huanchengfly.tieba.post.utils.forumbackup.FailedThreadReport
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import kotlinx.coroutines.launch

/**
 * 未备份成功的帖子清单（按失败原因分组）。
 *
 * ## 只收「连续失败被跳过」的帖
 *
 * 「水经验」「楼层过多」是用户自己设的过滤规则，与这里无关——放进同一个
 * 清单只会让人误以为备份出了问题。这里只看真的请求失败（含用户手动跳过）
 * 的帖子，它们需要用户确认原因、决定是否重试。
 *
 * 分组按数量倒序：失败最多的原因排最上面，一眼看到主要矛盾。
 *
 * @param backupId 目标备份；null 表示还没有任务（只显示空态）
 * @param onRetry 用户要求重试；参数为要重试的 threadId 集合，null 表示全部
 */
@Composable
fun ForumBackupFailedThreadsDialog(
    dialogState: DialogState,
    backupId: Long?,
    onRetry: (Set<Long>?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var meta by remember(backupId) { mutableStateOf<BackupMeta?>(null) }
    // 是否有录制好的网络请求（决定「导出」按钮是否可用）
    var hasCapture by remember(backupId) { mutableStateOf(false) }

    // 每次打开都重新读 manifest：任务可能刚跑过几轮，失败清单已变。
    LaunchedEffect(dialogState.show, backupId) {
        if (!dialogState.show) return@LaunchedEffect
        val id = backupId ?: return@LaunchedEffect
        meta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
        val dir = runCatching { ForumBackupManager.openDir(context, id) }.getOrNull()
        hasCapture = dir != null && FailureCapture.hasCapture(context, dir)
    }

    // 用 SAF 选一个目录导出。导出的是已脱敏的文本 + 原始响应二进制，
    // 用户可以直接把整个目录发给别人排查。
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        val id = backupId ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val dir = ForumBackupManager.openDir(context, id)
            if (dir == null) {
                context.toastShort(R.string.toast_export_no_capture)
                return@launch
            }
            val count = runCatching {
                FailureCapture.exportTo(context, dir, uri)
            }.getOrDefault(0)
            if (count > 0) {
                context.toastShort(R.string.toast_export_capture_done, count)
            } else {
                context.toastShort(R.string.toast_export_no_capture)
            }
        }
    }

    val groups: List<FailedGroup> = remember(meta) {
        FailedThreadReport.groupByReason(meta?.failedThreads.orEmpty())
    }
    val total = meta?.failedThreads.orEmpty().size

    Dialog(
        dialogState = dialogState,
        title = { Text(text = stringResource(id = R.string.title_failed_threads)) },
        buttons = {
            if (total > 0) {
                TextButton(
                    onClick = { onRetry(null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = MaterialTheme.colors.secondary,
                        contentColor = MaterialTheme.colors.onSecondary,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_retry_all_failed),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            // 导出第 3 次（最后一次）尝试的网络请求。
            // 内容已脱敏：Cookie / BDUSS / STOKEN / tbs / 签名只留长度。
            if (total > 0 && hasCapture) {
                TextButton(
                    onClick = { exportLauncher.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                        contentColor = ExtendedTheme.colors.text,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_export_capture),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            DialogNegativeButton(text = stringResource(id = R.string.btn_close))
        },
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (total == 0) {
                Text(text = stringResource(id = R.string.msg_failed_threads_empty))
            } else {
                Text(
                    text = stringResource(id = R.string.msg_failed_threads_hint, total),
                    style = MaterialTheme.typography.caption,
                    color = ExtendedTheme.colors.textSecondary,
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        // 上限限制在对话框内，避免几百条把窗口撑爆
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(groups, key = { it.reason }) { group ->
                        FailedGroupSection(group = group, onRetry = onRetry)
                    }
                }
            }
        }
    }
}

/** 一个失败原因分组：标题 + 帖子标题列表 + 重试。 */
@Composable
private fun FailedGroupSection(
    group: FailedGroup,
    onRetry: (Set<Long>?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(
                    id = R.string.label_failed_threads_group,
                    group.reason,
                    group.items.size,
                ),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.subtitle2,
                fontWeight = FontWeight.Bold,
                color = ExtendedTheme.colors.text,
            )
            TextButton(
                onClick = { onRetry(group.items.mapTo(HashSet()) { it.threadId }) },
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = ExtendedTheme.colors.primary,
                ),
            ) {
                Text(text = stringResource(id = R.string.btn_retry_group), fontSize = 14.sp)
            }
        }
        // 组内帖子最多的也只列前若干条：清单可达上百条，全列既卡又没人看。
        val shown = group.items.take(MAX_ITEMS_PER_GROUP)
        shown.forEach { item -> FailedThreadRow(item) }
        if (group.items.size > shown.size) {
            Text(
                text = stringResource(
                    id = R.string.msg_failed_threads_more,
                    group.items.size - shown.size,
                ),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@Composable
private fun FailedThreadRow(item: FailedThreadInfo) {
    Column(modifier = Modifier.padding(start = 4.dp)) {
        Text(
            text = item.title.ifBlank { "#${item.threadId}" },
            style = MaterialTheme.typography.body2,
            color = ExtendedTheme.colors.text,
        )
        Text(
            text = stringResource(
                id = R.string.msg_failed_thread_detail,
                item.threadId,
                item.attempts,
            ),
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )
    }
}

/** 每组最多列多少条（其余只报数量）。 */
private const val MAX_ITEMS_PER_GROUP = 5
