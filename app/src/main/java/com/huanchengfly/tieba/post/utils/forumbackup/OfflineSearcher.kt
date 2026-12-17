package com.huanchengfly.tieba.post.utils.forumbackup

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.models.backup.store.BackupThreadRecord
import com.huanchengfly.tieba.post.utils.forumbackup.store.ShardReader
import com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/**
 * 备份的离线搜索。
 *
 * ## 两阶段
 *
 * 1. **标题 + 作者**：只读 `threads.bin`（几十 MB 的摘要），全部在内存里匹配，
 *    通常是毫秒级。结果立刻可用。
 * 2. **正文**：流式扫描数据分片（可能数 GB）。每帖解析出 `BackupThreadRecord`，
 *    在 `posts[].text` / `replies[].text` 里找关键词。
 *
 * 分阶段的原因见 [BackupSearchState]：合并成一个「搜索中」会让用户在头几秒
 * 看不到任何结果，误以为失败。
 *
 * ## 不受「两个月限制」
 *
 * 这是离线搜索相对在线搜索的核心价值：在线搜索受服务端限制，只能搜近期帖子；
 * 这里搜的是本地备份，多旧的帖都能命中。
 *
 * ## 可中断
 *
 * 正文扫描是数分钟级操作，必须能随时取消（协程取消即可，
 * `currentCoroutineContext().ensureActive()` 保证及时响应）。
 */
class OfflineSearcher(
    private val context: Context,
    private val dir: DocumentFile,
) {

    /**
     * 执行搜索。
     *
     * 结果按「标题命中优先」输出：先吐全部标题命中，再吐正文命中的（去重）。
     *
     * @param keyword 关键词，空串直接返回空流
     * @param searchContent 是否扫描正文。false 时只跑第一阶段（瞬时完成）
     * @param onState 阶段变化回调，供 UI 显示「搜索标题中 / 扫描正文 1200/40000」
     */
    fun search(
        keyword: String,
        summaries: List<ThreadSummary>,
        searchContent: Boolean,
        onState: (BackupSearchState) -> Unit,
    ): Flow<BackupSearchHit> = channelFlow {
        if (keyword.isBlank()) {
            onState(BackupSearchState.Done(0, 0))
            return@channelFlow
        }
        val query = keyword.trim()

        // ── 阶段 1：标题 + 作者 ──
        onState(BackupSearchState.SearchingTitles)
        val titleHits = mutableListOf<BackupSearchHit>()
        val titleHitIds = HashSet<Long>()
        for (summary in summaries) {
            currentCoroutineContext().ensureActive()
            // 只匹配标题。作者名不参与：搜作者应该走用户页，
            // 混进来会让「搜标题关键词」的结果被大量无关帖子淹没。
            val matched = OfflineSearchMatcher.matches(summary.title, query)
            if (!matched) continue
            titleHitIds += summary.threadId
            titleHits += BackupSearchHit(
                threadId = summary.threadId,
                title = summary.title,
                authorName = summary.authorName,
                replyNum = summary.replyNum,
                lastReplyTime = summary.lastReplyTime,
                matchedIn = MatchField.TITLE,
                shardIndex = summary.shardIndex,
                offset = summary.offset,
                length = summary.length,
            )
        }
        titleHits.forEach { send(it) }

        if (!searchContent || summaries.isEmpty()) {
            onState(BackupSearchState.Done(titleHits = titleHits.size, contentHits = 0))
            return@channelFlow
        }

        // ── 阶段 2：正文 ──
        onState(
            BackupSearchState.SearchingContent(
                titleHits = titleHits.size,
                scannedThreads = 0,
                totalThreads = summaries.size,
            )
        )
        var scanned = 0
        var contentHits = 0
        // 标题已命中的帖不再用正文重复报一次：用户要的是「找到哪些帖」，
        // 而不是同一帖出现两次
        val reader = ShardReader(context, dir)
        val readerByShard = summaries
            .filter { it.shardIndex >= 0 && it.length > 0 }
            .groupBy { it.shardIndex }

        for ((shardIndex, entries) in readerByShard.toSortedMap()) {
            currentCoroutineContext().ensureActive()
            // 按分片顺序读：同一个分片只打开一次，避免反复开关文件
            val pending = entries
                .filter { it.threadId !in titleHitIds }
                .associateBy { it.threadId }
            if (pending.isEmpty()) {
                scanned += entries.size
                continue
            }
            reader.scanShard(shardIndex) { payload, _, _ ->
                currentCoroutineContext().ensureActive()
                val record = runCatching {
                    BackupThreadRecord.ADAPTER.decode(payload)
                }.getOrNull() ?: return@scanShard
                val summary = pending[record.thread_id] ?: return@scanShard
                scanned++

                val snippet = OfflineSearchMatcher.findInThread(
                    postTexts = collectTexts(record),
                    keyword = query,
                )
                if (snippet != null) {
                    contentHits++
                    send(
                        BackupSearchHit(
                            threadId = record.thread_id,
                            title = summary.title,
                            authorName = summary.authorName,
                            replyNum = summary.replyNum,
                            lastReplyTime = summary.lastReplyTime,
                            matchedIn = MatchField.CONTENT,
                            snippet = snippet,
                            shardIndex = summary.shardIndex,
                            offset = summary.offset,
                            length = summary.length,
                        )
                    )
                }
                onState(
                    BackupSearchState.SearchingContent(
                        titleHits = titleHits.size,
                        scannedThreads = scanned,
                        totalThreads = summaries.size,
                    )
                )
            }
        }

        onState(
            BackupSearchState.Done(
                titleHits = titleHits.size,
                contentHits = contentHits,
            )
        )
    }.flowOn(Dispatchers.IO)

    /**
     * 取一帖里所有可搜索的文本：楼层正文 + 楼中楼。
     *
     * 用 protobuf 里预存的 `text` 字段，不重新拼 content——
     * 抓取时就为此专门存了纯文本。
     */
    private fun collectTexts(record: BackupThreadRecord): List<String> {
        val out = ArrayList<String>(record.posts.size * 2)
        for (post in record.posts) {
            if (post.text.isNotBlank()) out += post.text
            for (reply in post.replies) {
                if (reply.text.isNotBlank()) out += reply.text
            }
        }
        return out
    }

    /** 搜索是否被取消：调用方据此把状态标成「结果不完整」。 */
    fun isCancellation(e: Throwable): Boolean = e is CancellationException
}

