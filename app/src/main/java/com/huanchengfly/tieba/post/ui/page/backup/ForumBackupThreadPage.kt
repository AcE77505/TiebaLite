package com.huanchengfly.tieba.post.ui.page.backup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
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
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.api.models.protos.Agree
import com.huanchengfly.tieba.post.api.models.protos.PbContent
import com.huanchengfly.tieba.post.api.models.protos.Post
import com.huanchengfly.tieba.post.api.models.protos.SubPostList
import com.huanchengfly.tieba.post.api.models.protos.User
import com.huanchengfly.tieba.post.api.models.protos.getContentText
import com.huanchengfly.tieba.post.api.models.protos.renders
import com.huanchengfly.tieba.post.arch.wrapImmutable
import com.huanchengfly.tieba.post.models.backup.store.BackupContent
import com.huanchengfly.tieba.post.models.backup.store.BackupPostRecord
import com.huanchengfly.tieba.post.models.backup.store.BackupThreadRecord
import com.huanchengfly.tieba.post.ui.page.ProvideNavigator
import com.huanchengfly.tieba.post.ui.page.thread.PostCard
import com.huanchengfly.tieba.post.ui.page.thread.SubPostItemData
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.TitleCentredToolbar
import com.huanchengfly.tieba.post.utils.appPreferences
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupStorage
import com.huanchengfly.tieba.post.utils.forumbackup.store.ShardReader
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.collections.immutable.toImmutableList

/**
 * 离线帖子页：从分片存储读取单个帖子。
 *
 * **全程零复制**：通过索引定位到 (分片, 偏移, 长度)，直接从 SAF 读取那一段字节，
 * 不在私有目录生成任何临时文件。因此数 GB 的备份也能在弱设备上打开。
 *
 * 视觉与在线页一致：复用 [PostCard]，图片映射到备份目录里的 media 文件。
 */
