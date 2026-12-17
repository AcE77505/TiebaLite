package com.huanchengfly.tieba.post.utils.forumbackup

/**
 * 离线搜索的进度与阶段。
 *
 * ## 为什么必须分阶段暴露
 *
 * 两个阶段代价差两个数量级：
 *
 * | 阶段 | 数据源 | 4 万帖耗时 |
 * |---|---|---|
 * | 标题 + 作者 | `threads.bin`（约 10MB，全量入内存） | < 1 秒 |
 * | 正文全文 | 数据分片（数 GB，只能流式扫） | 数分钟 |
 *
 * 若合并成一个「搜索中」，用户会在几秒内看不到标题结果，
 * 以为搜索卡住或失败。分开之后，标题命中立刻呈现，正文结果陆续追加。
 */
sealed interface BackupSearchState {
    /** 尚未开始 */
    data object Idle : BackupSearchState

    /** 正在匹配标题与作者（毫秒级） */
    data object SearchingTitles : BackupSearchState

    /**
     * 标题阶段完成，正文扫描中。
     *
     * @param titleHits 标题/作者命中的数量（此时已可展示）
     * @param scannedThreads 已扫描的帖子数
     * @param totalThreads 待扫描的帖子总数
     */
    data class SearchingContent(
        val titleHits: Int,
        val scannedThreads: Int,
        val totalThreads: Int,
    ) : BackupSearchState

    /**
     * 全部完成。
     *
     * @param titleHits 标题/作者命中数
     * @param contentHits 仅正文命中（标题未命中）的帖子数
     * @param cancelled 是否被用户中途取消（结果不完整）
     */
    data class Done(
        val titleHits: Int,
        val contentHits: Int,
        val cancelled: Boolean = false,
    ) : BackupSearchState {
        val total: Int get() = titleHits + contentHits
    }
}

/** 一条搜索结果。 */
data class BackupSearchHit(
    val threadId: Long,
    val title: String,
    val authorName: String,
    val replyNum: Int,
    val lastReplyTime: Long,
    /** 命中来源 */
    val matchedIn: MatchField,
    /**
     * 正文命中的上下文片段（标题命中时为 null）。
     *
     * 只取命中位置前后一小段，让用户确认「是不是想找的那句」。
     */
    val snippet: String? = null,
    /** 该帖在分片里的位置，供跳转 */
    val shardIndex: Int = -1,
    val offset: Long = -1,
    val length: Int = 0,
)

enum class MatchField {
    /** 标题或作者名命中 */
    TITLE,

    /** 仅正文命中 */
    CONTENT,
}

/**
 * 正文搜索的匹配逻辑（纯函数，便于单测）。
 *
 * 用子串包含而不是分词：与项目既定方案一致（FTS5 + unicode61 对中文不可靠，
 * 参考实现 AmberPost 也退回 LIKE）。
 */
object OfflineSearchMatcher {

    /** 命中位置前后各取多少字符作为片段。 */
    private const val SNIPPET_RADIUS = 40

    fun matches(text: String, keyword: String): Boolean =
        keyword.isNotEmpty() && text.contains(keyword, ignoreCase = true)

    /**
     * 提取命中处的上下文片段。
     *
     * 命中在开头附近时从头取；接近结尾时截到结尾。前后用 `…` 标记截断，
     * 让用户知道这只是片段。
     */
    fun snippet(text: String, keyword: String): String? {
        if (keyword.isEmpty()) return null
        val index = text.indexOf(keyword, ignoreCase = true)
        if (index < 0) return null
        val start = (index - SNIPPET_RADIUS).coerceAtLeast(0)
        val end = (index + keyword.length + SNIPPET_RADIUS).coerceAtMost(text.length)
        return buildString {
            if (start > 0) append('…')
            append(text, start, end)
            if (end < text.length) append('…')
        }
    }

    /**
     * 在一帖的全部楼层里找第一个命中，返回片段。
     *
     * 只返回**第一处**：用户搜索是想定位帖子，不是逐条看所有命中；
     * 列出全部命中会让结果列表被同一帖刷屏。
     */
    fun findInThread(
        postTexts: List<String>,
        keyword: String,
    ): String? {
        for (text in postTexts) {
            val s = snippet(text, keyword)
            if (s != null) return s
        }
        return null
    }
}
