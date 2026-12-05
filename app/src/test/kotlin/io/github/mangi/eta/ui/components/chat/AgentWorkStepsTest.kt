package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWorkStepsTest {

    @Test
    fun consecutiveSameToolCallsFormOneGroup() {
        val steps = listOf(
            tool("t1", "read_file"),
            tool("t2", "read_file"),
            tool("t3", "read_file"),
            tool("t4", "run_command"),
        ).toWorkSteps()

        assertEquals(2, steps.size)
        val group = steps[0] as AgentWorkStep.ToolGroup
        assertEquals(listOf("t1", "t2", "t3"), group.calls.map { it.id })
        assertTrue(steps[1] is AgentWorkStep.Single)
    }

    @Test
    fun thinkingBreaksToolGroup() {
        val steps = listOf(
            tool("t1", "read_file"),
            ThinkingMessageUi(id = "k1", content = "想", isStreaming = false),
            tool("t2", "read_file"),
        ).toWorkSteps()

        assertEquals(listOf("t1", "k1", "t2"), steps.map { it.key })
    }

    @Test
    fun browserCallsStayIndividual() {
        val steps = listOf(tool("b1", "browser_use"), tool("b2", "browser_use")).toWorkSteps()

        assertEquals(2, steps.size)
        assertTrue(steps.all { it is AgentWorkStep.Single })
    }

    @Test
    fun parallelSubagentCallsFormGroupWhileSingleStaysIndividual() {
        val singleSteps = listOf(tool("s1", "subagent")).toWorkSteps()
        assertEquals(1, singleSteps.size)
        assertTrue(singleSteps.single() is AgentWorkStep.Single)

        val parallelSteps = listOf(
            tool("s1", "subagent", status = ToolActivityStatusUi.Running),
            tool("s2", "subagent", status = ToolActivityStatusUi.Running),
        ).toWorkSteps()
        assertEquals(1, parallelSteps.size)
        val group = parallelSteps.single() as AgentWorkStep.ToolGroup
        assertEquals("subagent", group.toolName)
        assertEquals(listOf("s1", "s2"), group.calls.map { it.id })
        assertTrue(group.running)
    fun imageDisplayToolsStayIndividualAndOutOfGroups() {
    fun workImagesFoldIntoGroupsWhileDisplayedImagesStayIndividual() {
        val payload = ImageDisplayPayload(
            images = listOf(
                ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg"),
            ),
            visibility = ImageDisplayPayload.VISIBILITY_RESULT,
        )
        val steps = listOf(
            tool("r1", "read_image"),
            tool("r2", "read_image"),
            tool("d1", "read_images", command = displayed.encode()),
            tool("s1", "image_search"),
            tool("t1", "read_file"),
        ).toWorkSteps()

        // 5.13.0：带图片负载的调用（result 或 debug）一律单独成条——折叠成组会让图看不见；
        // 没有负载的普通调用照旧并组。
        assertEquals(4, steps.size)
        assertTrue(steps[0] is AgentWorkStep.ToolGroup)   // r1+r2 无图调用成组
        assertTrue(steps[1] is AgentWorkStep.Single)      // d1 结果图
        assertTrue(steps[2] is AgentWorkStep.Single)      // s1 搜图
        assertTrue(steps[3] is AgentWorkStep.Single)      // t1 单个普通工具
    }

    @Test
    fun debugImagePayloadAlsoStaysIndividualSoThumbnailsRemainVisible() {
        val debug = ImageDisplayPayload(
            images = listOf(
                ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg"),
            ),
            visibility = ImageDisplayPayload.VISIBILITY_DEBUG,
        )
        val steps = listOf(
            tool("d1", "read_image", command = debug.encode()),
            tool("d2", "read_image", command = debug.encode()),
        ).toWorkSteps()

        // 调试图虽然折叠进工作过程，但展开后要各自一行显示缩略图，不能被同名工具并成「2 次调用」。
        assertEquals(2, steps.size)
        assertTrue(steps.all { it is AgentWorkStep.Single })
    }

    @Test
    fun onlyResultVisibilityIsTreatedAsResultCard() {
        val result = ImageDisplayPayload(images = listOf(item()), visibility = ImageDisplayPayload.VISIBILITY_RESULT)
        val debug = ImageDisplayPayload(images = listOf(item()), visibility = ImageDisplayPayload.VISIBILITY_DEBUG)

        assertTrue(tool("r", "read_image", command = result.encode()).isResultImageCard())
        assertFalse(tool("d", "read_image", command = debug.encode()).isResultImageCard())
        // 未知值保守按 debug：不做外露。
        assertFalse(tool("x", "read_image", command = result.copy(visibility = "future").encode()).isResultImageCard())
    }

    @Test
    fun legacyPayloadWithoutVisibilityCountsAsResultCard() {
        val legacy = """{"version":1,"source":"read_image",""" +
            """"images":[{"id":"i.jpg","filePath":"/tmp/i.jpg","mimeType":"image/jpeg","width":64,"height":48}]}"""
        // 5.12.x 的历史记录没有该字段：必须仍按结果图外露，否则旧会话的图片卡片会全部消失。
        assertTrue(tool("legacy", "read_image", command = legacy).isResultImageCard())
    }

    @Test
    fun payloadWithoutImagesIsNotACard() {
        val empty = ImageDisplayPayload(
            images = emptyList(),
            visibility = ImageDisplayPayload.VISIBILITY_RESULT,
        ).encode()
        val message = tool("e", "read_image", command = empty)
        assertFalse(message.hasImageDisplayPayload())
        assertFalse(message.isResultImageCard())
    }

    @Test
    fun imagePayloadCommandStaysIndividualEvenForUnknownTool() {
        val payload = ImageDisplayPayload(
            images = listOf(
                ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg"),
            ),
        )
        val message = tool("x1", "some_tool", command = payload.encode())
        val steps = listOf(message, tool("x2", "some_tool")).toWorkSteps()

        // 带图片 payload 的调用单独成条；后续同名工具不受影响。
        assertEquals(2, steps.size)
        assertTrue(steps[0] is AgentWorkStep.Single)
    }

    @Test
    fun groupKeyStaysStableWhileCallsAppend() {
        val first = listOf(tool("t1", "read_file"), tool("t2", "read_file")).toWorkSteps()
        val next = listOf(tool("t1", "read_file"), tool("t2", "read_file"), tool("t3", "read_file")).toWorkSteps()

        assertEquals(first.single().key, next.single().key)
    }

    @Test
    fun terminalOutcomeUsesLastOutputLine() {
        val message = tool("t1", "run_command", resultSummary = "执行完成\nline 1\nline 2\n…")

        assertEquals("line 2", message.outcomeLine())
    }

    @Test
    fun trivialSuccessHasNoOutcome() {
        assertNull(tool("t1", "observe_screen", resultSummary = "完成").outcomeLine())
        assertEquals("2 张图片", tool("t2", "observe_screen", resultSummary = "完成 · 2 张图片").outcomeLine())
    }

    @Test
    fun failureOutcomeStripsPrefixAndCode() {
        val message = tool(
            "t1",
            "tap",
            status = ToolActivityStatusUi.Failed,
            resultSummary = "失败 · 找不到元素 · code=E_NOT_FOUND",
        )

        assertEquals("找不到元素", message.outcomeLine())
    }

    @Test
    fun failedTerminalFallsBackToOutput() {
        val message = tool(
            "t1",
            "run_command",
            status = ToolActivityStatusUi.Failed,
            resultSummary = "失败 · 退出码 1\nno such file",
        )

        assertEquals("退出码 1", message.outcomeLine())
    }

    @Test
    fun runningToolHasNoOutcome() {
        assertNull(tool("t1", "read_file", status = ToolActivityStatusUi.Running, resultSummary = "x").outcomeLine())
    }

    private fun item(): ImageDisplayPayload.Item = ImageDisplayPayload.Item(
        id = "a.jpg",
        filePath = "/tmp/a.jpg",
        mimeType = "image/jpeg",
    )

    private fun tool(
        id: String,
        name: String,
        status: ToolActivityStatusUi = ToolActivityStatusUi.Success,
        resultSummary: String? = null,
        command: String? = null,
    ) = ToolActivityMessageUi(
        id = id,
        toolName = name,
        status = status,
        argumentsSummary = name,
        command = command,
        resultSummary = resultSummary,
    )
}
