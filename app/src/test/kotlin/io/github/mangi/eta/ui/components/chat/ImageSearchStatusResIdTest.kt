package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 锁死「空结果时显示哪条文案」的映射。
 *
 * 为什么把判定从 Composable 里抽出来：项目没有 androidTest、也没有 ui-test-junit4，
 * 卡片内的 `when` 完全测不到，于是 invalid / web_failed / page_* 缺分支这种问题
 * 只能在真机上被用户发现（真机 page=0 显示成「搜图失败」就是这么来的）。
 * 抽成纯函数后，这条映射终于能被 JVM 单测覆盖。
 */
class ImageSearchStatusResIdTest {

    @Test
    fun schemaRejectionIsShownAsInvalidArguments() {
        // schema 层拒绝时 command 为空、notice 无从产生，只能靠「失败且无搜索负载」识别。
        assertEquals(
            R.string.image_search_invalid,
            imageSearchStatusResId(notice = null, toolFailed = true, hasResults = false),
        )
    }

    @Test
    fun pageOutOfRangeHasItsOwnMessage() {
        assertEquals(
            R.string.image_search_page_out_of_range,
            imageSearchStatusResId("page_out_of_range", toolFailed = false, hasResults = false),
        )
        // 回归：这一条以前没有分支，会被显示成通用「搜图失败」。
        assertNotEquals(
            R.string.image_search_failed,
            imageSearchStatusResId("page_out_of_range", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun pageNeedsExplicitSource() {
        assertEquals(
            R.string.image_search_page_requires_source,
            imageSearchStatusResId("page_requires_source", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun pageUnsupportedForSource() {
        assertEquals(
            R.string.image_search_page_unsupported,
            imageSearchStatusResId("page_unsupported_for_source", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun webFailureIsNotReportedAsEmptyResult() {
        assertEquals(
            R.string.image_search_web_failed,
            imageSearchStatusResId("web_failed", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun sourceFailuresKeepTheirOwnCopy() {
        assertEquals(
            R.string.image_search_danbooru_failed,
            imageSearchStatusResId("danbooru_failed", toolFailed = false, hasResults = false),
        )
        assertEquals(
            R.string.image_search_booru_empty,
            imageSearchStatusResId("booru_empty", toolFailed = false, hasResults = false),
        )
    }

    @Test
    fun unknownNoticeFallsBackToGenericFailure() {
        assertEquals(
            R.string.image_search_failed,
            imageSearchStatusResId("something_new", toolFailed = false, hasResults = false),
        )
        // 已有其它成功结果时，兜底说「没有匹配的图片」而不是「失败」。
        assertEquals(
            R.string.image_search_empty,
            imageSearchStatusResId("something_new", toolFailed = false, hasResults = true),
        )
    }

    @Test
    fun successWithoutNoticeUsesFallbackNotInvalid() {
        // 正常成功但 notice 为空（例如确实没有结果），不能误判成参数非法。
        assertEquals(
            R.string.image_search_failed,
            imageSearchStatusResId(notice = null, toolFailed = false, hasResults = false),
        )
    }
}
