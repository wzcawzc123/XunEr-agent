/*
 * 影片源的统一契约。
 *
 * 与搜图那边的多源模式同构，但有三处刻意不同（都是踩过的坑）：
 *  1. 来源**存字段**（HavenItem.sourceId），不靠 id 前缀推断——搜图用前缀判源，
 *     5.16.0 改了 content 却漏了卡片路径，导致 Danbooru 图被标成「维基共享资源」半年。
 *  2. 翻页是**显式页码**，不做跨调用去重。page=1 必须永远返回第一页，
 *     否则用户说「重新看第 1 页」时会拿到空结果。
 *  3. 每个源带**独立超时预算**：auto 会串两个源，不放预算最坏要等两倍超时。
 */
package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject

/** 一次源查询的结果；[status] 用 [HavenStatus] 的稳定值。 */
internal data class HavenSourceResult(
    val items: List<HavenItem> = emptyList(),
    val status: String = HavenStatus.OK,
    val hasNextPage: Boolean = false,
    /**
     * 本页被源侧净化规则丢掉的条数（Eporner 的真人内容过滤）。
     * Aggregator 会把它写进 content，避免模型把「过滤后只剩 N 条」说成「一共只有 N 条」。
     */
    val droppedCount: Int = 0,
)

/** 状态取值。模型与卡片都按这些字符串判断，不要就地造新值。 */
internal object HavenStatus {
    const val OK = "ok"
    /** 连上了但这个词真的没有结果。**不是失败**，回 ok=true。 */
    const val EMPTY = "empty"
    /** 连不上、超时、HTTP 非 200。 */
    const val FAILED = "failed"
    /** 连上了但响应结构不对（服务端改版）。 */
    const val UNAVAILABLE = "unavailable"
}

internal interface HavenSource {
    /** 稳定标识，写进 HavenItem.sourceId 与指标。 */
    val id: String

    /** 展示名，卡片信息条与给模型的 content 都用它。 */
    val displayName: String

    /** 这个源的结果点进去是否保证能播放。Perverzija 为 false。 */
    val playable: Boolean

    /**
     * 查询一页。
     *
     * @param query 已归一化的搜索词（非空、长度已校验）
     * @param page 从 1 开始
     * @param perPage 期望条数
     * @param transport 复用同一匿名传输层（无 Cookie、无缓存、超时上限）。
     *   注意它**会手动跟随重定向**（最多 5 跳）且不限制目标主机与协议，
     *   所以每个源都必须自己确认终态主机与完整性，见 [isFromHost] / [isTrustworthyFrom]。
     * @throws WebRequestException `WEB_CANCELLED` 必须原样抛出（用户取消），
     *   其余异常由调用方按 failed / unavailable 归类
     */
    fun search(
        query: String,
        page: Int,
        perPage: Int,
        transport: WebHttpTransport,
    ): HavenSourceResult
}

/**
 * 两个源共用的失败包装：把异常翻译成稳定状态，不外泄 URL 与异常栈。
 *
 * 单独抽出来的原因：两个源各自写一遍容易分叉——比如一个把 404 记成 empty、
 * 另一个记成 failed，模型就会把「源挂了」说成「没有这条」。
 */
internal fun havenGuardedSearch(
    source: HavenSource,
    query: String,
    page: Int,
    perPage: Int,
    transport: WebHttpTransport,
): HavenSourceResult = try {
    source.search(query, page, perPage, transport)
} catch (cancelled: WebRequestException) {
    // 用户取消不是源故障，必须原样上抛，让上层中止整轮而不是记成 failed。
    if (cancelled.code == "WEB_CANCELLED") throw cancelled
    HavenSourceResult(status = HavenStatus.FAILED)
} catch (_: Exception) {
    HavenSourceResult(status = HavenStatus.FAILED)
}

/** 给模型看的单条摘要；封面、时长等只服务卡片的字段不进 content。 */
internal fun HavenItem.toContentJson(): JSONObject = JSONObject()
    .put("title", title)
    .put("slug", slug)
    .put("url", url)
    .put("source", sourceId)
    // 明确标出「点进去不一定能播」，避免模型承诺「点开就能看」。
    .put("playable", playable)
