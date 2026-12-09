package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.web.HavenSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 卡片空态/失败态的文案映射。
 *
 * 与 imageSearchStatusResId 同理：Composable 内部的 when 没有测试覆盖，
 * 判定必须外提成纯函数才能用 JVM 单测锁住——5.16.3 的教训是「卡片独立路径漏改」
 * 不会被任何测试发现。
 */
class HavenSearchStatusTest {

    @Test
    fun invalidAndFailureStatesStayDistinct() {
        // schema 层参数校验失败：command 为空、notice 无从产生
        assertEquals(
            R.string.haven_search_invalid,
            havenSearchStatusResId(notice = null, toolFailed = true, hasResults = false),
        )
        assertEquals(
            R.string.haven_search_invalid,
            havenSearchStatusResId(notice = "invalid", toolFailed = false, hasResults = false),
        )
        // 连不上 ≠ 没结果
        assertEquals(
            R.string.haven_search_failed,
            havenSearchStatusResId(notice = "failed", toolFailed = false, hasResults = false),
        )
        assertEquals(
            R.string.haven_search_failed,
            havenSearchStatusResId(notice = "cancelled", toolFailed = false, hasResults = false),
        )
        // 连上了但响应结构不对：不是网络问题，也不能说成「没有结果」
        assertEquals(
            R.string.haven_search_unavailable,
            havenSearchStatusResId(notice = "unavailable", toolFailed = false, hasResults = false),
        )
        // 真的没结果
        assertEquals(
            R.string.haven_search_empty,
            havenSearchStatusResId(notice = "empty", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun unknownNoticeFallsBackByResultPresence() {
        assertEquals(
            R.string.haven_search_empty,
            havenSearchStatusResId(notice = null, toolFailed = false, hasResults = true),
        )
        assertEquals(
            R.string.haven_search_failed,
            havenSearchStatusResId(notice = null, toolFailed = false, hasResults = false),
        )
        assertEquals(
            R.string.haven_search_failed,
            havenSearchStatusResId(notice = "something_new", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun sourceStatusLine_listsOnlyQueriedSources() {
        // 单源查询：只显示那一个
        assertEquals(
            "AdultEmbed 有结果",
            HavenSearchResult(adultembedStatus = "ok").sourceStatusLine(),
        )
        // auto 两源都查了：都显示，且失败与空能分开
        assertEquals(
            "AdultEmbed 连不上 · Perverzija 无结果",
            HavenSearchResult(adultembedStatus = "failed", perverzijaStatus = "empty").sourceStatusLine(),
        )
        // 三个都查（含显式 haven）
        assertEquals(
            "AdultEmbed 有结果 · Perverzija 无结果 · Haven 不可用",
            HavenSearchResult(
                adultembedStatus = "ok",
                perverzijaStatus = "empty",
                havenStatus = "unavailable",
            ).sourceStatusLine(),
        )
        // 未查询任何源：不显示这一行
        assertNull(HavenSearchResult().sourceStatusLine())
    }

    @Test
    fun statusLabel_mapsAllStableValues() {
        assertEquals("有结果", statusLabel("ok"))
        assertEquals("无结果", statusLabel("empty"))
        assertEquals("连不上", statusLabel("failed"))
        assertEquals("不可用", statusLabel("unavailable"))
        // 未知值原样返回，不吞掉（便于以后加状态时暴露问题）
        assertEquals("weird", statusLabel("weird"))
    }

    @Test
    fun sourceStatusLine_includesEpornerWhenQueried() {
        // 新增源必须出现在状态行里：加源时最容易漏掉这种「独立渲染路径」。
        assertEquals(
            "Eporner 有结果",
            HavenSearchResult(epornerStatus = "ok").sourceStatusLine(),
        )
        assertEquals(
            "AdultEmbed 连不上 · Eporner 无结果",
            HavenSearchResult(adultembedStatus = "failed", epornerStatus = "empty").sourceStatusLine(),
        )
    }
}
