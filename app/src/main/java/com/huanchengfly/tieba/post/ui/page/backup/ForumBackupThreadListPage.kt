package com.huanchengfly.tieba.post.ui.page.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.api.models.protos.ThreadInfo
import com.huanchengfly.tieba.post.api.models.protos.User
import com.huanchengfly.tieba.post.arch.ImmutableHolder
import com.huanchengfly.tieba.post.arch.wrapImmutable
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.page.destinations.ForumBackupSearchPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ForumBackupThreadPageDestination
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.page.ProvideNavigator
import com.huanchengfly.tieba.post.ui.widgets.compose.FeedCard
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.TitleCentredToolbar
import com.huanchengfly.tieba.post.utils.appPreferences
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupStorage
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator

/**
 * 离线吧页：展示某份整吧备份里的帖子列表。
 *
 * 只读 `threads.bin`（帖子摘要，几十 MB），**不触碰数据分片**，
 * 所以即使备份有数 GB，列表也能秒开。视觉复用在线页的 `FeedCard`。
 */
@OptIn(ExperimentalMaterialApi::class)
@Destination
@Composable
fun ForumBackupThreadListPage(
    backupId: Long,
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var meta by remember { mutableStateOf<BackupMeta?>(null) }
    var threads by remember { mutableStateOf<List<ThreadSummary>>(emptyList()) }
    // 备份未包含头像、且用户开着「跳过未备份头像」时，不展示网络头像
    var includeAvatar by remember { mutableStateOf(true) }

    LaunchedEffect(backupId) {
        loading = true
        runCatching {
            val m = ForumBackupManager.meta(context, backupId)
            meta = m
            includeAvatar = !(context.appPreferences.forumBackupOfflineSkipMissingAvatar && m?.withAvatar == false)
            val dir = ForumBackupManager.openDir(context, backupId)
            threads = dir?.let { ForumBackupStorage.readThreads(context, it) }.orEmpty()
        }
        loading = false
    }

    // FeedCard 内部会读 LocalNavigator.current（点击卡片、头像等），
    // 离线页必须提供，否则抛 "No navigator is available"。
    ProvideNavigator(navigator = navigator) {
    MyScaffold(
        backgroundColor = Color.Transparent,
        topBar = {
            TitleCentredToolbar(
                title = {
                    Text(
                        text = meta?.forumName
                            ?: stringResource(id = R.string.title_forum_backup_list),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.h6,
                    )
                },
                navigationIcon = {
                    BackNavigationIcon(onBackPressed = { navigator.navigateUp() })
                },
                actions = {
                    // 搜索入口：离线备份的核心价值之一——不受服务端「只能搜近期」
                    // 的限制，多旧的帖都能搜到（搜的是本地数据）。
                    IconButton(
                        onClick = {
                            navigator.navigate(ForumBackupSearchPageDestination(backupId = backupId))
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = stringResource(id = R.string.title_search_backup),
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

            threads.isEmpty() -> Box(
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
                        imageVector = Icons.Outlined.Inbox,
                        contentDescription = null,
                        tint = ExtendedTheme.colors.textSecondary,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(id = R.string.msg_forum_backup_empty),
                        fontSize = 16.sp,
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
                items(threads, key = { it.threadId }) { summary ->
                    val holder: ImmutableHolder<ThreadInfo> =
                        remember(summary.threadId, includeAvatar) {
                            summary.toThreadInfo(includeAvatar).wrapImmutable()
                        }
                    FeedCard(
                        item = holder,
                        onClick = {
                            navigator.navigate(
                                ForumBackupThreadPageDestination(
                                    backupId = backupId,
                                    threadId = summary.threadId,
                                )
                            )
                        },
                        onAgree = {},
                        onClickReply = {
                            navigator.navigate(
                                ForumBackupThreadPageDestination(
                                    backupId = backupId,
                                    threadId = summary.threadId,
                                )
                            )
                        },
                    )
                }
            }
        }
    }
    }
}

/** 摘要记录 → 在线页用的 `ThreadInfo`，供 FeedCard 直接渲染。 */
internal fun ThreadSummary.toThreadInfo(
    /**
     * 是否带上头像地址。
     *
     * 传 false 时 portrait 置空，Avatar 会直接显示占位图而不发起网络请求——
     * 这正是「备份未包含头像时不联网」的实现方式。
     */
    includeAvatar: Boolean = true,
): ThreadInfo = ThreadInfo(
    id = threadId,
    threadId = threadId,
    title = title,
    replyNum = replyNum,
    viewNum = viewNum,
    lastTimeInt = lastReplyTime.toInt(),
    createTime = createTime.toInt(),
    isGood = if (isGood) 1 else 0,
    isTop = if (isTop) 1 else 0,
    authorId = authorId,
    agreeNum = 0,
    shareNum = 0,
    author = User(
        id = authorId,
        name = authorName,
        nameShow = authorName,
        portrait = if (includeAvatar) authorPortrait else "",
    ),
)
