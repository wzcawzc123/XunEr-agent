package io.github.mangi.eta.ui.components.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ChatDeckMotionStateTest {

    private fun state(initial: Int, last: Int, loop: Boolean = false) =
        ChatDeckMotionState(initial, last, loop)

    @Test
    fun slowDragTicksOncePerBoundaryCrossing() {
        val s = state(0, 5)
        val ticks = mutableListOf<Int>()
        s.tickHaptic = { ticks.add(s.dragTick) }
        s.startDrag()
        // 慢滑 0 → 1：越过 0.5 边界一次。
        repeat(10) { s.dragBy(0.1f) }
        assertEquals(1, ticks.size)
    }

    @Test
    fun fastFlingDragTicksForEveryPageCrossed() {
        val s = state(0, 5)
        val ticks = mutableListOf<Int>()
        s.tickHaptic = { ticks.add(s.dragTick) }
        s.startDrag()
        // fling 单次增量跨 3 页——必须补发 3 下，不能只振 1 下或漏振。
        s.dragBy(2.6f)
        assertEquals(3, ticks.size)
    }

    @Test
    fun backwardDragTicksPerBoundary() {
        val s = state(3, 5)
        val ticks = mutableListOf<Int>()
        s.tickHaptic = { ticks.add(s.dragTick) }
        s.startDrag()
        s.dragBy(-2.6f)
        assertEquals(3, ticks.size)
    }

    @Test
    fun settlePhaseTicksForPagesCrossed() {
        // settle 动画的逐帧值走 trackPositionTicks（与 dragBy 同一核心），
        // 这里直测核心：动画从 0.3 走到 3.0 应补发 3 下。
        val s = state(0, 5)
        s.startDrag()
        s.dragBy(0.3f)   // 拖到 0.3，未过边界
        assertEquals(0, s.dragTick)
        val ticks = mutableListOf<Int>()
        s.tickHaptic = { ticks.add(s.dragTick) }
        s.trackPositionTicks(1.0f)
        s.trackPositionTicks(2.0f)
        s.trackPositionTicks(3.0f)
        assertEquals(3, ticks.size)
    }

    @Test
    fun noTickWithinSamePage() {
        val s = state(2, 5)
        s.startDrag()
        s.trackPositionTicks(2.3f)
        s.trackPositionTicks(2.49f)
        assertEquals(0, s.dragTick)
    }

    @Test
    fun dragThenSettleContinuationDoesNotRetickCrossedBoundary() {
        val s = state(0, 5)
        s.startDrag()
        s.dragBy(0.7f)         // 拖过 1 下（0.5 边界），停在 0.7
        assertEquals(1, s.dragTick)
        // 模拟 settle：动画起点先同步 dragTickPage=0.7 的最近页 1... 这里直接续走 0.7→1.2，
        // 0.5 边界已数过，不能再数 → 只有 1.2 之前无新边界，总数保持 1。
        s.trackPositionTicks(1.2f)
        assertEquals(1, s.dragTick)
    }

    @Test
    fun loopDeckTicksAcrossWrap() {
        val s = state(0, 4, loop = true)
        val ticks = mutableListOf<Int>()
        s.tickHaptic = { ticks.add(s.dragTick) }
        s.startDrag()
        s.dragBy(-1.6f)   // 从 0 倒退越过 -1（循环语义下是第 4 页方向）
        assertEquals(2, ticks.size)   // -0.5 与 -1.5 两个边界
    }

    @Test
    fun emptyDeckDoesNotCrash() {
        // pageCount=0 → lastPage=-1：归一化前 coerceIn(0, -1) 会因 min>max 直接抛异常。
        val s = state(0, -1)
        assertEquals(0, s.pageAt(0))
        assertEquals(0, s.pageAt(5))
        assertEquals(0, s.settledPage)
        assertFalse(s.looping)
    }

    @Test
    fun emptyDeckIgnoresLoopRequest() {
        val s = state(0, -1, loop = true)
        assertFalse(s.looping)
    }

    @Test
    fun outOfRangeInitialPageIsNormalized() {
        val s = state(9, 2)
        assertEquals(2, s.settledPage)
        val negative = state(-3, 2)
        assertEquals(0, negative.settledPage)
    }
}
