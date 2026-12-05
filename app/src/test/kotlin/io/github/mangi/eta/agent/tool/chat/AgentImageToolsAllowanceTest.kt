package io.github.mangi.eta.agent.tool.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 暂存额度钳位：`/system/bin/sh`（mksh）内建 `[` 的整数比较按 32 位截断，
 * 额度超过 2^31-1 时会被算成负数、使 `[ sz -le allowance ]` 恒假并触发 exit 22。
 * 真机实证：空闲 84 GB 时读 /sdcard 图必失败（5.11.0）。
 */
class AgentImageToolsAllowanceTest {

    @Test
    fun `huge allowance is clamped to int32 max`() {
        // 真机日志里的实际数值：allowance=84862992384 → mksh 算成 -1036353536
        assertEquals(Int.MAX_VALUE.toLong(), shellComparableAllowance(84_862_992_384L))
        assertEquals(Int.MAX_VALUE.toLong(), shellComparableAllowance(2_147_483_648L))
        assertEquals(Int.MAX_VALUE.toLong(), shellComparableAllowance(Long.MAX_VALUE))
    }

    @Test
    fun `allowance within int32 range is untouched`() {
        assertEquals(2_147_483_647L, shellComparableAllowance(2_147_483_647L))
        assertEquals(1_002_816L, shellComparableAllowance(1_002_816L))
        assertEquals(0L, shellComparableAllowance(0L))
        assertEquals(1L, shellComparableAllowance(1L))
    }

    @Test
    fun `null allowance stays null so pre-check block is skipped`() {
        assertNull(shellComparableAllowance(null))
    }

    @Test
    fun `clamped value still admits any realistic image`() {
        // 钳位后的上限必须仍远大于图片预算（单图 2 MB / 渠道 3.67 MB）
        val clamped = shellComparableAllowance(84_862_992_384L)!!
        assertEquals(true, clamped >= 2L * 1024 * 1024)
        assertEquals(true, clamped >= 3_670_016L)
    }
}
