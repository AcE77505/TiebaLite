package com.huanchengfly.tieba.post.ui.page.forum

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.RangeSlider
import androidx.compose.material.Slider
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.FloatingActionButton
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Tab
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.MarkUnreadChatAlt
import androidx.compose.material.icons.filled.PersonOutline
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VerticalAlignTop
import androidx.compose.material.rememberScaffoldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.eygraber.compose.placeholder.PlaceholderHighlight
import com.eygraber.compose.placeholder.material.fade
import com.eygraber.compose.placeholder.material.placeholder
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.api.models.protos.frsPage.ForumInfo
import com.huanchengfly.tieba.post.arch.GlobalEvent
import com.huanchengfly.tieba.post.arch.ImmutableHolder
import com.huanchengfly.tieba.post.arch.collectPartialAsState
import com.huanchengfly.tieba.post.arch.emitGlobalEvent
import com.huanchengfly.tieba.post.arch.emitGlobalEventSuspend
import com.huanchengfly.tieba.post.arch.onEvent
import com.huanchengfly.tieba.post.arch.onGlobalEvent
import com.huanchengfly.tieba.post.arch.pageViewModel
import com.huanchengfly.tieba.post.dataStore
import com.huanchengfly.tieba.post.getInt
import com.huanchengfly.tieba.post.models.ForumHistoryExtra
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.models.database.History
import com.huanchengfly.tieba.post.toastShort
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.page.LocalNavigator
import com.huanchengfly.tieba.post.ui.page.ProvideNavigator
import com.huanchengfly.tieba.post.ui.page.backup.ForumBackupFailedThreadsDialog
import com.huanchengfly.tieba.post.ui.page.destinations.BackupSettingsPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ForumDetailPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ForumSearchPostPageDestination
import com.huanchengfly.tieba.post.ui.page.destinations.ReplyPageDestination
import com.huanchengfly.tieba.post.ui.page.forum.generaltablist.GeneralTabListPage
import com.huanchengfly.tieba.post.ui.page.forum.generaltablist.GeneralTabListUiEvent
import com.huanchengfly.tieba.post.ui.page.forum.threadlist.ForumThreadListPage
import com.huanchengfly.tieba.post.ui.page.forum.threadlist.ForumThreadListUiEvent
import com.huanchengfly.tieba.post.ui.widgets.compose.Avatar
import com.huanchengfly.tieba.post.ui.widgets.compose.AvatarPlaceholder
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.Button
import com.huanchengfly.tieba.post.ui.widgets.compose.Chip
import com.huanchengfly.tieba.post.ui.widgets.compose.ClickMenu
import com.huanchengfly.tieba.post.ui.widgets.compose.ConfirmDialog
import com.huanchengfly.tieba.post.ui.widgets.compose.Dialog
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogNegativeButton
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogPositiveButton
import com.huanchengfly.tieba.post.ui.widgets.compose.FeedCardPlaceholder
import com.huanchengfly.tieba.post.ui.widgets.compose.LazyLoad
import com.huanchengfly.tieba.post.ui.widgets.compose.LazyLoadHorizontalPager
import com.huanchengfly.tieba.post.ui.widgets.compose.MenuScope
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.PagerTabIndicator
import com.huanchengfly.tieba.post.ui.widgets.compose.PullToRefreshLayout
import com.huanchengfly.tieba.post.ui.widgets.compose.ScrollableTabRow
import com.huanchengfly.tieba.post.ui.widgets.compose.Sizes
import com.huanchengfly.tieba.post.ui.widgets.compose.Switch
import com.huanchengfly.tieba.post.ui.widgets.compose.TabClickMenu
import com.huanchengfly.tieba.post.ui.widgets.compose.Toolbar
import com.huanchengfly.tieba.post.ui.widgets.compose.debounceClickable
import com.huanchengfly.tieba.post.ui.widgets.compose.picker.ListSinglePicker
import com.huanchengfly.tieba.post.ui.widgets.compose.rememberDialogState
import com.huanchengfly.tieba.post.ui.widgets.compose.rememberMenuState
import com.huanchengfly.tieba.post.ui.widgets.compose.states.StateScreen
import com.huanchengfly.tieba.post.utils.AccountUtil.LocalAccount
import com.huanchengfly.tieba.post.utils.HistoryUtil
import com.huanchengfly.tieba.post.utils.StringUtil.getShortNumString
import com.huanchengfly.tieba.post.utils.TiebaUtil
import com.huanchengfly.tieba.post.utils.appPreferences
import com.huanchengfly.tieba.post.utils.requestPinShortcut
import com.huanchengfly.tieba.post.utils.forumbackup.BackupIntent
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupEngine
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.ramcosta.composedestinations.annotation.DeepLink
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.math.absoluteValue
import kotlin.math.max
import kotlin.math.min


private val LoadDistance = 70.dp

fun getSortType(
    context: Context,
    forumName: String,
): Int {
    val defaultSortType = context.appPreferences.defaultSortType?.toIntOrNull() ?: 0
    return context.dataStore.getInt("${forumName}_sort_type", defaultSortType)
}

suspend fun setSortType(
    context: Context,
    forumName: String,
    sortType: Int,
) {
    context.dataStore.edit {
        it[intPreferencesKey("${forumName}_sort_type")] = sortType
    }
}

@Composable
private fun ForumHeaderPlaceholder(
    forumName: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AvatarPlaceholder(size = Sizes.Large)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(id = R.string.title_forum, forumName),
                    style = MaterialTheme.typography.h6,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (LocalAccount.current != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(100))
                        .placeholder(
                            visible = true,
                            color = MaterialTheme.colors.surface,
                            highlight = PlaceholderHighlight.fade(),
                        )
                        .padding(horizontal = 18.dp, vertical = 6.dp)
                ) {
                    Text(text = stringResource(id = R.string.button_sign_in), fontSize = 13.sp)
                }
            }
        }
        // 占位态也留出统计行的高度，避免数据到达时 header 突然变高
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(2) {
                Box(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .placeholder(
                            visible = true,
                            color = MaterialTheme.colors.surface,
                            highlight = PlaceholderHighlight.fade(),
                        )
                        .padding(horizontal = 32.dp, vertical = 10.dp)
                ) {}
            }
        }
    }
}

