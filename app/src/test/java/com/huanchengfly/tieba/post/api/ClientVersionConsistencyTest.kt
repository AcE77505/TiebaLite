package com.huanchengfly.tieba.post.api

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ClientVersion 自洽性守卫。
 *
 * ## 重要历史：22.15.1.1 已被实测证明不可用（2026-12-14）
 *
 * 参考 publicwyext 的 8cfeadd，曾把四个常量统一提到官方 `22.15.1.1`。
 * 抓包（`/c/f/frs/page`，cmd=301001）证实服务端接受请求（`error.code = 0`），
 * 但**拒绝下发帖子列表**：
 *
 * - `FrsPageResponseData.thread_list`（字段 7）完全缺失
 * - 只回了 `f62 = "贴子审核中，稍候刷新再试"`
 * - `f64` 只有 60 个 `{id, 0}` 空壳，无标题无作者
 *
 * 原因是请求体自相矛盾：`_client_version` 抬到 22.15.1.1，但
 * `framework_ver`（3340042）、`sdk_ver`（2.34.0）、`swan_game_ver`（1038000）
 * 仍是 12.x 时代的值，被判定为伪造客户端。
 *
 * 旁证：qaqmin（活跃维护至 v4.0.77）至今未升级；publicwyext 升级后次日即归档停更。
 *
 * 若要重新尝试升级，必须**同时**核对 `ProtobufRequest.buildCommonRequest`
 * 各分支的配套字段，并重新抓包验证，而不是只改版本号字符串。
 */
class ClientVersionConsistencyTest {
    @Test
    fun clientVersionToStringMatchesVersionField() {
        ClientVersion.entries.forEach { version ->
            assertEquals(
                "ClientVersion.${version.name} 的 toString() 应等于 version",
                version.version,
                version.toString()
            )
        }
    }

    @Test
    fun clientVersionConstantsAreNotBlank() {
        ClientVersion.entries.forEach { version ->
            assertEquals(
                "ClientVersion.${version.name} 版本号不应为空",
                true,
                version.version.isNotBlank()
            )
        }
    }
}
