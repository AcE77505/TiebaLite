package com.huanchengfly.tieba.post.utils.forumbackup

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.github.panpf.sketch.request.DownloadRequest
import com.github.panpf.sketch.request.DownloadResult
import com.github.panpf.sketch.request.execute
import com.huanchengfly.tieba.post.api.TiebaApi
import com.huanchengfly.tieba.post.api.models.protos.PbContent
import com.huanchengfly.tieba.post.api.models.protos.Post
import com.huanchengfly.tieba.post.api.models.protos.SubPostList
import com.huanchengfly.tieba.post.api.models.protos.User
import com.huanchengfly.tieba.post.api.models.protos.frsPage.FrsPageResponse
import com.huanchengfly.tieba.post.api.models.protos.pbPage.PbPageResponseData
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.BackupPhase
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.models.backup.FailedThreadInfo
import com.huanchengfly.tieba.post.models.backup.ListStopReason
import com.huanchengfly.tieba.post.models.backup.MediaOwner
import com.huanchengfly.tieba.post.models.backup.store.BackupAuthor
import com.huanchengfly.tieba.post.models.backup.store.BackupContent
import com.huanchengfly.tieba.post.models.backup.store.BackupPostRecord
import com.huanchengfly.tieba.post.models.backup.store.BackupReplyRecord
import com.huanchengfly.tieba.post.models.backup.store.BackupThreadRecord
import com.huanchengfly.tieba.post.repository.EmptyDataException
import com.huanchengfly.tieba.post.repository.FrsPageRepository
import com.huanchengfly.tieba.post.repository.PbPageRepository
import com.huanchengfly.tieba.post.utils.forumbackup.store.BackupIndex
import com.huanchengfly.tieba.post.utils.forumbackup.store.IndexEntry
import com.huanchengfly.tieba.post.utils.forumbackup.store.ShardReader
import com.huanchengfly.tieba.post.utils.forumbackup.store.ShardWriter
import com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 整吧备份引擎（分片存储版）。
 *
 * ## 为什么一帖只写一次
 *
 * 分片是只追加的，记录写入后不能原地更新。所以每帖必须**先把楼层和楼中楼
 * 全部抓完**，组装成完整的 [BackupThreadRecord] 再落盘。相比原先「先存首屏、
 * 后续补楼中楼」的两段式，这里语义更干净，也避免了更新已写记录。
 *
 * ## 流程
 *
 * ```
 * LIST_THREADS   翻吧页列表到 has_more=0 → 写 threads.bin（摘要）
 * FETCH_POSTS    逐帖抓楼层 + 楼中楼 → 写分片 + 追加索引
 * DOWNLOAD_IMAGES 下载图片与头像到 media/
 * DONE
 * ```
 *
 * ## 断点续传
 *
 * 已完成的 threadId 存在 index.bin 里；恢复时取「摘要全集 - 索引已有」的差集。
 * 分片本身是追加的，重启后从 manifest 记录的 shardIndex/shardSize 继续写。
 */
