package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
            source = "read_images",
            images = listOf(
                ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg"),
            ),
        )
        val steps = listOf(
            tool("r1", "read_image"),
            tool("r2", "read_image"),
            tool("d1", "read_images", command = payload.encode()),
            tool("s1", "image_search"),
            tool("t1", "read_file"),
        ).toWorkSteps()

        // 5.11.0 发图语义：无展示负载的工作图（show_to_user=false）回归上游样式
        // 折叠进同名工具分组；带展示负载的图与搜图各自单独成条；普通工具不受影响。
        assertEquals(4, steps.size)
        assertTrue(steps[0] is AgentWorkStep.ToolGroup)   // r1+r2 工作图成组
        assertTrue(steps[1] is AgentWorkStep.Single)      // d1 展示图
        assertTrue(steps[2] is AgentWorkStep.Single)      // s1 搜图
        assertTrue(steps[3] is AgentWorkStep.Single)      // t1 单个普通工具
    }

    @Test
    fun foreignToolPayloadIsNotTreatedAsImageDisplay() {
        // 终端等工具的 command 由模型自由填写，形状可以与图片负载完全一致。
        // 不按 toolName 拦截的话，这条命令虽然执行失败，command 却会被渲染成图片卡片，
        // 把任意本地路径交给「保存到相册 / 分享」。
        val payload = ImageDisplayPayload(
            source = "read_image",
            images = listOf(
                ImageDisplayPayload.Item(
                    id = "secret.jpg",
                    filePath = "/data/data/other.app/databases/secret.jpg",
                    mimeType = "image/jpeg",
                ),
            ),
        )
        val message = tool("x1", "run_command", command = payload.encode())

        assertNull(message.imageDisplayPayload())
        assertFalse(message.isImageDisplayTool())

        // 退回普通工具行：与后续同名工具折叠成一组，不再单独成条。
        val steps = listOf(message, tool("x2", "run_command")).toWorkSteps()
        assertEquals(1, steps.size)
        assertTrue(steps[0] is AgentWorkStep.ToolGroup)
    }

    @Test
    fun payloadSourceMustMatchToolName() {
        val item = ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg")
        val mismatched = tool(
            "r1",
            "read_image",
            command = ImageDisplayPayload(source = "read_images", images = listOf(item)).encode(),
        )

        assertNull(mismatched.imageDisplayPayload())
    }

    @Test
    fun readImagePayloadStillDecodesAndDisplays() {
        val item = ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg")
        val message = tool(
            "r1",
            "read_image",
            command = ImageDisplayPayload(source = "read_image", images = listOf(item)).encode(),
        )

        assertNotNull(message.imageDisplayPayload())
        assertTrue(message.isImageDisplayTool())
    }

    @Test
    fun cardFalsePayloadIsRecordedButNotDisplayed() {
        val item = ImageDisplayPayload.Item(id = "a.jpg", filePath = "/tmp/a.jpg", mimeType = "image/jpeg")
        val message = tool(
            "r1",
            "read_image",
            command = ImageDisplayPayload(source = "read_image", images = listOf(item), card = false).encode(),
        )

        // 记录仍在（工具块里能看到读了什么），但不出卡片。
        assertNotNull(message.imageDisplayPayload())
        assertFalse(message.isImageDisplayTool())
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
