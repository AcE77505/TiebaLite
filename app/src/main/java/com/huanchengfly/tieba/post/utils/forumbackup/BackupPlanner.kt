package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.BackupPhase

/**
 * 本次启动备份的**意图**。
 *
 * ## 为什么需要它
 *
 * 之前 `start()` 只有一个 `listOnly` 布尔，其余全靠读 manifest 的 `phase`
 * 反推「该做什么」。这导致两类无用功：
 *
 * 1. 用户点「重试这一组」只想重抓那几帖，却因为 `phase` 或 `summaries`
 *    的某种组合被判成「列表没扫完」，于是重扫几万帖的列表；
 * 2. 暂停后再重试，索引一致性检查把「正常的时间差」当成损坏，
 *    触发全分片重建（几十 GB 读盘）。
 *
 * 把意图变成**调用方显式声明**的东西，从类型上就杜绝「推断错误」。
 * 每一个入口都必须说出自己要干什么，决策器再据此算出允许执行哪些阶段。
 */
enum class BackupIntent {
    /** 从备份列表点「继续」：按 manifest 状态推断下一步 */
    CONTINUE,

    /**
     * 只重试失败清单里的帖子。
     *
     * 硬约束：**绝不重扫列表**，也**绝不**因为索引检查而重建索引。
     * 那几帖的 threadId 就在摘要里，直接抓正文即可。
     */
    RETRY_FAILED,

    /**
     * 用户明确要求重扫列表（「继续扫描列表」按钮）。
     *
     * 从头扫第 1 页，收集新帖；正文阶段仍按差集跳过已抓的。
     */
    RESCAN_LIST,

    /**
     * 增量补扫：从头翻，追上上次的边界就停。
     *
     * 用于「撤销列表完成状态」后只想补新帖的场景，避免几小时的完整重扫。
     */
    RESCAN_LIST_INCREMENTAL,
}

/** 列表阶段该怎么做。 */
enum class ListScanMode {
    /** 完全不碰列表 */
    SKIP,

    /** 从 `listPage` 断点续扫 */
    RESUME,

    /** 从第 1 页重扫 */
    RESTART,

    /**
     * 从第 1 页**增量**扫描：只补前面被顶起来的新帖，追上旧边界就停。
     *
     * 完整重扫一个 4 万帖的吧要几小时，而用户通常只想补最近的新帖。
     * 这个模式从头翻，遇到连续若干页「全是已收录的帖子」就判定已追平，
     * 不再继续往后（后面的内容上次都已扫过）。
     *
     * ## 已知局限
     *
     * 按回复时间排序时帖子位置会漂移：被顶起的老帖会插到前面，可能造成
     * 「连续几页全已知」的假象，从而漏掉夹在更深处的新帖。
     * 所以它是**近似**——要绝对完整必须用 [RESTART]。UI 必须把这个区别说清楚。
     */
    INCREMENTAL,
}

/**
 * 一次运行要执行的阶段。
 *
 * 由 [BackupPlanner.plan] 根据「意图 + manifest 状态」算出，
 * 纯数据、可单测，避免任何隐含推断。
 */
data class BackupPlan(
    val listScan: ListScanMode,
    /** 是否要抓正文 */
    val fetchPosts: Boolean,
    /** 是否要下载图片/头像 */
    val downloadMedia: Boolean,
    /**
     * 允许重建索引吗。
     *
     * 只有「从备份列表点继续」这种通用入口才允许——重试失败帖时重建索引
     * 纯属浪费（索引对那几帖的判断完全够用）。
     */
    val allowIndexRebuild: Boolean,
    /** 需要向用户解释的决策理由（非空时显示在进度框里） */
    val reason: String = "",
) {
    /** 这次运行会不会真的干活。为空时应当拒绝启动，而不是空跑一遍标成「完成」。 */
    val doesAnyWork: Boolean
        get() = listScan != ListScanMode.SKIP || fetchPosts || downloadMedia
}

object BackupPlanner {

