package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.ListStopReason

/**
 * 帖子数量的三口径对照。
 *
 * ## 为什么要同时展示
 *
 * 服务端给了两个「总数」字段，但**都不可信**，且不可信的方式不同：
 *
 * | 字段 | 来源 | 失效方式 |
 * |---|---|---|
 * | `forum.thread_num` | 吧属性 | 不扣除审核隐藏的帖子 |
 * | `page.total_count` | 分页信息 | 超大吧会被封顶（实测 10000） |
 *
 * 而「实际会收集到多少」才是用户真正关心的：不是**已经**收了多少
 * （[collected]，扫描中会一直涨），而是**最终**能收多少。
 *
 * 这个值取决于列表是否已经扫完：
 * - 已确认扫完 → 就是 [collected]，确定值
 * - 还没扫完 → 未知，只能给出下界（≥ collected）与上界（服务端声称的上限）
 *
 * 纯数据 + 纯函数，便于单测。
 */
data class ThreadCountReport(
    /** 吧属性报告的主题帖总数；0 = 未获取 */
    val forumThreadNum: Int = 0,
    /** 分页信息报告的总数；0 = 未获取 */
    val pageTotalCount: Int = 0,
    /** 列表当前已收集到的帖子数（扫描中会增长） */
    val collected: Int = 0,
    /**
     * 列表是否已确认扫到尽头。
     * - `true`：最终数量已确定
     * - `false` / `null`：还没扫完，最终数量**未知**
     */
    val listComplete: Boolean? = null,
) {
    /** 两个服务端字段中较大的那个（0 表示都没拿到）。 */
    val serverMax: Int
        get() = maxOf(forumThreadNum, pageTotalCount)

    /** 最终数量是否已经确定（列表扫完了）。 */
    val isFinalKnown: Boolean
        get() = listComplete == true

    /**
     * 最终**至少**会收集到这么多。
     *
     * 列表未扫完时，已收集的部分是确定能拿到的，后续只会更多。
     */
    val finalAtLeast: Int
        get() = collected

    /**
     * 最终**最多**会收集到这么多。
     *
     * 列表已扫完 → 就是实际值；未扫完 → 取「服务端声称」与「已收集」的较大者
     * 作为上界估计。服务端会虚报（审核隐藏），所以这只是上限、不是预期值。
     */
    val finalAtMost: Int
        get() = if (isFinalKnown) collected else maxOf(serverMax, collected)

    /**
     * 已收集数超过服务端声称的上限。
     *
     * 说明服务端截断了自己的统计（页数预算曾因此算小）。
     * 实测有吧 `total_count` 封顶 10000，而实际能扫到 17000+。
     */
    val serverUnderReported: Boolean
        get() = serverMax > 0 && collected > serverMax

    /**
     * 列表已扫完，但实际数量明显少于服务端声称（不足 90%）。
     *
     * 说明服务端确实多报了：差额多为审核隐藏、深页不可达。
     * **只有扫完之后**才能下这个结论——扫描中数量当然少于声称值。
     */
    val serverOverReported: Boolean
        get() = isFinalKnown && serverMax > 0 && collected < serverMax * 0.9
}

object ThreadCountCalculator {

    /**
     * 终止原因的可读描述。
     *
     * 放在这里而不是 UI：这是纯字符串映射，可单测，也避免两个页面
     * （备份管理页、离线列表页）各写一份而措辞不一致。
     *
     * @param failedPageCount 失败页数，仅 [ListStopReason.PAGES_FAILED] 用得上
     */
    fun describeStopReason(reason: ListStopReason?, failedPageCount: Int = 0): String? =
        when (reason) {
            null, ListStopReason.COMPLETED -> null   // 正常结束不必打扰
            ListStopReason.EMPTY_STREAK ->
                "连续多页返回空但服务端仍称有下一页，已收尾"
            ListStopReason.PAGE_BUDGET_EXHAUSTED ->
                "已达到页数上限，可能还有更深的帖子未扫描"
            ListStopReason.PAGES_FAILED ->
                if (failedPageCount > 0) {
                    "有 $failedPageCount 页整页请求失败被跳过"
                } else {
                    "有整页请求失败被跳过"
                }
            ListStopReason.INCREMENTAL_CAUGHT_UP ->
                "增量补扫已追平上次边界，提前结束"
            ListStopReason.INTERRUPTED ->
                "扫描列表时被中断（暂停或出错）"
        }

    fun report(meta: BackupMeta): ThreadCountReport = ThreadCountReport(
        forumThreadNum = meta.forumThreadNum,
        pageTotalCount = meta.expectedThreads,
        collected = meta.threadTotal,
        listComplete = meta.listComplete,
    )
}
