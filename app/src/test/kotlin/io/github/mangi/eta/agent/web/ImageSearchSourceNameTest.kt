package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 锁死「这张图来自哪个源」的判定。
 *
 * 这个 bug 的真机表现：搜 Danbooru 的图，卡片上却写着「维基共享资源」。
 * 根因是卡片用了 `if (work.isPixiv) "Pixiv" else "Commons"` 这个二元猜测——
 * 而 `isPixiv` 只判 `sourceUrl == null`，Danbooru 和 Safebooru 都带 sourceUrl，
 * 于是全被当成 Commons。给模型看的 content 字段早就按 id 前缀判对了，
 * 界面这条独立路径一直没跟上，所以要从 `sourceName` 这一层锁住。
 */
class ImageSearchSourceNameTest {

    private fun work(id: String, sourceUrl: String?) = ImageSearchWork(
        id = id,
        title = "t",
        artist = "",
        thumbnail = "https://example.com/t.jpg",
        pages = 1,
        width = 100,
        height = 100,
        sourceUrl = sourceUrl,
    )

    @Test
    fun danbooruPostIsLabelledDanbooru() {
        val item = work("danbooru:11569655", "https://danbooru.donmai.us/posts/11569655")
        assertEquals(ImageSearchSource.Danbooru, item.sourceName)
    }

    @Test
    fun safebooruPostIsLabelledSafebooru() {
        val item = work("safebooru:7177952", "https://safebooru.org/index.php?page=post&s=view&id=7177952")
        assertEquals(ImageSearchSource.Safebooru, item.sourceName)
    }

    @Test
    fun commonsFileIsLabelledCommons() {
        val item = work("commons:998877", "https://commons.wikimedia.org/wiki/File:Example.jpg")
        assertEquals(ImageSearchSource.Commons, item.sourceName)
    }

    @Test
    fun pixivArtworkIsLabelledPixiv() {
        // Pixiv 作品没有 sourceUrl，artworkUrl 按 id 现拼 pixiv.net 地址。
        assertEquals(ImageSearchSource.Pixiv, work("152930247", null).sourceName)
    }

    @Test
    fun cardLabelNoLongerTreatsEverySourceUrlWorkAsCommons() {
        // 回归断言：这两个源都带 sourceUrl，二分法会把它们都算成 Commons。
        val danbooru = work("danbooru:1", "https://danbooru.donmai.us/posts/1")
        val safebooru = work("safebooru:2", "https://safebooru.org/index.php?page=post&s=view&id=2")
        assertNotEquals(ImageSearchSource.Commons, danbooru.sourceName)
        assertNotEquals(ImageSearchSource.Commons, safebooru.sourceName)
        // 同时确认 isPixiv 对它们仍然是 false（说明不能用 isPixiv 反推图源）
        assertEquals(false, danbooru.isPixiv)
        assertEquals(false, safebooru.isPixiv)
    }
}
