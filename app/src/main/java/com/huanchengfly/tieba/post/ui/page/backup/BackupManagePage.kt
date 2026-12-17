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
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.RangeSlider
import androidx.compose.material.Slider
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.toastShort
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.page.destinations.BackupSettingsPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ForumBackupThreadListPageDestination
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.ConfirmDialog
import com.huanchengfly.tieba.post.ui.widgets.compose.Dialog
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogNegativeButton
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.Switch
import com.huanchengfly.tieba.post.ui.widgets.compose.TitleCentredToolbar
import com.huanchengfly.tieba.post.ui.widgets.compose.rememberDialogState
import com.huanchengfly.tieba.post.utils.forumbackup.BackupIntent
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupEngine
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupStorage
import com.huanchengfly.tieba.post.utils.forumbackup.ThreadCountCalculator
import com.huanchengfly.tieba.post.utils.isBackupPathConfigured
import com.huanchengfly.tieba.post.utils.listBackupFiles
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份管理页。
 *
 * 分两块：
 * - **整吧备份**（分片存储）：点进去可离线浏览该吧的帖子列表与正文
 * - **单帖备份**（JSON + zip）：旧的按帖导出产物，仅列出
 *
 * 两者用不同的目录与格式，互不影响。
 */
@OptIn(ExperimentalMaterialApi::class)
@Destination
@Composable
fun BackupManagePage(
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var backupFiles by remember { mutableStateOf<List<DocumentFile>>(emptyList()) }
    var forumBackups by remember { mutableStateOf<List<BackupMeta>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<BackupMeta?>(null) }
    // 待确认「重新扫描列表」的任务
    var pendingResetList by remember { mutableStateOf<BackupMeta?>(null) }
    val resetListDialogState = rememberDialogState()
    val runningBackupId by ForumBackupManager.running.collectAsState()
    val backupProgress by ForumBackupManager.progress.collectAsState()
    // 点击备份通知时由 Activity 写入的「请打开进度窗口」请求
    val openProgressRequest by ForumBackupManager.openProgressRequest.collectAsState()

    // 进度弹窗。从这个页面启动的任务也要能看到进度——之前只有吧页有弹窗，
    // 在这里点「继续」会静默跑，用户不知道进行到哪一步。
    val progressDialogState = rememberDialogState()
    var progressText by remember { mutableStateOf("") }
    var progressBackupId by remember { mutableStateOf<Long?>(null) }
    val isProgressRunning = progressBackupId != null && runningBackupId == progressBackupId
    // 该任务的失败帖清单（用于「未备份成功的帖子」按钮计数）
    var progressMeta by remember { mutableStateOf<BackupMeta?>(null) }
    val failedThreadsDialogState = rememberDialogState()

    // 节奏参数调整弹窗：备份中途也能改，立即生效
    val pacingDialogState = rememberDialogState()
    var pacingTarget by remember { mutableStateOf<BackupMeta?>(null) }
    var pacingBurst by remember { mutableFloatStateOf(10f) }
    var pacingMin by remember { mutableFloatStateOf(1f) }
    var pacingMax by remember { mutableFloatStateOf(3f) }
    var pacingSkipWater by remember { mutableStateOf(true) }
    var pacingSkipHuge by remember { mutableStateOf(true) }
    var pacingMaxFloors by remember { mutableFloatStateOf(500f) }

    // 把引擎进度事件翻译成可读文案（与吧页保持一致的口径）
    LaunchedEffect(backupProgress) {
        val p = backupProgress ?: return@LaunchedEffect
        if (p.backupId != progressBackupId) return@LaunchedEffect
        val text = when (val e = p.event) {
            is ForumBackupEngine.Progress.Listing ->
                if (e.expected > 0 && e.collected <= e.expected) {
                    context.getString(
                        R.string.msg_forum_backup_listing_progress, e.collected, e.expected
                    )
                } else {
                    context.getString(R.string.msg_forum_backup_listing, e.collected)
                }
            is ForumBackupEngine.Progress.ListStagePaused -> context.getString(
                if (e.stoppedOnEmptyStreak) {
                    R.string.msg_forum_backup_list_stage_stalled
                } else {
                    R.string.msg_forum_backup_list_stage_paused
                },
                e.collected,
            )
            is ForumBackupEngine.Progress.WaterExpSkipped ->
                context.getString(R.string.msg_forum_backup_water_exp_skipped, e.count)
            is ForumBackupEngine.Progress.HugeThreadsSkipped ->
                context.getString(
                    R.string.msg_forum_backup_huge_skipped, e.count, e.maxFloors
                )
            is ForumBackupEngine.Progress.Diagnostic -> e.text
            is ForumBackupEngine.Progress.FetchingThread ->
                if (e.current <= 0) {
                    if (e.doneBefore > 0) {
                        context.getString(
                            R.string.msg_forum_backup_fetching_resume, e.doneBefore, e.total
                        )
                    } else {
                        context.getString(R.string.msg_forum_backup_fetching_start, e.total)
                    }
                } else {
                    context.getString(
                        R.string.msg_forum_backup_fetching,
                        e.doneBefore + e.current,
                        e.doneBefore + e.total,
                    )
                }
            is ForumBackupEngine.Progress.FetchingFloors -> context.getString(
                R.string.msg_forum_backup_fetching_floors,
                e.doneBefore + e.index,
                e.doneBefore + e.total,
                e.floors,
            )
            is ForumBackupEngine.Progress.MediaProgress ->
                context.getString(R.string.msg_forum_backup_media, e.current, e.total)
            is ForumBackupEngine.Progress.ThreadSkipped ->
                context.getString(R.string.msg_forum_backup_thread_skipped, e.title, e.reason)
            is ForumBackupEngine.Progress.ThreadRetrying ->
                context.getString(R.string.msg_forum_backup_thread_retrying, e.title, e.attempt)
            is ForumBackupEngine.Progress.FailedThreadsSummary ->
                context.getString(R.string.msg_forum_backup_failed_summary, e.count)
            is ForumBackupEngine.Progress.IncrementalCaughtUp ->
                context.getString(R.string.msg_forum_backup_incremental_done, e.collected)
            is ForumBackupEngine.Progress.ListIncomplete ->
                context.getString(
                    R.string.msg_forum_backup_list_incomplete,
                    e.collected, e.expected, e.failedPages,
                )
            is ForumBackupEngine.Progress.NothingToDo ->
                context.getString(R.string.msg_forum_backup_nothing_to_do, e.pending, e.failed)
            is ForumBackupEngine.Progress.Finished ->
                context.getString(R.string.msg_forum_backup_done)
            else -> null
        }
        if (text != null) progressText = text
    }

    // 任务结束时重新读一遍列表。
    //
    // 列表里的「结束原因」「列表完整性」「失败帖数」等都是任务跑完才落盘的。
    // 之前只在进入页面时读一次，于是这些字段要等用户退出再进来才更新——
    // 表现为「任务明明结束了，行里还是旧状态」。
    //
    // 只以 runningBackupId 为 key：进度事件每秒可能来几次，若把它也作为
    // key，每次都会触发一次全目录 manifest 扫描（SAF 上开销不小）。
    LaunchedEffect(runningBackupId) {
        if (runningBackupId != null) return@LaunchedEffect
        // 刚停止：引擎的 catch/finally 里还在写 manifest（NonCancellable
        // 落盘），稍等一下再读，否则拿到的是「暂停前」的旧内容。
        delay(300)
        forumBackups = ForumBackupManager.listAll(context)
    }

    // 进度窗口打开期间，读一次元信息用于失败帖计数，并在任务结束时刷新
    LaunchedEffect(progressDialogState.show, progressBackupId, isProgressRunning) {
        val id = progressBackupId ?: return@LaunchedEffect
        if (!progressDialogState.show) return@LaunchedEffect
        val m = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
        progressMeta = m
        // 未在运行：把窗口停在「终态」上，而不是过期的进度文案。
        // 从通知重新打开一个早已停止的任务时，用户要看到的是「已完成 /
        // 已暂停 / 失败原因」，而不是一句「正在抓取正文 1234 / 5678」。
        if (!isProgressRunning && m != null) {
            progressText = when (m.state) {
                BackupState.COMPLETED -> {
                    val failed = m.failedThreads.orEmpty().size
                    if (failed > 0) {
                        context.getString(R.string.msg_forum_backup_failed_summary, failed)
                    } else {
                        context.getString(R.string.msg_forum_backup_done)
                    }
                }
                BackupState.PAUSED -> context.getString(
                    R.string.toast_forum_backup_paused_short
                )
                BackupState.AUTO_PAUSED -> context.getString(
                    R.string.toast_forum_backup_auto_paused_short
                )
                BackupState.FAILED -> context.getString(
                    R.string.toast_forum_backup_failed,
                    m.lastError.orEmpty(),
                )
                else -> progressText
            }
        }
    }

    // 通知点击：把请求换成「打开该任务的进度窗口」。已经开着时 Manager 不会下发请求。
    LaunchedEffect(openProgressRequest) {
        val id = openProgressRequest ?: return@LaunchedEffect
        if (!ForumBackupManager.consumeOpenProgressRequest(id)) return@LaunchedEffect
        progressBackupId = id
        progressText = context.getString(R.string.msg_forum_backup_listing, 0)
        progressDialogState.show()
        forumBackups = ForumBackupManager.listAll(context)
    }

    // 登记「该任务的进度窗口正开着」，供通知点击时判断是否忽略。
    // 必须在窗口可见时才登记：用户关掉窗口后再点通知，应该重新打开它。
    DisposableEffect(progressDialogState.show, progressBackupId) {
        val id = progressBackupId
        if (progressDialogState.show && id != null) {
            ForumBackupManager.beginWatchingProgress(id)
            onDispose { ForumBackupManager.stopWatchingProgress(id) }
        } else {
            onDispose { }
        }
    }

    // 重新收集列表：把「列表已扫完」的结论撤销，并让用户选增量还是完整。
    //
    // 两种方式的代价差两个数量级（4 万帖：增量约几分钟，完整要几小时），
    // 所以必须让用户自己选，不能替他决定。
    Dialog(
        dialogState = resetListDialogState,
        title = { Text(text = stringResource(id = R.string.title_rescan_list)) },
        buttons = {
            // 增量：默认推荐
            TextButton(
                onClick = {
                    val target = pendingResetList ?: return@TextButton
                    coroutineScope.launch {
                        ForumBackupManager.resetListState(context, target.id)
                        resetListDialogState.show = false
                        pendingResetList = null
                        // 直接开跑，用户点这个按钮的意图就是「现在补」
                        progressBackupId = target.id
                        progressText = context.getString(R.string.msg_forum_backup_listing, 0)
                        progressDialogState.show()
                        ForumBackupManager.start(
                            context, target.id,
                            intent = BackupIntent.RESCAN_LIST_INCREMENTAL,
                        )
                        context.toastShort(R.string.toast_list_reset)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = MaterialTheme.colors.secondary,
                    contentColor = MaterialTheme.colors.onSecondary,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_rescan_incremental),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            // 完整重扫：代价大，文案里写明
            TextButton(
                onClick = {
                    val target = pendingResetList ?: return@TextButton
                    coroutineScope.launch {
                        ForumBackupManager.resetListState(context, target.id)
                        resetListDialogState.show = false
                        pendingResetList = null
                        progressBackupId = target.id
                        progressText = context.getString(R.string.msg_forum_backup_listing, 0)
                        progressDialogState.show()
                        ForumBackupManager.start(
                            context, target.id,
                            intent = BackupIntent.RESCAN_LIST,
                        )
                        context.toastShort(R.string.toast_list_reset)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                    contentColor = ExtendedTheme.colors.text,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_rescan_full),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            DialogNegativeButton(
                text = stringResource(id = R.string.button_cancel),
                onClick = { pendingResetList = null },
            )
        },
    ) {
        Text(
            text = stringResource(
                id = R.string.msg_rescan_list,
                pendingResetList?.forumName.orEmpty(),
            )
        )
    }

    val noPathDialogState = rememberDialogState()
    val deleteDialogState = rememberDialogState()

    ConfirmDialog(
        dialogState = noPathDialogState,
        onConfirm = { navigator.navigate(BackupSettingsPageDestination) },
        confirmText = stringResource(id = R.string.btn_go_to_backup_settings),
        cancelText = stringResource(id = R.string.button_cancel),
        title = { Text(text = stringResource(id = R.string.title_backup_settings)) },
    ) {
        Text(text = stringResource(id = R.string.msg_backup_path_not_configured))
    }

    ConfirmDialog(
        dialogState = deleteDialogState,
        onConfirm = {
            val target = pendingDelete ?: return@ConfirmDialog
            coroutineScope.launch {
                ForumBackupManager.delete(context, target.id)
                pendingDelete = null
                context.toastShort(R.string.toast_forum_backup_deleted)
                forumBackups = ForumBackupManager.listAll(context)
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

    // 进度弹窗：可随时暂停，暂停后按钮变成「继续」
    Dialog(
        dialogState = progressDialogState,
        cancelable = true,
        title = { Text(text = stringResource(id = R.string.title_forum_backup_progress)) },
        buttons = {
            // 失败帖清单入口：只在确实有失败帖时出现，避免占位干扰。
            val failedCount = progressMeta?.failedThreads.orEmpty().size
            if (failedCount > 0) {
                TextButton(
                    onClick = { failedThreadsDialogState.show() },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                        contentColor = ExtendedTheme.colors.text,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_view_failed_threads, failedCount),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            // 备份中途也能调节奏：不从任务启动，直接改活跃的 pacer
            TextButton(
                onClick = {
                    val id = progressBackupId ?: return@TextButton
                    coroutineScope.launch {
                        val m = ForumBackupManager.meta(context, id)
                        if (m != null) {
                            pacingTarget = m
                            pacingBurst = m.burstSize.toFloat()
                            pacingMin = m.delayMin
                            pacingMax = m.delayMax
                            pacingSkipWater = m.skipWaterExpThreads ?: true
                            pacingSkipHuge = m.skipHugeThreads ?: true
                            pacingMaxFloors = m.maxFloors.toFloat()
                            pacingDialogState.show()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                    contentColor = ExtendedTheme.colors.text,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_adjust_pacing),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            // 「跳过当前帖」：某帖在服务端卡死时，等它自己失败要好几分钟，
            // 这里能让引擎尽快退出这一帖，并把它列进失败清单供以后重试。
            if (isProgressRunning) {
                TextButton(
                    onClick = {
                        val id = progressBackupId ?: return@TextButton
                        if (!ForumBackupManager.skipCurrentThread()) {
                            context.toastShort(R.string.toast_no_thread_to_skip)
                            return@TextButton
                        }
                        context.toastShort(R.string.toast_skipping_current_thread)
                        coroutineScope.launch {
                            progressMeta = runCatching {
                                ForumBackupManager.meta(context, id)
                            }.getOrNull()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                        contentColor = ExtendedTheme.colors.text,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_skip_current_thread),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            TextButton(
                onClick = {
                    if (isProgressRunning) {
                        ForumBackupManager.pause()
                        context.toastShort(R.string.toast_backup_paused)
                    } else {
                        val id = progressBackupId ?: return@TextButton
                        progressDialogState.show()
                        ForumBackupManager.start(context, id)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                    contentColor = ExtendedTheme.colors.text,
                ),
            ) {
                Text(
                    text = stringResource(
                        id = if (isProgressRunning) {
                            R.string.btn_pause_backup
                        } else {
                            R.string.btn_resume_backup
                        }
                    ),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (isProgressRunning) {
                CircularProgressIndicator()
            }
            Text(text = progressText)
        }
    }

    // 未备份成功的帖子：按失败原因分组，可逐组或全部重试。
    // 只收「连续失败被跳过」与「手动跳过」的帖，不含规则过滤的跳过。
    ForumBackupFailedThreadsDialog(
        dialogState = failedThreadsDialogState,
        backupId = progressBackupId,
        onRetry = { ids ->
            val id = progressBackupId ?: return@ForumBackupFailedThreadsDialog
            coroutineScope.launch {
                // 先等正在跑的那一轮真正停下：它的 catch 会用内存里的
                // failedThreads 再写一次 manifest，若我们清完再让它收尾，
                // 清除结果会被原样覆盖回去。
                ForumBackupManager.pauseAndWait()
                ForumBackupManager.clearFailedThreads(context, id, ids)
                failedThreadsDialogState.show = false
                progressDialogState.show()
                progressText = context.getString(R.string.msg_forum_backup_retrying)
                // 必须是 RETRY_FAILED：只重抓这几帖，**不重扫列表**。
                // 之前用默认的 CONTINUE，phase 停在 LIST_THREADS 时会重跑整份列表。
                ForumBackupManager.start(context, id, intent = BackupIntent.RETRY_FAILED)
                progressMeta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
                forumBackups = ForumBackupManager.listAll(context)
                context.toastShort(R.string.toast_failed_threads_cleared)
            }
        },
    )

    // 节奏参数调整：改动立即作用于运行中的任务，同时落盘
    Dialog(
        dialogState = pacingDialogState,
        title = { Text(text = stringResource(id = R.string.title_adjust_pacing)) },
        buttons = {
            TextButton(
                onClick = {
                    val id = pacingTarget?.id ?: return@TextButton
                    coroutineScope.launch {
                        ForumBackupManager.updateTaskSettings(
                            context = context,
                            backupId = id,
                            burstSize = pacingBurst.toInt().coerceAtLeast(1),
                            delayMin = pacingMin,
                            delayMax = pacingMax.coerceAtLeast(pacingMin),
                            skipWaterExp = pacingSkipWater,
                            skipHugeThreads = pacingSkipHuge,
                            maxFloors = pacingMaxFloors.toInt().coerceAtLeast(0),
                        )
                        context.toastShort(R.string.toast_pacing_updated)
                        pacingDialogState.show = false
                        forumBackups = ForumBackupManager.listAll(context)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = MaterialTheme.colors.secondary,
                    contentColor = MaterialTheme.colors.onSecondary,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.button_sure_default),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            TextButton(
                onClick = { pacingDialogState.show = false },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                    contentColor = ExtendedTheme.colors.text,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.button_cancel),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(
                    id = R.string.label_forum_backup_burst,
                    pacingBurst.toInt(),
                )
            )
            Slider(
                value = pacingBurst,
                onValueChange = { pacingBurst = it },
                valueRange = 1f..30f,
                steps = 28,
            )
            Text(
                text = stringResource(
                    id = R.string.label_forum_backup_delay,
                    pacingMin,
                    pacingMax,
                )
            )
            RangeSlider(
                value = pacingMin..pacingMax,
                onValueChange = { range ->
                    pacingMin = range.start
                    pacingMax = range.endInclusive.coerceAtLeast(range.start + 0.1f)
                },
                valueRange = 0.5f..30f,
                steps = 58,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = stringResource(id = R.string.label_forum_backup_skip_water_exp))
                    Text(
                        text = stringResource(id = R.string.summary_forum_backup_skip_water_exp),
                        style = MaterialTheme.typography.caption,
                        color = ExtendedTheme.colors.textSecondary,
                    )
                }
                Switch(
                    checked = pacingSkipWater,
                    onCheckedChange = { pacingSkipWater = it },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = stringResource(id = R.string.label_forum_backup_skip_huge))
                    Text(
                        text = stringResource(
                            id = R.string.summary_forum_backup_skip_huge,
                            pacingMaxFloors.toInt(),
                        ),
                        style = MaterialTheme.typography.caption,
                        color = ExtendedTheme.colors.textSecondary,
                    )
                }
                Switch(
                    checked = pacingSkipHuge,
                    onCheckedChange = { pacingSkipHuge = it },
                )
            }
            if (pacingSkipHuge) {
                Text(
                    text = stringResource(
                        id = R.string.label_forum_backup_max_floors,
                        pacingMaxFloors.toInt(),
                    )
                )
                Slider(
                    value = pacingMaxFloors,
                    onValueChange = { pacingMaxFloors = it },
                    valueRange = 100f..5000f,
                    steps = 48,
                )
            }
            Text(
                text = stringResource(id = R.string.summary_adjust_pacing_live),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
    }

    LaunchedEffect(Unit) {
        loading = true
        // 整吧备份使用独立目录，单帖备份是另一个目录
        forumBackups = ForumBackupManager.listAll(context)
        if (context.isBackupPathConfigured()) {
            backupFiles = context.listBackupFiles()
        }
        loading = false
    }

    val isEmpty = forumBackups.isEmpty() && backupFiles.isEmpty()

    MyScaffold(
        backgroundColor = Color.Transparent,
        topBar = {
            TitleCentredToolbar(
                title = {
                    Text(
                        text = stringResource(id = R.string.title_backup_management),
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

            isEmpty -> Box(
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
                        text = stringResource(id = R.string.title_no_backup),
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
                if (forumBackups.isNotEmpty()) {
                    item(key = "forum_backup_header") {
                        SectionHeader(stringResource(id = R.string.title_forum_backup_list))
                    }
                    items(forumBackups, key = { "fb_${it.id}" }) { meta ->
                        ForumBackupEntry(
                            meta = meta,
                            isRunning = runningBackupId == meta.id,
                            onOpen = {
                                navigator.navigate(
                                    ForumBackupThreadListPageDestination(backupId = meta.id)
                                )
                            },
                            onToggleRun = {
                                if (runningBackupId == meta.id) {
                                    ForumBackupManager.pause()
                                } else {
                                    // 打开进度弹窗再启动，否则用户看不到任何进展
                                    progressBackupId = meta.id
                                    progressText = context.getString(
                                        R.string.msg_forum_backup_listing, 0
                                    )
                                    progressDialogState.show()
                                    ForumBackupManager.start(context, meta.id)
                                }
                                coroutineScope.launch {
                                    forumBackups = ForumBackupManager.listAll(context)
                                }
                            },
                            onDelete = {
                                pendingDelete = meta
                                deleteDialogState.show()
                            },
                            onResetList = {
                                pendingResetList = meta
                                resetListDialogState.show()
                            },
                        )
                    }
                }
                if (backupFiles.isNotEmpty()) {
                    item(key = "thread_backup_header") {
                        SectionHeader(stringResource(id = R.string.title_backup_single))
                    }
                    items(backupFiles, key = { "tb_${it.uri}" }) { file ->
                        BackupFileItem(file = file)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
        style = MaterialTheme.typography.caption,
        color = ExtendedTheme.colors.textSecondary,
        fontWeight = FontWeight.Medium,
    )
}

/**
 * 一条整吧备份。
 *
 * 显示吧名、时间、状态与统计；点击整行进入离线浏览该吧的帖子列表。
 */
@Composable
private fun ForumBackupEntry(
    meta: BackupMeta,
    isRunning: Boolean,
    onOpen: () -> Unit,
    onToggleRun: () -> Unit,
    onDelete: () -> Unit,
    onResetList: () -> Unit,
) {
    val context = LocalContext.current
    val dateText = remember(meta.createdAt) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(meta.createdAt * 1000L))
    }
    // 目录大小要遍历 SAF，属于 IO，异步取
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
            Icon(
                imageVector = Icons.Outlined.Folder,
                contentDescription = null,
                tint = ExtendedTheme.colors.primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = meta.forumName,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp),
                style = MaterialTheme.typography.subtitle1,
                fontWeight = FontWeight.Bold,
                color = ExtendedTheme.colors.text,
            )
            BackupStateChip(state = meta.state, isRunning = isRunning)
            // 每行都有操作按钮，已完成的项目也能继续：
            // 继续会重新扫一遍列表以补齐遗漏，正文靠索引差集跳过已抓过的。
            if (isRunning) {
                IconButton(onClick = onToggleRun, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Pause,
                        contentDescription = stringResource(id = R.string.btn_pause_backup),
                        tint = ExtendedTheme.colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                // 未完成与已完成都显示「继续」：已完成的重跑会补漏、跳过已抓的
                IconButton(onClick = onToggleRun, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.PlayArrow,
                        contentDescription = stringResource(id = R.string.btn_resume_backup),
                        tint = ExtendedTheme.colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(id = R.string.title_delete_forum_backup),
                    tint = ExtendedTheme.colors.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Text(
            text = "$dateText · $sizeText",
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )
        Text(
            text = listOf(
                stringResource(id = R.string.forum_backup_stat_threads, meta.threadDone),
                stringResource(id = R.string.forum_backup_stat_posts, meta.postDone),
                stringResource(id = R.string.forum_backup_stat_replies, meta.replyDone),
            ).joinToString("  "),
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )
        // 帖子数三个口径对照：服务端两个字段 + 客户端实际收集数。
        // 并排显示是为了让「服务端统计失真」这件事一眼可见。
        ThreadCountRow(meta = meta)

        // 列表完整性：这是决定「继续」会不会补扫列表的依据，必须可见。
        // 用户对照网页版发现少帖时，可以点「重新扫描列表」撤销这个结论。
        ListCompletenessRow(meta = meta, onReset = onResetList)

        // 索引诊断：续传失效时能直接看出是哪一环（读回条数 / 有效条数 / 重建数）
        meta.indexDiagnostic?.let { diag ->
            Text(
                text = diag,
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
        meta.lastError
            ?.takeIf { meta.state == BackupState.FAILED || meta.state == BackupState.AUTO_PAUSED }
            ?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.caption,
                    color = Color(0xFFE53935),
                )
            }
    }
}

/**
 * 帖子数的三个口径。
 *
 * 服务端给的两个「总数」都会失真，且方式不同：
 * - `forum.thread_num` 不扣除审核隐藏的帖子
 * - `page.total_count` 在超大吧会被封顶（实测 10000）
 *
 * 用户关心的是**最终会收集到多少**，不是「此刻已收多少」——后者在扫描中
 * 会一直涨，没有参考价值。列表没扫完时最终值未知，只能给下界与上界。
 */
@Composable
private fun ThreadCountRow(meta: BackupMeta) {
    val report = remember(
        meta.forumThreadNum, meta.expectedThreads, meta.threadTotal, meta.listComplete,
    ) {
        ThreadCountCalculator.report(meta)
    }
    // 两个服务端字段都没拿到时只显示最终数量，避免「0 / 0」的噪音
    val hasServerValue = report.serverMax > 0
    val text = when {
        !hasServerValue -> stringResource(
            id = R.string.forum_backup_thread_count_final_only,
            report.collected,
        )
        // 列表已扫完：最终数量是确定值
        report.isFinalKnown -> stringResource(
            id = R.string.forum_backup_thread_count_detail_final,
            report.forumThreadNum,
            report.pageTotalCount,
            report.finalAtLeast,
        )
        // 没扫完：给出区间，明确「还会增长」
        else -> stringResource(
            id = R.string.forum_backup_thread_count_detail_pending,
            report.forumThreadNum,
            report.pageTotalCount,
            report.finalAtLeast,
            report.finalAtMost,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )
        // 只在数据确实矛盾时补一句解释，正常情况不打扰
        when {
            report.serverUnderReported -> Text(
                text = stringResource(
                    id = R.string.forum_backup_thread_count_under_reported,
                    report.serverMax,
                    report.finalAtLeast,
                ),
                style = MaterialTheme.typography.caption,
                color = Color(0xFFFB8C00),
            )
            report.serverOverReported -> Text(
                text = stringResource(
                    id = R.string.forum_backup_thread_count_over_reported,
                    report.serverMax,
                    report.finalAtLeast,
                ),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
    }
}

/**
 * 帖子列表的收集状态。
 *
 * 「是否扫到尽头」是引擎推断出来的结论，既不精确也不该隐式——推断可能因为
 * 服务端当时深页返回空而失败。所以把它摆在界面上，并提供「重新扫描列表」
 * 让用户撤销：重置页码后从头扫，已抓的正文与索引完全不动。
 */
@Composable
private fun ListCompletenessRow(meta: BackupMeta, onReset: () -> Unit) {
    val complete = meta.listComplete
    // 终止原因：只有非正常结束才有值（COMPLETED / null 返回 null）。
    // 这是用户最需要的信息——「没扫完」但不知道为什么，等于没说。
    val stopReason = remember(meta.listStopReason, meta.failedPages) {
        ThreadCountCalculator.describeStopReason(
            meta.listStopReason,
            meta.failedPages.orEmpty().size,
        )
    }
    val (text, color) = when {
        complete == true ->
            stringResource(id = R.string.forum_backup_list_complete) to
                ExtendedTheme.colors.textSecondary
        complete == false ->
            stringResource(id = R.string.forum_backup_list_incomplete) to Color(0xFFFB8C00)
        // 旧备份没有这个字段：状态未知，提示用户可能不完整
        else ->
            stringResource(id = R.string.forum_backup_list_unknown) to
                ExtendedTheme.colors.textSecondary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = text,
                style = MaterialTheme.typography.caption,
                color = color,
            )
            // 非正常结束时追加原因，同样用橙色——它就是「为什么可能缺帖」的答案
            if (stopReason != null && complete != true) {
                Text(
                    text = stringResource(R.string.forum_backup_list_stop_reason, stopReason),
                    style = MaterialTheme.typography.caption,
                    color = Color(0xFFFB8C00),
                )
            }
        }
        // 只在「不完整 / 未知」时提供撤销入口：已确认完整时没必要给
        if (complete != true) {
            TextButton(
                onClick = onReset,
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = ExtendedTheme.colors.primary,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_rescan_list),
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun BackupStateChip(state: BackupState, isRunning: Boolean = false) {
    val (text, color) = when {
        // 状态以内存中的运行态为准：manifest 可能还没刷新到最新一次落盘
        isRunning ->
            stringResource(id = R.string.forum_backup_state_running) to ExtendedTheme.colors.primary
        state == BackupState.COMPLETED ->
            stringResource(id = R.string.forum_backup_state_completed) to Color(0xFF43A047)
        state == BackupState.RUNNING ->
            stringResource(id = R.string.forum_backup_state_paused) to ExtendedTheme.colors.textSecondary
        state == BackupState.PAUSED ->
            stringResource(id = R.string.forum_backup_state_paused) to ExtendedTheme.colors.textSecondary
        state == BackupState.AUTO_PAUSED ->
            stringResource(id = R.string.forum_backup_state_auto_paused) to Color(0xFFFB8C00)
        state == BackupState.FAILED ->
            stringResource(id = R.string.forum_backup_state_failed) to Color(0xFFE53935)
        else ->
            stringResource(id = R.string.forum_backup_state_idle) to ExtendedTheme.colors.textSecondary
    }
    Text(
        text = text,
        style = MaterialTheme.typography.caption,
        color = color,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(end = 4.dp),
    )
}

@Composable
private fun BackupFileItem(file: DocumentFile) {
    Box(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = file.name ?: "",
                style = MaterialTheme.typography.body1,
                color = ExtendedTheme.colors.text,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = android.text.format.DateFormat.format(
                    "yyyy-MM-dd HH:mm:ss",
                    file.lastModified()
                ).toString(),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
    }
}
