package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖方案 A（用量元信息）与方案 C（收尾拦截）的纯函数判据。
 * 这些判据直接对抗两类真机问题：模型编造上下文用量、承诺「要继续」却收工。
 */
class AgentCompletionGaugeTest {

    // ---- 方案 A：用量元信息 ----

    @Test
    fun gaugeReportsExactPercentAndBand() {
        val text = AgentCompletionGauge.gaugeText(used = 450_751, window = 1_000_000)
        assertNotNull(text)
        assertTrue(text!!.contains("45%"))
        assertTrue(text.contains("充裕"))
        assertTrue(text.contains("这是精确值"))
        // 明确否决臆测余量——这是要修的缺口
        assertTrue(text.contains("不要因推测的余量不足"))
    }

    @Test
    fun gaugeBandsAtBoundaries() {
        val ample = AgentCompletionGauge.gaugeText(used = 599_999, window = 1_000_000)
        assertTrue(ample!!.contains("充裕"))
        val moderate = AgentCompletionGauge.gaugeText(used = 600_000, window = 1_000_000)
        assertTrue(moderate!!.contains("偏多"))
        val tight = AgentCompletionGauge.gaugeText(used = 800_000, window = 1_000_000)
        assertTrue(tight!!.contains("紧张"))
    }

    @Test
    fun gaugeClampsPercentIntoRange() {
        // 异常输入不应产生 >100% 或负百分比
        val over = AgentCompletionGauge.gaugeText(used = 2_000_000, window = 1_000_000)
        assertTrue(over!!.contains("100%"))
        val zero = AgentCompletionGauge.gaugeText(used = 0, window = 1_000_000)
        assertTrue(zero!!.contains("0%"))
    }

    @Test
    fun gaugeReturnsNullWhenDataUnknown() {
        // 未知用量/窗口时必须返回 null，宁可不注入也不编造——这正是要修的核心
        assertNull(AgentCompletionGauge.gaugeText(used = null, window = 1_000_000))
        assertNull(AgentCompletionGauge.gaugeText(used = 100, window = null))
        assertNull(AgentCompletionGauge.gaugeText(used = 100, window = 0))
        assertNull(AgentCompletionGauge.gaugeText(used = -1, window = 1_000_000))
    }

    // ---- 方案 C：收尾拦截判据 ----

    @Test
    fun detectsClosingLanguageWithoutAction() {
        assertTrue(AgentCompletionGauge.isClosingWithoutAction("我继续做第 1 项，这是最后一块结构性工作。"))
        assertTrue(AgentCompletionGauge.isClosingWithoutAction("下一步是改输入区。"))
        assertTrue(AgentCompletionGauge.isClosingWithoutAction("累计 23 个提交，剩余两项。"))
    }

    @Test
    fun normalCompletionIsNotTreatedAsClosing() {
        // 真正完成的汇报（无「要继续/下一步」）不应触发续跑，避免空转
        assertFalse(AgentCompletionGauge.isClosingWithoutAction("全部做完了，这是最终结果。"))
        assertFalse(AgentCompletionGauge.isClosingWithoutAction("任务已完成并验证通过。"))
        assertFalse(AgentCompletionGauge.isClosingWithoutAction("   "))
    }

    @Test
    fun detectsUserCompletionDirective() {
        assertTrue(AgentCompletionGauge.isCompletionDirective("继续执行 直到这次计划全部完成才能停下来"))
        assertTrue(AgentCompletionGauge.isCompletionDirective("一直执行，做完为止"))
        assertTrue(AgentCompletionGauge.isCompletionDirective("全部做完再汇报"))
    }

    @Test
    fun casualContinueIsNotCompletionDirective() {
        // 普通的「继续」不应被当作「跑到底」，否则收尾拦截会误触发
        assertFalse(AgentCompletionGauge.isCompletionDirective("继续"))
        assertFalse(AgentCompletionGauge.isCompletionDirective("好的"))
        assertFalse(AgentCompletionGauge.isCompletionDirective(""))
    }

    // ---- 方案 B：摘要进度结构（防回归）----

    @Test
    fun summaryProgressDirectiveIsPresent() {
        val instructions = AgentContextSummarizer.buildSummaryInstructions(roleplay = false)
        assertTrue(instructions.contains("进度与剩余"))
        assertTrue(instructions.contains("未完成"))
        assertTrue(instructions.contains("当前是否可继续"))
    }

    @Test
    fun summaryInstructionsKeepSensitiveRules() {
        val instructions = AgentContextSummarizer.buildSummaryInstructions(roleplay = false)
        assertTrue(instructions.contains("不得抄录进摘要"))
        assertEquals(true, instructions.contains("关键实体与线索"))
    }
}
