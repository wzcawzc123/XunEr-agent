package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.media.ImageDisplayPayload
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import io.github.mangi.eta.ui.model.UserMessageUi
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatTimelineEntriesTest {

    @Test
    fun unchangedWorkProcessReusesPreviousEntry() {
        val thinking = ThinkingMessageUi(id = "think-1", content = "分析", isStreaming = false)
        val first = listOf(
            UserMessageUi(id = "user-1", content = "问题"),
            thinking,
            AgentMessageUi(id = "agent-1", content = "答", isStreaming = true),
        )
        val previous = first.toTimelineEntries()
        val next = listOf(
            first[0],
            thinking,
            AgentMessageUi(id = "agent-1", content = "答案", isStreaming = true),
        ).toTimelineEntries(previous)

        assertSame(previous[1], next[1])
    }

    @Test
    fun changedWorkProcessMemberCreatesNewEntry() {
        val first = listOf(ThinkingMessageUi(id = "think-1", content = "分析", isStreaming = true))
        val previous = first.toTimelineEntries()
        val next = listOf(
            ThinkingMessageUi(id = "think-1", content = "分析中", isStreaming = true),
        ).toTimelineEntries(previous)

        assertNotSame(previous[0], next[0])
    }

    @Test
    fun prependingTheStartOfAWorkProcessPreservesItsVisibleKey() {
        val partialThinking = ThinkingMessageUi("think-tail", "后续思考", isStreaming = false)
        val answer = AgentMessageUi("answer", "结果")
        val previous = listOf(partialThinking, answer).toTimelineEntries()
        val next = listOf(
            UserMessageUi("user", "问题"),
            ThinkingMessageUi("think-start", "起始思考", isStreaming = false),
            partialThinking,
            answer,
        ).toTimelineEntries(previous)

        assertEquals(previous[0].key, next[1].key)
        assertEquals(previous[1].key, next[2].key)
        assertEquals(2, (next[1] as AgentTimelineEntry.WorkProcess).messages.size)
    }

    @Test
    fun splittingAPreviouslyPrependedGroupDoesNotReuseItsKeyTwice() {
        val first = ThinkingMessageUi("think-first", "起始思考", isStreaming = false)
        val last = ThinkingMessageUi("think-last", "后续思考", isStreaming = false)
        val previous = listOf(first, last).toTimelineEntries(listOf(last).toTimelineEntries())

        val next = listOf(first, AgentMessageUi("answer", "中间结果"), last).toTimelineEntries(previous)

        assertEquals(next.size, next.map { it.key }.distinct().size)
    }

    // ── 5.13.0 图片分流：result 外露成卡片，debug 折叠进工作过程（展开即可见真图） ──
    //
    // 注意：用户消息本身也是 AgentTimelineEntry.Message 条目，断言一律只看
    // 工具条目（[visibleCardIds] → [foldedToolMessages]），否则会把 user-1 算进图片。

    @Test
    fun resultImageCardIsVisibleWhileItsToolRowStaysFolded() {
        val card = imageTool("img-1", ImageDisplayPayload.VISIBILITY_RESULT)
        val entries = listOf(UserMessageUi("user-1", "看图"), card).toTimelineEntries()

        val work = entries.filterIsInstance<AgentTimelineEntry.WorkProcess>().single()
        // 卡片外露（挂在折叠条上方），工具行仍在工作过程里。
        assertEquals(listOf("img-1"), work.leadingCards.map { it.id })
        assertEquals(listOf("img-1"), entries.visibleCardIds())
        // 折叠副本剥掉 payload：展开工作块时不该再渲染一遍卡片。
        assertEquals(listOf("img-1#tool"), work.messages.map { it.id })
        assertNull((work.messages.single() as ToolActivityMessageUi).command)
    }

    @Test
    fun debugImageStaysInsideWorkProcessWithPayloadIntact() {
        val debug = imageTool("img-1", ImageDisplayPayload.VISIBILITY_DEBUG)
        val entries = listOf(UserMessageUi("user-1", "看图"), debug).toTimelineEntries()

        // 调试图不进消息流，但 payload 必须保留——工作过程展开时靠它渲染缩略图。
        assertEquals(emptyList<String>(), entries.visibleCardIds())
        val folded = entries.foldedToolMessages().single()
        assertEquals("img-1", folded.id)
        assertEquals(debug.command, folded.command)
    }

    @Test
    fun thirdResultCardInSameTurnFoldsIntoWorkProcess() {
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("b", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("c", ImageDisplayPayload.VISIBILITY_RESULT),
        ).toTimelineEntries()

        // 上限是「每轮 2 张卡片」：第三张不丢，折进工作块（展开仍可见真图）。
        assertEquals(listOf("a", "b"), entries.visibleCardIds())
        assertEquals(listOf("c"), entries.foldedToolMessages().map { it.id })
    }

    @Test
    fun resultCardsHangOnTheFollowingWorkProcessInsteadOfSplittingIt() {
        // 真实形态：思考 → 读图(结果) → 再思考。卡片不能把工作过程劈成两段碎条。
        val entries = listOf(
            UserMessageUi("user-1", "做个图"),
            ThinkingMessageUi("think-1", "先想想", isStreaming = false),
            imageTool("img-1", ImageDisplayPayload.VISIBILITY_RESULT),
            ThinkingMessageUi("think-2", "再看看", isStreaming = false),
            AgentMessageUi("answer", "好了"),
        ).toTimelineEntries()

        // 整段只有一条工作过程：卡片挂在它前面，而不是把这一段劈成两块。
        val work = entries.filterIsInstance<AgentTimelineEntry.WorkProcess>().single()
        assertEquals(listOf("img-1"), work.leadingCards.map { it.id })
        assertEquals(listOf("img-1"), entries.visibleCardIds())
        // 卡片不单独占一个消息流条目，工具行仍在工作过程内部。
        assertEquals(emptyList<String>(), entries.standaloneToolIds())
        assertEquals(listOf("think-1", "img-1#tool", "think-2"), work.messages.map { it.id })
    }

    @Test
    fun resultCardsDoNotLeakAcrossTurnBoundary() {
        // 上一轮末尾没被工作过程接走的卡片，不能挂到下一轮的工作过程上。
        val entries = listOf(
            UserMessageUi("user-1", "第一轮"),
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
            UserMessageUi("user-2", "第二轮"),
            ThinkingMessageUi("think-1", "第二轮思考", isStreaming = false),
        ).toTimelineEntries()

        // 上一轮的卡片只会挂在上一轮末尾的工作过程上；第二轮的工作过程必须干净。
        val works = entries.filterIsInstance<AgentTimelineEntry.WorkProcess>()
        assertEquals(listOf("a"), works.first().leadingCards.filterIsInstance<ToolActivityMessageUi>().map { it.id })
        assertEquals(emptyList<String>(), works.last().leadingCards.map { it.id })
        assertEquals(listOf("a"), entries.visibleCardIds())
    }

    @Test
    fun multipleCardsInSameSegmentKeepTheirOrder() {
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("b", ImageDisplayPayload.VISIBILITY_RESULT),
            ThinkingMessageUi("think-1", "看完继续", isStreaming = false),
        ).toTimelineEntries()

        val work = entries.filterIsInstance<AgentTimelineEntry.WorkProcess>().single()
        assertEquals(listOf("a", "b"), work.leadingCards.map { it.id })
    }

    @Test
    fun cardLimitResetsAtEachUserMessage() {
        val entries = listOf(
            UserMessageUi("user-1", "第一轮"),
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("b", ImageDisplayPayload.VISIBILITY_RESULT),
            UserMessageUi("user-2", "第二轮"),
            imageTool("c", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("d", ImageDisplayPayload.VISIBILITY_RESULT),
        ).toTimelineEntries()

        assertEquals(listOf("a", "b", "c", "d"), entries.visibleCardIds())
    }

    @Test
    fun customCardLimitIsHonoured() {
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
            imageTool("b", ImageDisplayPayload.VISIBILITY_RESULT),
        ).toTimelineEntries(maxResultImageCardsPerTurn = 1)

        assertEquals(listOf("a"), entries.visibleCardIds())
    }

    @Test
    fun multiImageDeckCountsAsOneCardNotOnePerImage() {
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            imageTool("deck-1", ImageDisplayPayload.VISIBILITY_RESULT, imageCount = 6),
            imageTool("deck-2", ImageDisplayPayload.VISIBILITY_RESULT, imageCount = 6),
            imageTool("deck-3", ImageDisplayPayload.VISIBILITY_RESULT, imageCount = 6),
        ).toTimelineEntries()

        // 一次 read_images 的 6 张仍是一个可翻页牌堆、视觉只占一格，按卡片计而不是按张数计；
        // 否则正常的多图查看会立刻触发折叠。
        assertEquals(listOf("deck-1", "deck-2"), entries.visibleCardIds())
    }

    @Test
    fun legacyPayloadWithoutVisibilityBehavesAsResultCard() {
        // 5.12.x 的历史记录没有 visibility 字段：必须仍外露成卡片，否则旧会话里的图全部消失。
        val legacy = """{"version":1,"source":"read_image",""" +
            """"images":[{"id":"i.jpg","filePath":"/tmp/i.jpg","mimeType":"image/jpeg","width":64,"height":48}]}"""
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            rawImageTool("legacy", legacy),
        ).toTimelineEntries()

        assertEquals(listOf("legacy"), entries.visibleCardIds())
    }

    @Test
    fun unknownVisibilityValueIsFoldedRatherThanExposed() {
        val entries = listOf(
            UserMessageUi("user-1", "看图"),
            imageTool("weird", "screenshot_mode"),
        ).toTimelineEntries()

        // 未知新值保守折叠：宁可少露一张，也不要凭空多出一张卡片。
        assertEquals(emptyList<String>(), entries.visibleCardIds())
        assertEquals(listOf("weird"), entries.foldedToolMessages().map { it.id })
    }

    @Test
    fun imageSearchCardStillExposesItself() {
        // 搜图走独立 payload，但同为「用户要看的结果」，不能被每轮卡片上限或工作块吞掉。
        val search = ToolActivityMessageUi(
            id = "search-1",
            toolName = "image_search",
            status = ToolActivityStatusUi.Success,
            argumentsSummary = "image_search",
            command = null,
            resultSummary = null,
        )
        val entries = listOf(
            UserMessageUi("user-1", "搜图"),
            search,
            imageTool("a", ImageDisplayPayload.VISIBILITY_RESULT),
        ).toTimelineEntries()

        assertEquals("搜图卡片不能被工作过程吞掉", listOf("search-1"), entries.standaloneToolIds())
        assertEquals(listOf("a"), entries.visibleCardIds())
    }

    @Test
    fun plainToolCallsStillJoinOneWorkProcess() {
        // 回归：图片分流不能把普通工具调用从工作过程里挤出去。
        val entries = listOf(
            UserMessageUi("user-1", "跑一下"),
            ToolActivityMessageUi(
                id = "t1",
                toolName = "read_file",
                status = ToolActivityStatusUi.Success,
                argumentsSummary = "read_file",
            ),
            ToolActivityMessageUi(
                id = "t2",
                toolName = "read_file",
                status = ToolActivityStatusUi.Success,
                argumentsSummary = "read_file",
            ),
        ).toTimelineEntries()

        assertEquals(1, entries.filterIsInstance<AgentTimelineEntry.WorkProcess>().size)
        assertEquals(emptyList<String>(), entries.visibleCardIds())
        assertEquals(emptyList<String>(), entries.foldedToolMessages().map { it.id })
        assertEquals(
            listOf("t1", "t2"),
            entries.filterIsInstance<AgentTimelineEntry.WorkProcess>().single().messages.map { it.id },
        )
    }

    /** 独立占消息流条目的工具 id（排除用户消息、也排除挂在工作过程上的卡片）。 */
    private fun List<AgentTimelineEntry>.standaloneToolIds(): List<String> =
        filterIsInstance<AgentTimelineEntry.Message>()
            .map { it.message }
            .filterIsInstance<ToolActivityMessageUi>()
            .map { it.id }

    /** 用户实际能看到的图片卡片 id：独立条目 + 挂在工作过程上的 leadingCards，按流内顺序。 */
    private fun List<AgentTimelineEntry>.visibleCardIds(): List<String> =
        flatMap { entry ->
            when (entry) {
                is AgentTimelineEntry.Message ->
                    (entry.message as? ToolActivityMessageUi)
                        ?.takeIf { it.hasImageDisplayPayload() }
                        ?.let { listOf(it.id) }
                        .orEmpty()
                is AgentTimelineEntry.WorkProcess ->
                    entry.leadingCards
                        .filterIsInstance<ToolActivityMessageUi>()
                        .map { it.id }
            }
        }

    /** 折叠进工作过程的图片消息（保留 payload 的那些；外露卡片的 #tool 副本无 payload）。 */
    private fun List<AgentTimelineEntry>.foldedToolMessages(): List<ToolActivityMessageUi> =
        filterIsInstance<AgentTimelineEntry.WorkProcess>()
            .flatMap { it.messages }
            .filterIsInstance<ToolActivityMessageUi>()
            .filter { it.hasImageDisplayPayload() }

    private fun imageTool(
        id: String,
        visibility: String,
        imageCount: Int = 1,
    ): ToolActivityMessageUi = rawImageTool(
        id = id,
        command = ImageDisplayPayload(
            source = "read_image",
            images = (1..imageCount).map { index ->
                ImageDisplayPayload.Item(
                    id = "$id-$index.jpg",
                    filePath = "/tmp/$id-$index.jpg",
                    mimeType = "image/jpeg",
                    width = 64,
                    height = 48,
                )
            },
            visibility = visibility,
        ).encode(),
    )

    private fun rawImageTool(id: String, command: String): ToolActivityMessageUi =
        ToolActivityMessageUi(
            id = id,
            toolName = "read_image",
            status = ToolActivityStatusUi.Success,
            argumentsSummary = "read_image",
            command = command,
            resultSummary = null,
        )
}
