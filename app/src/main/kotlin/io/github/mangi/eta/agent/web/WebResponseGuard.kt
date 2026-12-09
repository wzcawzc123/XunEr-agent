package io.github.mangi.eta.agent.web

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 响应是否确实来自预期主机。
 *
 * 传输层会**手动跟随重定向**（最多 5 跳），而它对每一跳只校验 URL 形态
 * （非空、长度、无控制字符、无内嵌凭据），**不限制主机，也不禁止 https→http 降级**。
 * 所以「base URL 硬编码、schema 里没有 url 参数」并不等于请求不会跑偏：
 * 上游只要回一个 `302 Location: http://192.168.x.x/` 或 `http://169.254.169.254/`，
 * 客户端就会真的去请求内网地址并把响应读进内存。
 *
 * 每个源在自己这一层确认终态 URL：必须 https、443 端口、无内嵌凭据，
 * 且主机与预期**完全一致**（不做子域通配，避免 `evil.<预期域>` 借道）。
 *
 * 同一仓库里 Commons（`ImageSearch`）与 Pixiv 早已各自做了这道校验，
 * 本函数把同一口径抽出来给其余源复用，避免五个源各写一遍分叉。
 */
internal fun WebHttpResponse.isFromHost(expectedHost: String): Boolean {
    val url = finalUrl.takeIf { it.isNotBlank() && it.length <= 4_096 }?.toHttpUrlOrNull() ?: return false
    val host = url.host.trimEnd('.').lowercase()
    val expected = expectedHost.trimEnd('.').lowercase()
    if (expected.isEmpty()) return false
    return url.isHttps &&
        url.port == 443 &&
        url.username.isEmpty() &&
        url.password.isEmpty() &&
        host == expected
}

/**
 * 响应结构是否可信：**未截断**且终态主机与预期一致。
 *
 * 截断的响应不能当完整 JSON 解析（否则会把「读了一半」误判成「结构不对」或「空结果」），
 * 主机不符则是重定向跑偏。两者都应让调用方归「该源不可用」，而不是继续解析。
 */
internal fun WebHttpResponse.isTrustworthyFrom(expectedHost: String): Boolean =
    !truncated && isFromHost(expectedHost)
