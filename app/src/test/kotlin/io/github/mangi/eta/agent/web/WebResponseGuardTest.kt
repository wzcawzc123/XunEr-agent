package io.github.mangi.eta.agent.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终态主机校验的测试。
 *
 * 传输层会手动跟随重定向（最多 5 跳）且不限制目标主机与协议，所以每个源必须自己确认
 * 响应确实来自预期主机、且没有被截断。这里既测通用闸门，也测五个源各自的接线
 * （用各自的 base 主机构造响应，避免「闸门写对了但某个源接错主机」漏网）。
 */
class WebResponseGuardTest {

    private fun response(
        finalUrl: String,
        status: Int = 200,
        truncated: Boolean = false,
    ) = WebHttpResponse(
        requestedUrl = finalUrl,
        finalUrl = finalUrl,
        status = status,
        contentType = "application/json",
        bytes = ByteArray(0),
        truncated = truncated,
    )

    // ── 通用闸门 ────────────────────────────────────────────────────────

    @Test
    fun acceptsSameHostOverHttps() {
        assertTrue(response("https://danbooru.donmai.us/posts.json").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun normalizesCaseAndTrailingDot() {
        assertTrue(response("https://Danbooru.Donmai.US./posts.json").isFromHost("danbooru.donmai.us"))
        assertTrue(response("https://danbooru.donmai.us/x").isFromHost("DANBOORU.DONMAI.US."))
    }

    @Test
    fun rejectsForeignHost() {
        assertFalse(response("https://evil.example/posts.json").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsSubdomainOfExpectedHost() {
        // 不做子域通配：evil.<预期域> 不能借道
        assertFalse(response("https://evil.danbooru.donmai.us/x").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsSchemeDowngrade() {
        assertFalse(response("http://danbooru.donmai.us/posts.json").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsPrivateAndLoopbackTargets() {
        assertFalse(response("http://169.254.169.254/latest/meta-data").isFromHost("danbooru.donmai.us"))
        assertFalse(response("http://127.0.0.1:8080/x").isFromHost("danbooru.donmai.us"))
        assertFalse(response("https://192.168.1.1/x").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsNonDefaultPort() {
        assertFalse(response("https://danbooru.donmai.us:8443/x").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsEmbeddedCredentials() {
        assertFalse(response("https://user:pass@danbooru.donmai.us/x").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsBlankOrUnparsableFinalUrl() {
        assertFalse(response("").isFromHost("danbooru.donmai.us"))
        assertFalse(response("   ").isFromHost("danbooru.donmai.us"))
        assertFalse(response("not a url").isFromHost("danbooru.donmai.us"))
    }

    @Test
    fun rejectsEmptyExpectedHost() {
        assertFalse(response("https://danbooru.donmai.us/x").isFromHost(""))
        assertFalse(response("https://danbooru.donmai.us/x").isFromHost("."))
    }

    @Test
    fun truncatedResponseIsNotTrustworthy() {
        val truncated = response("https://danbooru.donmai.us/posts.json", truncated = true)
        assertTrue(truncated.isFromHost("danbooru.donmai.us"))
        assertFalse(truncated.isTrustworthyFrom("danbooru.donmai.us"))
    }

    // ── 五个源各自的接线 ────────────────────────────────────────────────

    @Test
    fun danbooruAcceptsOnlyItsOwnHost() {
        assertTrue(DanbooruSearch.isTrustworthy(response("https://danbooru.donmai.us/posts.json?tags=x")))
        assertTrue(DanbooruSearch.isCountTrustworthy(response("https://danbooru.donmai.us/counts/posts.json")))
        assertFalse(DanbooruSearch.isTrustworthy(response("https://safebooru.org/index.php")))
        assertFalse(DanbooruSearch.isCountTrustworthy(response("https://evil.example/counts/posts.json")))
        assertFalse(DanbooruSearch.isTrustworthy(response("https://danbooru.donmai.us/posts.json", truncated = true)))
    }

    @Test
    fun safebooruAcceptsOnlyItsOwnHost() {
        assertTrue(SafebooruSearch.isTrustworthy(response("https://safebooru.org/index.php?page=dapi")))
        assertFalse(SafebooruSearch.isTrustworthy(response("https://danbooru.donmai.us/posts.json")))
        assertFalse(SafebooruSearch.isTrustworthy(response("http://safebooru.org/index.php")))
    }

    @Test
    fun adultEmbedAcceptsOnlyItsOwnApiHost() {
        assertTrue(AdultEmbedSource.isTrustworthy(response("https://${AdultEmbedSource.HOST}/api/v1/search")))
        assertFalse(AdultEmbedSource.isTrustworthy(response("https://${AdultEmbedSource.PLAYER_HOST}/api/v1/search")))
        assertFalse(AdultEmbedSource.isTrustworthy(response("https://evil.example/api/v1/search")))
    }

    @Test
    fun perverzijaAcceptsOnlyItsOwnApiHost() {
        assertTrue(PerverzijaSource.isTrustworthy(response("https://${PerverzijaSource.HOST}/v1/scenes")))
        // 观看站与资料站是同源站点的其它主机，API 响应不该从那里回来
        assertFalse(PerverzijaSource.isTrustworthy(response("https://${PerverzijaSource.WATCH_HOST}/v1/scenes")))
        assertFalse(PerverzijaSource.isTrustworthy(response("https://${PerverzijaSource.PAGE_HOST}/v1/scenes")))
    }

    @Test
    fun hentaiHavenAcceptsOnlyItsBaseUrlHost() {
        assertTrue(HentaiHavenSource.isTrustworthy(response("${HentaiHavenSource.BASE_URL}/api/search?q=x")))
        assertFalse(HentaiHavenSource.isTrustworthy(response("https://hentaihaven.xxx/api/search")))
        assertFalse(HentaiHavenSource.isTrustworthy(response("https://evil.example/api/search")))
    }
}
