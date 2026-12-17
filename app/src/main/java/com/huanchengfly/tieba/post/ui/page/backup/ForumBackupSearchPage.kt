package com.huanchengfly.tieba.post.ui.page.backup

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.ContentAlpha
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.Icon
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.page.destinations.ForumBackupThreadPageDestination
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.SearchBox
import com.huanchengfly.tieba.post.ui.widgets.compose.TopAppBarContainer
import com.huanchengfly.tieba.post.utils.forumbackup.BackupSearchHit
import com.huanchengfly.tieba.post.utils.forumbackup.BackupSearchState
import com.huanchengfly.tieba.post.utils.forumbackup.MatchField
import com.huanchengfly.tieba.post.utils.forumbackup.OfflineSearcher
import com.huanchengfly.tieba.post.utils.forumbackup.SearchSessionCache
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupStorage
import com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 备份的离线搜索页。
 *
 * ## 布局参照在线搜索
 *
 * 顶栏用 [SearchBox]（与吧内搜索同一个组件），下方是结果列表。
 *
 * ## 与在线搜索的本质区别
 *
 * 在线搜索受服务端限制只能搜近期帖子；这里搜的是本地备份，
 * **多旧的帖都能命中**。这也是整吧备份存在的核心价值之一。
 *
 * ## 两个阶段
 *
 * 标题/作者命中是毫秒级，正文命中要扫数 GB 分片。界面必须把两者分开显示，
 * 否则用户会在头几秒看不到任何结果而以为搜索失败。
 */