/**
 * 搜索会话的进程级缓存。
 *
 * ## 为什么不能只用 `remember`
 *
 * 用户点开某条结果进帖子页、再返回时，搜索页的 Composable 会被重建，
 * `remember` 全部丢失——已输入的关键词和结果列表都没了。要重新搜一遍，
 * 而正文搜索是分钟级的。这是用户明确抱怨的问题。
 *
 * ## 为什么不做成 ViewModel
 *
 * 搜索结果可达上万个对象（标题+片段），塞进 SavedState 会撑爆 Bundle。
 * 而它本来就不需要跨进程恢复：进程死了重搜即可。进程级单例刚好。
 *
 * 以 backupId 为键：不同备份的搜索互不干扰。
 */
object SearchSessionCache {

    /** 一份搜索会话的完整状态。 */
    data class Session(
        val keyword: String = "",
        val state: BackupSearchState = BackupSearchState.Idle,
        val hits: List<BackupSearchHit> = emptyList(),
        /** 用户是否勾选了「搜索正文」 */
        val searchContent: Boolean = true,
    )

    private val sessions = HashMap<Long, Session>()

    @Synchronized
    fun get(backupId: Long): Session = sessions[backupId] ?: Session()

    @Synchronized
    fun put(backupId: Long, session: Session) {
        sessions[backupId] = session
    }

    @Synchronized
    fun clear(backupId: Long) {
        sessions.remove(backupId)
    }
}
