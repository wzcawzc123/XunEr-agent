package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentFileVisionToolCatalogTest {
    @Test
    fun readImageFollowsFileToolsInsteadOfPersonalDataReads() {
        assertFalse("read_image" in names(terminalTools = false, sensitiveReads = true))
        assertTrue("read_image" in names(terminalTools = true, sensitiveReads = false))
        assertTrue(readImageDescription().contains("同一轮最多调用 3 张"))
        assertTrue(readImageDescription().contains("多张图片后再继续"))
    }

    @Test
    fun readImageRequiresVisibilityEnum() {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        val readImage = (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_image" }
            .getJSONObject("function")
        val params = readImage.getJSONObject("parameters")
        val properties = params.getJSONObject("properties")
        assertTrue(properties.has("visibility"))
        val visibility = properties.getJSONObject("visibility")
        assertEquals("string", visibility.getString("type"))
        // 枚举而不是 boolean：默认值不再靠猜，非法值由校验器按 enum 拒绝并列出合法取值。
        assertEquals(listOf("result", "debug"), visibility.getJSONArray("enum").stringList())
        // 必填：漏传即在 schema 层暴露，别再靠关键词兜底猜用户意图（5.12.1 的教训）。
        assertTrue(params.getJSONArray("required").toString().contains("visibility"))
        assertTrue(readImage.getString("description").contains("visibility"))
    }

    @Test
    fun readImagesExposesCappedPathsArrayAndVisibilityEnum() {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        val readImages = (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_images" }
            .getJSONObject("function")
        val params = readImages.getJSONObject("parameters")
        val properties = params.getJSONObject("properties")

        val paths = properties.getJSONObject("paths")
        assertEquals("array", paths.getString("type"))
        // 每项 maxLength 1024、整个数组最多 6 项（与 read_image 单张的 path 约束同值）。
        assertEquals("string", paths.getJSONObject("items").getString("type"))
        assertEquals(1_024, paths.getJSONObject("items").getInt("maxLength"))
        assertEquals(6, paths.getInt("maxItems"))

        assertTrue(properties.has("visibility"))
        assertEquals(listOf("result", "debug"), properties.getJSONObject("visibility").getJSONArray("enum").stringList())
        val required = params.getJSONArray("required").toString()
        assertTrue(required.contains("visibility"))
        assertTrue(required.contains("paths"))
    }

    @Test
    fun readImagesDescriptionDocumentsBatchCallLimitAndDeckCard() {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        val description = (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_images" }
            .getJSONObject("function")
            .getString("description")
        assertTrue(description.contains("同一轮最多调用 2 次本工具"))
        assertTrue(description.contains("12 张"))
        assertTrue(description.contains("牌堆"))
    }

    @Test
    fun readImagesFollowsFileToolsInsteadOfPersonalDataReads() {
        assertFalse("read_images" in names(terminalTools = false, sensitiveReads = true))
        assertTrue("read_images" in names(terminalTools = true, sensitiveReads = false))
    }

    private fun readImageDescription(): String {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        return (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_image" }
            .getJSONObject("function")
            .getString("description")
    }

    private fun names(terminalTools: Boolean, sensitiveReads: Boolean): Set<String> =
        AgentToolCatalog.build(
            terminalTools = terminalTools,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = sensitiveReads,
            deviceSensitiveActionTools = false,
        ).toolNames()

    private fun JSONArray.stringList(): List<String> = (0 until length()).map { optString(it) }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
