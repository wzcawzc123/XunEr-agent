package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.RootRequirement
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWebToolCatalogTest {
    @Test
    fun publicWebToolsNeedNeitherRootNorAccessibility() {
        listOf("web_search", "fetch_url").forEach { name ->
            val requirement = requireNotNull(AgentToolRequirements.find(name))
            assertEquals(RootRequirement.NONE, requirement.rootRequirement)
            assertEquals(false, requirement.accessibility)
        }
    }

    /**
     * 锁定 image_search 的页码契约。
     *
     * 值得单独锁的原因：page 只对 danbooru / booru 有意义，其余源传了会被工具拒绝并给出
     * page_requires_source / page_unsupported_for_source。一旦有人「顺手」把 commons 加进
     * source 枚举，这里会立刻变红——而 commons 没有分页入口，加了只会制造歧义。
     */
    @Test
    fun imageSearchExposesPageAndKeepsSourceEnumTight() {
        val tools = JSONArray()
        AgentWebToolCatalog.appendTo(tools)
        val image = (0 until tools.length()).map(tools::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == "image_search" }
        val parameters = image.getJSONObject("function").getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")

        assertEquals(false, parameters.getBoolean("additionalProperties"))

        val page = properties.getJSONObject("page")
        assertEquals("integer", page.getString("type"))
        assertEquals(1, page.getInt("minimum"))
        assertEquals(1000, page.getInt("maximum"))

        val sources = properties.getJSONObject("source").getJSONArray("enum")
            .let { array -> (0 until array.length()).map(array::getString) }
        assertTrue("danbooru 必须保留在 source 枚举里", "danbooru" in sources)
        assertTrue("booru 是 Safebooru 的兼容入口，不能删", "booru" in sources)
        assertTrue("Commons 没有分页入口，不应出现在 source 枚举里", "commons" !in sources)
    }

}
