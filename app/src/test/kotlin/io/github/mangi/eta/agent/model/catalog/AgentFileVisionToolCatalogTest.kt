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
        // 代码里没有「按轮计数」的限制，文案不得承诺（ac114a29 修的正是这个）。
        assertFalse(readImageDescription().contains("同一轮最多调用"))
        assertTrue(readImageDescription().contains("图片预算"))
    }

    @Test
    fun readImageExposesOptionalShowToUserToggle() {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        val readImage = (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_image" }
            .getJSONObject("function")
        val params = readImage.getJSONObject("parameters")
        val properties = params.getJSONObject("properties")
        assertTrue(properties.has("show_to_user"))
        assertEquals("boolean", properties.getJSONObject("show_to_user").getString("type"))
        // 展示开关必须是可选参数（默认不展示），老调用不带该参数也能工作。
        assertFalse(params.getJSONArray("required").toString().contains("show_to_user"))
    }

    @Test
    fun readImagesExposesCappedPathsArrayAndOptionalShowToUserToggle() {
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

        assertTrue(properties.has("show_to_user"))
        assertEquals("boolean", properties.getJSONObject("show_to_user").getString("type"))
        assertFalse(params.getJSONArray("required").toString().contains("show_to_user"))
        assertTrue(params.getJSONArray("required").toString().contains("paths"))
    }

    @Test
    fun readImagesDescriptionDocumentsBatchCallLimitAndDeckCard() {
        val tools = AgentToolCatalog.build(terminalTools = true, browserTools = false)
        val description = (0 until tools.length())
            .map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "read_images" }
            .getJSONObject("function")
            .getString("description")
        assertFalse(description.contains("同一轮最多调用"))
        assertTrue(description.contains("单次最多 6 张"))
        assertTrue(description.contains("牌堆"))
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

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