@Composable
private fun ForumHeader(
    forumInfoImmutableHolder: ImmutableHolder<ForumInfo>,
    onOpenForumInfo: () -> Unit,
    onBtnClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (forum) = forumInfoImmutableHolder
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Avatar(
                data = forum.avatar,
                size = Sizes.Large,
                contentDescription = null
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.debounceClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenForumInfo
                    )
                ) {
                    Text(
                        text = stringResource(id = R.string.title_forum, forum.name),
                        style = MaterialTheme.typography.h6,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
//                    Icon(
//                        imageVector = Icons.Rounded.KeyboardArrowRight,
//                        contentDescription = null,
//                        modifier = Modifier.size(16.dp)
//                    )
                }
                AnimatedVisibility(visible = forum.is_like == 1) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(
                            progress = max(
                                0F,
                                min(
                                    1F,
                                    forum.cur_score * 1.0F / (max(1.0F, forum.levelup_score * 1.0F))
                                )
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(100))
                                .height(8.dp),
                            color = ExtendedTheme.colors.primary,
                            backgroundColor = ExtendedTheme.colors.primary.copy(alpha = 0.25f)
                        )
                        Text(
                            text = stringResource(
                                id = R.string.tip_forum_header_liked,
                                forum.user_level.toString(),
                                forum.level_name
                            ),
                            style = MaterialTheme.typography.caption,
                            color = ExtendedTheme.colors.textSecondary,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
            val btnEnabled =
                (forum.is_like != 1) || (forum.sign_in_info?.user_info?.is_sign_in != 1)
            if (LocalAccount.current != null) {
                Button(
                    onClick = onBtnClick,
                    elevation = null,
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = ExtendedTheme.colors.primary,
                        contentColor = ExtendedTheme.colors.onAccent
                    ),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
                    enabled = btnEnabled
                ) {
                    val text = when {
                        forum.is_like != 1 -> stringResource(id = R.string.button_follow)
                        forum.sign_in_info?.user_info?.is_sign_in == 1 -> stringResource(
                            id = R.string.button_signed_in,
                            forum.sign_in_info.user_info.cont_sign_num
                        )

                        else -> stringResource(id = R.string.button_sign_in)
                    }
                    Text(text = text, fontSize = 13.sp)
                }
            }
        }
        // 关注数 / 帖子数：图标与样式复用搜索页（SearchForumPage）的 Chip。
        // 两个都为 0 时整行隐藏：proto3 未下发的字段默认为 0，显示「0 关注」会误导。
        if (forum.member_num > 0 || forum.post_num > 0) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (forum.member_num > 0) {
                    val concernText = forum.member_num.getShortNumString()
                    Chip(
                        text = concernText,
                        prefixIcon = {
                            Icon(
                                imageVector = Icons.Default.PersonOutline,
                                contentDescription = stringResource(
                                    id = R.string.forum_concern_num,
                                    concernText
                                )
                            )
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                }
                if (forum.post_num > 0) {
                    val postText = forum.post_num.getShortNumString()
                    Chip(
                        text = postText,
                        prefixIcon = {
                            Icon(
                                imageVector = Icons.Default.MarkUnreadChatAlt,
                                contentDescription = stringResource(
                                    id = R.string.forum_post_num,
                                    postText
                                )
                            )
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                }
            }
        }
    }
}

private fun shareForum(context: Context, forumName: String) {
    TiebaUtil.shareText(
        context,
        "https://tieba.baidu.com/f?kw=$forumName",
        context.getString(R.string.title_forum, forumName)
    )
}

