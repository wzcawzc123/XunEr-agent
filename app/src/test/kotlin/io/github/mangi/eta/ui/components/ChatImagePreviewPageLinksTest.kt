package io.github.mangi.eta.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 大图「打开原页」的 pageLinks 传递与多图各自链接取值（纯 JVM，不起 Compose）。
 */
class ChatImagePreviewPageLinksTest {

    @Test
    fun legacyOpenWithoutPageLinksKeepsEmptyDefaults() {
        val previewer = ChatImagePreviewer()
        previewer.open(images = listOf("/tmp/a.png", "/tmp/b.png"), initialIndex = 1, groupKey = "g")
        val request = requireNotNull(previewer.request)
        assertEquals(listOf("/tmp/a.png", "/tmp/b.png"), request.images)
        assertEquals(1, request.initialIndex)
        assertEquals("g", request.groupKey)
        // 老调用缺省 pageLinks = 空 → 每页都取不到链接（按钮不显示），零影响。
        assertTrue(request.pageLinks.isEmpty())
        assertNull(request.pageLinkAt(0))
        assertNull(request.pageLinkAt(1))
    }

    @Test
    fun pageLinksPassThroughOpenAndFollowCurrentPage() {
        val previewer = ChatImagePreviewer()
        previewer.open(
            images = listOf("/tmp/a.png", "/tmp/b.png", "/tmp/c.png"),
            pageLinks = listOf("https://a.example/1", null, "https://c.example/3"),
        )
        val request = requireNotNull(previewer.request)
        // 翻到哪页取哪页的链接，各自对应。
        assertEquals("https://a.example/1", request.pageLinkAt(0))
        assertNull(request.pageLinkAt(1))
        assertEquals("https://c.example/3", request.pageLinkAt(2))
    }

    @Test
    fun shorterPageLinksYieldNullBeyondCoverage() {
        val previewer = ChatImagePreviewer()
        previewer.open(
            images = listOf("/tmp/a.png", "/tmp/b.png"),
            pageLinks = listOf("https://a.example/1"),
        )
        val request = requireNotNull(previewer.request)
        assertEquals("https://a.example/1", request.pageLinkAt(0))
        assertNull(request.pageLinkAt(1))
    }

    @Test
    fun blankPageLinkTreatedAsMissing() {
        val previewer = ChatImagePreviewer()
        previewer.open(images = listOf("/tmp/a.png"), pageLinks = listOf("   "))
        assertNull(requireNotNull(previewer.request).pageLinkAt(0))
    }

    @Test
    fun outOfRangePageLinkTreatedAsMissing() {
        val previewer = ChatImagePreviewer()
        previewer.open(images = listOf("/tmp/a.png"), pageLinks = listOf("https://a.example/1"))
        val request = requireNotNull(previewer.request)
        assertNull(request.pageLinkAt(-1))
        assertNull(request.pageLinkAt(1))
    }

    @Test
    fun pageLinksSnapshotIsolatedFromCallerMutation() {
        val links = mutableListOf<String?>("https://a.example/1")
        val previewer = ChatImagePreviewer()
        previewer.open(images = listOf("/tmp/a.png"), pageLinks = links)
        links[0] = "https://mutated.example"
        assertEquals("https://a.example/1", requireNotNull(previewer.request).pageLinkAt(0))
    }
}
