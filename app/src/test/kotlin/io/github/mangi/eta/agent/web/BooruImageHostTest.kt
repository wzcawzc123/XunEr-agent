package io.github.mangi.eta.agent.web

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * booru 两源的图片主机白名单与文本截断。
 *
 * 此前 Danbooru / Safebooru 把 API 里的图片 URL **原样**塞进作品：响应数据可以把缩略图或
 * 原图指向任意公网 https 主机（加载器只挡内网、不挡公网），等于跟踪像素 + 泄露设备 IP 与 UA。
 * Commons 早就是主机白名单，这两个源没跟上。
 *
 * 实测（2026-12-09）：Danbooru 的 `large_file_url` / `file_url` 都在 `cdn.donmai.us`，
 * Safebooru 的 `file_url` / `preview_url` 都在 `safebooru.org`。
 */
class BooruImageHostTest {

    private fun danbooruPost(
        id: Long = 1L,
        large: String? = "https://cdn.donmai.us/sample/11/8a/sample-x.jpg",
        preview: String? = "https://cdn.donmai.us/preview/11/8a/preview-x.jpg",
        file: String? = "https://cdn.donmai.us/original/11/8a/x.jpg",
        characters: String = "landscape",
        artist: String = "someone",
    ) = JSONObject()
        .put("id", id)
        .put("large_file_url", large ?: "")
        .put("preview_file_url", preview ?: "")
        .put("file_url", file ?: "")
        .put("tag_string_character", characters)
        .put("tag_string_artist", artist)
        .put("image_width", 1200)
        .put("image_height", 1600)
        .put("score", 10)
        .put("fav_count", 3)

    private fun safebooruPost(
        id: Long = 1L,
        file: String? = "https://safebooru.org/images/39/x.jpg",
        preview: String? = "https://safebooru.org/thumbnails/39/thumbnail_x.jpg",
        tags: String = "landscape artist:someone",
    ) = JSONObject()
        .put("id", id)
        .put("file_url", file ?: "")
        .put("preview_url", preview ?: "")
        .put("tags", tags)
        .put("width", 1200)
        .put("height", 1600)

    // ── Danbooru ────────────────────────────────────────────────────────

    @Test
    fun danbooru_acceptsOwnCdn() {
        val work = DanbooruSearch.parseForTest(JSONArray().put(danbooruPost()), 24, "landscape").single()

        assertEquals("https://cdn.donmai.us/sample/11/8a/sample-x.jpg", work.thumbnail)
        assertEquals("https://cdn.donmai.us/original/11/8a/x.jpg", work.originalUrl)
    }

    @Test
    fun danbooru_fallsBackToPreviewWhenSampleHostIsForeign() {
        val work = DanbooruSearch.parseForTest(
            JSONArray().put(danbooruPost(large = "https://evil.example/sample.jpg")),
            24,
            "landscape",
        ).single()

        assertEquals("https://cdn.donmai.us/preview/11/8a/preview-x.jpg", work.thumbnail)
    }

    @Test
    fun danbooru_skipsEntryWhenNoOwnHostImageIsUsable() {
        val works = DanbooruSearch.parseForTest(
            JSONArray().put(
                danbooruPost(
                    large = "https://evil.example/sample.jpg",
                    preview = "https://evil.example/preview.jpg",
                ),
            ),
            24,
            "landscape",
        )

        assertTrue(works.isEmpty())
    }

    @Test
    fun danbooru_dropsForeignOriginalButKeepsEntry() {
        val work = DanbooruSearch.parseForTest(
            JSONArray().put(danbooruPost(file = "https://evil.example/orig.jpg")),
            24,
            "landscape",
        ).single()

        assertNull(work.originalUrl)
    }

    @Test
    fun danbooru_rejectsPlainHttpAndOtherDomains() {
        val works = DanbooruSearch.parseForTest(
            JSONArray().put(
                danbooruPost(
                    large = "http://cdn.donmai.us/sample.jpg",
                    preview = "https://donmai.us.evil.example/x.jpg",
                ),
            ),
            24,
            "landscape",
        )

        assertTrue(works.isEmpty())
    }

    @Test
    fun danbooru_truncatesArtistAndTitle() {
        val work = DanbooruSearch.parseForTest(
            JSONArray().put(
                danbooruPost(
                    characters = "a".repeat(400),
                    artist = "b".repeat(400),
                ),
            ),
            24,
            "zzz",
        ).single()

        assertEquals(160, work.title.length)
        assertEquals(80, work.artist.length)
    }

    // ── Safebooru ───────────────────────────────────────────────────────

    @Test
    fun safebooru_acceptsOwnHost() {
        val work = SafebooruSearch.parseForTest(JSONArray().put(safebooruPost()), 24, "landscape").single()

        assertEquals("https://safebooru.org/thumbnails/39/thumbnail_x.jpg", work.thumbnail)
        assertEquals("https://safebooru.org/images/39/x.jpg", work.originalUrl)
    }

    @Test
    fun safebooru_skipsEntryWhenFileHostIsForeign() {
        val works = SafebooruSearch.parseForTest(
            JSONArray().put(safebooruPost(file = "https://evil.example/x.jpg")),
            24,
            "landscape",
        )

        assertTrue(works.isEmpty())
    }

    @Test
    fun safebooru_fallsBackToFileWhenPreviewHostIsForeign() {
        val work = SafebooruSearch.parseForTest(
            JSONArray().put(safebooruPost(preview = "https://evil.example/thumb.jpg")),
            24,
            "landscape",
        ).single()

        assertEquals("https://safebooru.org/images/39/x.jpg", work.thumbnail)
    }

    @Test
    fun safebooru_rejectsPlainHttp() {
        val works = SafebooruSearch.parseForTest(
            JSONArray().put(safebooruPost(file = "http://safebooru.org/images/39/x.jpg")),
            24,
            "landscape",
        )

        assertTrue(works.isEmpty())
    }

    @Test
    fun safebooru_truncatesArtistAndTitle() {
        val work = SafebooruSearch.parseForTest(
            JSONArray().put(
                safebooruPost(tags = "artist:" + "b".repeat(400) + " " + "a".repeat(400)),
            ),
            24,
            "zzz",
        ).single()

        assertEquals(80, work.artist.length)
        assertTrue(work.title.length <= 160)
    }
}
