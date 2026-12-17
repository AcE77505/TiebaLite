package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.FailedThreadInfo

/**
 * 失败帖的合并与分组。
 *
 * 备份过程中「抓取失败被跳过」的帖子会累积在 `BackupMeta.failedThreads` 里。
 * 一个几万帖的备份跑下来可能有几十条，散着看毫无意义；按失败原因归类后
 * 用户才能一眼看出「是网络断了还是被风控了」，并决定要不要重试。
 *
 * 这里全部是纯函数，便于单测。**不要**把「水经验」「楼层过多」这类
 * 规则过滤的结果混进来——那两种是用户主动选择的跳过。
 */
object FailedThreadReport {

    /**
     * 合并一条新的失败记录。
     *
     * 同一帖重复失败时保留**最新原因**并累加次数：原因可能是变化的
     * （先超时、后风控），用户最需要看到的是最近一次。
     */
    fun merge(
        existing: List<FailedThreadInfo>,
        incoming: FailedThreadInfo,
    ): List<FailedThreadInfo> {
        val idx = existing.indexOfFirst { it.threadId == incoming.threadId }
        if (idx < 0) return existing + incoming
        val old = existing[idx]
        val merged = old.copy(
            title = incoming.title.ifBlank { old.title },
            reason = incoming.reason.ifBlank { old.reason },
            failedAt = incoming.failedAt,
            attempts = old.attempts + 1,
        )
        return existing.toMutableList().apply { this[idx] = merged }
    }

    /** 批量合并。 */
    fun mergeAll(
        existing: List<FailedThreadInfo>,
        incoming: List<FailedThreadInfo>,
    ): List<FailedThreadInfo> = incoming.fold(existing) { acc, item -> merge(acc, item) }

    /** 外部来源的失败原因文本多变（异常 message），归一化后分组更稳定。 */
    fun normalizeReason(reason: String?): String {
        val text = reason?.trim().orEmpty()
        if (text.isEmpty()) return UNKNOWN_REASON
        // 去掉可能附带的 threadId 等易变前缀，只留错误主体
        return text.take(MAX_REASON_LEN)
    }

    /**
     * 按原因分组，组内按失败时间倒序（最近失败的排前面）。
     *
     * 分组按数量倒序：失败最多的原因排最上面，用户一眼看到主要问题。
     */
    fun groupByReason(items: List<FailedThreadInfo>): List<FailedGroup> =
        items.groupBy { normalizeReason(it.reason) }
            .map { (reason, list) ->
                FailedGroup(
                    reason = reason,
                    items = list.sortedByDescending { it.failedAt },
                )
            }
            .sortedWith(
                compareByDescending<FailedGroup> { it.items.size }
                    .thenBy { it.reason }
            )

    /**
     * 从待抓清单里剔除「已被跳过」的帖子。
     *
     * 没有这一步，续跑/重试时会每一轮都撞在同一批失败帖上，
     * 每撞一次就要经历「重试 → 退避 → 失败」的完整流程，备份永远推进不了。
     */
    fun excludeSkipped(
        pending: List<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>,
        skipped: List<FailedThreadInfo>?,
    ): List<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary> {
        if (skipped.isNullOrEmpty()) return pending
        val ids = skipped.mapTo(HashSet()) { it.threadId }
        return pending.filterNot { it.threadId in ids }
    }

    /** 失败原因过长时截断，避免 manifest 里塞进整段 HTML 错误页。 */
    const val MAX_REASON_LEN = 120

    const val UNKNOWN_REASON = "未知错误"

    /** 用户在备份窗口里手动跳过的帖，原因固定成这个便于分组。 */
    const val REASON_MANUAL_SKIP = "手动跳过"}

/** 同一原因的一批失败帖。 */
data class FailedGroup(
    val reason: String,
    val items: List<FailedThreadInfo>,
)

/**
 * 用户点了「跳过当前帖」。
 *
 * 与抓取失败区分开：这不是错误，而是用户的明确意图。但两者在清单里
 * 同样需要可见——用户跳过的帖也是「这次没备份到」的帖，之后可能想补。
 *
 * 与 [ThreadTooLargeException] 分开：那是规则过滤，不计入失败清单。
 */
internal class ThreadSkipRequestedException :
    Exception("用户手动跳过")

/**
 * 某一帖**反复重试仍失败**，因此被暂时跳过。
 *
 * 只有到这个异常才意味着「单帖真的抓不下来」。偶发一次超时会在
 * 引擎内部重试掉，不会升级成跳过——这一点很关键：若把偶发失败也列进
 * 失败清单，用户会看到一堆本可自动恢复的帖，反而失去参考价值。
 */
internal class ThreadFetchExhaustedException(
    val causeMessage: String,
    val attempts: Int = 0,
) : Exception("重试 $attempts 次仍失败：$causeMessage")