private suspend fun sendToDesktop(
    context: Context,
    forum: ForumInfo,
    onSuccess: () -> Unit = {},
    onFailure: (String) -> Unit = {}
) {
    requestPinShortcut(
        context,
        "forum_${forum.id}",
        forum.avatar,
        context.getString(R.string.title_forum, forum.name),
        Intent(Intent.ACTION_VIEW).setData(Uri.parse("tblite://forum/${forum.name}")),
        onSuccess = onSuccess,
        onFailure = onFailure
    )
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterialApi::class)
@Destination(
    deepLinks = [
        DeepLink(uriPattern = "tblite://forum/{forumName}")
    ]
)
@Composable
fun ForumPage(
    forumName: String,
    viewModel: ForumViewModel = pageViewModel(),
    navigator: DestinationsNavigator
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    LazyLoad(loaded = viewModel.initialized) {
        viewModel.send(ForumUiIntent.Load(forumName, getSortType(context, forumName)))
        viewModel.initialized = true
    }

    val scaffoldState = rememberScaffoldState()
    val snackbarHostState = scaffoldState.snackbarHostState
    viewModel.onEvent<ForumUiEvent.SignIn.Success> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_sign_success,
                "${it.signBonusPoint}",
                "${it.userSignRank}"
            )
        )
    }
    viewModel.onEvent<ForumUiEvent.SignIn.Failure> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_sign_failed,
                it.errorMsg
            )
        )
    }
    viewModel.onEvent<ForumUiEvent.Like.Success> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_like_success,
                it.memberSum,
            )
        )
    }
    viewModel.onEvent<ForumUiEvent.Like.Failure> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_like_failed,
                it.errorMsg
            )
        )
    }
    viewModel.onEvent<ForumUiEvent.Unlike.Success> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_unlike_success
            )
        )
    }
    viewModel.onEvent<ForumUiEvent.Unlike.Failure> {
        snackbarHostState.showSnackbar(
            message = context.getString(
                R.string.toast_unlike_failed,
                it.errorMsg
            )
        )
    }

    val isLoading by viewModel.uiState.collectPartialAsState(
        prop1 = ForumUiState::isLoading,
        initial = false
    )
    val isError by viewModel.uiState.collectPartialAsState(
        prop1 = ForumUiState::isError,
        initial = false
    )
    val forumInfo by viewModel.uiState.collectPartialAsState(
        prop1 = ForumUiState::forum,
        initial = null
    )
    val tbs by viewModel.uiState.collectPartialAsState(prop1 = ForumUiState::tbs, initial = null)
    val navTabInfo by viewModel.uiState.collectPartialAsState(
        prop1 = ForumUiState::navTabInfo,
        initial = null
    )
    val generalTabs by remember {
        derivedStateOf {
            navTabInfo?.tab?.filter { it.isGeneralTab == 1 }?.filter { it.tabType == 15 } ?: emptyList()
        }
    }

    val account = LocalAccount.current
    val pagerState = rememberPagerState(pageCount = { 2 + generalTabs.size })
    val latestListState = rememberLazyListState()
    val goodListState = rememberLazyListState()

    // 自定义分区（第 3 个及之后的 tab）的滚动状态。
    // 这些页面的 LazyListState 原先在 GeneralTabListPage 内部自建，
    // pager 把远离的页面回收后状态就丢了，返回时列表跳回顶部。
    // 提到这里用 map 缓存，页面重建时复用的还是同一个 state。
    val generalTabListStates = remember {
        mutableStateMapOf<Int, LazyListState>()
    }
    fun generalTabListState(index: Int): LazyListState =
        generalTabListStates.getOrPut(index) { LazyListState() }

    val currentPage by remember {
        derivedStateOf {
            pagerState.currentPage
        }
    }

    val currentListState = if (currentPage == 0) latestListState else goodListState

    val coroutineScope = rememberCoroutineScope()

    val density = LocalDensity.current

    var heightOffset by rememberSaveable { mutableFloatStateOf(0f) }
    var headerHeight by rememberSaveable {
        mutableFloatStateOf(
            with(density) {
                (Sizes.Large + 16.dp * 2).toPx()
            }
        )
    }

    val isListAtTop by remember {
        derivedStateOf {
            currentListState.firstVisibleItemIndex == 0 && currentListState.firstVisibleItemScrollOffset == 0
        }
    }

    val isHeaderExpanded by remember {
        derivedStateOf { heightOffset == 0f }
    }

    val enablePullToRefresh by remember {
        derivedStateOf { currentPage < 2 && isListAtTop && isHeaderExpanded }
    }

    val isShowTopBarArea by remember {
        derivedStateOf {
            heightOffset.absoluteValue < headerHeight
        }
    }

    val unlikeDialogState = rememberDialogState()

    LaunchedEffect(forumInfo) {
        if (forumInfo != null && !context.appPreferences.incognitoMode) {
            val (forum) = forumInfo as ImmutableHolder<ForumInfo>
            HistoryUtil.saveHistory(
                History(
                    title = context.getString(R.string.title_forum, forum.name),
                    timestamp = System.currentTimeMillis(),
                    avatar = forum.avatar,
                    type = HistoryUtil.TYPE_FORUM,
                    data = forum.name,
                    extras = Json.encodeToString(ForumHistoryExtra(forum.id))
                )
            )
        }
    }

    if (account != null && forumInfo != null) {
        ConfirmDialog(
            dialogState = unlikeDialogState,
            onConfirm = {
                viewModel.send(
                    ForumUiIntent.Unlike(forumInfo!!.get { id }, forumName, tbs ?: account.tbs)
                )
            },
            title = {
                Text(
                    text = stringResource(
                        id = R.string.title_dialog_unfollow_forum,
                        forumName
                    )
                )
            }
        )
    }

    // ── 整吧备份 ─────────────────────────────────────────────────────────────

    // 备份配置面板：登录 / 头像 / 连发数 / 冷却间隔（每次备份前确认）
    val forumBackupConfigDialog = rememberDialogState()
    var cfgUseLogin by remember { mutableStateOf(context.appPreferences.forumBackupUseLogin) }
    var cfgWithAvatar by remember { mutableStateOf(context.appPreferences.forumBackupWithAvatar) }
    var cfgSkipWaterExp by remember { mutableStateOf(context.appPreferences.forumBackupSkipWaterExp) }
    var cfgSkipHuge by remember { mutableStateOf(context.appPreferences.forumBackupSkipHuge) }
    var cfgMaxFloors by remember { mutableStateOf(context.appPreferences.forumBackupMaxFloors.toFloat()) }
    var cfgBurst by remember { mutableStateOf(10f) }
    var cfgDelayMin by remember { mutableStateOf(1f) }
    var cfgDelayMax by remember { mutableStateOf(3f) }

    val forumBackupProgressDialog = rememberDialogState()
    var forumBackupText by remember { mutableStateOf("") }
    var forumBackupId by remember { mutableStateOf<Long?>(null) }
    val forumBackupRunning by ForumBackupManager.running.collectAsState()
    val forumBackupProgress by ForumBackupManager.progress.collectAsState()
    val isForumBackupRunning = forumBackupId != null && forumBackupRunning == forumBackupId
    // 列表阶段已结束、停在等待用户决定下一步的状态
    var forumBackupListPaused by remember { mutableStateOf(false) }
    // 诊断行（索引/差集状态），常驻显示在进度框里
    var forumBackupDiagnostic by remember { mutableStateOf<String?>(null) }
    // 该任务的失败帖清单（用于「未备份成功的帖子」按钮计数与弹窗）
    var forumBackupMeta by remember { mutableStateOf<BackupMeta?>(null) }
    val forumBackupFailedDialog = rememberDialogState()
    // 每次任务结束只提示一次
    var forumBackupNotified by remember { mutableStateOf(true) }
    // 本轮是否「无事可做」。引擎报 NothingToDo 后不能弹「备份完成」，
    // 否则用户会以为真的又备份了一遍（实际什么都没跑）。
    var forumBackupNothingToDo by remember { mutableStateOf(false) }

    // 失败 / 自动暂停的详情对话框：内容常驻且可复制，方便反馈
    val forumBackupErrorDialog = rememberDialogState()
    var forumBackupErrorText by remember { mutableStateOf("") }

    // 发现同吧未完成任务时的选择：继续上次 / 重新开始
    val forumBackupResumeDialog = rememberDialogState()
    var resumableMeta by remember { mutableStateOf<BackupMeta?>(null) }
    // 用户选过「重新开始」后要排除的旧任务：它们仍是暂停状态，
    // 不排除的话每次点「备份整个吧」都会又弹出续传提示。
    var discardedBackups by remember { mutableStateOf<Set<Long>>(emptySet()) }

    // 把引擎进度事件翻译成可读文案
    LaunchedEffect(forumBackupProgress) {
        val p = forumBackupProgress
        if (p == null || forumBackupId == null || p.backupId != forumBackupId) return@LaunchedEffect
        forumBackupText = when (val e = p.event) {
            is ForumBackupEngine.Progress.Listing ->
                if (e.expected > 0 && e.collected <= e.expected) {
                    // 只有预告值仍然成立时才显示分母。
                    // 服务端对 total_count 有截断（实测有吧给 10000，实际已超 17000），
                    // 分子超过分母时说明预告值不可信，此时只报已发现数，避免「17000 / 10000」的荒谬显示。
                    context.getString(
                        R.string.msg_forum_backup_listing_progress,
                        e.collected,
                        e.expected
                    )
                } else {
                    context.getString(R.string.msg_forum_backup_listing, e.collected)
                }
            is ForumBackupEngine.Progress.ListFailed ->
                context.getString(R.string.msg_forum_backup_list_retry, e.page, e.attempt)
            is ForumBackupEngine.Progress.PageSkipped ->
                context.getString(R.string.msg_forum_backup_page_skipped, e.page, e.message)
            is ForumBackupEngine.Progress.ListStoppedOnEmptyStreak ->
                context.getString(R.string.msg_forum_backup_empty_streak_stop, e.page)
            is ForumBackupEngine.Progress.WaterExpSkipped ->
                context.getString(R.string.msg_forum_backup_water_exp_skipped, e.count)
            is ForumBackupEngine.Progress.HugeThreadsSkipped ->
                context.getString(
                    R.string.msg_forum_backup_huge_skipped, e.count, e.maxFloors
                )
            is ForumBackupEngine.Progress.Diagnostic -> {
                forumBackupDiagnostic = e.text
                forumBackupText
            }
            is ForumBackupEngine.Progress.ThreadSkipped -> {
                // 清单刚变长，刷新一次让「未备份成功的帖子（N）」跟着涨
                coroutineScope.launch {
                    forumBackupMeta = runCatching {
                        ForumBackupManager.meta(context, p.backupId)
                    }.getOrNull()
                }
                context.getString(R.string.msg_forum_backup_thread_skipped, e.title, e.reason)
            }
            is ForumBackupEngine.Progress.ListStagePaused -> {
                forumBackupListPaused = true
                if (e.stoppedOnEmptyStreak) {
                    context.getString(R.string.msg_forum_backup_list_stage_stalled, e.collected)
                } else {
                    context.getString(R.string.msg_forum_backup_list_stage_paused, e.collected)
                }
            }
            is ForumBackupEngine.Progress.FetchingThread ->
                if (e.current <= 0) {
                    // 刚进入正文阶段、还没抓完第一帖。
                    // 这里要说明「已有多少帖完成过」，否则续跑时用户会以为从零开始。
                    if (e.doneBefore > 0) {
                        context.getString(
                            R.string.msg_forum_backup_fetching_resume,
                            e.doneBefore,
                            e.total,
                        )
                    } else {
                        context.getString(R.string.msg_forum_backup_fetching_start, e.total)
                    }
                } else {
                    // current 是「本次待抓清单里的第几个」，不是全吧序号。
                    // 换算成全局：已完成 + 本次进度。
                    context.getString(
                        R.string.msg_forum_backup_fetching,
                        e.doneBefore + e.current,
                        e.doneBefore + e.total,
                    )
                }
            is ForumBackupEngine.Progress.FetchingFloors ->
                context.getString(
                    R.string.msg_forum_backup_fetching_floors,
                    e.doneBefore + e.index,
                    e.doneBefore + e.total,
                    e.floors,
                )
            is ForumBackupEngine.Progress.MediaProgress ->
                context.getString(R.string.msg_forum_backup_media, e.current, e.total)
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
            is ForumBackupEngine.Progress.NothingToDo -> {
                forumBackupNothingToDo = true
                context.getString(R.string.msg_forum_backup_nothing_to_do, e.pending, e.failed)
            }
            is ForumBackupEngine.Progress.Finished ->
                context.getString(R.string.msg_forum_backup_done)
            else -> forumBackupText
        }
    }

    // 任务结束（完成 / 失败 / 自动暂停）：关闭进度框并给出明确结果反馈
    LaunchedEffect(forumBackupRunning, forumBackupId) {
        val id = forumBackupId ?: return@LaunchedEffect
        if (forumBackupRunning == id) {
            forumBackupNotified = false
            return@LaunchedEffect
        }
        if (forumBackupNotified) return@LaunchedEffect

        var meta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
        // 只在「终态」时才收尾。
        // forumBackupRunning 经 StateFlow 收集，可能比 start() 晚一帧，
        // 若不校验状态，启动瞬间会被误判成「已结束」并弹出假的暂停提示。
        fun isTerminalState(m: BackupMeta?): Boolean {
            val st = m?.state
            return st == BackupState.COMPLETED ||
                st == BackupState.FAILED ||
                st == BackupState.PAUSED ||
                st == BackupState.AUTO_PAUSED
        }
        // 若还没读到终态，稍等再读一次：引擎的落盘在 NonCancellable 里，
        // running 变 null 可能早于 manifest 写完。不重试的话这次的
        // 「结束原因 / 完整性」就漏掉了，只能等下次进页面才更新。
        if (!isTerminalState(meta)) {
            kotlinx.coroutines.delay(300)
            if (forumBackupRunning == id) return@LaunchedEffect
            meta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
        }
        val state = meta?.state
        if (!isTerminalState(meta)) return@LaunchedEffect

        // 列表阶段暂停是「等待用户决策」的中间状态，不是任务结束：
        // 必须保持进度框打开，否则「继续扫描 / 开始抓取正文」两个按钮就没了。
        //
        // 判据用落盘的 listStageDone，而不是 phase：列表此时其实已经扫完，
        // 不能靠 phase 表达「等待决策」这种额外含义。
        if (state == BackupState.PAUSED && meta.listStageDone) {
            forumBackupListPaused = true
            forumBackupNotified = true
            return@LaunchedEffect
        }

        forumBackupNotified = true
        // 终态时刷新一次失败帖清单：完成/暂停后用户可能要去看哪几帖没成功
        forumBackupMeta = meta

        // 本轮什么都没做：进度框保留并显示原因，不弹「备份完成」，
        // 也不因此把窗口关掉——那会让人误以为又跑了一遍。
        if (forumBackupNothingToDo) {
            forumBackupText = context.getString(
                R.string.msg_forum_backup_nothing_to_do_hint
            )
            return@LaunchedEffect
        }

        when (state) {
            // 成功与手动暂停用轻量 toast 即可
            BackupState.COMPLETED -> {
                val missing = meta.failedPages.orEmpty()
                val failedThreads = meta.failedThreads.orEmpty().size
                when {
                    // 有帖子没备份成功时优先说这件事：它比「缺了几页」更影响完整性，
                    // 而且可以直接在窗口里逐条重试。
                    failedThreads > 0 -> context.toastShort(
                        R.string.toast_forum_backup_done_with_failed,
                        meta.threadDone,
                        meta.postDone,
                        failedThreads,
                    )
                    missing.isEmpty() -> context.toastShort(
                        R.string.toast_forum_backup_done,
                        meta.threadDone,
                        meta.postDone,
                    )
                    else -> context.toastShort(
                        R.string.toast_forum_backup_done_with_gaps,
                        meta.threadDone,
                        missing.size,
                        missing.take(10).joinToString(", ") { it.toString() },
                    )
                }
                // 有失败帖时**保留进度框**：用户需要在这里看清单、重试。
                // 没有失败帖就照旧关掉，避免多此一举。
                if (failedThreads > 0) {
                    forumBackupText = context.getString(
                        R.string.msg_forum_backup_failed_summary,
                        failedThreads,
                    )
                    return@LaunchedEffect
                }
                forumBackupProgressDialog.show = false
            }
            BackupState.PAUSED -> {
                forumBackupProgressDialog.show = false
                context.toastShort(R.string.toast_forum_backup_paused_short)
            }
            // 失败 / 自动暂停需要用户看清原因并可能反馈，用常驻对话框并允许复制
            BackupState.FAILED, BackupState.AUTO_PAUSED -> {
                forumBackupProgressDialog.show = false
                forumBackupErrorText = buildString {
                    append(
                        context.getString(
                            if (state == BackupState.FAILED) {
                                R.string.toast_forum_backup_failed
                            } else {
                                R.string.toast_forum_backup_auto_paused_short
                            },
                            meta.lastError ?: "",
                        )
                    )
                    append("\n\n")
                    append(context.getString(R.string.msg_forum_backup_error_detail))
                    append("\n")
                    append(context.getString(R.string.forum_backup_stat_threads, meta.threadDone))
                    append("  ")
                    append(context.getString(R.string.forum_backup_stat_posts, meta.postDone))
                    append("  ")
                    append(context.getString(R.string.forum_backup_stat_replies, meta.replyDone))
                    append("  ")
                    append(context.getString(R.string.forum_backup_stat_media, meta.mediaDone))
                    append("\n")
                    append(context.getString(R.string.forum_backup_phase, ForumBackupManager.phaseLabel(meta.phase)))
                    // 索引诊断：续传失效时靠这一行定位是哪一环出了问题
                    meta.indexDiagnostic?.let {
                        append("\n")
                        append(it)
                    }
                }
                forumBackupErrorDialog.show()
            }
            else -> Unit
        }
    }

    // 打开进度框时读一次任务元信息（失败帖计数要用）
    LaunchedEffect(forumBackupProgressDialog.show, forumBackupId, forumBackupRunning) {
        val id = forumBackupId ?: return@LaunchedEffect
        if (!forumBackupProgressDialog.show) return@LaunchedEffect
        forumBackupMeta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
    }

    // 登记「该任务的进度窗口正开着」：点通知时据此忽略重复打开。
    DisposableEffect(forumBackupProgressDialog.show, forumBackupId) {
        val id = forumBackupId
        if (forumBackupProgressDialog.show && id != null) {
            ForumBackupManager.beginWatchingProgress(id)
            onDispose { ForumBackupManager.stopWatchingProgress(id) }
        } else {
            onDispose { }
        }
    }

    // 局部函数必须先声明后使用（Kotlin 局部作用域规则）
    /**
     * 把某个 backupId 接到进度弹窗上并启动。
     *
     * @param listOnly 只扫列表就停。**只对新建任务为 true**：新任务还没有摘要，
     *                 先让用户看到「共 N 帖」再决定是否抓正文，深页被截断时能补救。
     *
     *                 已有摘要的**续跑绝不能传 true**：planner 本来就会跳过列表，
     *                 再传 listOnly 会强行在「列表阶段」停下，制造出一次假的
     *                 「列表扫描已结束，等待决策」，看起来像又扫了一遍。
     * @param intent 运行意图，见 [BackupIntent]
     */
    fun attachForumBackup(
        id: Long,
        listOnly: Boolean = false,
        intent: BackupIntent = BackupIntent.CONTINUE,
    ) {
        forumBackupId = id
        forumBackupNotified = false
        forumBackupListPaused = false
        forumBackupDiagnostic = null
        forumBackupNothingToDo = false
        forumBackupText = context.getString(R.string.msg_forum_backup_listing, 0)
        forumBackupProgressDialog.show()
        ForumBackupManager.start(context, id, listOnly = listOnly, intent = intent)
    }

    /** 新建一份备份并启动。 */
    fun startNewForumBackup(
        useLogin: Boolean,
        withAvatar: Boolean,
        burstSize: Int,
        delayMin: Float,
        delayMax: Float,
        skipWaterExp: Boolean = cfgSkipWaterExp,
        skipHugeThreads: Boolean = cfgSkipHuge,
        maxFloors: Int = cfgMaxFloors.toInt().coerceAtLeast(0),
    ) {
        coroutineScope.launch {
            val id = ForumBackupManager.createTask(
                context = context,
                forumName = forumName,
                forumId = forumInfo?.get { id } ?: 0L,
                useLogin = useLogin,
                withAvatar = withAvatar,
                burstSize = burstSize,
                delayMin = delayMin,
                delayMax = delayMax,
                skipWaterExpThreads = skipWaterExp,
                skipHugeThreads = skipHugeThreads,
                maxFloors = maxFloors,
            )
            // 新建任务先只扫列表：让用户看到「共 N 帖」再决定是否抓正文
            attachForumBackup(id, listOnly = true)
        }
    }

    fun startForumBackup(
        useLogin: Boolean,
        withAvatar: Boolean,
        burstSize: Int,
        delayMin: Float,
        delayMax: Float,
        skipWaterExp: Boolean,
        skipHugeThreads: Boolean,
        maxFloors: Int,
    ) {
        // 必须先设置备份目录
        if (context.appPreferences.forumBackupPath.isNullOrEmpty()) {
            context.toastShort(R.string.msg_forum_backup_need_path)
            navigator.navigate(BackupSettingsPageDestination)
            return
        }
        // 记住本次选择，下次打开面板时沿用
        context.appPreferences.forumBackupUseLogin = useLogin
        context.appPreferences.forumBackupWithAvatar = withAvatar
        context.appPreferences.forumBackupSkipWaterExp = skipWaterExp
        context.appPreferences.forumBackupSkipHuge = skipHugeThreads
        context.appPreferences.forumBackupMaxFloors = maxFloors

        coroutineScope.launch {
            // 同吧已有未完成任务时，先问「继续」还是「重新开始」。
            // 不直接续传是因为用户可能就是想重抓一遍（比如上次参数选错了）。
            val resumable = runCatching {
                ForumBackupManager.findResumable(context, forumName, discardedBackups)
            }.getOrNull()
            if (resumable != null) {
                resumableMeta = resumable
                forumBackupResumeDialog.show()
                return@launch
            }
            startNewForumBackup(
                useLogin, withAvatar, burstSize, delayMin, delayMax,
                skipWaterExp, skipHugeThreads, maxFloors,
            )
        }
    }

    // 备份配置面板：每次备份前确认登录/头像/节奏参数
    Dialog(
        dialogState = forumBackupConfigDialog,
        title = { Text(text = stringResource(id = R.string.title_forum_backup_config)) },
        buttons = {
            DialogPositiveButton(
                text = stringResource(id = R.string.btn_start_backup),
                onClick = {
                    startForumBackup(
                        useLogin = cfgUseLogin,
                        withAvatar = cfgWithAvatar,
                        burstSize = cfgBurst.toInt().coerceAtLeast(1),
                        delayMin = cfgDelayMin,
                        delayMax = cfgDelayMax.coerceAtLeast(cfgDelayMin),
                        skipWaterExp = cfgSkipWaterExp,
                        skipHugeThreads = cfgSkipHuge,
                        maxFloors = cfgMaxFloors.toInt().coerceAtLeast(0),
                    )
                },
            )
            DialogNegativeButton(text = stringResource(id = R.string.button_cancel))
        },
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = stringResource(id = R.string.title_forum_backup_config_forum, forumName))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = stringResource(id = R.string.label_forum_backup_login))
                Switch(checked = cfgUseLogin, onCheckedChange = { cfgUseLogin = it })
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = stringResource(id = R.string.label_forum_backup_avatar))
                Switch(checked = cfgWithAvatar, onCheckedChange = { cfgWithAvatar = it })
            }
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
                    checked = cfgSkipWaterExp,
                    onCheckedChange = { cfgSkipWaterExp = it },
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
                            cfgMaxFloors.toInt(),
                        ),
                        style = MaterialTheme.typography.caption,
                        color = ExtendedTheme.colors.textSecondary,
                    )
                }
                Switch(
                    checked = cfgSkipHuge,
                    onCheckedChange = { cfgSkipHuge = it },
                )
            }
            if (cfgSkipHuge) {
                Text(
                    text = stringResource(
                        id = R.string.label_forum_backup_max_floors,
                        cfgMaxFloors.toInt(),
                    )
                )
                Slider(
                    value = cfgMaxFloors,
                    onValueChange = { cfgMaxFloors = it },
                    valueRange = 100f..5000f,
                    steps = 48,
                )
            }

            Text(text = stringResource(id = R.string.label_forum_backup_burst, cfgBurst.toInt()))
            Slider(
                value = cfgBurst,
                onValueChange = { cfgBurst = it },
                valueRange = 1f..30f,
                steps = 28,
            )

            Text(
                text = stringResource(
                    id = R.string.label_forum_backup_delay,
                    cfgDelayMin,
                    cfgDelayMax,
                )
            )
            // 用一个范围滑块同时控制上下限，避免两个独立滑块互相约束、容易拖错
            RangeSlider(
                value = cfgDelayMin..cfgDelayMax,
                onValueChange = { range ->
                    cfgDelayMin = range.start
                    cfgDelayMax = range.endInclusive.coerceAtLeast(range.start + 0.1f)
                },
                valueRange = 0.5f..30f,
                steps = 58,
            )
            Text(
                text = stringResource(
                    id = R.string.summary_forum_backup_config,
                    cfgBurst.toInt(),
                    cfgDelayMin,
                    cfgDelayMax,
                ),
                style = MaterialTheme.typography.caption,
                color = ExtendedTheme.colors.textSecondary,
            )
        }
    }

    // 发现同吧未完成任务：让用户选「继续上次」还是「重新开始」。
    // 之前只会在进度弹窗里给「继续」，弹窗一关就没有入口，只能新开一份重抓。
    Dialog(
        dialogState = forumBackupResumeDialog,
        title = { Text(text = stringResource(id = R.string.title_forum_backup_resume)) },
        buttons = {
            DialogPositiveButton(
                text = stringResource(id = R.string.btn_resume_backup),
                onClick = {
                    val id = resumableMeta?.id ?: return@DialogPositiveButton
                    // 已有摘要的续跑：按 manifest 状态决定，绝不强加 listOnly
                    attachForumBackup(id, listOnly = false)
                },
            )
            DialogNegativeButton(
                text = stringResource(id = R.string.btn_restart_backup),
                onClick = {
                    // 记住这份旧任务，后续不再提示续传它
                    resumableMeta?.let { discardedBackups = discardedBackups + it.id }
                    startNewForumBackup(
                        useLogin = cfgUseLogin,
                        withAvatar = cfgWithAvatar,
                        burstSize = cfgBurst.toInt().coerceAtLeast(1),
                        delayMin = cfgDelayMin,
                        delayMax = cfgDelayMax.coerceAtLeast(cfgDelayMin),
                    )
                },
            )
        },
    ) {
        val m = resumableMeta
        Text(
            text = stringResource(
                id = R.string.msg_forum_backup_resume_found,
                m?.forumName.orEmpty(),
                m?.threadDone ?: 0,
            ),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }

    // 失败 / 自动暂停详情：常驻对话框，内容可选中复制
    Dialog(
        dialogState = forumBackupErrorDialog,
        title = { Text(text = stringResource(id = R.string.title_forum_backup_error)) },
        buttons = {
            // 重试：自动暂停/失败后从这里直接续跑。
            // 引擎的差集逻辑会跳过已抓完的帖，所以「重试」不会从头再来。
            // 用裸 TextButton 而不是 DialogPositiveButton——后者点完会 dismiss()，
            // 而这个对话框需要在任务重新跑起来后由进度框接管，两个框不能同时消失。
            TextButton(
                onClick = {
                    val id = forumBackupId ?: return@TextButton
                    forumBackupErrorDialog.show = false
                    forumBackupNotified = false
                    forumBackupListPaused = false
                    forumBackupText = context.getString(R.string.msg_forum_backup_retrying)
                    forumBackupProgressDialog.show()
                    ForumBackupManager.start(context, id)
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = ExtendedTheme.colors.primary,
                    contentColor = ExtendedTheme.colors.onAccent,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_retry_backup),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            // 不能用 DialogPositiveButton：它的 onClick 之后会强制 dismiss()，
            // 复制完窗口就关了。这里用裸 TextButton，复制后保持窗口打开。
            TextButton(
                onClick = {
                    clipboardManager.setText(AnnotatedString(forumBackupErrorText))
                    context.toastShort(R.string.toast_copied)
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(100),
                colors = ButtonDefaults.textButtonColors(
                    backgroundColor = MaterialTheme.colors.secondary,
                    contentColor = MaterialTheme.colors.onSecondary,
                ),
            ) {
                Text(
                    text = stringResource(id = R.string.btn_copy_error),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            DialogNegativeButton(text = stringResource(id = R.string.button_ok))
        },
    ) {
        // SelectionContainer 让用户既能长按选中、也能配合上面的「复制」按钮一键复制
        SelectionContainer {
            Text(
                text = forumBackupErrorText,
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }
    }

    Dialog(
        dialogState = forumBackupProgressDialog,
        // 运行中禁止误关（关了就看不到进度与「跳过」按钮）；
        // 列表阶段等待决策时同样不能关——关掉就失去了「继续扫描 / 抓取正文」两个按钮。
        // 其余情况（已完成 / 已暂停 / 失败）必须能关，否则有失败帖时窗口会永远停在屏幕上。
        cancelable = !isForumBackupRunning && !forumBackupListPaused,
        cancelableOnTouchOutside = !isForumBackupRunning && !forumBackupListPaused,
        title = { Text(text = stringResource(id = R.string.title_forum_backup_progress)) },
        buttons = {
            // 失败帖清单入口：有失败帖就显示，运行中与结束后都能点。
            val failedCount = forumBackupMeta?.failedThreads.orEmpty().size
            if (failedCount > 0) {
                TextButton(
                    onClick = { forumBackupFailedDialog.show() },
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
            // 「跳过当前帖」：某帖在服务端卡死时不必干等它失败
            if (isForumBackupRunning) {
                TextButton(
                    onClick = {
                        val id = forumBackupId ?: return@TextButton
                        if (!ForumBackupManager.skipCurrentThread()) {
                            context.toastShort(R.string.toast_no_thread_to_skip)
                            return@TextButton
                        }
                        context.toastShort(R.string.toast_skipping_current_thread)
                        coroutineScope.launch {
                            forumBackupMeta = runCatching {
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
            // 列表阶段已跑完、停在等待决策时，给出「继续扫」与「进入正文」两个选择。
            // 以前这里只有暂停/继续，列表一结束就自动进入正文，深页被截断时无法补救。
            if (forumBackupListPaused && !isForumBackupRunning) {
                // 不能用 DialogPositiveButton / DialogNegativeButton：它们点完会
                // 无条件 dismiss()，窗口直接消失。这个弹窗是「等待决策」的状态载体，
                // 必须一直开着，直到任务真正跑起来（那时 isForumBackupRunning 为真）。
                TextButton(
                    onClick = {
                        val id = forumBackupId ?: return@TextButton
                        // RESCAN_LIST 必须显式声明：不能指望引擎从 phase 猜。
                        // 用户点这个按钮就是要补扫列表（新帖在前面），从头扫。
                        ForumBackupManager.start(
                            context, id, listOnly = true, intent = BackupIntent.RESCAN_LIST
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = MaterialTheme.colors.secondary,
                        contentColor = MaterialTheme.colors.onSecondary,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_continue_listing),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                TextButton(
                    onClick = {
                        val id = forumBackupId ?: return@TextButton
                        ForumBackupManager.start(context, id)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                        contentColor = ExtendedTheme.colors.text,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_start_fetching_posts),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            } else {
                DialogNegativeButton(
                    text = if (isForumBackupRunning) {
                        stringResource(id = R.string.btn_pause_backup)
                    } else {
                        stringResource(id = R.string.btn_resume_backup)
                    },
                    onClick = {
                        val id = forumBackupId ?: return@DialogNegativeButton
                        if (isForumBackupRunning) {
                            ForumBackupManager.pause()
                            context.toastShort(R.string.toast_backup_paused)
                        } else {
                            ForumBackupManager.start(context, id)
                        }
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (isForumBackupRunning) {
                CircularProgressIndicator()
            }
            Text(text = forumBackupText)
            // 诊断行常驻：不被后续进度事件覆盖。
            // 用 SelectionContainer 包住，便于长按选中复制。
            forumBackupDiagnostic?.let { d ->
                SelectionContainer {
                    Text(
                        text = d,
                        style = MaterialTheme.typography.caption,
                        color = ExtendedTheme.colors.textSecondary,
                    )
                }
                TextButton(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(d))
                        context.toastShort(R.string.toast_copied)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(100),
                    colors = ButtonDefaults.textButtonColors(
                        backgroundColor = ExtendedTheme.colors.text.copy(alpha = 0.1f),
                        contentColor = ExtendedTheme.colors.text,
                    ),
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_copy_diagnostic),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }
    }

    // 未备份成功的帖子：按失败原因分组，可逐组/全部重试。
    // 只含「连续失败被跳过」与「手动跳过」，不含规则过滤的跳过。
    ForumBackupFailedThreadsDialog(
        dialogState = forumBackupFailedDialog,
        backupId = forumBackupId,
        onRetry = { ids ->
            val id = forumBackupId ?: return@ForumBackupFailedThreadsDialog
            coroutineScope.launch {
                // 先等正在跑的那一轮落盘完成，否则它的收尾会用内存里的
                // failedThreads 把我们刚清掉的结果覆盖回去。
                ForumBackupManager.pauseAndWait()
                ForumBackupManager.clearFailedThreads(context, id, ids)
                forumBackupFailedDialog.show = false
                forumBackupNotified = false
                forumBackupListPaused = false
                forumBackupText = context.getString(R.string.msg_forum_backup_retrying)
                forumBackupDiagnostic = null
                forumBackupProgressDialog.show()
                // 必须是 RETRY_FAILED：只重抓这几帖，**不重扫列表**。
                ForumBackupManager.start(context, id, intent = BackupIntent.RETRY_FAILED)
                forumBackupMeta = runCatching { ForumBackupManager.meta(context, id) }.getOrNull()
                context.toastShort(R.string.toast_failed_threads_cleared)
            }
        },
    )

    // startForumBackup 已上移至配置面板之前（局部函数需先声明后使用）
    // ── End 整吧备份 ─────────────────────────────────────────────────────────
    onGlobalEvent<GlobalEvent.AddThreadSuccess>() {
        coroutineScope.launch {
            if (currentPage >= 2) {
                emitGlobalEvent(GeneralTabListUiEvent.BackToTop)
                emitGlobalEvent(GeneralTabListUiEvent.Refresh())
            } else {
                emitGlobalEventSuspend(
                    ForumThreadListUiEvent.BackToTop(
                        currentPage == 1
                    )
                )
                emitGlobalEventSuspend(
                    ForumThreadListUiEvent.Refresh(
                        currentPage == 1,
                        getSortType(
                            context,
                            forumName
                        )
                    )
                )
            }
        }
    }

    onGlobalEvent<ForumThreadListUiEvent.AddThread>(
        filter = { it.forumName == forumName },
    ) {
        if (account == null) {
            context.toastShort(R.string.title_not_logged_in)
        } else if (forumInfo != null) {
            navigator.navigate(
                ReplyPageDestination(
                    forumId = forumInfo!!.get { id },
                    forumName = forumName,
                    threadId = 0L,
                )
            )
        } else context.toastShort(R.string.toast_add_thread_failed)
    }

    ProvideNavigator(navigator = navigator) {
        StateScreen(
            modifier = Modifier.fillMaxSize(),
            isEmpty = forumInfo == null,
            isError = isError,
            isLoading = isLoading,
            onReload = {
                viewModel.send(
                    ForumUiIntent.Load(
                        forumName,
                        getSortType(context, forumName)
                    )
                )
            },
            loadingScreen = {
                LoadingPlaceholder(forumName)
            }
        ) {
            MyScaffold(
                scaffoldState = scaffoldState,
                backgroundColor = Color.Transparent,
                modifier = Modifier.fillMaxSize(),
                topBar = {
                    ForumToolbar(
                        forumName = forumName,
                        showTitle = !isShowTopBarArea,
                        menuContent = {
                            DropdownMenuItem(
                                onClick = {
                                    shareForum(context, forumName)
                                    dismiss()
                                }
                            ) {
                                Text(text = stringResource(id = R.string.title_share))
                            }
                            DropdownMenuItem(
                                onClick = {
                                    if (forumInfo != null) {
                                        val (forum) = forumInfo!!
                                        coroutineScope.launch {
                                            sendToDesktop(
                                                context,
                                                forum,
                                                onSuccess = {
                                                    coroutineScope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            message = context.getString(
                                                                R.string.toast_send_to_desktop_success
                                                            )
                                                        )
                                                    }
                                                },
                                                onFailure = {
                                                    coroutineScope.launch {
                                                        snackbarHostState.showSnackbar(
                                                            message = context.getString(
                                                                R.string.toast_send_to_desktop_failed,
                                                                it
                                                            )
                                                        )
                                                    }
                                                }
                                            )
                                        }
                                    }
                                    dismiss()
                                }
                            ) {
                                Text(text = stringResource(id = R.string.title_send_to_desktop))
                            }
                            DropdownMenuItem(
                                onClick = {
                                    unlikeDialogState.show()
                                    dismiss()
                                }
                            ) {
                                Text(text = stringResource(id = R.string.title_unfollow))
                            }
                            DropdownMenuItem(
                                onClick = {
                                    dismiss()
                                    // 先弹配置面板，确认参数后再开始
                                    forumBackupConfigDialog.show()
                                }
                            ) {
                                Text(text = stringResource(id = R.string.title_backup_whole_forum))
                            }
                        },
                        forumId = forumInfo?.get { id }
                    )
                },
                floatingActionButton = {
                    if (context.appPreferences.forumFabFunction != "hide" || (context.appPreferences.hideReply == true && context.appPreferences.forumFabFunction == "post")) {
                        FloatingActionButton(
                            onClick = {
                                when (context.appPreferences.forumFabFunction) {
                                    "refresh" -> {
                                        coroutineScope.launch {
                                            if (currentPage >= 2) {
                                                emitGlobalEvent(GeneralTabListUiEvent.BackToTop)
                                                emitGlobalEvent(GeneralTabListUiEvent.Refresh())
                                            } else {
                                                emitGlobalEventSuspend(
                                                    ForumThreadListUiEvent.BackToTop(
                                                        currentPage == 1
                                                    )
                                                )
                                                emitGlobalEventSuspend(
                                                    ForumThreadListUiEvent.Refresh(
                                                        currentPage == 1,
                                                        getSortType(
                                                            context,
                                                            forumName
                                                        )
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    "back_to_top" -> {
                                        coroutineScope.launch {
                                            if (currentPage >= 2) {
                                                emitGlobalEvent(GeneralTabListUiEvent.BackToTop)
                                            } else {
                                                emitGlobalEvent(
                                                    ForumThreadListUiEvent.BackToTop(
                                                        currentPage == 1
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    else -> {
                                        coroutineScope.launch {
                                            emitGlobalEvent(
                                                ForumThreadListUiEvent.AddThread(forumName)
                                            )
                                        }
                                    }
                                }
                            },
                            backgroundColor = ExtendedTheme.colors.windowBackground,
                            contentColor = ExtendedTheme.colors.primary,
                            modifier = Modifier.navigationBarsPadding()
                        ) {
                            Icon(
                                imageVector = when (context.appPreferences.forumFabFunction) {
                                    "refresh" -> Icons.Rounded.Refresh
                                    "back_to_top" -> Icons.Rounded.VerticalAlignTop
                                    else -> Icons.Rounded.Add
                                },
                                contentDescription = null
                            )
                        }
                    }
                }
            ) { contentPadding ->
                var isFakeLoading by remember { mutableStateOf(false) }
                LaunchedEffect(isFakeLoading) {
                    if (isFakeLoading) {
                        delay(1000)
                        isFakeLoading = false
                    }
                }

                PullToRefreshLayout(
                    refreshing = isFakeLoading,
                    enabled = enablePullToRefresh,
                    onRefresh = {
                        coroutineScope.emitGlobalEvent(
                            ForumThreadListUiEvent.Refresh(
                                currentPage == 1,
                                getSortType(
                                    context,
                                    forumName
                                )
                            )
                        )
                        isFakeLoading = true
                    }
                ) {
                    val headerNestedScrollConnection = remember {
                        object : NestedScrollConnection {
                            override fun onPreScroll(
                                available: Offset,
                                source: NestedScrollSource,
                            ): Offset {
                                if (available.y < 0) {
                                    val prevHeightOffset = heightOffset
                                    heightOffset = max(heightOffset + available.y, -headerHeight)
                                    if (prevHeightOffset != heightOffset) {
                                        return available.copy(x = 0f)
                                    }
                                }

                                return Offset.Zero
                            }

                            override fun onPostScroll(
                                consumed: Offset,
                                available: Offset,
                                source: NestedScrollSource,
                            ): Offset {
                                if (available.y > 0f) {
                                    // Adjust the height offset in case the consumed delta Y is less than what was
                                    // recorded as available delta Y in the pre-scroll.
                                    val prevHeightOffset = heightOffset
                                    heightOffset = min(heightOffset + available.y, 0f)
                                    if (prevHeightOffset != heightOffset) {
                                        return available.copy(x = 0f)
                                    }
                                }

                                return Offset.Zero
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .padding(contentPadding)
                            .nestedScroll(headerNestedScrollConnection)
                    ) {
                        Column {
                            val containerHeight by remember {
                                derivedStateOf {
                                    with(density) {
                                        (headerHeight + heightOffset).toDp()
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .height(containerHeight)
                                    .clipToBounds()
                            ) {
                                Box(
                                    modifier = Modifier
                                        .wrapContentHeight(
                                            align = Alignment.Bottom,
                                            unbounded = true
                                        )
                                        .onSizeChanged {
                                            headerHeight = it.height.toFloat()
                                        }
                                ) {
                                    forumInfo?.let { holder ->
                                        ForumHeader(
                                            forumInfoImmutableHolder = holder,
                                            onOpenForumInfo = {
                                                navigator.navigate(
                                                    ForumDetailPageDestination(
                                                        forumId = holder.get { this.id })
                                                )
                                            },
                                            onBtnClick = {
                                                val (forum) = holder
                                                when {
                                                    forum.is_like != 1 -> viewModel.send(
                                                        ForumUiIntent.Like(
                                                            forum.id,
                                                            forum.name,
                                                            tbs ?: account!!.tbs
                                                        )
                                                    )

                                                    forum.sign_in_info?.user_info?.is_sign_in != 1 -> {
                                                        viewModel.send(
                                                            ForumUiIntent.SignIn(
                                                                forum.id,
                                                                forum.name,
                                                                tbs ?: account!!.tbs
                                                            )
                                                        )
                                                    }
                                                }
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(16.dp)
                                        )
                                    }
                                }
                            }

                            val tabTextStyle = MaterialTheme.typography.button.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                letterSpacing = 0.sp
                            )

                            ScrollableTabRow(
                                selectedTabIndex = currentPage,
                                indicator = { tabPositions ->
                                    PagerTabIndicator(
                                        pagerState = pagerState,
                                        tabPositions = tabPositions
                                    )
                                },
                                divider = {},
                                backgroundColor = Color.Transparent,
                                contentColor = ExtendedTheme.colors.primary,
                                edgePadding = 0.dp,
                                modifier = Modifier
                                    .wrapContentWidth(align = Alignment.Start)
                                    .align(Alignment.Start)
                            ) {
                                var currentSortType by remember {
                                    mutableIntStateOf(
                                        getSortType(
                                            context,
                                            forumName
                                        )
                                    )
                                }
                                TabClickMenu(
                                    selected = currentPage == 0,
                                    onClick = {
                                        coroutineScope.launch {
                                            pagerState.animateScrollToPage(0)
                                        }
                                    },
                                    text = {
                                        Text(
                                            text = stringResource(id = R.string.tab_forum_latest),
                                            style = tabTextStyle
                                        )
                                    },
                                    menuContent = {
                                        ListSinglePicker(
                                            itemTitles = persistentListOf(
                                                stringResource(id = R.string.title_sort_by_reply),
                                                stringResource(id = R.string.title_sort_by_send)
                                            ),
                                            itemValues = persistentListOf(0, 1),
                                            selectedPosition = currentSortType,
                                            onItemSelected = { _, _, value, changed ->
                                                if (changed) {
                                                    currentSortType = value
                                                    coroutineScope.launch {
                                                        setSortType(context, forumName, value)
                                                        emitGlobalEvent(
                                                            ForumThreadListUiEvent.Refresh(
                                                                currentPage == 1,
                                                                value
                                                            )
                                                        )
                                                    }
                                                }
                                                dismiss()
                                            }
                                        )
                                    },
                                    selectedContentColor = ExtendedTheme.colors.primary,
                                    unselectedContentColor = ExtendedTheme.colors.textSecondary
                                )
                                Tab(
                                    selected = currentPage == 1,
                                    onClick = {
                                        coroutineScope.launch {
                                            pagerState.animateScrollToPage(1)
                                        }
                                    },
                                    selectedContentColor = ExtendedTheme.colors.primary,
                                    unselectedContentColor = ExtendedTheme.colors.textSecondary
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .padding(horizontal = 16.dp)
                                    ) {
                                        Text(
                                            text = stringResource(id = R.string.tab_forum_good),
                                            style = tabTextStyle
                                        )
                                    }
                                }
                                generalTabs.forEach { tab ->
                                    val tabIndex = 2 + generalTabs.indexOf(tab)
                                    var currentSortIndex by remember(tab.tabId) {
                                        mutableIntStateOf(0)
                                    }
                                    if (tab.sort_menu.isNotEmpty()) {
                                        TabClickMenu(
                                            selected = currentPage == tabIndex,
                                            onClick = {
                                                coroutineScope.launch {
                                                    pagerState.animateScrollToPage(tabIndex)
                                                }
                                            },
                                            text = {
                                                Text(
                                                    text = tab.tabName,
                                                    style = tabTextStyle
                                                )
                                            },
                                            menuContent = {
                                                ListSinglePicker(
                                                    itemTitles = tab.sort_menu.map { it.text }.toImmutableList(),
                                                    itemValues = tab.sort_menu.map { it.source_id }.toImmutableList(),
                                                    selectedPosition = currentSortIndex,
                                                    onItemSelected = { position, _, value, changed ->
                                                        if (changed) {
                                                            currentSortIndex = position
                                                            coroutineScope.launch {
                                                                emitGlobalEvent(GeneralTabListUiEvent.Refresh(sortType = value))
                                                            }
                                                        }
                                                        dismiss()
                                                    }
                                                )
                                            },
                                            selectedContentColor = ExtendedTheme.colors.primary,
                                            unselectedContentColor = ExtendedTheme.colors.textSecondary
                                        )
                                    } else {
                                        Tab(
                                            selected = currentPage == tabIndex,
                                            onClick = {
                                                coroutineScope.launch {
                                                    pagerState.animateScrollToPage(tabIndex)
                                                }
                                            },
                                            selectedContentColor = ExtendedTheme.colors.primary,
                                            unselectedContentColor = ExtendedTheme.colors.textSecondary
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier
                                                    .height(48.dp)
                                                    .padding(horizontal = 16.dp)
                                            ) {
                                                Text(
                                                    text = tab.tabName,
                                                    style = tabTextStyle
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (forumInfo != null) {
                                LazyLoadHorizontalPager(
                                    state = pagerState,
                                    modifier = Modifier.fillMaxSize(),
                                    key = { it },
                                    verticalAlignment = Alignment.Top,
                                    userScrollEnabled = true,
                                ) { pageIndex ->
                                    when (pageIndex) {
                                        0, 1 -> ForumThreadListPage(
                                            forumId = forumInfo!!.get { id },
                                            forumName = forumInfo!!.get { name },
                                            isGood = pageIndex == 1,
                                            lazyListState = if (pageIndex == 0) latestListState else goodListState
                                        )
                                        else -> {
                                            val tabIndex = pageIndex - 2
                                            if (tabIndex < generalTabs.size) {
                                                GeneralTabListPage(
                                                    forumId = forumInfo!!.get { id },
                                                    forumName = forumInfo!!.get { name },
                                                    navTabInfo = generalTabs[tabIndex],
                                                    viewModel = pageViewModel(key = "general_tab_$tabIndex"),
                                                    lazyListState = generalTabListState(tabIndex),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LoadingPlaceholder(
    forumName: String
) {
    val context = LocalContext.current

    MyScaffold(
        backgroundColor = Color.Transparent,
        modifier = Modifier
            .fillMaxSize(),
        topBar = {
            ForumToolbar(
                forumName = forumName,
                showTitle = false,
                menuContent = {
                    DropdownMenuItem(
                        onClick = {
                            shareForum(context, forumName)
                            dismiss()
                        }
                    ) {
                        Text(text = stringResource(id = R.string.title_share))
                    }
                }
            )
        }
    ) { contentPadding ->
        Column(modifier = Modifier.padding(contentPadding)) {
            ForumHeaderPlaceholder(
                forumName = forumName,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            )
            Row(modifier = Modifier.height(48.dp)) {
                persistentListOf(
                    stringResource(id = R.string.tab_forum_latest),
                    stringResource(id = R.string.tab_forum_good),
                ).fastForEach {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = it,
                            modifier = Modifier.placeholder(
                                visible = true,
                                color = MaterialTheme.colors.surface,
                                highlight = PlaceholderHighlight.fade(),
                            ),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.sp,
                            style = MaterialTheme.typography.button,
                        )
                    }
                }
            }
            repeat(4) {
                FeedCardPlaceholder()
            }
        }
    }
}

@Composable
private fun BackNavigationIconPlaceholder() {
    IconButton(
        onClick = {},
        enabled = false,
        modifier = Modifier.alpha(0f)
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = null
        )
    }
}

@Composable
private fun ForumToolbar(
    forumName: String,
    showTitle: Boolean,
    menuContent: @Composable (MenuScope.() -> Unit)? = null,
    forumId: Long? = null,
) {
    val navigator = LocalNavigator.current
    Toolbar(
        title = {
            if (showTitle) Text(
                text = stringResource(
                    id = R.string.title_forum,
                    forumName
                )
            )
        },
        navigationIcon = {
            BackNavigationIcon(onBackPressed = {
                val navigateUp =
                    navigator.navigateUp()
            })
        },
        actions = {
            if (forumId != null) {
                var lastClickTime by remember { mutableLongStateOf(0L) }
                IconButton(
                    onClick = {
                        val currentTime = System.currentTimeMillis()
                        val delayMillis = 500L
                        if (currentTime - lastClickTime >= delayMillis) {
                            navigator.navigate(ForumSearchPostPageDestination(forumName, forumId))
                        }
                        lastClickTime = currentTime
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = stringResource(id = R.string.btn_search_in_forum)
                    )
                }
            }
            Box {
                if (menuContent != null) {
                    val menuState = rememberMenuState()
                    ClickMenu(
                        menuContent = menuContent,
                        menuState = menuState,
                        triggerShape = CircleShape
                    ) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = stringResource(id = R.string.btn_more)
                            )
                        }
                    }
                }
            }
        }
    )
}