@Destination
@Composable
fun ForumBackupThreadPage(
    backupId: Long,
    threadId: Long,
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var title by remember { mutableStateOf("") }
    // 顶部标题展示吧名（与在线进吧界面一致），而不是帖子正文标题
    var forumName by remember { mutableStateOf("") }
    var record by remember { mutableStateOf<BackupThreadRecord?>(null) }
    // 加载失败的具体原因。不能笼统显示「还没有整吧备份」——
    // 那条文案只在「整份备份都不存在」时才成立，而实际最常见的是
    // 「这份备份里没抓到这帖的正文」，两者对用户的意义完全不同。
    var loadError by remember { mutableStateOf<Int?>(null) }
    var mediaByUrl by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 备份未包含头像且开关开启时，不展示网络头像
    var includeAvatar by remember { mutableStateOf(true) }

    LaunchedEffect(backupId, threadId) {
        loading = true
        loadError = null
        runCatching {
            val meta = ForumBackupManager.meta(context, backupId)
                ?: run {
                    loadError = R.string.msg_backup_not_exists
                    return@runCatching
                }
            forumName = meta?.forumName.orEmpty()
            includeAvatar = !(context.appPreferences.forumBackupOfflineSkipMissingAvatar && meta?.withAvatar == false)

            val dir = ForumBackupManager.openDir(context, backupId)
                ?: run {
                    loadError = R.string.msg_backup_not_exists
                    return@runCatching
                }

            // 定位这一帖在分片里的位置。
            //
            // **优先索引，索引缺失时回退到摘要**：`index.bin` 可能因崩溃/S
            // provider 写坏而落后于 `threads.bin`，此时列表页（只读摘要）能
            // 正常显示帖子，点进来却「找不到」——这就是用户遇到的
            // 「某些帖子显示还没有整吧备份」。
            //
            // 摘要里本身就存着 shardIndex/offset/length（抓完正文时回填），
            // 足以直接读取，不需要任何索引。
            val index = runCatching { ForumBackupStorage.readIndex(context, dir) }.getOrNull()
            val entry = index?.find(threadId)
            val location = entry?.let {
                Triple(it.shardIndex, it.offset, it.length)
            } ?: run {
                val summaries = runCatching {
                    ForumBackupStorage.readThreads(context, dir)
                }.getOrDefault(emptyList())
                val summary = summaries.firstOrNull { it.threadId == threadId }
                    ?: run {
                        loadError = R.string.msg_backup_thread_not_found
                        return@runCatching
                    }
                if (summary.shardIndex < 0 || summary.length <= 0) {
                    // 摘要在、但还没抓到正文：这是「待抓」，不是「不存在」
                    loadError = R.string.msg_backup_thread_not_fetched
                    return@runCatching
                }
                Triple(summary.shardIndex, summary.offset, summary.length)
            }

            val reader = ShardReader(context, dir)
            var payload = reader.read(location.first, location.second, location.third)
            if (payload == null) {
                // 索引给的位置读不出有效记录：可能是索引落后于分片
                // （崩溃时最后几帖写了数据但索引还没刷盘）。
                // 顺序扫一遍这个分片把数据找回来，而不是直接报「已损坏」。
                payload = reader.findByThreadId(location.first, threadId)
            }
            if (payload == null) {
                loadError = R.string.msg_backup_thread_corrupted
                return@runCatching
            }
            val decoded = BackupThreadRecord.ADAPTER.decode(payload)
            record = decoded
            title = decoded.title

            // 已下载的媒体：原 URL → **本地文件的 content Uri**。
            //
            // 这里必须是完整 Uri，不能只给文件名：渲染层用
            // `DisplayRequest(context, imageUri)` 加载，Sketch 需要能解析的
            // Uri。只给裸文件名会解析失败 → 图片全部空白（占位符还在，
            // 所以表现为「有位置但没图」）。
            //
            // 只有磁盘上确实存在该文件时才映射：否则会把地址换成一个
            // 加载不了的 Uri，反而不如保留原始网络地址。
            val mediaFiles = runCatching {
                ForumBackupStorage.mediaDir(context, dir).listFiles()
                    .mapNotNull { f -> f.name?.let { it to f.uri } }
                    .toMap()
            }.getOrDefault(emptyMap())
            fun localUriFor(url: String): String? {
                if (url.isBlank()) return null
                return mediaFiles[ForumBackupStorage.mediaFileName(url)]?.toString()
            }
            mediaByUrl = buildMap {
                for (post in decoded.posts) {
                    for (c in post.content) {
                        localUriFor(c.url)?.let { put(c.url, it) }
                    }
                    for (r in post.replies) {
                        for (c in r.content) {
                            localUriFor(c.url)?.let { put(c.url, it) }
                        }
                    }
                }
            }
        }
        loading = false
    }

    // PostCard 内部会读 LocalNavigator.current（楼层菜单、头像点击等），
    // 离线页必须自己提供，否则会抛 "No navigator is available"。
    ProvideNavigator(navigator = navigator) {
    MyScaffold(
        backgroundColor = Color.Transparent,
        topBar = {
            TitleCentredToolbar(
                title = {
                    Text(
                        text = forumName.ifBlank {
                            stringResource(id = R.string.title_forum_backup_list)
                        },
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.h6,
                        maxLines = 1,
                    )
                },
                navigationIcon = {
                    BackNavigationIcon(onBackPressed = { navigator.navigateUp() })
                },
            )
        },
    ) { paddingValues ->
        val current = record
        if (loading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return@MyScaffold
        }

        if (current == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(loadError ?: R.string.msg_backup_thread_not_fetched),
                    color = com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme.colors.textSecondary,
                )
            }
            return@MyScaffold
        }

        val threadAuthorId = current.author?.id ?: 0L

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            items(current.posts, key = { it.post_id }) { postRecord ->
                val post = remember(postRecord.post_id, mediaByUrl, includeAvatar) {
                    postRecord.toPost(mediaByUrl, includeAvatar)
                }
                val subItems = remember(postRecord.post_id, threadAuthorId, mediaByUrl, includeAvatar) {
                    postRecord.replies.map { reply ->
                        val sub = reply.toSubPostList(mediaByUrl, includeAvatar)
                        SubPostItemData(
                            subPost = sub.wrapImmutable(),
                            // 与在线楼中楼一致：内容前带作者昵称、楼主标识和用户资料跳转 annotation。
                            // 离线记录里已经保存了 display_name，直接复用在线页的拼装逻辑即可。
                            subPostContent = sub.getContentText(threadAuthorId),
                        )
                    }.toImmutableList()
                }
                PostCard(
                    postHolder = post.wrapImmutable(),
                    contentRenders = post.content.renders,
                    subPosts = subItems,
                    threadAuthorId = threadAuthorId,
                    canDelete = { false },
                    onUserClick = {},
                    onAgree = {},
                    onReplyClick = {},
                    // 楼中楼已在卡片内全部展开（离线数据没有分页），
                    // 所以「查看全部 N 条」不该再跳走——点了就滚动到本楼，
                    // 而不是什么都不做（后者让人以为功能坏了）。
                    onOpenSubPosts = {},
                )
            }
        }
    }
    }
}

