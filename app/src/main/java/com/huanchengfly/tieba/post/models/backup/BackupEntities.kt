package com.huanchengfly.tieba.post.models.backup

/**
 * 整吧备份的元信息。
 *
 * 序列化为备份目录下的 `manifest.json`，同时也充当「任务状态」的持久化载体：
 * 暂停 / 恢复 / 崩溃后重启，都靠读它来判断进度。
 *
 * 不再使用 Room：整吧备份改成分片存储（见 `utils.forumbackup.store`），
 * 数据量可达数 GB，而 SAF 目录无法承载 SQLite。
 */
data class BackupMeta(
    /** 任务 id，用创建时间戳（秒） */
    val id: Long = 0,
    /** 吧名 */
    val forumName: String = "",
    /** 吧 id，可能为 0 */
    val forumId: Long = 0,
    /** 创建时间（秒） */
    val createdAt: Long = 0,
    /** 最近更新时间（秒） */
    val updatedAt: Long = 0,

    val state: BackupState = BackupState.IDLE,
    val phase: BackupPhase = BackupPhase.LIST_THREADS,

    /** 是否使用登录态抓取 */
    val useLogin: Boolean = true,
    /** 是否下载头像 */
    val withAvatar: Boolean = false,
    /** 是否下载图片 */
    val withImages: Boolean = true,
    /**
     * 是否跳过标题含「水经验」的帖子（严格匹配这三个字，区分大小写不涉及）。
     *
     * 这类帖子纯粹是刷经验，内容无价值，但数量可能很多——尤其在一些
     * 水楼密集的吧。默认跳过，可在备份前关闭。
     *
     * 可空是为了兼容旧 manifest（Gson 反序列化缺失字段会填 null），
     * 读取处按「默认跳过」处理。
     */
    val skipWaterExpThreads: Boolean? = true,
    /**
     * 是否跳过楼层过多的帖子（热门水楼动辄上万层，抓取耗时以小时计）。
     *
     * 可空以兼容旧 manifest；读取处按默认开启处理。
     */
    val skipHugeThreads: Boolean? = true,
    /**
     * 「楼层过多」的阈值：超过这个层数就跳过。
     *
     * 0 或负数表示不限制（等同关闭该过滤）。
     */
    val maxFloors: Int = 500,

    /** 一轮突发内连续请求数 */
    val burstSize: Int = 10,
    /** 冷却等待下限（秒） */
    val delayMin: Float = 1.0f,
    /** 冷却等待上限（秒） */
    val delayMax: Float = 3.0f,

    /** 列表阶段已收集到的帖子摘要数 */
    val threadTotal: Int = 0,
    /**
     * 列表阶段已确认落盘的最后一页（0 = 尚未开始）。
     *
     * 只有 `threads.bin` 写入成功时才推进，保证「摘要文件 + 页码」始终自洽，
     * 恢复时从 `listPage + 1` 继续翻页，不必从第 1 页重来。
     */
    val listPage: Int = 0,
    /**
     * 吧属性里的主题帖总数（来自第 1 页响应的 `forum.thread_num`，field 10）。
     *
     * 与 [expectedThreads] 是两个独立来源，用于交叉验证：
     * 服务端对 `total_count` 有截断（实测封顶 10000），而 `thread_num` 是
     * 吧本身的属性、不依赖分页参数。但两者都可能**不扣除被审核隐藏的帖子**，
     * 所以要跟实际收集数放在一起给用户看，而不是当成权威值。
     *
     * 0 表示服务端没给或尚未获取。
     */
    val forumThreadNum: Int = 0,
    /**
     * 服务端预告的帖子总数（来自第 1 页响应的 `page.total_count`）。
     *
     * 这是**开工时的快照**：备份期间新帖/删帖都会让它漂移，而且列表会剔除
     * 广告与直播帖，所以最终 [threadTotal] 通常小于它。仅用于展示与页数预算。
     */
    val expectedThreads: Int = 0,
    /**
     * 翻页时彻底失败、被跳过的页码（重试耗尽后仍失败）。
     *
     * 这些页的帖子会永久缺失，完成时需要明确告知用户，不能假装备份完整。
     *
     * 注意：Gson 反序列化旧版 manifest 时（文件里没有这个字段）会把这里
     * 写成 null 而不是空列表，所以读取处一律用 `?: emptyList()` 兜底。
     */
    val failedPages: List<Int>? = emptyList(),
    /**
     * 列表阶段是否已跑完、正停在「等待用户决定是否进入正文」的状态。
     *
     * 不能用 `phase == LIST_THREADS` 表示：那时列表其实**已经扫完了**，
     * 退回该值会让下一次进入误判「还没扫」而重跑一轮空页。
     */
    val listStageDone: Boolean = false,
    /**
     * 帖子列表是否**确认扫到了尽头**（服务端 `has_more = 0`）。
     *
     * ## 为什么必须单独记
     *
     * 列表阶段有 5 条退出路径，其中只有「服务端说没有下一页」才算真正扫完；
     * 其余（空页连击、页数预算耗尽、整页失败跳过）都是**被迫收尾**，
     * 列表很可能不完整。
     *
     * 以前这个区别只体现在一条一次性提示里，之后没有任何地方记得住。
     * 于是 phase 一推进到正文阶段，「列表还缺帖」这件事就永远丢失了——
     * 用户点「继续」只会补抓已有摘要里的正文，后面大量从未收集到的帖子
     * 再也不会被尝试。
     *
     * 现在把它落盘，由 [BackupPlanner] 据此决定「继续」时是否要续扫列表。
     *
     * 可空以兼容旧 manifest：null 表示状态未知，按「未确认完整」处理
     * （宁可多扫一次，也不能静默漏帖）。
     */
    val listComplete: Boolean? = null,
    /**
     * 列表阶段**为什么结束**。落盘以便事后查看（尤其是「没扫完」时）。
     *
     * 可空以兼容旧 manifest；null 表示未记录。
     */
    val listStopReason: ListStopReason? = null,
    /**
     * 列表阶段使用的排序方式（见 `ForumBackupEngine.SORT_BY_*`）。
     *
     * 断点续传的前提是**排序一致**：页码只在同一排序下才有意义。
     * 旧版备份（字段缺失）按 0（回复时间）处理——那正是当年的行为。
     */
    val listSortType: Int? = null,
    /** 已完成抓取的帖子数 */
    val threadDone: Int = 0,
    /** 已抓取的楼层数 */
    val postDone: Int = 0,
    /** 已抓取的楼中楼数 */
    val replyDone: Int = 0,
    /** 已下载的媒体数 */
    val mediaDone: Int = 0,

    /** 断点：最后一个完整落盘的 threadId */
    val lastThreadId: Long = 0,
    /** 分片序号（当前正在写的分片） */
    val shardIndex: Int = 0,
    /** 当前分片已写字节数 */
    val shardSize: Long = 0,

    /**
     * 抓取失败、被暂时跳过的帖子。
     *
     * ## 为什么不与「筛选跳过」混在一起
     *
     * 标题含「水经验」、楼层超过上限的帖子是**规则主动过滤**，用户本来就
     * 不想要；而这里记录的是**请求反复失败**的帖子（超时、风控、服务端报错）。
     * 后者需要用户逐个确认原因、决定是否重试，所以只收后一种。
     *
     * 有两重用途：
     * 1. 续跑/重试时按 threadId 跳过，不会每一轮都撞在同一帖上；
     * 2. 备份结束后按原因分组展示，供用户确认与重试。
     *
     * 可空是为了兼容旧 manifest（Gson 缺字段填 null），读取处一律
     * `?: emptyList()` 兜底。
     */
    val failedThreads: List<FailedThreadInfo>? = emptyList(),

    /** 最近一次错误信息 */
    val lastError: String? = null,
    /**
     * 诊断信息：最近一次恢复时索引的状态。
     *
     * 续传是否生效完全取决于索引能否正确读回，但这一步失败时目前没有任何
     * 用户可见的痕迹（表现为「明明有进度，却从第 1 帖重来」）。把关键数字
     * 记下来，出问题时有据可查。
     *
     * 形如 `idx=159/159 rebuilt=0`：读回条目数 / 其中 threadId 非 0 的条数 / 重建补回的条数。
     */
    val indexDiagnostic: String? = null,
)

