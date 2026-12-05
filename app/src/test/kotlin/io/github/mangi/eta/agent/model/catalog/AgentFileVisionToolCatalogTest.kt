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
