package com.huanchengfly.tieba.post.utils.forumbackup

/**
 * 帖子楼层数超过设定的上限，被**主动跳过**（不是抓取失败）。
 *
 * 用独立异常类型是为了让调用方能把它与真正的网络/解析错误区分开：
 * 前者不该计入「连续失败」、不该触发自动暂停。
 */
internal class ThreadTooLargeException(
    val threadId: Long,
    val totalFloors: Int,
    val maxFloors: Int,
) : Exception("帖子 $threadId 有 $totalFloors 楼，超过上限 $maxFloors")

/**
 * 「楼层过多」过滤：跳过超过 [maxFloors] 层的帖子。
 *
 * 为什么需要：热门水楼可能有上万层，单帖抓取要翻几百页楼层、每楼再补楼中楼，
 * 耗时以小时计，而且这类帖子通常没有存档价值。跳过它们能显著缩短整体备份时间。
 *
 * ## 两个阶段各自的判据
 *
 * | 阶段 | 可用数据 | 说明 |
 * |---|---|---|
 * | 列表扫描 | `ThreadInfo.replyNum` | 列表接口只给回复数，**约等于**楼层数 |
 * | 正文抓取 | `page.total_num` | 服务端给的楼层总数，权威 |
 *
 * 扫描期用回复数预判可以避免「抓完首屏才发现该跳过」的浪费；
 * 正文期用 `total_num` 兜底——扫描期的估值可能有偏差。
 */
internal object FloorLimitFilter {

    /** 默认阈值：超过这么多层就跳过。 */
    const val DEFAULT_MAX_FLOORS = 500

    /**
     * 扫描期判定：按列表接口给的回复数预判。
     *
     * `replyNum` 是回复数而非严格楼层数（不含楼主层），所以这里的判断
     * 是「疑似超限」。真正决定跳过是在正文期用 `total_num` 复核。
     *
     * 为了不漏掉边界情况，这里对 `replyNum` 少算 1 层（楼主层）来补偿：
     * 回复 500 的帖子实际约 501 层。
     */
    fun exceedsByReplyNum(replyNum: Int, maxFloors: Int, enabled: Boolean): Boolean {
        if (!enabled || maxFloors <= 0) return false
        return replyNum + 1 > maxFloors
    }

    /**
     * 正文期判定：用服务端给的楼层总数。
     *
     * @param totalFloors `page.total_num`，为 0 表示服务端没给，
     *                    此时不跳过（宁可多抓也不误杀）
     */
    fun exceedsByTotalFloors(totalFloors: Int, maxFloors: Int, enabled: Boolean): Boolean {
        if (!enabled || maxFloors <= 0) return false
        if (totalFloors <= 0) return false
        return totalFloors > maxFloors
    }
}
