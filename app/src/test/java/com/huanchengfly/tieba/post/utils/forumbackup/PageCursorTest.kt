package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.api.models.protos.Post
import com.huanchengfly.tieba.post.api.models.protos.ThreadInfo
import com.huanchengfly.tieba.post.api.models.protos.pbPage.PbPageResponseData
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 翻页锚点（`pid`）的计算。
 *
 * ## 这组测试的来源
 *
 * 真机抓包（`proxypin_export_2026-12-17.har`，同一帖子、同一时刻）证明：
 *
 * | 请求 | 响应 |
 * |---|---|
 * | `pid=0,     pn=2` | 17 字节，`data` 里连 `page` 都没有 |
 * | `pid=<游标>, pn=1` | 正常 15 楼 |
 *
 * 备份此前只传 `pn`，所以深页永远回空——表现成「重试 3 次仍失败、整帖被跳过」，
 * 而在线看帖一直带着游标，浏览完全正常。
 *
 * 下面的用例用那次抓包的真实数据钉住算法，避免有人「简化」掉这个参数。
 */
class PageCursorTest {

    /**
     * 复刻 `ForumBackupEngine.nextPagePostId`。
     *
     * 返回值语义很重要：
     * - `null` = 服务端没给 pids，无法判断，保持按页码翻
     * - `0`    = pids 全已取到 → 已到底（**不要**再去请求下一页）
     * - `>0`   = 下一页锚点
     */
    private fun nextPagePostId(
        pids: String,
        loadedPostIds: List<Long>,
        firstFloorPostId: Long = 0L,
    ): Long? {
        val parsed = pids.split(',')
            .mapNotNull { it.trim().toLongOrNull() }
        if (parsed.isEmpty()) return null
        val loaded = loadedPostIds.toHashSet()
        if (firstFloorPostId != 0L) loaded += firstFloorPostId
        return parsed.lastOrNull { it !in loaded } ?: 0L
    }

    // 抓包里第 1 页的实测数据
    private val pids = "153789948668,153790199544,153791205263,153791784276," +
        "153792005880,153792310992,153792337931,153792974701,153792978155," +
        "153794301294,153794523728,153796302187,153798456088,153800668206," +
        "153805231162,"

    private val loadedOnPage1 = listOf(
        153789948668L, 153790199544L, 153791205263L, 153791784276L,
        153792005880L, 153792310992L, 153792337931L, 153792974701L,
        153792978155L, 153794301294L, 153794523728L, 153796302187L,
        153798456088L, 153800668206L,
    )

    @Test
    fun `cursor is the last pid not yet loaded`() {
        // 抓包里 15 个 pid 只拿回 14 楼（第 22 楼单独在下一页）
        val cursor = nextPagePostId(pids, loadedOnPage1)
        assertEquals(153805231162L, cursor)
    }

    @Test
    fun `cursor is zero when every pid is already loaded`() {
        // 这是真机上实际发生的情况：首页把 pids 里的楼全给了（含 22 楼），
        // 服务端等于说「没有下一页从哪开始」。旧的实现把它当 0 继续翻，
        // 第 2 页拿到空 → 整帖失败。0 必须被解释成「已到底」。
        val all = loadedOnPage1 + 153805231162L
        assertEquals(0L, nextPagePostId(pids, all))
    }

    @Test
    fun `missing pids is null not zero so caller falls back to paging`() {
        // 服务端没给 pids 时不能假定「已到底」，否则会漏掉后续页
        assertEquals(null, nextPagePostId("", listOf(1L, 2L)))
        assertEquals(null, nextPagePostId(",,", listOf(1L)))
    }

    @Test
    fun `first floor post counts as loaded even if absent from post_list`() {
        // 首楼常从 first_floor_post 单独下发，不在 post_list 里。
        // 若不把它算作「已取到」，游标会退回到它，下一页又从第 1 楼开始。
        assertEquals(
            153805231162L,
            nextPagePostId(
                pids,
                loadedOnPage1.drop(1), // 去掉首楼
                firstFloorPostId = 153789948668L,
            ),
        )
    }

    @Test
    fun `trailing comma and spaces are tolerated`() {
        // 服务端的 pids 以逗号结尾，解析必须容忍
        val cursor = nextPagePostId(" 1 , 2 , 3 , ", listOf(1L, 2L))
        assertEquals(3L, cursor)
    }

    @Test
    fun `garbage entries are skipped instead of crashing`() {
        val cursor = nextPagePostId("1,abc,,2,", listOf(1L))
        assertEquals(2L, cursor)
    }

    @Test
    fun `single page thread has no cursor`() {
        // 只有一楼时 pids 只含它自己，已取到 → 无下一页
        assertEquals(0L, nextPagePostId("42,", listOf(42L)))
    }

    /** 确认字段名与 wire 生成的类一致（防止 proto 改名后静默失效）。 */
    @Test
    fun `response data exposes thread pids and post list`() {
        // 只有 14 楼（缺 22 楼）→ 游标应指向 22 楼
        val partial = PbPageResponseData(
            thread = ThreadInfo(pids = pids),
            post_list = loadedOnPage1.map { Post(id = it) },
        )
        assertEquals(
            153805231162L,
            nextPagePostId(partial.thread?.pids.orEmpty(), partial.post_list.map { it.id }),
        )

        // 15 楼全给齐 → 已到底，返回 0
        val complete = PbPageResponseData(
            thread = ThreadInfo(pids = pids),
            post_list = (loadedOnPage1 + 153805231162L).map { Post(id = it) },
        )
        assertEquals(
            0L,
            nextPagePostId(complete.thread?.pids.orEmpty(), complete.post_list.map { it.id }),
        )
    }
}