/**
 * 一次失败的记录：某帖在某一轮里抓取失败。
 *
 * 只记录**连续失败后被跳过**的帖子（不是被筛选规则跳过的）。
 * 同一帖可能在不同轮次反复失败，后端会按 threadId 合并并累加计数。
 */
data class FailedThreadInfo(
    val threadId: Long,
    val title: String = "",
    /** 失败原因文本，用于分组展示 */
    val reason: String = "",
    /** 失败发生的时间（秒） */
    val failedAt: Long = 0,
    /** 累计失败次数 */
    val attempts: Int = 1,
)

/**
 * 列表阶段的终止原因。
 *
 * 只有 [COMPLETED] 代表真的扫到了尽头；其余都是**被迫收尾**，列表可能缺帖。
 * 把它落盘，用户事后能知道「上次为什么停了」，而不是只看到一句「未扫完」。
 */
enum class ListStopReason {
    /** 服务端明确 `has_more = 0`：唯一正常的结束 */
    COMPLETED,

    /** 连续多页返回空，但服务端仍声称有下一页 */
    EMPTY_STREAK,

    /** 页数预算耗尽（按预告总数折算出的上限） */
    PAGE_BUDGET_EXHAUSTED,

    /**
     * 部分页整页请求失败、重试耗尽后被跳过。
     *
     * 注意它可能与其他原因同时成立——此时优先报告更能说明问题的那个
     * （见 `ForumBackupEngine` 里的判定顺序）。
     */
    PAGES_FAILED,

    /** 增量模式追平旧边界，提前收尾（不算缺帖） */
    INCREMENTAL_CAUGHT_UP,

    /** 用户暂停或发生异常 */
    INTERRUPTED,
}

/** 备份状态。 */
enum class BackupState {
    /** 尚未开始或刚创建 */
    IDLE,

    /** 正在抓取 */
    RUNNING,

    /** 用户手动暂停 */
    PAUSED,

    /** 连续失败触发的自动暂停 */
    AUTO_PAUSED,

    /** 已完成 */
    COMPLETED,

    /** 不可恢复的失败 */
    FAILED;

    /**
     * 是否还能继续。
     *
     * 除 COMPLETED 外都算可续：即便是 FAILED，已抓到的分片与索引仍然有效，
     * 续跑会跳过已完成的帖子，比从头再来省得多。
     */
    val isResumable: Boolean
        get() = this != COMPLETED
}

/** 抓取阶段，用于断点续传时定位。 */
enum class BackupPhase {
    /** 正在拉吧页列表，收集 threadId 全集 */
    LIST_THREADS,

    /** 正在逐帖抓取（正文 + 楼中楼）并写入分片 */
    FETCH_POSTS,

    /** 正在下载媒体 */
    DOWNLOAD_IMAGES,

    /** 全部完成 */
    DONE,
}

object MediaOwner {
    const val AVATAR = "avatar"
    const val POST_IMAGE = "post_image"
    const val REPLY_IMAGE = "reply_image"
    const val VIDEO = "video"
}
