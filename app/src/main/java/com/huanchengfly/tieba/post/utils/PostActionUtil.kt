package com.huanchengfly.tieba.post.utils

/**
 * 收藏楼层等路由参数中的 ID 可能只是占位（0），
 * 优先采用服务端已加载出来的真实 ID，避免用 0 去做接口请求。
 */
internal fun resolvePositiveId(loadedId: Long?, routeId: Long?): Long =
    loadedId?.takeIf { it > 0 } ?: routeId?.takeIf { it > 0 } ?: 0L

/**
 * 判断一条回复是否属于当前账号。
 *
 * 老帖子（尤其是被降级的）里 `author_id` 可能为 0，只有嵌套的 `author.id` 有值；
 * 只比对 `author_id` 会导致「自己的回复」被判成别人的，删除时带上错误的 delete_my_post，
 * 于是服务端静默失败。这里两个来源都用上。
 */
internal fun isOwnPost(authorId: Long?, nestedAuthorId: Long?, accountId: Long?): Boolean =
    accountId != null && accountId > 0 &&
        resolvePositiveId(authorId, nestedAuthorId) == accountId

/**
 * 提交前校验回复目标，避免把 0 当成合法 ID 发出去后「提示成功但没发出去」。
 */
internal fun validateReplyTarget(
    forumId: Long,
    forumName: String,
    threadId: Long,
    postId: Long?,
    subPostId: Long?,
) {
    require(forumId > 0 && forumName.isNotBlank()) { "贴吧信息未加载完整，请返回刷新后重试" }
    require(threadId > 0) { "帖子 ID 无效，请重新打开帖子" }
    require(postId == null || postId > 0) { "楼层 ID 无效，请重新打开楼中楼后重试" }
    require(subPostId == null || (subPostId > 0 && postId != null)) {
        "楼中楼 ID 或所属楼层信息缺失，请重新打开楼中楼后重试"
    }
}
