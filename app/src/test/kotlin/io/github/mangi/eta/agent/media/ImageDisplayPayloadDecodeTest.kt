package io.github.mangi.eta.agent.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 诊断用：用真机实测到的真实 payload 验证 decode 是否成功。
 * 背景：真机上 read_image 的 payload 存进了 DB，但 UI 路由没走 ImageMessageCard。
 */
class ImageDisplayPayloadDecodeTest {

    @Test
    fun decodesRealPayloadFromDevice() {
        // 真机 2026-12-05 实测的完整 payload（conv-6fba4168）
        val raw = """{"version":1,"source":"read_image","images":[{"id":"41846d6f-545d-4a46-92aa-d6811867c80d.jpg","filePath":"/data/user/0/io.github.mangi.eta/files/image_display/41846d6f-545d-4a46-92aa-d6811867c80d.jpg","mimeType":"image/jpeg","width":2330,"height":1452}],"errorMessage":null}"""

        val payload = ImageDisplayPayload.decode(raw)
        println("DECODE_RESULT payload=$payload")
        assertNotNull("真实 payload 应能解码", payload)
        assertEquals("应解出 1 张图", 1, payload!!.images.size)
        assertEquals("41846d6f-545d-4a46-92aa-d6811867c80d.jpg", payload.images[0].id)
        assertEquals(2330, payload.images[0].width)
    }

    @Test
    fun rejectsNonJsonCommand() {
        // 人类可读命令摘要不应被误当成 payload
        assertNull(ImageDisplayPayload.decode("查看图片"))
        assertNull(ImageDisplayPayload.decode(""))
        assertNull(ImageDisplayPayload.decode(null))
    }

    @Test
    fun decodeAndEncodeRoundTrip() {
        val original = ImageDisplayPayload(
            source = "read_image",
            images = listOf(
                ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg", width = 10, height = 20)
            ),
        )
        val decoded = ImageDisplayPayload.decode(original.encode())
        assertNotNull(decoded)
        assertEquals(original.images, decoded!!.images)
    }

    @Test
    fun rejectsPayloadFromUnknownSource() {
        // command 通道是所有工具共用的：终端工具的 command 由模型自由填写，
        // 形状可以与本负载完全一致，所以来源不在白名单内的一律丢弃。
        val foreign = """{"version":1,"source":"run_command","images":[{"id":"a.jpg","filePath":"/data/data/other.app/secret.jpg"}]}"""
        assertNull(ImageDisplayPayload.decode(foreign))

        val blank = """{"version":1,"source":"","images":[{"id":"a.jpg","filePath":"/tmp/a.jpg"}]}"""
        assertNull(ImageDisplayPayload.decode(blank))
    }

    @Test
    fun acceptsEveryKnownToolSource() {
        for (source in ImageDisplayPayload.TOOL_NAMES) {
            val raw = """{"version":1,"source":"$source","images":[{"id":"a.jpg","filePath":"/tmp/a.jpg"}]}"""
            assertNotNull("来源 $source 应被接受", ImageDisplayPayload.decode(raw))
        }
    }
}