    /**
     * 计算本次运行的阶段计划。
     *
     * @param intent 调用方声明的意图
     * @param phase manifest 里记录的阶段
     * @param summaryCount `threads.bin` 读到的摘要条数
     * @param pendingCount 待抓帖数（摘要 − 索引）
     * @param failedCount 失败清单条数
     * @param mediaPending 待下载媒体数
     * @param listComplete 列表是否**确认**扫到尽头；null = 旧备份，状态未知
     */
    fun plan(
        intent: BackupIntent,
        phase: BackupPhase,
        summaryCount: Int,
        pendingCount: Int,
        failedCount: Int,
        mediaPending: Int,
        listComplete: Boolean? = true,
    ): BackupPlan = when (intent) {
        // ── 显式重扫列表 ──
        BackupIntent.RESCAN_LIST -> BackupPlan(
            listScan = ListScanMode.RESTART,
            fetchPosts = true,
            downloadMedia = mediaPending > 0,
            allowIndexRebuild = false,
            reason = "按你的要求完整重扫列表",
        )

        // ── 增量补扫 ──
        BackupIntent.RESCAN_LIST_INCREMENTAL -> BackupPlan(
            listScan = ListScanMode.INCREMENTAL,
            fetchPosts = true,
            downloadMedia = mediaPending > 0,
            allowIndexRebuild = false,
            reason = "增量扫描列表：只补前面新增的帖子，追平旧边界即停",
        )

        // ── 只重试失败帖 ──
        BackupIntent.RETRY_FAILED -> {
            // 摘要丢了就没法定位这些帖，只能退回扫列表——但这是异常情况，
            // 明确说出来，不能静默替用户决定。
            if (summaryCount == 0) {
                BackupPlan(
                    listScan = ListScanMode.RESTART,
                    fetchPosts = true,
                    downloadMedia = false,
                    allowIndexRebuild = false,
                    reason = "摘要缺失，无法定位失败帖，只能重新扫描列表",
                )
            } else {
                BackupPlan(
                    listScan = ListScanMode.SKIP,
                    // 失败帖刚从清单里移除，必然出现在待抓集里；
                    // 若仍为 0，说明清除没生效，交给调用方据 doesAnyWork 拒绝启动。
                    fetchPosts = pendingCount > 0 || failedCount > 0,
                    downloadMedia = mediaPending > 0,
                    allowIndexRebuild = false,
                    reason = if (failedCount > 0) {
                        "重试 $failedCount 个未备份成功的帖子，不重扫列表"
                    } else {
                        "没有待重试的帖子"
                    },
                )
            }
        }

        // ── 通用继续：按 manifest 推断 ──
        BackupIntent.CONTINUE -> {
            val needsBootstrap = summaryCount == 0
            // 列表上次没能确认扫完 → 必须续扫，否则缺的帖子永远抓不到。
            //
            // 这是用户实际遇到的坑：图片下完点「继续」，只补抓了已有摘要里的
            // 正文，后面大量从未被收集到的帖子直接被跳过——因为 phase 已经
            // 推进到正文阶段，列表缺帖这件事没有任何地方记得住。
            val listIncomplete = summaryCount > 0 && listComplete != true
            val listScan = when {
                // 摘要为空：没扫过，或摘要读失败被清空。必须重新收集。
                needsBootstrap -> ListScanMode.RESTART
                // 上次停在列表阶段：从断点续扫
                phase == BackupPhase.LIST_THREADS -> ListScanMode.RESUME
                // 列表已知不完整：从断点续扫，把剩下的页补齐
                listIncomplete -> ListScanMode.RESUME
                // 其余（正文/图片/完成）一律不碰列表。
                //
                // 「已完成」也走这里：它只代表上一轮跑到尽头，
                // 不代表列表要重来。要补新帖请用 RESCAN_LIST。
                else -> ListScanMode.SKIP
            }
            BackupPlan(
                listScan = listScan,
                fetchPosts = pendingCount > 0 || failedCount > 0,
                downloadMedia = mediaPending > 0,
                allowIndexRebuild = true,
                reason = when {
                    needsBootstrap -> "摘要为空，重新扫描列表"
                    phase == BackupPhase.LIST_THREADS -> "从断点续扫列表"
                    listIncomplete -> "上次列表未扫完（可能缺帖），继续补齐"
                    else -> ""
                },
            )
        }
    }

    /**
     * 索引一致性判定。
     *
     * ## 为什么不能用「条目数必须相等」
     *
     * 索引落盘是**节流**的（每 [ForumBackupEngine.INDEX_FLUSH_EVERY] 条写一次），
     * 而 `threadDone` 每帖都更新。所以运行中 `threadDone` 必然比磁盘上的
     * 条目多，最多差一个 flush 窗口。把它当损坏会让每次暂停后的重试都触发
     * 全分片重建——几十 GB 读盘，纯属无用功。
     *
     * 判定改为：差距**超出 flush 窗口**才算损坏。
     *
     * @param validEntries 磁盘上 threadId 非 0 的条目数
     * @param threadDone manifest 记录的已完成帖数
     * @param readEntries 磁盘上读回的全部条目数（含无效）
     */
    fun isIndexBroken(
        validEntries: Int,
        threadDone: Int,
        readEntries: Int,
    ): Boolean {
        if (threadDone <= 0) return false
        // 存在 threadId 为 0 的条目 —— 这是真损坏（SAF 追加写坏的特征）
        if (validEntries < readEntries) return true
        // 差距超过一个节流窗口才算损坏
        return validEntries + INDEX_FLUSH_WINDOW < threadDone
    }

    /** 与 `ForumBackupEngine.INDEX_FLUSH_EVERY` 保持一致。 */
    const val INDEX_FLUSH_WINDOW = 50
}
