package io.github.mangi.eta.agent.model.format

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁死 `image_search` 的结果摘要。
 *
 * 主结果在 `works` 数组里（`results` 是配套的网页链接，通常为空）。历史上出过
 * 「明明搜到 24 张，摘要却写未找到相关结果」——12-06 的真实会话里 36 次调用**全部**
 * 是这样，所以补上这条防回归测试（此前完全没有覆盖）。
 */
class ImageSearchSummaryTest {
    private val formatter = AgentTraceFormatter()

    @Test
    fun worksArrayIsCountedInsteadOfReportedAsEmpty() {
        val content = """{"query":"kafka","popular":true,"works":[""" +
            """{"id":"1","title":"a","artist":"b","thumbnail":"https://x/1.jpg"},""" +
            """{"id":"2","title":"c","artist":"d","thumbnail":"https://x/2.jpg"}]}"""

        val summary = formatter.summarizeResult("image_search", AgentModelClient.ToolResult(content))

        assertFalse("不应报未找到，实际：$summary", summary.contains("未找到"))
        assertTrue("应报出找到的张数，实际：$summary", summary.contains("2"))
    }

    @Test
    fun emptyWorksArrayReportsNoResults() {
        val content = """{"query":"nothing","works":[]}"""
        val summary = formatter.summarizeResult("image_search", AgentModelClient.ToolResult(content))

        assertTrue("空结果应明确说明，实际：$summary", summary.contains("未找到"))
    }

    @Test
    fun worksWinsOverEmptyResultsArray() {
        // 服务端同时给出空 results 和非空 works 时，必须认 works。
        val content = """{"query":"mix","results":[],"works":[""" +
            """{"id":"1","title":"a","artist":"b","thumbnail":"https://x/1.jpg"}]}"""
        val summary = formatter.summarizeResult("image_search", AgentModelClient.ToolResult(content))

        assertFalse("works 非空时不能因为 results 空就报未找到，实际：$summary", summary.contains("未找到"))
        assertTrue("应报出找到的张数，实际：$summary", summary.contains("1"))
    }
}