class ForumBackupEngine(
    private val context: Context,
    private val dir: DocumentFile,
    private val metaId: Long,
    private val pacer: RequestPacer = RequestPacer(),
) {

    /** 当前任务的元信息；每次更新都会落盘到 manifest.json。 */
    private var meta: BackupMeta = BackupMeta()

    /**
     * 是否跳过「水经验」帖的**运行时开关**。
     *
     * 不能只在 `collectThreads` 开头读一次 manifest 就完事：那样用户中途
     * 关掉/打开过滤不会生效，得等下一次重扫列表。这里做成可变状态，
     * 由 [updateFilters] 直接写，列表收集的每一帖都会读它。
     */
    @Volatile
    /** 上次 manifest 落盘时间，用于节流。 */
    private var lastManifestFlushAt: Long = 0L

    private var skipWaterExpEnabled: Boolean = true

    /** 是否跳过楼层过多的帖子（运行时开关，运行中可改）。 */
    @Volatile
    private var skipHugeThreadsEnabled: Boolean = true

    /** 楼层数上限；<= 0 表示不限制。 */
    @Volatile
    private var maxFloors: Int = FloorLimitFilter.DEFAULT_MAX_FLOORS

    /**
     * 用户点了「跳过当前帖」，值是**要跳过的 threadId**。
     *
     * 引擎正在抓的那一帖可能在服务端卡死（某页一直超时、楼中楼翻不完），
     * 等它自己失败要几分钟。这里记下目标帖，让抓取循环在翻页/翻楼时检查，
     * 命中就抛 [ThreadSkipRequestedException]。
     *
     * 为什么记 id 而不是布尔：布尔在被读到之前无法区分「用户想跳过刚抓完
     * 的那一帖」与「用户想跳过下一帖」。前者应当被丢弃，否则会误伤下一帖。
     */
    @Volatile
    private var skipCurrentTarget: Long = 0L

    /** 最近一次上报给 UI 的「正在抓取的帖子」，供 [requestSkipCurrent] 定位。 */
    @Volatile
    private var currentThreadId: Long = 0L

    /**
     * 请求跳过当前正在抓取的帖子。
     *
     * @return false 表示此刻没有正在抓取的帖（两帖之间、或已经抓完），
     *         调用方应据此提示用户，而不是假装跳过成功
     */
    fun requestSkipCurrent(): Boolean {
        val target = currentThreadId
        if (target == 0L) return false
        skipCurrentTarget = target
        return true
    }

    /** 检查是否该跳过这一帖；命中则清位并抛出，让抓取循环尽快退出。 */
    private fun ensureNotSkipRequested(threadId: Long) {
        if (skipCurrentTarget == threadId) {
            skipCurrentTarget = 0L
            throw ThreadSkipRequestedException()
        }
    }

    /**
     * 备份中途修改过滤开关，立即作用于后续收集到的帖。
     *
     * @param skipWaterExp 是否跳过标题含「水经验」的帖子
     * @param skipHugeThreads 是否跳过楼层过多的帖子
     * @param maxFloors 楼层上限，<= 0 表示不限制
     */
    fun updateFilters(
        skipWaterExp: Boolean,
        skipHugeThreads: Boolean = skipHugeThreadsEnabled,
        maxFloors: Int = this.maxFloors,
    ) {
        skipWaterExpEnabled = skipWaterExp
        skipHugeThreadsEnabled = skipHugeThreads
        this.maxFloors = maxFloors
    }

    /** 分片写入器，整个备份过程复用以减少 SAF 开关流开销。 */
    private var writer: ShardWriter? = null

    /** 本次新增的索引条目（连同已有的一起写回 index.bin）。 */
    private val newIndexEntries = mutableListOf<IndexEntry>()

    /** 已追加进 index.bin 的条目数，用于增量追加。 */
    private var persistedIndexEntries = 0

    /** 上一轮列表扫描是否因「连续空页」而收尾，供 listOnly 的提示复用。 */
    private var lastListStoppedOnEmptyStreak = false

    /** 本次跑出的帖子摘要（用于最终写 threads.bin）。 */
    private val summaries = mutableListOf<ThreadSummary>()

    /**
     * 本轮从 threads.bin 读回时的摘要条数。
     *
     * 写入前的下限：摘要只增不减，任何「比这个数少」的写入都会覆盖历史数据。
     * 真机上出现过「4 万帖的备份只剩 22 条摘要」——索引还在、摘要却被少量结果覆盖。
     */
    private var persistedSummariesAtLoad = 0

    /** 待下载媒体：url → ownerType。用 Map 天然去重。 */
    private val pendingMedia = LinkedHashMap<String, String>()

    /**
     * 此前已落盘的待下载 URL 全集。
     *
     * 续传时只会抓剩下的帖，`pendingMedia` 里没有之前那些帖的图片地址；
     * 若直接拿它覆盖 `media.txt`，早先记录的 URL 就丢了，那些图永远不会下载。
     */
    private var persistedMediaUrls: Set<String> = emptySet()

    /** 已下载的媒体文件名（url → 文件名）。 */
    private val downloadedMedia = HashMap<String, String>()

    /**
     * 执行（或继续）备份。
     *
     * @param intent 本次运行的**意图**（见 [BackupIntent]）。调用方必须显式声明，
     *               不再靠 manifest 的 phase 反推——那正是「点重试却重扫列表」
     *               这类无用功的来源。
     * @param listOnly 只跑「收集帖子列表」阶段，结束就停下（状态置 PAUSED）。
     * @return true 表示因 [listOnly] 在列表阶段停下，还没进入正文抓取
     * @throws CancellationException 用户暂停时抛出，状态已写为 PAUSED
     */
    suspend fun run(
        onProgress: suspend (Progress) -> Unit = {},
        listOnly: Boolean = false,
        intent: BackupIntent = BackupIntent.CONTINUE,
    ): Boolean {
        meta = ForumBackupStorage.readManifest(context, dir) ?: error("备份清单不存在")
        // 用 manifest 里的值初始化运行时开关（旧 manifest 缺失时默认跳过）
        skipWaterExpEnabled = meta.skipWaterExpThreads ?: true
        skipHugeThreadsEnabled = meta.skipHugeThreads ?: true
        maxFloors = meta.maxFloors

        if (meta.state == BackupState.COMPLETED) {
            onProgress(Progress.Diagnostic("已完成的备份：只补抓缺少的正文，不会重扫列表"))
        }

        // 必须在这里记下原始状态：下面 updateMeta 会把它改成 RUNNING，之后就读不到了。
        // 「什么都没做」时要还原成这个值，而不是写回 RUNNING（那会让暂停中的任务
        // 看起来一直在跑）。
        val originalState = meta.state
        val wasCompleted = originalState == BackupState.COMPLETED
        updateMeta(state = BackupState.RUNNING, lastError = null, clearError = true, persist = true)

        try {
            // ── 载入索引与摘要 ──
            //
            // 注意这里**只读**，不做任何重建。重建的判定放到算出计划之后：
            // 「重试失败帖」这种明确意图根本不需要碰索引的完整性。
            val existingIndex = ForumBackupStorage.readIndex(context, dir)
            newIndexEntries += existingIndex.entries()
            persistedIndexEntries = newIndexEntries.size

            val loadedSummaries = runCatching {
                ForumBackupStorage.readThreads(context, dir)
            }.getOrElse { e ->
                onProgress(
                    Progress.Diagnostic(
                        "threads.bin 读取失败(${e.message})，尝试从分片重建摘要…"
                    )
                )
                val rebuilt = runCatching {
                    ForumBackupStorage.rebuildThreadsFromShards(
                        context, dir, BackupThreadRecord.ADAPTER
                    )
                }.getOrDefault(emptyList())
                if (rebuilt.isNotEmpty()) {
                    runCatching { ForumBackupStorage.writeThreads(context, dir, rebuilt) }
                    onProgress(Progress.Diagnostic("已从分片重建 ${rebuilt.size} 条摘要"))
                }
                rebuilt
            }
            summaries += loadedSummaries
            persistedSummariesAtLoad = summaries.size

            // ── 算出本次要做什么 ──
            val doneIds = newIndexEntries.mapTo(HashSet()) { it.threadId }
            val skippedIds = meta.failedThreads.orEmpty().mapTo(HashSet()) { it.threadId }
            val pendingCount = summaries.count { it.threadId !in doneIds && it.threadId !in skippedIds }
            val plan = BackupPlanner.plan(
                intent = intent,
                phase = meta.phase,
                summaryCount = summaries.size,
                pendingCount = pendingCount,
                failedCount = meta.failedThreads.orEmpty().size,
                mediaPending = ForumBackupStorage.readMediaUrls(context, dir).size,
                listComplete = meta.listComplete,
            )
            if (plan.reason.isNotBlank()) {
                onProgress(Progress.Diagnostic("本次计划：${plan.reason}"))
            }

            // 什么都没得做就别空跑：直接保持原状态退出，绝不能标成「完成」。
            // 以前这种情况下 run() 会一路跑到结尾写 COMPLETED，用户以为备份好了。
            if (!plan.doesAnyWork && plan.listScan == ListScanMode.SKIP) {
                // 还原成进入前的状态：RUNNING 是临时的，不能当作结果留下
                updateMeta(state = originalState, persist = true)
                onProgress(
                    Progress.NothingToDo(
                        pending = pendingCount,
                        failed = meta.failedThreads.orEmpty().size,
                    )
                )
                return false
            }

            // ── 索引自愈：只在计划允许、且确实损坏时才做 ──
            //
            // 「重试失败帖」allowIndexRebuild = false：那几帖的 threadId 就在
            // 摘要里，索引对它们的判断完全够用，重建只是白读几十 GB 分片。
            if (plan.allowIndexRebuild) {
                healIndexAndSummaries(onProgress)
            }
            updateMeta(
                indexDiagnostic = indexDiagnostic(
                    read = newIndexEntries.size,
                    valid = newIndexEntries.count { it.threadId != 0L },
                    rebuilt = lastRebuiltCount,
                )
            )

            // ── 列表阶段 ──
            if (plan.listScan != ListScanMode.SKIP) {
                collectThreads(
                    onProgress = onProgress,
                    rescanFromStart = plan.listScan == ListScanMode.RESTART,
                    incremental = plan.listScan == ListScanMode.INCREMENTAL,
                )
            } else {
                // 列表阶段被跳过时，phase 必须诚实地停在「正文」，
                // 否则下次进入又会误判「列表还没扫」而重扫。
                updateMeta(phase = BackupPhase.FETCH_POSTS, listStageDone = false, persist = true)
            }

            // listOnly：列表阶段结束后停在这里，不自动进入正文。
            if (listOnly) {
                runCatching {
                    if (summaries.size >= persistedSummariesAtLoad) {
                        ForumBackupStorage.writeThreads(context, dir, summaries)
                    }
                }
                // phase 推进到 FETCH_POSTS：列表阶段**确实已经结束了**。
                // 绝不能退回 LIST_THREADS —— 那会让下次进入时误判「列表还没扫」。
                updateMeta(
                    state = BackupState.PAUSED,
                    phase = BackupPhase.FETCH_POSTS,
                    listStageDone = true,
                    persist = true,
                )
                onProgress(
                    Progress.ListStagePaused(
                        collected = summaries.size,
                        stoppedOnEmptyStreak = lastListStoppedOnEmptyStreak,
                    )
                )
                return true
            }

            // ── 正文阶段 ──
            if (plan.fetchPosts) {
                updateMeta(phase = BackupPhase.FETCH_POSTS, listStageDone = false, persist = true)
                fetchPosts(onProgress)
            }

            // 收尾：把索引与摘要、待下载媒体清单落盘
            withContext(Dispatchers.IO) {
                writer?.finish()
                writer = null
            }
            persistIndex(force = true)
            ForumBackupStorage.writeThreads(context, dir, summaries)
            persistMediaUrls()

            // ── 媒体阶段 ──
            if ((meta.withImages || meta.withAvatar) && plan.downloadMedia) {
                updateMeta(phase = BackupPhase.DOWNLOAD_IMAGES, persist = true)
                downloadMedia(onProgress)
            }

            updateMeta(state = BackupState.COMPLETED, phase = BackupPhase.DONE, persist = true)
            val final = meta
            onProgress(
                Progress.Finished(
                    threads = final.threadDone,
                    posts = final.postDone,
                    replies = final.replyDone,
                    failed = final.failedThreads.orEmpty().size,
                )
            )
            return false
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { persistOnInterrupt() }
            // 若停在列表阶段（还没推进到正文），把「被打断」也记成因，
            // 这样用户事后能区分「服务端不给内容」与「我自己按了暂停」。
            val inListPhase = meta.phase == BackupPhase.LIST_THREADS
            updateMeta(
                state = BackupState.PAUSED,
                listStopReason = if (inListPhase) ListStopReason.INTERRUPTED else null,
                persist = true,
            )
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) { persistOnInterrupt() }
            updateMeta(
                state = BackupState.FAILED,
                lastError = t.message ?: t.javaClass.simpleName,
                persist = true,
            )
            throw t
        }
    }

    /** 本次运行重建了多少条索引（仅用于诊断展示）。 */
    private var lastRebuiltCount = 0

    /** 诊断字符串，供备份列表与进度框展示。 */
    private fun indexDiagnostic(read: Int, valid: Int, rebuilt: Int): String =
        "idx=$read/$valid rebuilt=$rebuilt " +
            "bytes=${ForumBackupStorage.lastIndexBytes} " +
            "sums=${summaries.size} sumsBytes=${ForumBackupStorage.lastThreadsBytes} " +
            "done=${meta.threadDone}"

    /**
     * 索引与摘要的自愈。
     *
     * **只在 [BackupPlan.allowIndexRebuild] 为真时调用**：重建要扫全部分片，
     * 几十万帖就是几十 GB 读盘。用户点「重试这一组」时完全不需要它。
     *
     * ## 判定为什么不能是「条目数相等」
     *
     * 索引落盘是节流的（每 [INDEX_FLUSH_EVERY] 条写一次），而 `threadDone`
     * 每帖都更新。运行中两者本来就会差一个节流窗口，把它当损坏会让**每次
     * 暂停后的重试都触发全分片重建**。真正的判据见
     * [BackupPlanner.isIndexBroken]。
     */
    private suspend fun healIndexAndSummaries(onProgress: suspend (Progress) -> Unit) {
        lastRebuiltCount = 0

        // ── 摘要自愈：索引比摘要多出一倍以上，说明 threads.bin 丢过内容 ──
        val idxCount = newIndexEntries.count { it.threadId != 0L }
        if (idxCount > 0 && summaries.isNotEmpty() && idxCount > summaries.size * 2) {
            onProgress(
                Progress.Diagnostic("检测到摘要异常(索引 $idxCount / 摘要 ${summaries.size})，从分片重建…")
            )
            val rebuilt = runCatching {
                ForumBackupStorage.rebuildThreadsFromShards(context, dir, BackupThreadRecord.ADAPTER)
            }.getOrDefault(emptyList())
            if (rebuilt.size > summaries.size) {
                summaries.clear()
                summaries += rebuilt
                persistedSummariesAtLoad = summaries.size
                runCatching { ForumBackupStorage.writeThreads(context, dir, summaries) }
                onProgress(Progress.Diagnostic("已从分片重建 ${rebuilt.size} 条摘要"))
            }
        }

        // ── 索引自愈 ──
        val readEntries = newIndexEntries.size
        val validEntries = newIndexEntries.count { it.threadId != 0L }
        if (!BackupPlanner.isIndexBroken(validEntries, meta.threadDone, readEntries)) return

        onProgress(
            Progress.Diagnostic(
                "索引与进度不一致(有效 $validEntries / 记录 ${meta.threadDone})，正在重建…"
            )
        )
        // 先试最省事的路径：摘要里就带着每帖在分片里的位置
        val fromSummaries = summaries
            .filter { it.shardIndex >= 0 && it.length > 0 }
            .map {
                IndexEntry(
                    threadId = it.threadId,
                    shardIndex = it.shardIndex,
                    offset = it.offset,
                    length = it.length,
                )
            }
        if (fromSummaries.size > validEntries) {
            lastRebuiltCount = fromSummaries.size
            newIndexEntries.clear()
            newIndexEntries += fromSummaries
        } else {
            lastRebuiltCount = rebuildIndexFromShards()
            if (lastRebuiltCount > validEntries) {
                newIndexEntries.clear()
                newIndexEntries += rebuiltEntries
            }
        }
        if (newIndexEntries.size > validEntries) {
            ForumBackupStorage.writeIndex(context, dir, newIndexEntries)
            persistedIndexEntries = newIndexEntries.size
            onProgress(Progress.Diagnostic("索引已重建：$lastRebuiltCount 条"))
        }
    }

    /** 中断时的统一落盘：关分片、补索引、写摘要与待下载清单。任何一步失败都不阻断其余步骤。 */
    private suspend fun persistOnInterrupt() {
        runCatching { withContext(Dispatchers.IO) { writer?.finish() } }
        writer = null
        runCatching { persistIndex(force = true) }
        runCatching { ForumBackupStorage.writeThreads(context, dir, summaries) }
        // 清单也要落盘：否则恢复时媒体阶段无事可做，任务却显示「已完成」
        runCatching { persistMediaUrls() }
    }

    /**
     * 从分片重建索引。
     *
     * 索引损坏时（条目数少于 `threadDone`）的兜底：逐片顺序扫描，解析每条记录
     * 拿到 threadId，配合扫描时记录的 offset/length 重新拼出索引。
     *
     * 只有在索引对不上账时才会调用，正常路径不会走到这里。
     *
     * @return 重建出的条目数；同时把结果写入 [rebuiltEntries]
     */
    private suspend fun rebuildIndexFromShards(): Int {
        val reader = ShardReader(context, dir)
        rebuiltEntries.clear()
        for (shardIndex in reader.shardIndexes()) {
            currentCoroutineContext().ensureActive()
            reader.scanShard(shardIndex) { payload, offset, length ->
                val tid = runCatching {
                    BackupThreadRecord.ADAPTER.decode(payload).thread_id
                }.getOrNull() ?: return@scanShard
                if (tid != 0L) {
                    rebuiltEntries += IndexEntry(
                        threadId = tid,
                        shardIndex = shardIndex,
                        offset = offset,
                        length = length,
                    )
                }
            }
        }
        return rebuiltEntries.size
    }

    /** [rebuildIndexFromShards] 的结果，避免重复分配。 */
    private val rebuiltEntries = mutableListOf<IndexEntry>()

    /**
     * 把索引落盘。
     *
     * 这里**整份重写**而不是追加。
     *
     * 曾经为了省 IO 改用 `openOutputStream(uri, "wa")` 追加定长条目，但
     * SAF 各家 provider 对 `"wa"` 的实现差异很大（有的要求文件已存在、
     * 有的从 0 覆盖、有的直接把整个文件清空），一旦写错位置，索引就与分片
     * 对不上，续传时 `readIndex` 读到的条目数不足，于是**从第 1 帖重抓**。
     *
     * 索引是定长的，10 万帖也才 2.3MB，整份重写的开销远小于「续传失效后
     * 重抓几万帖」。正确性优先。
     */
    /**
     * 把索引落盘。
     *
     * ## 为什么不能每帖都写
     *
     * 每次 `writeIndex` 都是一次 SAF 跨进程调用（`openOutputStream("wt")`），
     * 要经过 `ExternalStorageProvider` 进程。真机日志显示这会带来两个后果：
     *
     * 1. **连坐被杀**：备份全程挂着该 provider 的连接，而华为的耗电管控
     *    会定期杀掉 `com.android.externalstorage`，AMS 随之把「依赖该 provider」
     *    的进程一起清掉——日志原文：`depends on provider ... in dying proc`。
     * 2. **耗电飙升**：实测 47mA，位居榜首。
     *
     * 所以改成攒够 [INDEX_FLUSH_EVERY] 条才写一次。代价是崩溃时最多丢这么多帖的
     * 索引（它们会被重抓，正文在分片里已有，不会重复占用太多空间），
     * 换来的是每秒数百次的 SAF 写降为每几十秒一次。
     */
    private suspend fun persistIndex(force: Boolean = false) {
        val pending = newIndexEntries.size - persistedIndexEntries
        if (pending <= 0) return
        if (!force && pending < INDEX_FLUSH_EVERY) return
        ForumBackupStorage.writeIndex(context, dir, newIndexEntries)
        persistedIndexEntries = newIndexEntries.size
    }
    /**
     * 落盘待下载媒体清单。
     *
     * 取「已落盘的 ∪ 本次抓到的」：续传时本次只抓了剩下的帖，
     * 直接覆盖会把早先记录的图片地址抹掉。
     */
    private suspend fun persistMediaUrls() {
        val merged = persistedMediaUrls + pendingMedia.keys
        if (merged.isEmpty()) return
        ForumBackupStorage.writeMediaUrls(context, dir, merged)
        persistedMediaUrls = merged
    }


    // ────────────────────────────────────────────────────────────────────────
    // 阶段 1：收集帖子摘要
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun collectThreads(
        onProgress: suspend (Progress) -> Unit,
        rescanFromStart: Boolean,
        /** 增量模式：追上旧边界即停，不翻完全部页 */
        incremental: Boolean = false,
    ) {
        // ── 排序方式：回复时间（0）──
        //
        // 曾经改成按发布时间（1），理由是「回复时间排序下帖子位置会漂移、
        // 理论上会漏帖」。但真机实测（同一个吧）推翻了这个取舍：
        //
        //   回复时间排序：能翻到 17000+ 条（567+ 页）
        //   发布时间排序：只到 9643 条（约 321 页）就被连续空页截断
        //
        // 也就是说按发布时间排序时**服务端深翻能力明显更差**，直接丢掉近一半
        // 帖子。漏帖只是理论风险，而翻不下去是实测发生的确定损失，所以改回
        // 回复时间。若将来要重试发布时间排序，必须先验证它能翻过 320 页。
        updateMeta(listSortType = SORT_BY_REPLY_TIME)

        // 旧 manifest 没有这个字段（Gson 会填 null），按默认「跳过」处理。
        // 注意这里**不建局部 val**：过滤开关运行中可改，每帖都读运行时状态。
        var skippedWaterExp = 0
        var skippedHugeThreads = 0

        val seen = summaries.mapTo(HashSet()) { it.threadId }
        // 起始页：
        // - 未完成的项目从 listPage 继续（那页很可能就是上次卡住的地方，
        //   重试同页有 seen 去重兜底，不会产生重复摘要）；
        // - **已完成的项目从第 1 页重扫**：它上次已经翻到尽头，从 listPage
        //   开始只会立刻撞到空页退出，等于什么都没扫。而新帖总是出现在前面，
        //   必须从头找。已有帖在 seen 里，不会重复收录。
        var page = if (rescanFromStart || incremental) 1 else meta.listPage.coerceAtLeast(1)
        // listPage 表示「已落盘的最后一页」，续传时先沿用这份摘要
        if (page > 1) onProgress(Progress.Listing(page - 1, summaries.size))
        var lastPersistedPage = page - 1
        // 上次写入 threads.bin 时的条数，用于防止「少量摘要覆盖大量摘要」
        var lastPersistedSummaryCount = summaries.size

        var failedPages = meta.failedPages.orEmpty()
        // 连续空页计数：单页为空不足以判定到底，见下方注释
        var consecutiveEmpty = 0
        // 当前页已重试了几次（空响应重试，与网络失败重试是两回事）
        var emptyRetry = 0
        // 因「连续空页但 has_more 仍为真」而收尾时置位，用于提示用户可能不完整
        var emptyStreakStop = false
        // 列表是否**确认扫到尽头**。只有服务端明说 has_more = 0 才算。
        // 其余退出路径（空页连击、页数预算耗尽、整页失败）一律视为不完整。
        var reachedListEnd = false
        // ── 增量模式专用 ──
        // 连续多少页「一条新帖都没收到」。达到阈值说明已经追平上次的边界，
        // 再往后翻都是旧内容，没必要继续。
        var consecutiveKnownPages = 0
        // 上次已收录的 threadId 全集（增量判定「新帖」的基准）
        val knownBefore = if (incremental) HashSet(seen) else emptySet()
        var incrementalStop = false
        // 动态页数上限。expected 只作参考，不可全信（服务端会截断），
        // 所以预算同时取「按预告值折算」与「保底上限」的较大者。
        //
        // **预算必须以起始页为下界**：续扫时 listPage 可能已经超过
        // MAX_LIST_PAGES（深页翻到 3000 页后暂停），若预算仍是 2000，
        // 循环条件 `page <= maxPages` 一开始就不成立 —— 点「继续」会
        // 什么都不做直接结束，用户看到的是「瞬间完成」。
        var maxPages = maxOf(MAX_LIST_PAGES, page)
        var expected = meta.expectedThreads

        while (maxPages <= 0 || page <= maxPages) {
            currentCoroutineContext().ensureActive()

            val response = try {
                requestListPageWithRetry(page, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 重试耗尽：记入缺失清单后跳过这一页。
                // 不能静默跳过——那会让用户以为备份完整。
                if (page !in failedPages) {
                    failedPages = failedPages + page
                    updateMeta(failedPages = failedPages)
                }
                onProgress(Progress.PageSkipped(page, e.message ?: "unknown"))
                page++
                continue
            }

            val data = response.data_
            val threads = data?.thread_list.orEmpty()

            // 第 1 页就拿到服务端的帖子总数预告，顺便推算需要翻多少页。
            // 注意 total_page 是按服务端自己的 page_size 算的，与我们请求的
            // rn 不一致（实测：12.5 万帖的服务端 total_page=1715，按 rn=30
            // 实际要翻 4172 页），所以只能自己用 total_count / rn 折算。
            //
            // 这个值是**参考值，不可全信**：服务端会截断（实测有吧返回 10000
            // 封顶而实际已超 17000）。它只用于展示与页数预算，绝不参与结束判定。
            val pageInfo = data?.page

            // 吧属性里的主题帖总数（`forum.thread_num`，field 10）。
            // 与 page.total_count 是**两个独立来源**，都要记下来：
            // 前者是吧本身的属性、不依赖分页参数，后者会随 rn 波动。
            // 两者都可能不扣除「审核隐藏」的帖子，所以只用于对照展示。
            val forumThreadNum = data?.forum?.thread_num ?: 0
            if (forumThreadNum > 0 && forumThreadNum != meta.forumThreadNum) {
                updateMeta(forumThreadNum = forumThreadNum)
            }

            val serverTotal = pageInfo?.total_count ?: 0
            if (serverTotal > 0) {
                // 只要是第一页（或预算尚未按真实值抬升过），就按最新值刷新预算。
                // 用 max 保证预算只增不减：预告值偏低时不会把预算压小。
                if (expected <= 0 || serverTotal > expected) {
                    expected = serverTotal
                    maxPages = maxOf(maxPages, listPageBudget(expected))
                    updateMeta(expectedThreads = expected, threadTotal = summaries.size)
                }
            }

            if (threads.isEmpty()) {
                // 空页不等于到底。深页偶发返回空是贴吧服务端的已知行为
                // （旧版代码甚至因此把 rn 从 90 降到 30）。直接 page++ 会
                // 静默丢掉整页内容，所以先在**同一页**上重试几次。
                val hasMore = pageInfo?.let { it.has_more != 0 } ?: false
                if (!hasMore) {
                    reachedListEnd = true
                    break
                }

                if (emptyRetry < EMPTY_PAGE_RETRY_TIMES) {
                    emptyRetry++
                    delay(EMPTY_PAGE_RETRY_DELAY_MS * emptyRetry)
                    // 页码不动，重试同一页
                    continue
                }

                // 同一页重试仍为空：认定这一页确实没有内容，前进一页
                emptyRetry = 0
                consecutiveEmpty++
                // 结束判定只看服务端的 has_more，预告值不参与（见上）。
                // 连续多页都如此说明服务端已无法返回更深的列表，只能收尾。
                if (consecutiveEmpty >= EMPTY_PAGES_BEFORE_STOP) {
                    emptyStreakStop = true
                    break
                }
                page++
                continue
            }

            consecutiveEmpty = 0
            emptyRetry = 0
            pacer.onSuccess()

            // 增量模式：本页收录了多少此前没见过的帖子
            var newThisPage = 0

            threads.forEach { t ->
                val tid = if (t.id != 0L) t.id else t.threadId
                if (tid == 0L || !seen.add(tid)) return@forEach

                // 增量模式：统计本页「本次新收录且上次没收录过」的帖子数。
                // 用 knownBefore 而不是 seen —— seen 已在本轮被 add 过。
                if (incremental && tid !in knownBefore) newThisPage++

                // 跳过「水经验」类帖子（标题含这三个字，严格匹配）。
                // 放在 seen.add 之后：即使被跳过也记入 seen，避免同一帖
                // 在后续页再次出现时被重复判定。
                if (shouldSkipThread(t.title, skipWaterExpEnabled)) {
                    skippedWaterExp++
                    return@forEach
                }

                // 跳过楼层过多的帖子：列表接口只给回复数，先做预估。
                // 正文阶段还会用服务端的楼层总数复核一次——这里只是省掉
                // 「抓完首屏才发现该跳过」的浪费。
                if (FloorLimitFilter.exceedsByReplyNum(
                        replyNum = t.replyNum,
                        maxFloors = maxFloors,
                        enabled = skipHugeThreadsEnabled,
                    )
                ) {
                    skippedHugeThreads++
                    return@forEach
                }

                val author = t.author ?: User()
                summaries += ThreadSummary(
                    threadId = tid,
                    title = t.title.orEmpty(),
                    authorId = author.id,
                    authorName = author.nameShow.takeIf { it.isNotBlank() } ?: author.name,
                    authorPortrait = author.portrait.orEmpty(),
                    replyNum = t.replyNum,
                    viewNum = t.viewNum,
                    createTime = t.createTime.toLong(),
                    lastReplyTime = t.lastTimeInt.toLong(),
                    isGood = t.isGood == 1,
                    isTop = t.isTop == 1,
                    // 以下三项在写入分片时回填
                    shardIndex = -1,
                    offset = -1,
                    length = 0,
                )
            }

            onProgress(Progress.Listing(page, summaries.size, expected))
            updateMeta(threadTotal = summaries.size)

            // has_more 必须从原始 page 读：repository 会剔除广告/直播，
            // 条数少于 page_size 但 has_more 仍可能为 1。
            val hasMore = pageInfo?.let { it.has_more != 0 } ?: false

            // ── 增量模式：追平旧边界就停 ──
            //
            // 按回复时间排序时新帖总在最前面，所以连续几页全是已知帖，
            // 说明已经翻过了「上次开始扫描时」的边界，再往后都是上次扫过的。
            if (incremental) {
                if (newThisPage == 0) {
                    consecutiveKnownPages++
                    if (consecutiveKnownPages >= INCREMENTAL_STOP_PAGES) {
                        incrementalStop = true
                        break
                    }
                } else {
                    consecutiveKnownPages = 0
                }
            }

            // 定期把摘要与页码一起落盘。两者必须同一次写，否则会出现
            // 「页码说翻到第 30 页、摘要却只到第 20 页」的错位。
            //
            // 摘要只增不减：summaries 是本轮从 threads.bin 读回 + 本次新收集的，
            // 条数不可能少于读回时的数量。若出现变少，说明内存状态被意外重置，
            // 此时写盘会把历史摘要覆盖掉——宁可跳过这次写入也不能丢数据。
            if ((page - lastPersistedPage) >= CHECKPOINT_PAGES || !hasMore) {
                if (summaries.size >= lastPersistedSummaryCount) {
                    ForumBackupStorage.writeThreads(context, dir, summaries)
                    lastPersistedSummaryCount = summaries.size
                    updateMeta(listPage = page)
                    lastPersistedPage = page
                }
            }

            page++
            if (!hasMore) {
                // 服务端明确说没有下一页了 —— 这是唯一能确认「列表扫完」的信号
                reachedListEnd = true
                break
            }
            pacer.beforeRequest()
        }

        // 无论是否因空页收尾，列表阶段**都已经结束了**，phase 必须推进。
        //
        // 以前 emptyStreakStop 为真时不推进 phase，于是 phase 永远停在
        // LIST_THREADS —— 用户下次点「继续」又会被判定「列表没扫完」而
        // 重扫一遍列表。真实原因由 Progress.ListStoppedOnEmptyStreak 告知，
        // 不靠 phase 承载这种额外语义。
        if (emptyStreakStop) {
            onProgress(Progress.ListStoppedOnEmptyStreak(page))
        }
        // 判定终止原因。顺序有意义：越具体的越优先。
        //
        // 「到期」与「页数预算」都能解释「为什么停在这么靠后的页」，
        // 而「页失败」与「空页」是服务端层面的问题，对排查更关键。
        val stopReason = when {
            incrementalStop -> ListStopReason.INCREMENTAL_CAUGHT_UP
            reachedListEnd -> ListStopReason.COMPLETED
            emptyStreakStop -> ListStopReason.EMPTY_STREAK
            // 有整页失败时优先报告它：那是「明确有内容但没拿到」，
            // 比「预算用完了」更值得用户注意。
            failedPages.isNotEmpty() -> ListStopReason.PAGES_FAILED
            else -> ListStopReason.PAGE_BUDGET_EXHAUSTED
        }

        // 增量模式停下时「旧边界之后的部分本来就不用重扫」，所以它不算缺帖，
        // listComplete 保持原值（之前已确认完整就仍是完整）。
        val listCompleteAfterScan = when (stopReason) {
            ListStopReason.INCREMENTAL_CAUGHT_UP -> meta.listComplete ?: true
            else -> reachedListEnd
        }
        // 把「列表到底扫完了没有」与「为什么停」一起落盘。
        // 这是后续所有「继续」决策的依据：不完整就必须允许续扫，
        // 而终止原因让用户事后知道上次到底卡在哪。
        updateMeta(
            phase = BackupPhase.FETCH_POSTS,
            listStageDone = false,
            listComplete = listCompleteAfterScan,
            listStopReason = stopReason,
            persist = true,
        )
        if (incrementalStop) {
            onProgress(Progress.IncrementalCaughtUp(summaries.size))
        }
        if (!reachedListEnd) {
            onProgress(
                Progress.ListIncomplete(
                    collected = summaries.size,
                    expected = expected,
                    failedPages = failedPages.size,
                )
            )
        }

        if (skippedWaterExp > 0) {
            onProgress(Progress.WaterExpSkipped(skippedWaterExp))
        }
        if (skippedHugeThreads > 0) {
            onProgress(Progress.HugeThreadsSkipped(skippedHugeThreads, maxFloors))
        }

        lastListStoppedOnEmptyStreak = emptyStreakStop
    }

    /**
     * 拉取一页列表，失败时**重试同一页**而不是直接跳过。
     *
     * 旧实现超时一次就 `page++`，那一页的 30 帖永久丢失且用户无从察觉。
     * 这里退避重试若干次，全部失败才把异常抛给调用方记入缺失清单。
     */
    private suspend fun requestListPageWithRetry(
        page: Int,
        onProgress: suspend (Progress) -> Unit,
    ): FrsPageResponse {
        var lastError: Exception? = null
        for (attempt in 0 until LIST_RETRY_TIMES) {
            if (attempt > 0) {
                // 线性退避：2s, 4s, 6s…… 避免同一时刻的重试继续撞限流
                delay(LIST_RETRY_DELAY_MS * attempt)
            }
            try {
                return FrsPageRepository
                    .frsPage(
                        forumName = meta.forumName,
                        page = page,
                        loadType = 0,
                        sortType = SORT_BY_REPLY_TIME,
                        forceNew = true,
                    )
                    .first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                onProgress(Progress.ListFailed(page, e.message ?: "unknown", attempt + 1))
                // 不调用 pacer.onFailure()：重试本身就是恢复机制，
                // 把它计入「连续失败」会让后续阶段更容易误触发自动暂停。
                // 全部重试都失败时，异常会抛给调用方记入缺失清单。
            }
        }
        throw lastError ?: IllegalStateException("拉取第 $page 页失败")
    }

    /**
     * 按预告帖数推算需要的页数上限。
     *
     * `rn = 30`，再留 [LIST_PAGE_HEADROOM] 倍余量：备份期间会有新帖涌入，
     * 且剔除广告后条数会波动。下限保持 [MAX_LIST_PAGES] 以免小吧被卡住。
     *
     * **重要**：服务端对 `total_count` 会截断（实测有吧返回 10000 的封顶值，
     * 而实际帖数已超过 17000）。所以这里算出的预算只能往上抬，不能往下压——
     * 若预告值偏低，真实所需页数会更多，宁可多翻也不能提前收尾。
     */
    private fun listPageBudget(expectedThreads: Int): Int {
        val needed = (expectedThreads + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE
        val padded = (needed * LIST_PAGE_HEADROOM).toInt()
        return maxOf(padded, MAX_LIST_PAGES)
    }

    // ────────────────────────────────────────────────────────────────────────
    // 阶段 2：逐帖抓取并写入分片
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun fetchPosts(onProgress: suspend (Progress) -> Unit) {
        val done = newIndexEntries.mapTo(HashSet()) { it.threadId }
        // 此前因连续失败被跳过的帖子不再重试，否则每轮都会在同样的帖子上
        // 走一遍「重试 → 退避 → 失败」，备份永远推进不了。
        val previouslySkipped = meta.failedThreads.orEmpty()
        val pendingRaw = summaries.filter { it.threadId !in done }
        val pending = FailedThreadReport.excludeSkipped(pendingRaw, previouslySkipped)
        val summaryIds = summaries.mapTo(HashSet()) { it.threadId }
        if (previouslySkipped.isNotEmpty()) {
            onProgress(
                Progress.Diagnostic(
                    "已跳过 ${previouslySkipped.size} 个此前抓取失败的帖子，可在备份窗口查看/重试"
                )
            )
        }

        // 本次运行的统计基线。
        //
        // 关键点：`done` 非空说明这是续跑，meta 里的 postDone/replyDone 已经是
        // 之前所有已完成帖子的累计值，可以直接作为基线。
        //
        // 但若 `pending.size` 等于 `summaries.size`（一条都没抓过，或索引损坏
        // 导致差集为空），基线必须归零——否则 stats 会从旧值继续往上加，
        // 表现为「楼层数比实际多、且越跑越大」。
        val resumingExisting = done.isNotEmpty() && pending.size < summaries.size
        val basePostDone = if (resumingExisting) meta.postDone else 0
        val baseReplyDone = if (resumingExisting) meta.replyDone else 0
        var floorsThisRun = 0
        var repliesThisRun = 0
        // 正文阶段因楼层超限被跳过的帖数
        var skippedHugeInFetch = 0
        // 连续「抓取失败被跳过」的帖数（成功抓一帖即清零）。
        // 用于区分「个别帖坏了」与「网络/风控整体不可用」。
        var skippedStreak = 0

        // 立即上报一次，别让 UI 干等第一帖抓完。
        // 单帖可能要翻多页楼层 + 每楼补抓楼中楼，第一帖耗时可能以分钟计；
        // 而此前第一次上报在抓完首帖之后，这段时间进度框停在上一阶段的文案上
        // （「列表扫描已结束」）一直转圈，看起来像卡死。
        onProgress(Progress.FetchingThread(0, pending.size, "", doneBefore = done.size))
        // 诊断：直接算出「索引里的 threadId 有多少真的出现在摘要里」。
        //
        // 这是判断续传为何失效的关键数字：
        //   hit == done.size  → 索引与摘要同源，差集正常
        //   hit == 0          → 索引里的 threadId 和摘要的完全不是一套，
        //                       差集必然把所有帖判为未抓（即「从第 1 帖重来」）
        val hit = done.count { it in summaryIds }
        // 已抓帖在摘要列表里的位置分布：决定「从第 1 帖开始」是否正确。
        // 若 minPos=0 且 maxPos 很小，说明已抓的是最前面那批，重抓才是 bug；
        // 若 minPos 很大（比如 41071），说明已抓的其实在末尾，从头抓是对的。
        val positions = summaries.indices.filter { summaries[it].threadId in done }
        val diag = "idx=${newIndexEntries.size} done=${done.size} hit=$hit " +
            "pend=${pending.size} sums=${summaries.size} " +
            "pos=${positions.firstOrNull() ?: -1}..${positions.lastOrNull() ?: -1}"
        updateMeta(indexDiagnostic = diag)

        // ── 一致性护栏：索引远多于摘要，说明 threads.bin 丢过内容 ──
        //
        // 正常时两者同步增长（每抓一帖各加一条）。摘要每 20 帖落一次盘，
        // 所以索引略多是正常的；但多出**一倍以上**只能是摘要被覆盖过——
        // 那时 index.bin 留着历史记录，threads.bin 却只剩一小截，hit 会接近 0。
        //
        // 这种情况继续跑会「跑完剩余 pending → 标记 COMPLETED」，
        // 用户看到「4 万帖只备份了 733 帖」却显示成功。必须停下报错。
        val orphanEntries = done.size - hit
        if (orphanEntries > 0 && done.size > summaries.size * 2) {
            // 走到这里说明摘要文件坏了（索引条目数超过摘要的两倍）。
            // 但分片里的正文是完好的——直接在 run() 开头统一修复后再进来，
            // 这里若还能触发，说明修复也失败了，只能报错。
            throw IllegalStateException(
                "摘要与索引不一致：索引 ${done.size} 条，摘要 ${summaries.size} 条。" +
                    "已尝试从分片恢复但仍缺 $orphanEntries 条，请删除该备份重新开始。"
            )
        }
        // 同时推给进度框：不用去备份列表翻，运行当下就能看到
        onProgress(Progress.Diagnostic(diag))
        if (pending.isEmpty()) {
            // 待抓清单为空也要报失败帖数：可能是「本次全被过滤/此前全失败」，
            // 用户仍然需要看到清单入口。
            reportFailedSummary(onProgress)
            return
        }

        // threadId → 在 summaries 里的下标。
        // 原来每帖都 `summaries.indexOfFirst`，几万帖是 O(n²)：
        // 10000 帖就要扫 5000 万次，这在弱设备上会明显拖慢进度。
        val summaryIndex = summaries.withIndex().associateTo(HashMap()) { it.value.threadId to it.index }

        for ((i, summary) in pending.withIndex()) {
            currentCoroutineContext().ensureActive()
            // 让「跳过当前帖」能定位到这一帖：UI 点按钮时不带帖子信息，
            // 只能靠引擎自己记下「现在正在抓谁」。
            currentThreadId = summary.threadId
            // 清掉指向**其它**帖的残留跳过意图。上一帖已经结束时用户可能刚点过
            // 「跳过」，那条意图属于已完成的帖，不能顺延到这一帖。
            if (skipCurrentTarget != 0L && skipCurrentTarget != summary.threadId) {
                skipCurrentTarget = 0L
            }

            try {
                val record = fetchThreadRecordWithRetry(
                    summary = summary,
                    onProgress = onProgress,
                    index = i,
                    total = pending.size,
                    doneBefore = done.size,
                )
                val payload = BackupThreadRecord.ADAPTER.encode(record)

                val shard = writableShard()
                val appended = shard.append(payload)

                newIndexEntries += IndexEntry(
                    threadId = record.thread_id,
                    shardIndex = appended.shardIndex,
                    offset = appended.offset,
                    length = appended.length,
                )
                // 回填摘要里的位置，供列表页直接定位
                val idx = summaryIndex[record.thread_id]
                if (idx != null && idx >= 0) {
                    summaries[idx] = summaries[idx].copy(
                        shardIndex = appended.shardIndex,
                        offset = appended.offset,
                        length = appended.length,
                        replyNum = record.reply_num,
                        lastReplyTime = record.last_reply_time,
                    )
                }

                pacer.onSuccess()
                skippedStreak = 0
                // 这一帖已经落盘，不再是「当前帖」：否则用户此刻点「跳过」
                // 会把已完成的它记进失败清单。
                currentThreadId = 0L

                // 先追加索引，再更新 manifest 统计。
                // 顺序很重要：manifest 里的 threadDone/postDone 是「已落盘」的口径，
                // 若先记统计再落索引，中途崩溃会让统计把重抓的帖重复计入。
                persistIndex()

                // postDone / replyDone 用「本次运行开始时为基线 + 本轮累计」，
                // 而不是 `meta.postDone + ...`。
                //
                // 后者在跨运行时会重复累加：暂停后继续时 meta.postDone 已是上次的
                // 总额，再往里加就变成两次之和，于是楼层数看起来比实际多、且越跑越多。
                floorsThisRun += record.posts.size
                repliesThisRun += record.posts.sumOf { it.replies.size }

                updateMeta(
                    lastThreadId = record.thread_id,
                    threadDone = newIndexEntries.size,
                    postDone = basePostDone + floorsThisRun,
                    replyDone = baseReplyDone + repliesThisRun,
                    shardIndex = appended.shardIndex,
                    shardSize = appended.offset + appended.length,
                )

                onProgress(
                    Progress.FetchingThread(
                        current = i + 1,
                        total = pending.size,
                        title = summary.title,
                        doneBefore = done.size,
                    )
                )

                // 摘要（含每帖在分片里的位置）每 20 帖落一次即可：
                // 摘要只用于列表展示与定位，重抓时会被回填覆盖，不影响正确性。
                if ((i + 1) % SUMMARY_FLUSH_EVERY == 0) {
                    ForumBackupStorage.writeThreads(context, dir, summaries)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ThreadSkipRequestedException) {
                // 用户手动跳过：记进失败清单（原因写明是手动），
                // 这样它在备份窗口里可见，之后还能单独重试。
                val reason = FailedThreadReport.REASON_MANUAL_SKIP
                val updated = FailedThreadReport.merge(
                    meta.failedThreads.orEmpty(),
                    FailedThreadInfo(
                        threadId = summary.threadId,
                        title = summary.title,
                        reason = reason,
                        failedAt = System.currentTimeMillis() / 1000,
                    ),
                )
                updateMeta(failedThreads = updated, persist = true)
                onProgress(Progress.ThreadSkipped(summary.threadId, summary.title, reason))
                // 手动跳过是用户意图，不累计「连续失败」，
                // 也不调用 pacer.onFailure()——否则跳几帖就会误触发自动暂停。
                skippedStreak = 0
                currentThreadId = 0L
            } catch (e: ThreadTooLargeException) {
                // 楼层超限：这是「主动跳过」，不是抓取失败。
                // 不能调 pacer.onFailure()，否则连续跳过几帖就会误触发自动暂停。
                currentThreadId = 0L
                skippedHugeInFetch++
                onProgress(
                    Progress.HugeThreadsSkipped(
                        count = skippedHugeInFetch,
                        maxFloors = e.maxFloors,
                    )
                )
            } catch (e: ThreadFetchExhaustedException) {
                // 这一帖**自己**连续重试仍失败 → 暂时跳过，记入失败清单。
                //
                // 注意这里只针对单帖：偶发一次失败会在
                // [fetchThreadRecordWithRetry] 内部重试掉，不会走到这里；
                // 因此「被跳过」的帖都是真的反复失败，值得列给用户看。
                // 与「水经验 / 楼层过多」的规则过滤完全不同，后者不进清单。
                val reason = FailedThreadReport.normalizeReason(e.causeMessage)
                val updated = FailedThreadReport.merge(
                    meta.failedThreads.orEmpty(),
                    FailedThreadInfo(
                        threadId = summary.threadId,
                        title = summary.title,
                        reason = reason,
                        failedAt = System.currentTimeMillis() / 1000,
                    ),
                )
                // 把「最后一次尝试」的请求/响应写进备份目录。
                // 只有到这里（真的重试耗尽）才落盘，抓成功的帖不会留下任何文件。
                runCatching { FailureCapture.persist(context, dir) }
                // 跳过是重要节点，必须立即落盘：否则进程一死，
                // 这帖又会回到待抓清单，下一轮继续撞它。
                updateMeta(failedThreads = updated, persist = true)
                onProgress(Progress.ThreadSkipped(summary.threadId, summary.title, reason))
                currentThreadId = 0L
                skippedStreak++
                // 安全阀：连续多个帖子都失败，说明不是个别帖的问题，
                // 而是网络断开或整站风控。此时继续跳过只会把待抓清单
                // 一条条标成失败，必须停下来让用户处理。
                if (skippedStreak >= MAX_CONSECUTIVE_SKIPS) {
                    autoPause("连续 $skippedStreak 个帖子抓取失败，疑似网络或风控问题")
                }
            } catch (e: Exception) {
                // 非「单帖抓取失败」的异常：分片写入失败、摘要写盘失败等。
                // 这些与具体帖子无关，跳过它毫无意义（下一帖同样会失败），
                // 必须停下来，否则会静默丢数据。
                throw e
            }

            pacer.beforeRequest()
        }

        // 正文阶段跑完：把「失败被跳过」的帖数报给 UI。
        reportFailedSummary(onProgress)
    }

    /** 上报「因失败被跳过」的帖数（0 时不打扰用户）。 */
    private suspend fun reportFailedSummary(onProgress: suspend (Progress) -> Unit) {
        val failedCount = meta.failedThreads.orEmpty().size
        if (failedCount > 0) {
            onProgress(Progress.FailedThreadsSummary(failedCount))
        }
    }

    /**
     * 抓一帖，失败时**在帖内重试**若干次；全失败才抛 [ThreadFetchExhaustedException]。
     *
     * 为什么按帖重试而不是「失败就跳过」：服务端偶发超时、空响应很常见，
     * 下一轮抓同一帖往往就好了。立刻跳过会把大量本可自动恢复的帖塞进
     * 失败清单，用户面对几百条「失败」反而无从判断。
     *
     * 重试都在**同一帖**上做，因此清单里出现的每一帖，都是真的反复失败。
     *
     * 手动跳过与楼层超限**不重试**：前者是用户意图，后者是规则过滤，直接抛。
     */
    private suspend fun fetchThreadRecordWithRetry(
        summary: ThreadSummary,
        onProgress: suspend (Progress) -> Unit,
        index: Int,
        total: Int,
        doneBefore: Int,
    ): BackupThreadRecord {
        var lastError: String? = null
        for (attempt in 0 until THREAD_RETRY_TIMES) {
            if (attempt > 0) {
                onProgress(
                    Progress.ThreadRetrying(summary.threadId, summary.title, attempt)
                )
                // 线性退避：同一帖连续失败多半是临时限流，退让一点再试
                delay(THREAD_RETRY_DELAY_MS * attempt)
                // 注意：这里**不**清跳过意图。用户可能在两次重试之间点了
                // 「跳过」，清掉就等于吞掉他的意图。
            }
            // 只录**最后一次**尝试的请求/响应：前几次失败多半是抖动，
            // 真正需要用户看的只有「重试耗尽那一次服务端回了什么」。
            // 更早的尝试显式关掉录制，避免把上一轮的残留带入这一轮。
            FailureCapture.begin(
                threadId = summary.threadId,
                threadTitle = summary.title,
                attempt = attempt + 1,
                capture = attempt == THREAD_RETRY_TIMES - 1,
            )
            try {
                val record = fetchThreadRecord(summary) { floors ->
                    // 进度上报失败不能拖垮抓取：它会落进外层 catch，
                    // 被误判成「这帖抓取失败」。
                    runCatching {
                        onProgress(
                            Progress.FetchingFloors(
                                index = index + 1,
                                total = total,
                                title = summary.title,
                                floors = floors,
                                doneBefore = doneBefore,
                            )
                        )
                    }
                }
                // 抓成功就丢弃录制：这帖不需要出现在失败清单里，
                // 也不该在用户的备份目录里留下任何调试文件。
                FailureCapture.discard()
                return record
            } catch (e: CancellationException) {
                FailureCapture.discard()
                throw e
            } catch (e: ThreadSkipRequestedException) {
                // 用户手动跳过：不重试
                FailureCapture.discard()
                throw e
            } catch (e: ThreadTooLargeException) {
                // 规则过滤：不重试（也不计入失败清单）
                FailureCapture.discard()
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                FailureCapture.recordError(lastError)
                // 单帖失败不计入 pacer 的连续失败：pacer 是「整体节奏」的
                // 健康度指标，单帖抖动不该把整轮任务拖进自动暂停。
                onProgress(Progress.ThreadFailed(summary.threadId, lastError))
            }
        }
        throw ThreadFetchExhaustedException(
            causeMessage = lastError ?: FailedThreadReport.UNKNOWN_REASON,
            attempts = THREAD_RETRY_TIMES,
        )
    }

    /**
     * 从一页响应里算出下一页的 pid 锚点。
     *
     * 与在线看帖的实现完全一致（`ThreadViewModel.getNextPagePostId`）：
     * 服务端在 `thread.pids` 里给出本页涉及的楼，减去本页实际拿到的
     * postId，剩下的最后一个就是下一页的起点。
     *
     * @return
     * - `null`：服务端没给 `pids`，**无法判断**还有没有下一页（保持按页码翻）
     * - `0`：`pids` 全部已取到 → 服务端没给「下一页从哪开始」，已经到底
     * - `>0`：下一页的锚点
     */
    private fun nextPagePostId(data: PbPageResponseData): Long? {
        val pids = data.thread?.pids.orEmpty()
            .split(',')
            .mapNotNull { it.trim().toLongOrNull() }
        if (pids.isEmpty()) return null
        val loaded = data.post_list.mapTo(HashSet()) { it.id }
        data.first_floor_post?.let { loaded += it.id }
        return pids.lastOrNull { it !in loaded } ?: 0L
    }

    /**
     * 抓一帖的全部内容：楼层 + 每楼楼中楼，一次性组装成完整记录。
     *
     * @param onFloorPage 每翻一页楼层时回调 (已取得的楼层数)，用于让 UI
     *                    在长帖上也有反馈——热门帖可能几百楼、每页 15 楼，
     *                    单帖耗时可达数分钟，期间不更新进度会像卡死。
     */
    private suspend fun fetchThreadRecord(
        summary: ThreadSummary,
        onFloorPage: suspend (Int) -> Unit = {},
    ): BackupThreadRecord {
        val first = PbPageRepository
            .pbPage(threadId = summary.threadId, page = 1, forumId = null)
            .first()
        ensureNotSkipRequested(summary.threadId)
        val firstData = first.data_ ?: error("空响应")
        val totalPage = firstData.page?.new_total_page ?: 1

        // 正文期复核：扫描期用回复数预判过，但那是估值（不含楼主层，
        // 且服务端 replyNum 与实际楼层可能不一致）。这里拿到权威的楼层总数
        // 后再判一次，避免把真正超限的帖子抓下来。
        //
        // 抛专用异常而不是 return 空记录：调用方要据此区分「跳过」与「抓取失败」，
        // 否则会被计进连续失败、误触发自动暂停。
        val totalFloors = firstData.page?.total_num ?: 0
        if (FloorLimitFilter.exceedsByTotalFloors(
                totalFloors = totalFloors,
                maxFloors = maxFloors,
                enabled = skipHugeThreadsEnabled,
            )
        ) {
            throw ThreadTooLargeException(summary.threadId, totalFloors, maxFloors)
        }

        // 用 postId 去重。
        //
        // 服务端分页存在重叠：同一楼可能出现在相邻两页，或首屏的
        // first_floor_post 与 post_list 同时带回。不去重的话楼层数会虚高，
        // 而且累加的 postDone 会随之无限增长——这正是「10 楼的帖子
        // 备份出 20 楼、越抓越多」的成因。
        val seenPostIds = HashSet<Long>()
        val allPosts = mutableListOf<Post>()
        fun addPost(p: Post?) {
            if (p == null) return
            if (p.id == 0L) return
            if (seenPostIds.add(p.id)) allPosts += p
        }
        addPost(firstData.first_floor_post)
        firstData.post_list.forEach { addPost(it) }

        // 首屏不参与节奏计数（模拟「点进帖子立刻看到」）
        pacer.markFirstScreen()

        // ── 翻页锚点（pid）──
        //
        // 服务端分页要求带上「下一页从哪一楼开始」的锚点，否则深页直接回空。
        // 真机抓包对照（同一个帖子、同一时刻）：
        //
        //   pid=0,      pn=2  → 响应 17 字节，data 里连 page 都没有
        //   pid=<游标>, pn=1  → 正常返回 15 楼
        //
        // 在线看帖一直带着它，所以浏览正常；备份此前只传 pn，于是第 2 页
        // 永远是空 —— 表现为「重试 3 次仍失败、整帖被跳过」。
        //
        // 游标算法照搬在线实现（ThreadViewModel.getNextPagePostId）：
        // thread.pids 是服务端给的「本页涉及的楼」清单，减去本页已拿到的，
        // 剩下的最后一个就是下一页的起点。
        var cursor = nextPagePostId(firstData)

        // 首页就把 pids 里的楼全给了 → 服务端没给「下一页从哪开始」→ 已到底。
        //
        // 这个判定很关键：page.total_num / has_more / new_total_page 在
        // 「帖子被审核、部分楼层被隐藏」时会**虚高**。实测该帖声明
        // total_num=30（2 页），实际只放行 15 楼，中间 2/3/4/16/18/19/21
        // 全被抽掉且未从总数里扣除。若按声明页数继续翻，只会拿到空响应。
        //
        // 另外：只有一页时不可能「翻不完」，与游标无关——单页帖的 pids
        // 里仍可能含被隐藏的楼（游标不为 0），只按游标判定会误抛「未抓全」。
        var reachedEnd = totalPage <= 1 || cursor == 0L

        if (!reachedEnd) {
            for (page in 2..totalPage) {
                currentCoroutineContext().ensureActive()
                ensureNotSkipRequested(summary.threadId)
                pacer.beforeRequest()
                val resp = try {
                    PbPageRepository
                        .pbPage(
                            threadId = summary.threadId,
                            page = page,
                            // 有锚点就带上：没有锚点的深页请求服务端会直接返回空
                            postId = cursor ?: 0L,
                            forumId = null,
                        )
                        .first()
                } catch (e: EmptyDataException) {
                    // 空页 = 服务端没有更多内容了。这与「网络失败」不同，
                    // 不该重试整帖（重试 3 次也还是空，白白把帖送进失败清单）。
                    reachedEnd = true
                    break
                }
                val pageData = resp.data_
                if (pageData == null) {
                    reachedEnd = true
                    break
                }
                val posts = pageData.post_list
                if (posts.isEmpty()) {
                    reachedEnd = true
                    break
                }
                // 首屏已取到的楼不再重复添加（分页边界会重叠）
                val before = allPosts.size
                posts.forEach { addPost(it) }
                pacer.onSuccess()
                // 一页全是重复的说明已经翻过界，没必要继续请求
                if (allPosts.size == before) {
                    reachedEnd = true
                    break
                }
                // 本页拿到新内容，按本页重新算下一页锚点；为 0 即已到底
                cursor = nextPagePostId(pageData)
                if (cursor == 0L) {
                    reachedEnd = true
                    break
                }
                // 长帖翻页时给 UI 一点反馈，避免看起来卡死
                onFloorPage(allPosts.size)
                if (page >= totalPage) reachedEnd = true
            }
        }
        // 首屏也汇报一次，短帖（只有一页）同样能看到楼层数
        onFloorPage(allPosts.size)

        // 没翻完就把半截内容当「完整」写进去，是不可接受的静默残缺：
        // 用户之后没有任何线索知道这帖少了一半。
        // 抛出去会走「重试 → 记入失败清单」的既有路径，用户能看到并再试。
        if (!reachedEnd) {
            throw IllegalStateException(
                "帖子 ${summary.threadId} 未抓全：服务端声明 $totalPage 页，" +
                    "实际只取到 ${allPosts.size} 楼后不再返回内容"
            )
        }

        val postRecords = mutableListOf<BackupPostRecord>()
        for (post in allPosts.sortedBy { it.floor }) {
            val pid = post.id
            if (pid == 0L) continue

            val author = post.author ?: User()

            // 楼中楼：首屏只带前 4 条，这里补全到服务端给出的总数
            val inlineReplies = post.sub_post_list?.sub_post_list.orEmpty()
            val replies = completeReplies(summary.threadId, post, inlineReplies)

            postRecords += BackupPostRecord(
                post_id = pid,
                floor = post.floor.toInt(),
                time = post.time.toLong(),
                author = author.toBackupAuthor(),
                content = post.content.map { it.toBackupContent() },
                text = post.toPlainText(),
                agree_num = post.agree?.agreeNum ?: 0L,
                replies = replies,
                reply_count = post.sub_post_number,
            )

            // 收集媒体
            if (meta.withImages) {
                post.content.forEach { c -> c.bestImageUrl()?.let { pendingMedia[it] = MediaOwner.POST_IMAGE } }
                replies.forEach { r ->
                    r.content.forEach { c -> c.url.takeIf { it.isNotBlank() }?.let { pendingMedia[it] = MediaOwner.REPLY_IMAGE } }
                }
            }
            if (meta.withAvatar) {
                avatarUrl(author.portrait)?.let { pendingMedia[it] = MediaOwner.AVATAR }
            }
        }

        return BackupThreadRecord(
            thread_id = summary.threadId,
            title = summary.title,
            author = BackupAuthor(
                id = summary.authorId,
                name = summary.authorName,
                display_name = summary.authorName,
                portrait = summary.authorPortrait,
            ),
            create_time = summary.createTime,
            last_reply_time = summary.lastReplyTime,
            reply_num = summary.replyNum,
            view_num = summary.viewNum,
            is_good = summary.isGood,
            is_top = summary.isTop,
            posts = postRecords,
            fetched_at = System.currentTimeMillis() / 1000,
            complete = true,
        )
    }

    /**
     * 补齐某一楼的楼中楼。
     *
     * 首屏已带前 4 条；若服务端总数更多，则翻页补齐。
     * 补抓失败时退化为「只保留首屏那几条」，不让整帖失败。
     */
    private suspend fun completeReplies(
        threadId: Long,
        post: Post,
        inline: List<SubPostList>,
    ): List<BackupReplyRecord> {
        val merged = LinkedHashMap<Long, SubPostList>()
        inline.forEach { merged[it.id] = it }

        val expected = post.sub_post_number
        if (expected > merged.size) {
            var page = 1
            var guard = 0
            while (merged.size < expected && guard++ < MAX_REPLY_PAGES) {
                currentCoroutineContext().ensureActive()
                ensureNotSkipRequested(threadId)
                pacer.beforeRequest()
                val ok = runCatching {
                    val resp = TiebaApi.getInstance()
                        .pbFloorFlow(threadId, post.id, 0L, page, 0L)
                        .first()
                    val list = resp.data_?.subpost_list.orEmpty()
                    if (list.isEmpty()) {
                        if (pacer.onFailure()) throw IllegalStateException("楼中楼连续返回空")
                        false
                    } else {
                        list.forEach { merged[it.id] = it }
                        pacer.onSuccess()
                        val pg = resp.data_?.page
                        val hasMore = pg != null && pg.has_more != 0 && pg.current_page < pg.total_page
                        hasMore
                    }
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    // 「跳过当前帖」必须穿透这里的兜底：runCatching 会把异常
                    // 吞成 false，用户点了跳过却毫无反应（楼多的帖子尤其明显）。
                    if (e is ThreadSkipRequestedException) throw e
                    false
                }
                if (!ok) break
                page++
            }
        }

        return merged.values
            .sortedBy { it.time }
            .map { it.toBackupReplyRecord() }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 阶段 3：媒体下载
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun downloadMedia(onProgress: suspend (Progress) -> Unit) {
        // 续传时抓取阶段已被跳过，pendingMedia 是空的 → 从落盘的清单恢复，
        // 否则剩余图片永远不会下载，任务却会被标记成「已完成」。
        val persisted = ForumBackupStorage.readMediaUrls(context, dir)
        persisted.forEach { pendingMedia.getOrPut(it) { "" } }
        persistedMediaUrls = persisted.toSet()
        // 已下载过的（media/ 里已有同名文件）直接跳过，不重复请求
        val existing = mediaDir().listFiles().mapNotNull { it.name }.toHashSet()

        val entries = pendingMedia.keys
            .filterNot { ForumBackupStorage.mediaFileName(it) in existing }
        if (entries.isEmpty()) {
            updateMeta(mediaDone = existing.size)
            onProgress(Progress.MediaPending(0))
            return
        }

        var failed = 0
        // 续传时 media/ 里已有上次下载的图，它们不会被重新下载，
        // 所以统计要以「磁盘上已有」为基数，而不是本轮下载数
        val alreadyHave = existing.size
        onProgress(Progress.MediaProgress(0, entries.size))

        for ((index, url) in entries.withIndex()) {
            currentCoroutineContext().ensureActive()
            pacer.beforeRequest()
            val fileName = ForumBackupStorage.mediaFileName(url)
            try {
                val result = DownloadRequest(context, url).execute()
                if (result is DownloadResult.Success) {
                    // 直接 createFile，**不走 findFile**。
                    //
                    // `entries` 已经过滤掉「磁盘上已有同名文件」的项（见上方
                    // `existing`），所以这里的目标文件必然不存在，findFile
                    // 只会白白列举一遍整个 media/ 目录。目录里上万张图时，
                    // 这一次列举就是秒级开销，逐张累积成「20 秒 10 张」。
                    val target = mediaDir().createFile("image/jpeg", fileName)
                        // provider 偶尔会因重名拒绝创建：此时才回退到查找
                        ?: mediaDir().findFile(fileName)
                    if (target != null) {
                        context.contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                            result.data.data.newInputStream().use { it.copyTo(out) }
                        }
                        downloadedMedia[url] = fileName
                    }
                    pacer.onSuccess()
                } else {
                    failed++
                    // 媒体失败**不计入** pacer 的连续失败：
                    //
                    // pacer 的阈值是「连续 3 次」，原本服务于贴吧 API 的风控判断。
                    // CDN 图片 403/404 极其常见（帖子配图被删、外链失效），
                    // 几张坏图就会让整个媒体阶段 autoPause——用户看到的是
                    // 「下载到一半突然停了」，而实际上其余图完全正常。
                    //
                    // 这里只统计失败数，阶段结束时统一提示。
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
            }

            // 每张都上报：`onProgress` 只是给 StateFlow 赋值，开销可忽略，
            // 而每 10 张才报会让进度框长时间停在同一个数字上，看起来像卡死。
            // 配合修复后的 SAF 查询，用户能直观看到速度恢复。
            updateMeta(mediaDone = alreadyHave + downloadedMedia.size)
            onProgress(Progress.MediaProgress(index + 1, entries.size))
        }

        updateMeta(mediaDone = alreadyHave + downloadedMedia.size)
        onProgress(Progress.MediaProgress(entries.size, entries.size))
        if (failed > 0) onProgress(Progress.MediaFailed(failed))
    }

    // ────────────────────────────────────────────────────────────────────────
    // 工具
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun writableShard(): ShardWriter {
        writer?.let { return it }
        val w = ShardWriter(context, dir)
        // 断点续传：manifest 记录了当前分片时，从该分片继续追加。
        // 不用 meta.shardSize 定位——旧值只用于展示，实际边界由写入器实测。
        if (meta.shardIndex > 0 || meta.shardSize > 0) {
            w.resumeAt(meta.shardIndex)
        }
        writer = w
        return w
    }

    /**
     * media/ 目录句柄，**只解析一次**。
     *
     * `dir.findFile("media")` 在 SAF 上是一次跨进程目录查询（几十到几百毫秒）。
     * 原先每下载一张图要调用两次（`mediaDir().findFile(...)` 与
     * `mediaDir().createFile(...)`），图片越多越慢——实测退化成
     * 「20 秒才下 10 张图」，其中绝大部分时间耗在这上面，与网络无关。
     */
    private var cachedMediaDir: DocumentFile? = null

    private suspend fun mediaDir(): DocumentFile =
        cachedMediaDir ?: ForumBackupStorage.mediaDir(context, dir).also { cachedMediaDir = it }

    private suspend fun autoPause(reason: String): Nothing {
        withContext(NonCancellable) { persistOnInterrupt() }
        updateMeta(state = BackupState.AUTO_PAUSED, lastError = reason, persist = true)
        throw IllegalStateException("已自动暂停：$reason")
    }

    /** 更新并落盘 manifest。 */
    private suspend fun updateMeta(
        state: BackupState? = null,
        phase: BackupPhase? = null,
        listStageDone: Boolean? = null,
        listComplete: Boolean? = null,
        listStopReason: ListStopReason? = null,
        threadTotal: Int? = null,
        threadDone: Int? = null,
        postDone: Int? = null,
        replyDone: Int? = null,
        mediaDone: Int? = null,
        lastThreadId: Long? = null,
        shardIndex: Int? = null,
        shardSize: Long? = null,
        listPage: Int? = null,
        expectedThreads: Int? = null,
        forumThreadNum: Int? = null,
        failedPages: List<Int>? = null,
        listSortType: Int? = null,
        failedThreads: List<FailedThreadInfo>? = null,
        lastError: String? = null,
        indexDiagnostic: String? = null,
        clearError: Boolean = false,
        /** 为 true 时无条件落盘（关键节点用）。默认按 [MANIFEST_FLUSH_INTERVAL_MS] 节流。 */
        persist: Boolean = false,
    ) {
        meta = meta.copy(
            state = state ?: meta.state,
            phase = phase ?: meta.phase,
            listStageDone = listStageDone ?: meta.listStageDone,
            listComplete = listComplete ?: meta.listComplete,
            listStopReason = listStopReason ?: meta.listStopReason,
            updatedAt = System.currentTimeMillis() / 1000,
            threadTotal = threadTotal ?: meta.threadTotal,
            threadDone = threadDone ?: meta.threadDone,
            postDone = postDone ?: meta.postDone,
            replyDone = replyDone ?: meta.replyDone,
            mediaDone = mediaDone ?: meta.mediaDone,
            lastThreadId = lastThreadId ?: meta.lastThreadId,
            shardIndex = shardIndex ?: meta.shardIndex,
            shardSize = shardSize ?: meta.shardSize,
            listPage = listPage ?: meta.listPage,
            expectedThreads = expectedThreads ?: meta.expectedThreads,
            forumThreadNum = forumThreadNum ?: meta.forumThreadNum,
            failedPages = failedPages ?: meta.failedPages,
            listSortType = listSortType ?: meta.listSortType,
            failedThreads = failedThreads ?: meta.failedThreads,
            // lastError 是可空的：`?:` 会把「想清空」也当成「不传」，
            // 所以清空必须单独走 clearError
            lastError = when {
                clearError -> null
                lastError != null -> lastError
                else -> meta.lastError
            },
            indexDiagnostic = indexDiagnostic ?: meta.indexDiagnostic,
        )
        // manifest 每次写都是一次 SAF 跨进程调用，而抓取阶段每帖都会更新它。
        // 节流到最多每 MANIFEST_FLUSH_INTERVAL_MS 一次；状态切换等关键节点
        // 由调用方传 persist = true 强制立即落盘。
        val now = System.currentTimeMillis()
        if (persist || now - lastManifestFlushAt >= MANIFEST_FLUSH_INTERVAL_MS) {
            lastManifestFlushAt = now
            ForumBackupStorage.writeManifest(context, dir, meta)
        }
    }

    // ──────────────────────────── proto 转换 ────────────────────────────────

    private fun User.toBackupAuthor(): BackupAuthor = BackupAuthor(
        id = id,
        name = name.orEmpty(),
        display_name = nameShow.takeIf { it.isNotBlank() } ?: name.orEmpty(),
        portrait = portrait.orEmpty(),
    )

    private fun PbContent.toBackupContent(): BackupContent {
        val (w, h) = bsize.split(",").let { parts ->
            (parts.getOrNull(0)?.toIntOrNull() ?: width) to
                (parts.getOrNull(1)?.toIntOrNull() ?: height)
        }
        return BackupContent(
            type = type,
            text = text,
            url = bestImageUrl() ?: link,
            extra = c,
            width = w,
            height = h,
            origin_url = originSrc,
            origin_size = originSize,
            pic_id = "",
            web_url = if (type == 5) dynamic_ else "",
            duration = duringTime,
        )
    }

    private fun SubPostList.toBackupReplyRecord(): BackupReplyRecord {
        val author = author ?: User()
        return BackupReplyRecord(
            reply_id = id,
            floor = floor.toInt(),
            time = time.toLong(),
            author = author.toBackupAuthor(),
            content = content.map { it.toBackupContent() },
            text = content.joinToString("") { c ->
                when (c.type) {
                    0, 1, 4, 9, 27, 35, 40 -> c.text
                    2 -> "#(${c.c})"
                    else -> ""
                }
            },
            agree_num = agree?.agreeNum ?: 0L,
        )
    }

    private fun Post.toPlainText(): String =
        content.joinToString("") { c ->
            when (c.type) {
                0, 1, 4, 9, 27, 35, 40 -> c.text
                2 -> "#(${c.c})"
                else -> ""
            }
        }

    /** 图片优先取原图，其次大图。 */
    private fun PbContent.bestImageUrl(): String? {
        if (type != 3 && type != 20) return null
        return when {
            originSrc.isNotBlank() -> originSrc
            bigCdnSrc.isNotBlank() -> bigCdnSrc
            bigSrc.isNotBlank() -> bigSrc
            src.isNotBlank() -> src
            else -> null
        }
    }

    private fun avatarUrl(portrait: String?): String? {
        if (portrait.isNullOrBlank()) return null
        return "https://himg.bdimg.com/sys/portraitn/item/$portrait"
    }

    // ──────────────────────────── 进度事件 ──────────────────────────────────

    sealed interface Progress {
        /**
         * @param expected 服务端预告的帖子总数；未知时为 0
         */
        data class Listing(
            val page: Int,
            val collected: Int,
            val expected: Int = 0,
        ) : Progress
        data class ListFailed(val page: Int, val message: String, val attempt: Int) : Progress
        /** 重试耗尽后整页被跳过，该页内容永久缺失。 */
        data class PageSkipped(val page: Int, val message: String) : Progress
        /**
         * 连续多页返回空、但服务端仍声称有下一页，被迫收尾。
         *
         * 列表可能不完整，需要提示用户。
         */
        data class ListStoppedOnEmptyStreak(val page: Int) : Progress
        /**
         * listOnly 模式下列表阶段已结束，停在这里等待用户决定下一步。
         *
         * @param collected 已收集到的帖子摘要数
         * @param stoppedOnEmptyStreak 是否因「连续空页但服务端称还有更多」而收尾
         */
        data class ListStagePaused(
            val collected: Int,
            val stoppedOnEmptyStreak: Boolean = false,
        ) : Progress
        /** 已跳过若干「标题含水经验」的帖子 */
        data class WaterExpSkipped(val count: Int) : Progress
        /** 已跳过若干「楼层过多」的帖子 */
        data class HugeThreadsSkipped(val count: Int, val maxFloors: Int) : Progress
        /**
         * 诊断信息，直接显示在进度框里。
         *
         * 续传问题反复排查无果，与其等用户去翻备份列表，不如在运行时
         * 就把「索引条数 / 交集命中数 / 待抓数 / 摘要数」摆出来。
         */
        data class Diagnostic(val text: String) : Progress
        data class FetchingThread(
            val current: Int,
            val total: Int,
            val title: String,
            /** 已抓完的帖数（跨续跑累计），用于显示全局进度 */
            val doneBefore: Int = 0,
        ) : Progress
        /**
         * 正在抓某帖的楼层（细粒度进度）。
         *
         * 单帖可能有几百楼，每页 15 楼要翻几十次；不给反馈会让进度框
         * 长时间停在同一句话上，看起来像卡死。
         */
        data class FetchingFloors(
            val index: Int,
            val total: Int,
            val title: String,
            val floors: Int,
            /** 已抓完的帖数（跨续跑累计），用于显示全局进度 */
            val doneBefore: Int = 0,
        ) : Progress
        data class ThreadFailed(val threadId: Long, val message: String) : Progress
        /**
         * 某帖抓取失败，正在**同一帖**上重试。
         *
         * 与 [ThreadSkipped] 的区别：这只是过程中的抖动，通常下一次就好；
         * 只有重试次数耗尽才会升级成「跳过」并进入失败清单。
         */
        data class ThreadRetrying(
            val threadId: Long,
            val title: String,
            val attempt: Int,
        ) : Progress
        /**
         * 某帖因**连续失败**被跳过（不是被「水经验 / 楼层过多」规则过滤）。
         *
         * 一次性事件，用于进度提示；汇总清单请读 `BackupMeta.failedThreads`。
         */
        data class ThreadSkipped(
            val threadId: Long,
            val title: String,
            val reason: String,
        ) : Progress
        data class MediaPending(val count: Int) : Progress
        data class MediaProgress(val current: Int, val total: Int) : Progress
        data class MediaFailed(val count: Int) : Progress
        /** 正文阶段结束：有多少帖因失败被跳过（需在备份窗口里查看）。 */
        data class FailedThreadsSummary(val count: Int) : Progress
        /**
         * 本次运行没有任何需要执行的工作（没有待抓帖、没有待下载媒体）。
         *
         * 以前这种情况会一路跑到结尾标成「完成」，用户以为备份真的做了什么。
         * 现在明确告知并**保持原状态**退出。
         */
        /**
         * 列表阶段收尾时**没能确认扫到尽头**。
         *
         * 可能原因：连续多页返回空但服务端仍说 has_more、页数预算耗尽、
         * 若干整页请求失败。列表很可能缺帖，必须让用户知道，
         * 否则他会以为备份完整。
         */
        data class ListIncomplete(
            val collected: Int,
            /** 服务端预告的总数；不可信，仅作参考 */
            val expected: Int,
            val failedPages: Int,
        ) : Progress
        /** 增量扫描已追平上次的边界，提前结束（不算缺帖）。 */
        data class IncrementalCaughtUp(val collected: Int) : Progress
        data class NothingToDo(
            val pending: Int,
            val failed: Int,
        ) : Progress
        data class Finished(
            val threads: Int,
            val posts: Int,
            val replies: Int,
            /** 因失败被跳过、尚未备份的帖数 */
            val failed: Int = 0,
        ) : Progress
    }

    companion object {
        /** 单楼楼中楼最多翻多少页。 */
        const val MAX_REPLY_PAGES = 500

        /** 列表阶段每翻多少页落一次摘要与页码。 */
        const val CHECKPOINT_PAGES = 10

        /** 抓取阶段每多少帖落一次摘要文件。 */
        /** manifest 最小落盘间隔（毫秒）。每帖都写会造成大量 SAF 跨进程调用。 */
        const val MANIFEST_FLUSH_INTERVAL_MS = 2000L

        /** 抓取阶段每累积多少条索引才落一次盘（减少 SAF 跨进程写）。 */
        const val INDEX_FLUSH_EVERY = 50

        /** 抓取阶段每多少帖落一次摘要文件。 */
        const val SUMMARY_FLUSH_EVERY = 20

        /**
         * 按发布时间排序。
         *
         * 备份必须用这个而不是回复时间（0）：按回复时间排序时，帖子位置会
         * 随新回复不断变化，翻到深页后此前见过的帖会被顶到前面去，导致遗漏。
         * 按发布时间排序时新帖只出现在头部，向后翻的页序保持稳定。
         *
         * 依据 aiotieba 的 ThreadSortType 注释：无论该吧有没有热门分区，
         * `1` 都表示「按发布时间」，语义稳定。
         */
        const val SORT_BY_CREATE_TIME = 1

        /** 按回复时间排序（旧版备份使用的排序，仅用于识别历史数据）。 */
        const val SORT_BY_REPLY_TIME = 0

        /** 单页列表请求失败后的重试次数（不含首次）。 */
        const val LIST_RETRY_TIMES = 4

        /** 每次重试的线性退避步长（毫秒）。 */
        const val LIST_RETRY_DELAY_MS = 2000L

        /** 连续多少页为空才考虑结束列表阶段。 */
        const val EMPTY_PAGES_BEFORE_STOP = 5

        /** 单页返回空时，在同一页上重试几次（深页偶发空响应）。 */
        const val EMPTY_PAGE_RETRY_TIMES = 3

        /** 空页重试的退避步长（毫秒）。 */
        const val EMPTY_PAGE_RETRY_DELAY_MS = 1500L

        /** 列表页每页条数，与 `MixedTiebaApiImpl` 里的 `rn` 保持一致。 */
        const val LIST_PAGE_SIZE = 30

        /** 页数预算的冗余倍数：备份期间会有新帖涌入。 */
        const val LIST_PAGE_HEADROOM = 1.5

        /** 旧版兜底：预告总数未知时最多翻多少页。 */
        const val MAX_LIST_PAGES = 2000

        /**
         * 增量扫描时，连续多少页「一条新帖都没有」即判定已追平旧边界。
         *
         * 取 3 而不是 1：按回复时间排序时，被顶起的老帖会插到前面，
         * 单页全已知可能是巧合；连续 3 页（90 帖）更可靠。
         *
         * 这仍是**近似**——要绝对完整必须用「完整重扫」。
         */
        const val INCREMENTAL_STOP_PAGES = 3

        /**
         * 单帖抓取的重试次数（含首次）。
         *
         * 偶发超时/空响应很常见，同一帖多试几次基本都能过。只有全部失败
         * 才会把它列进「未备份成功的帖子」——清单里的每一条都是真的抓不下来。
         */
        const val THREAD_RETRY_TIMES = 3

        /** 单帖重试的线性退避步长（毫秒）。 */
        const val THREAD_RETRY_DELAY_MS = 2000L

        /**
         * 连续多少个帖子因失败被跳过就强制暂停。
         *
         * 「跳过」的设计前提是**个别帖子**有问题（已删除、权限特殊）。
         * 但若连续多帖都失败，性质就变了——那是网络断开或整站风控，
         * 继续跳过只会把待抓清单一条条标成失败，还可能加速触发风控。
         */
        const val MAX_CONSECUTIVE_SKIPS = 3
    }
}
