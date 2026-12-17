package com.huanchengfly.tieba.post.utils.forumbackup

/**
 * 标题过滤：是否跳过「水经验」类帖子。
 *
 * 这类帖子纯粹刷经验、内容无价值，但在水楼密集的吧可能占相当比例。
 * 跳过它们能明显减少备份量。
 *
 * **严格匹配**：只认标题里出现「水经验」这三个连续汉字。
 * 不做同义词扩展（如「水一贴」「涨经验」「刷经验」都不算），
 * 避免误伤正常讨论贴——备份是长期资产，宁可多抓也不该漏掉真内容。
 */
internal fun isWaterExpThreadTitle(title: String?): Boolean =
    title?.contains(WATER_EXP_KEYWORD) == true

/** 触发跳过的关键词，严格三个字。 */
internal const val WATER_EXP_KEYWORD = "水经验"

/**
 * 判断一帖是否应当被跳过。
 *
 * @param skipEnabled 是否启用该过滤（对应 `BackupMeta.skipWaterExpThreads`）
 */
internal fun shouldSkipThread(title: String?, skipEnabled: Boolean): Boolean =
    skipEnabled && isWaterExpThreadTitle(title)