@OptIn(ExperimentalMaterialApi::class)
@Destination
@Composable
fun ForumBackupSearchPage(
    backupId: Long,
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    var summary by remember { mutableStateOf<BackupMeta?>(null) }
    var threads by remember { mutableStateOf<List<ThreadSummary>>(emptyList()) }
    var dir by remember { mutableStateOf<DocumentFile?>(null) }
    // 从会话缓存恢复：进帖子再返回时 Composable 会重建，
    // 若只用 remember，关键词与结果都会丢，用户得重搜（正文搜索是分钟级）。
    val cached = remember(backupId) { SearchSessionCache.get(backupId) }
    var keyword by remember(backupId) { mutableStateOf(cached.keyword) }
    var state by remember(backupId) { mutableStateOf(cached.state) }
    var hits by remember(backupId) { mutableStateOf(cached.hits) }
    var job by remember { mutableStateOf<Job?>(null) }
    // 用户关掉「搜索正文」时只跑第一阶段（秒回）
    var searchContent by remember(backupId) { mutableStateOf(cached.searchContent) }

    // 状态变化就写回缓存，保证返回时不丢
    LaunchedEffect(backupId, keyword, state, hits, searchContent) {
        SearchSessionCache.put(
            backupId,
            SearchSessionCache.Session(keyword, state, hits, searchContent),
        )
    }

    val listState = rememberLazyListState()

    LaunchedEffect(backupId) {
        runCatching {
            summary = ForumBackupManager.meta(context, backupId)
            dir = ForumBackupManager.openDir(context, backupId)
            threads = dir?.let { ForumBackupStorage.readThreads(context, it) }.orEmpty()
        }
    }

    // 从详情页返回时，若上次停在「扫描正文中」，那个协程已经随页面销毁而停止。
    // 不能让它一直显示「正在扫描」——用户会以为还在跑。标成已取消并说明结果不全。
    LaunchedEffect(backupId) {
        val s = state
        if (s is BackupSearchState.SearchingContent) {
            state = BackupSearchState.Done(
                titleHits = s.titleHits,
                contentHits = hits.count { it.matchedIn == MatchField.CONTENT },
                cancelled = true,
            )
        }
    }

    // 进入页面就聚焦搜索框：用户点「搜索」按钮进来，意图明确。
    // 但若是从详情返回（已有结果），就不该抢焦点把键盘弹出来。
    LaunchedEffect(Unit) {
        if (hits.isEmpty() && keyword.isBlank()) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    fun startSearch(query: String) {
        if (query.isBlank()) return
        val currentDir = dir ?: return
        job?.cancel()
        hits = emptyList()
        keyboardController?.hide()
        focusRequester.freeFocus()
        job = scope.launch {
            OfflineSearcher(context, currentDir)
                .search(
                    keyword = query,
                    summaries = threads,
                    searchContent = searchContent,
                    onState = { state = it },
                )
                .catch { e ->
                    // 取消是用户主动行为，不是错误；其余异常要告知
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    state = BackupSearchState.Done(0, 0)
                }
                .collect { hit ->
                    // 用列表副本触发重组。channelFlow 里 send 的是离散事件，
                    // 逐个追加是安全的；但必须**重新赋值**（而非 add），
                    // 否则 Compose 感知不到变化。
                    hits = hits + hit
                }
        }
    }

    // 新搜索开始时把列表滚回顶部，否则用户看到的是上一次的滚动位置
    LaunchedEffect(hits.size) {
        if (hits.size == 1) listState.scrollToItem(0)
    }

    MyScaffold(
        topBar = {
            TopAppBarContainer(
                topBar = {
                    Box(
                        modifier = Modifier
                            .height(64.dp)
                            .background(ExtendedTheme.colors.topBar)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        SearchBox(
                            keyword = keyword,
                            onKeywordChange = { keyword = it },
                            modifier = Modifier.fillMaxSize(),
                            focusRequester = focusRequester,
                            onKeywordSubmit = { startSearch(it) },
                            prependIcon = {
                                BackNavigationIcon(onBackPressed = { navigator.navigateUp() })
                            },
                            placeholder = {
                                Text(
                                    text = stringResource(
                                        id = R.string.hint_search_backup,
                                        summary?.forumName.orEmpty(),
                                    ),
                                    color = ExtendedTheme.colors.onTopBarSurface
                                        .copy(alpha = ContentAlpha.medium),
                                )
                            },
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            SearchStatusBar(
                state = state,
                searchContent = searchContent,
                onToggleSearchContent = {
                    searchContent = it
                    // 切换后立刻用当前关键词重搜，否则开关看起来没作用
                    if (keyword.isNotBlank()) startSearch(keyword)
                },
                onCancel = {
                    job?.cancel()
                    state = when (val s = state) {
                        is BackupSearchState.SearchingContent -> BackupSearchState.Done(
                            titleHits = s.titleHits,
                            contentHits = hits.count { it.matchedIn == MatchField.CONTENT },
                            cancelled = true,
                        )
                        is BackupSearchState.SearchingTitles -> BackupSearchState.Done(
                            titleHits = hits.size, contentHits = 0, cancelled = true,
                        )
                        else -> state
                    }
                },
            )

            when {
                keyword.isBlank() -> SearchHint(
                    text = stringResource(R.string.msg_search_backup_hint),
                )
                hits.isEmpty() && state is BackupSearchState.SearchingTitles -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
                hits.isEmpty() && state is BackupSearchState.Done -> SearchHint(
                    text = stringResource(R.string.msg_search_backup_no_result, keyword),
                )
                else -> LazyColumn(state = listState) {
                    items(hits, key = { "${it.threadId}" }) { hit ->
                        SearchResultItem(
                            hit = hit,
                            keyword = keyword,
                            onClick = {
                                navigator.navigate(
                                    ForumBackupThreadPageDestination(
                                        backupId = backupId,
                                        threadId = hit.threadId,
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

/**
 * 状态栏：显示当前阶段、进度，并提供「取消」。
 *
 * 正文扫描可能持续数分钟，没有进度与取消入口会让人以为卡死。
 */
@Composable
private fun SearchStatusBar(
    state: BackupSearchState,
    searchContent: Boolean,
    onToggleSearchContent: (Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    when (state) {
        BackupSearchState.Idle -> Unit

        BackupSearchState.SearchingTitles -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.msg_search_backup_titles),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
            ContentToggle(searchContent = searchContent, onChange = onToggleSearchContent)
        }

        is BackupSearchState.SearchingContent -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(
                        R.string.msg_search_backup_content_progress,
                        state.titleHits,
                        state.scannedThreads,
                        state.totalThreads,
                    ),
                    style = MaterialTheme.typography.caption,
                    color = ExtendedTheme.colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCancel, shape = RoundedCornerShape(100)) {
                    Text(text = stringResource(R.string.btn_cancel_search), fontSize = 13.sp)
                }
            }
            // 进度条让「还在跑」与「卡住了」区分得开
            val progress = if (state.totalThreads > 0) {
                state.scannedThreads.toFloat() / state.totalThreads
            } else 0f
            LinearProgressIndicator(
                progress = progress,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        is BackupSearchState.Done -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (state.cancelled) {
                    stringResource(R.string.msg_search_backup_done_cancelled, state.total)
                } else {
                    stringResource(
                        R.string.msg_search_backup_done,
                        state.titleHits,
                        state.contentHits,
                    )
                },
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * 「是否搜索正文」开关。
 *
 * 标题搜索是毫秒级、正文搜索是分钟级，这个选择对耗时影响巨大，
 * 必须让用户随时能切。
 */
@Composable
private fun ContentToggle(searchContent: Boolean, onChange: (Boolean) -> Unit) {
    TextButton(
        onClick = { onChange(!searchContent) },
        shape = RoundedCornerShape(100),
    ) {
        Text(
            text = stringResource(
                if (searchContent) R.string.btn_search_content_on else R.string.btn_search_content_off
            ),
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun StatusRow(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        style = MaterialTheme.typography.caption,
        color = ExtendedTheme.colors.textSecondary,
    )
}

@Composable
private fun SearchHint(text: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = ExtendedTheme.colors.textSecondary,
                modifier = Modifier.size(48.dp),
            )
            Text(
                text = text,
                fontSize = 14.sp,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
    }
}

/**
 * 一条搜索结果。
 *
 * 标题命中与正文命中的区别必须一眼可见：正文命中附带片段，
 * 用户才能判断「是不是想找的那句」。
 */
@Composable
private fun SearchResultItem(
    hit: BackupSearchHit,
    keyword: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = hit.title.ifBlank { "#${hit.threadId}" },
            style = MaterialTheme.typography.subtitle1,
            fontWeight = FontWeight.Medium,
            color = ExtendedTheme.colors.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        hit.snippet?.let { snippet ->
            Text(
                text = snippet,
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = listOf(
                hit.authorName.ifBlank { "—" },
                stringResource(R.string.msg_search_backup_reply_count, hit.replyNum),
                if (hit.matchedIn == MatchField.TITLE) {
                    stringResource(R.string.msg_search_backup_match_title)
                } else {
                    stringResource(R.string.msg_search_backup_match_content)
                },
            ).joinToString(" · "),
            style = MaterialTheme.typography.caption,
            color = ExtendedTheme.colors.textSecondary,
        )
    }
}
