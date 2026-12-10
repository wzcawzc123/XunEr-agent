package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolOutputCompactorTest {

    /** 构造一份贴近真实工具信封的 JSON：text 字段是长正文，外加一批 links。 */
    private fun envelope(textChars: Int, linkCount: Int = 0): String {
        val links = JSONArray()
        repeat(linkCount) { index ->
            links.put(
                JSONObject()
                    .put("id", index)
                    .put("text", "链接 $index")
                    .put("url", "https://example.com/$index"),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("document_id", "web_1234")
            .put("offset_chars", 0)
            .put("next_offset_chars", textChars)
            .put("total_chars", textChars)
            .put("returned_chars", textChars)
            .put("text", "正".repeat(textChars))
            .put("has_more", true)
            .put("links", links)
            .toString()
    }

    @Test
    fun shortOutputIsUntouched() {
        val short = "ok".repeat(100)
        assertEquals(short, AgentToolOutputCompactor.compact(short))
    }

    @Test
    fun longOutputKeepsHeadAndTailAndMarksOmission() {
        val head = "START".repeat(400)          // 2000 chars
        val middle = "m".repeat(20_000)
        val tail = "END".repeat(700)            // 2100 chars > KEEP_TAIL，确保尾巴不含中间段
        val content = head + middle + tail
        val compacted = AgentToolOutputCompactor.compact(content)

        assertTrue(compacted.length < content.length)
        assertTrue(compacted.contains("已省略"))
        assertTrue(compacted.contains("START"))
        assertTrue(compacted.contains("END"))
        // 中间的大段被拿走，头尾边界正确
        assertFalse(compacted.contains("mmmmmmmmmmmm"))
    }

    @Test
    fun errorLinesAreSurfaced() {
        val content = "normal line\n" +
            "Exception in thread \"main\": java.lang.NullPointerException\n".repeat(1) +
            "m".repeat(15_000) +
            "\nE/AndroidRuntime: FATAL EXCEPTION: main\n"
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue(compacted.contains("NullPointerException"))
        assertTrue(compacted.contains("FATAL EXCEPTION"))
    }

    @Test
    fun noErrorLinesYieldsNoErrorSection() {
        val content = "aaaa".repeat(4_000)
        val compacted = AgentToolOutputCompactor.compact(content)
        assertFalse(compacted.contains("关键错误"))
    }

    @Test
    fun omissionMarkerReportsApproximateLineCount() {
        // 9999 行、每行以 \n 结尾：末尾换行只是上一行的终止符，不另起一行。
        // 旧实现按「换行数 + 1」在这里会多报成「共约 10000 行」。
        val content = buildString {
            repeat(9_999) { append("line $it\n") }
        }
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue(compacted.contains("共约 9999 行"))
        assertFalse(compacted.contains("共约 10000 行"))
    }

    @Test
    fun lineCountStillCountsLastLineWithoutTrailingNewline() {
        // 末尾不带换行时最后一行也是一行：9999 行 "line" + 1 行 "tail" = 10000 行。
        val content = "line\n".repeat(9_999) + "tail"
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue(compacted.contains("共约 10000 行"))
        assertFalse(compacted.contains("共约 10001 行"))
    }

    // ── 结构化（JSON）结果：绝不能按字符切坏 ──────────────────────────────

    @Test
    fun jsonUnderStructuredLimitIsReturnedUntouched() {
        // 旧实现会把这份 12000 正文的信封砍成头 1600 + 尾 2000：text 字段几乎全丢、JSON 解析不回来。
        val content = envelope(textChars = 12_000, linkCount = 40)
        assertTrue("构造应超过文本阈值", content.length > AgentToolOutputCompactor.SOFT_LIMIT_CHARS)
        assertEquals(content, AgentToolOutputCompactor.compact(content))
    }

    @Test
    fun raisingToolLimitIsNotPunished() {
        // 调大 max_chars 到 16000 反而拿得更少，是旧实现最反直觉的坑。
        val content = envelope(textChars = 16_000, linkCount = 40)
        val compacted = AgentToolOutputCompactor.compact(content)
        assertEquals(content, compacted)
        assertEquals(16_000, JSONObject(compacted).getString("text").length)
    }

    @Test
    fun oversizedJsonStaysParseableAndReportsOmissions() {
        val content = envelope(textChars = 60_000, linkCount = 200)
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue("压缩后必须仍是合法 JSON", compacted.length < content.length)
        val parsed = JSONObject(compacted)
        // 结构完好：分页游标等关键字段原样保留，模型才能接着分段读。
        assertEquals(60_000, parsed.getInt("total_chars"))
        assertEquals(60_000, parsed.getInt("next_offset_chars"))
        assertTrue(parsed.getBoolean("has_more"))
        // 被收缩的部分必须留痕，否则模型不知道自己拿的是残本。
        val notes = parsed.getJSONArray("_l0_compacted")
        assertTrue(notes.length() > 0)
        assertTrue(notes.toString().contains("text"))
        assertTrue(notes.toString().contains("links"))
    }

    @Test
    fun structuredBoundaryIsInclusive() {
        val target = AgentToolOutputCompactor.STRUCTURED_LIMIT_CHARS
        val base = JSONObject().put("ok", true).put("text", "x".repeat(100))
        var pad = target - base.toString().length - 16
        var content = base.put("pad", "p".repeat(pad.coerceAtLeast(0))).toString()
        // 每多一个 'p' 恰好长 1 字符，两轮内对齐到阈值。
        while (content.length < target) {
            pad += target - content.length
            content = base.put("pad", "p".repeat(pad)).toString()
        }
        while (content.length > target) {
            pad -= content.length - target
            content = base.put("pad", "p".repeat(pad.coerceAtLeast(0))).toString()
        }
        assertEquals(target, content.length)
        assertEquals("阈值处应原样放行", content, AgentToolOutputCompactor.compact(content))

        val over = base.put("pad", "p".repeat(pad + 1)).toString()
        assertEquals(target + 1, over.length)
        val compacted = AgentToolOutputCompactor.compact(over)
        assertTrue("超过阈值才收缩", compacted.length < over.length)
        assertTrue(JSONObject(compacted).has("_l0_compacted"))
    }

    @Test
    fun topLevelArrayFallsBackToTextCompaction() {
        // 顶层数组不做结构化收缩（包一层对象会改变形状），保持既有文本行为。
        val content = JSONArray().apply { repeat(2_000) { put("item $it") } }.toString()
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue(compacted.contains("已省略"))
        assertTrue(compacted.startsWith("["))
    }

    @Test
    fun brokenJsonStillFallsBackToTextCompaction() {
        // 长得像 JSON 但解析不了（历史遗留残片）：不能抛异常，退回文本压缩。
        val content = "{not json at all ".repeat(2_000)
        val compacted = AgentToolOutputCompactor.compact(content)
        assertTrue(compacted.contains("已省略"))
    }

    @Test
    fun uiNodeListKeepsIndexSemanticsWhenShrunk() {
        // observe_screen 在 max_nodes=120 时约 40K，超过结构化阈值：收缩后每个保留节点仍带自己的 index。
        val nodes = JSONArray()
        repeat(120) { index ->
            // 按真实节点字段构造：实测单节点 JSON 约 300 字符，120 节点约 36K。
            nodes.put(
                JSONObject()
                    .put("index", index)
                    .put("text", "节点 $index")
                    .put("desc", "")
                    .put("class", "android.widget.TextView")
                    .put("package", "io.github.mangi.eta")
                    .put("view_id", "id/node_$index")
                    .put("bounds", "[0,${index * 10}][100,${index * 10 + 50}]")
                    .put("center", JSONObject().put("x", 50).put("y", index * 10 + 25))
                    .put("clickable", true)
                    .put("long_clickable", false)
                    .put("scrollable", false)
                    .put("focused", false)
                    .put("editable", false)
                    .put("password", false)
                    .put("enabled", true),
            )
        }
        val content = JSONObject()
            .put("ok", true)
            .put("observation_id", "o1")
            .put("ui_tree_status", "available")
            .put("ui_nodes", nodes)
            .toString()
        assertTrue(content.length > AgentToolOutputCompactor.STRUCTURED_LIMIT_CHARS)
        val parsed = JSONObject(AgentToolOutputCompactor.compact(content))
        assertEquals("o1", parsed.getString("observation_id"))
        val kept = parsed.getJSONArray("ui_nodes")
        assertTrue(kept.length() > 0)
        for (position in 0 until kept.length()) {
            assertEquals(position, kept.getJSONObject(position).getInt("index"))
        }
        assertTrue(parsed.getJSONArray("_l0_compacted").toString().contains("ui_nodes"))
    }
}