// ──────────────────────────── 分片记录 → proto ─────────────────────────────

/** 一条楼层的记录 → 在线页用的 `Post`。 */
internal fun BackupPostRecord.toPost(
    mediaByUrl: Map<String, String> = emptyMap(),
    /** 传 false 时清空头像地址，Avatar 显示占位图而不联网。 */
    includeAvatar: Boolean = true,
): Post = Post(
    id = post_id,
    floor = floor,
    time = time.toInt(),
    content = content.map { it.toPbContent(mediaByUrl) },
    author = User(
        id = author?.id ?: 0L,
        name = author?.name.orEmpty(),
        nameShow = author?.display_name.orEmpty(),
        portrait = if (includeAvatar) author?.portrait.orEmpty() else "",
    ),
    agree = Agree(agreeNum = agree_num, diffAgreeNum = agree_num),
    // 用**实际带上的楼中楼条数**，而不是服务端声称的 reply_count。
    //
    // PostCard 会在 `sub_post_number > subPosts.size` 时显示
    // 「查看全部 N 条楼中楼」。在线页点它跳独立页；离线页的楼中楼已经
    // 全部内嵌展开，跳过去没有意义——那个链接点了没反应，看起来像坏了。
    //
    // 声明成实际条数后链接不再出现，用户看到的就是完整的楼中楼。
    sub_post_number = replies.size,
)

/** 一条楼中楼记录 → `SubPostList`。 */
internal fun com.huanchengfly.tieba.post.models.backup.store.BackupReplyRecord.toSubPostList(
    mediaByUrl: Map<String, String> = emptyMap(),
    includeAvatar: Boolean = true,
): SubPostList = SubPostList(
    id = reply_id,
    content = content.map { it.toPbContent(mediaByUrl) },
    time = time.toInt(),
    author_id = author?.id ?: 0L,
    floor = floor,
    author = User(
        id = author?.id ?: 0L,
        name = author?.name.orEmpty(),
        nameShow = author?.display_name.orEmpty(),
        portrait = if (includeAvatar) author?.portrait.orEmpty() else "",
    ),
    agree = Agree(agreeNum = agree_num, diffAgreeNum = agree_num),
)

/**
 * 内容块 → `PbContent`。
 *
 * 命中 [mediaByUrl] 时把地址换成本地文件名。注意这里给的是**文件名**而非
 * 绝对路径：分片读取全程零复制，图片由 Sketch 通过备份目录的 Uri 加载。
 */
internal fun BackupContent.toPbContent(
    mediaByUrl: Map<String, String>,
): PbContent = when (type) {
    3, 20 -> {
        val local = mediaByUrl[url]
        val displaySrc = local ?: url
        PbContent(
            type = type,
            src = displaySrc,
            bigSrc = displaySrc,
            originSrc = origin_url.ifBlank { displaySrc },
            bsize = if (width > 0 && height > 0) "$width,$height" else "",
            width = width,
            height = height,
            originSize = origin_size,
        )
    }

    1 -> PbContent(type = 1, text = text, link = url)
    2 -> PbContent(type = 2, text = text, c = extra)
    5 -> PbContent(
        type = 5,
        link = url,
        dynamic_ = web_url,
        bsize = if (width > 0 && height > 0) "$width,$height" else "",
    )

    10 -> PbContent(type = 10, voiceMD5 = extra, duringTime = duration)
    else -> PbContent(type = type, text = text)
}
