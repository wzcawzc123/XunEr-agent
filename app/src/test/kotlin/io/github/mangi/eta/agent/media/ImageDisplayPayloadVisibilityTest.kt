package io.github.mangi.eta.agent.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 锁死 [ImageDisplayPayload.visibility] 的三条契约：
 *
 *  1. **向后兼容**：5.12.x 及更早的 payload 没有该字段，解码后必须是 result。
 *     这些记录当时只由「用户可见」的图生成，若误判成 debug，历史里所有图片卡片都会消失。
 *  2. **未知值保守**：未来版本写入的新值、或被改坏的数据，一律按 debug 处理——
 *     宁可折叠（展开仍能看），也不要凭空在消息流里多出一张卡片。
 *  3. **编码可读**：encode 保留 visibility 键，便于事后排查一张图为何外露/折叠。
 */
class ImageDisplayPayloadVisibilityTest {

    @Test
    fun legacyPayloadWithoutVisibilityDecodesAsResult() {
        val legacy = """{"version":1,"source":"read_image",""" +
            """"images":[{"id":"a.jpg","filePath":"/tmp/a.jpg","mimeType":"image/jpeg","width":64,"height":48}]}"""

        val payload = ImageDisplayPayload.decode(legacy)

        assertNotNull(payload)
        assertEquals(ImageDisplayVisibility.Result, payload!!.visibilityKind)
        assertEquals(ImageDisplayPayload.VISIBILITY_RESULT, payload.visibility)
    }

    @Test
    fun explicitDebugAndResultRoundTrip() {
        val debug = ImageDisplayPayload(
            source = "read_image",
            images = listOf(item()),
            visibility = ImageDisplayPayload.VISIBILITY_DEBUG,
        )
        val restoredDebug = ImageDisplayPayload.decode(debug.encode())
        assertEquals(ImageDisplayVisibility.Debug, restoredDebug?.visibilityKind)

        val result = ImageDisplayPayload(
            source = "read_image",
            images = listOf(item()),
            visibility = ImageDisplayPayload.VISIBILITY_RESULT,
        )
        val restoredResult = ImageDisplayPayload.decode(result.encode())
        assertEquals(ImageDisplayVisibility.Result, restoredResult?.visibilityKind)
    }

    @Test
    fun unknownOrBlankVisibilityFallsBackToDebug() {
        val unknown = payloadJson("screenshot_mode")
        assertEquals(ImageDisplayVisibility.Debug, ImageDisplayPayload.decode(unknown)?.visibilityKind)

        val blank = payloadJson("")
        assertEquals(ImageDisplayVisibility.Debug, ImageDisplayPayload.decode(blank)?.visibilityKind)
    }

    @Test
    fun visibilityParsingIsCaseInsensitive() {
        assertEquals(
            ImageDisplayVisibility.Result,
            ImageDisplayPayload.decode(payloadJson("RESULT"))?.visibilityKind,
        )
        assertEquals(
            ImageDisplayVisibility.Debug,
            ImageDisplayPayload.decode(payloadJson("Debug"))?.visibilityKind,
        )
    }

    @Test
    fun encodeAlwaysWritesVisibilityKey() {
        val encoded = ImageDisplayPayload(images = listOf(item())).encode()
        assertJsonValue(encoded, "\"visibility\":\"result\"")
    }

    @Test
    fun decodeStillRejectsNonPayloadJson() {
        // 既有防线：人类可读的命令摘要、恰好含 images 的其它 JSON 都不能被当成图片负载。
        assertNull(ImageDisplayPayload.decode("查看图片"))
        assertNull(ImageDisplayPayload.decode("""{"images":[{"id":"a.jpg"}]}"""))
        assertFalse(ImageDisplayPayload.decode(null)?.images?.isNotEmpty() == true)
    }

    private fun item(): ImageDisplayPayload.Item = ImageDisplayPayload.Item(
        id = "a.jpg",
        filePath = "/tmp/a.jpg",
        mimeType = "image/jpeg",
        width = 64,
        height = 48,
    )

    private fun payloadJson(visibility: String): String =
        """{"version":1,"source":"read_image","visibility":"$visibility",""" +
            """"images":[{"id":"a.jpg","filePath":"/tmp/a.jpg","mimeType":"image/jpeg","width":64,"height":48}]}"""

    private fun assertJsonValue(encoded: String, expected: String) {
        assert(encoded.contains(expected)) { "编码结果缺少 $expected：$encoded" }
    }
}
