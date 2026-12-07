package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.R
import org.junit.Assert.assertEquals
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
}
