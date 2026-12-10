/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Distances are in pages, and velocities are in pages per second. */
internal class ChatDeckMotionState(initialPage: Int, lastPageIndex: Int, loop: Boolean = false) {
    /**
     * 末页下标与起始页在构造时就归一化。
     *
     * 调用方传 pageCount=0（lastPage=-1）时，原来的 `coerceIn(0, lastPage)` 会因 min>max
     * 直接抛 IllegalArgumentException；起始页越界同理。归一化后任何路径都不会崩，
     * Compose 侧仍在入口挡掉空列表（见 ChatLocalImageDeck）。
     */
    private val lastPage = lastPageIndex.coerceAtLeast(0)
    private val startPage = initialPage.coerceIn(0, lastPage)
    val looping = loop && lastPage > 0

    /**
     * 拖动过程刻度振动回调，由宿主 Composable 挂在本实例上（每 deck 独立，
     * 不用全局变量——列表回收旧 deck 时不能误清新 deck 的回调）。
     */
    var tickHaptic: (() -> Unit)? = null
    var position by mutableFloatStateOf(startPage.toFloat())
        private set
    var settledPage by mutableIntStateOf(startPage)
        private set
    var isSettling by mutableStateOf(false)
        private set

    private var targetPage = startPage
    private var dragStartPage = startPage
    private var settlement: Job? = null
    private var settleFrom = startPage.toFloat()

    /** 拖动过程中每次越过「过半」页边界就 +1，供 UI 触发过程刻度振动。 */
    var dragTick by mutableIntStateOf(0)
        private set
    private var dragTickPage = startPage

    fun pageAt(slot: Int): Int = if (looping) slot.mod(lastPage + 1) else slot.coerceIn(0, lastPage)

    val sizingPosition: Float
        get() {
            val current = position
            if (!isSettling) return current
            val target = targetPage.toFloat()
            return current.coerceIn(minOf(settleFrom, target), maxOf(settleFrom, target))
        }

    fun startDrag() {
        stopSettlement()
        dragStartPage = position.roundToInt().let { if (looping) it else it.coerceIn(0, lastPage) }
        dragTickPage = position.roundToInt()
    }

    fun dragBy(delta: Float) {
        position = if (looping) position + delta else chatDeckDragPosition(position, delta, lastPage)
        trackPositionTicks(position)
    }

    /**
     * 过程刻度核心：以 [value] 为当前进度，每越过一个整页边界补发一次 tick。
     * 快速 fling 单次增量可跨多页、settle 动画也会翻页，都走这里补发，不让任何
     * 一次翻页漏振。拖动与动画衔接处先同步 [dragTickPage] 免重复触发。
     */
    internal fun trackPositionTicks(value: Float) {
        val nearest = value.roundToInt()
        while (nearest != dragTickPage) {
            dragTickPage += if (nearest > dragTickPage) 1 else -1
            dragTick++
            tickHaptic?.invoke()
        }
    }

    fun release(velocity: Float, scope: CoroutineScope) {
        val speed = velocity.coerceIn(-5f, 5f)
        val next = chatDeckReleasePage(position, speed, dragStartPage, lastPage, looping)
        settle(next, speed, scope)
    }

    fun step(direction: Int, scope: CoroutineScope) {
        val requested = targetPage + direction
        val next = if (looping) requested else requested.coerceIn(0, lastPage)
        settle(next, direction * 0.8f, scope)
    }

    fun jumpTo(page: Int) {
        targetPage = pageAt(page)
        finish()
    }

    fun finish() {
        stopSettlement()
        position = targetPage.toFloat()
        settledPage = pageAt(targetPage)
    }

    private fun stopSettlement() {
        settlement?.cancel()
        settlement = null
        isSettling = false
    }

    private fun settle(next: Int, velocity: Float, scope: CoroutineScope) {
        stopSettlement()
        targetPage = next
        settleFrom = position
        if (abs(position - next) < 0.002f && abs(velocity) < 0.01f) {
            finish()
            return
        }
        isSettling = true
        settlement = scope.launch {
            try {
                // Draw the spring itself so its overshoot remains visible at the first and last page.
                val springVelocity = if (looping) velocity * 0.6f else velocity
                // fling 松手后的翻页过程发生在本动画里——同样按越界补刻度振动，
                // 与拖动中的手感无缝衔接；先同步 dragTickPage 免误触发。
                dragTickPage = position.roundToInt()
                animate(position, next.toFloat(), springVelocity, chatDeckSpring(springVelocity, gentle = looping)) { value, _ ->
                    position = value
                    trackPositionTicks(value)
                }
                position = next.toFloat()
                settledPage = pageAt(next)
            } finally {
                if (settlement === coroutineContext.job) {
                    isSettling = false
                    settlement = null
                }
            }
        }
    }
}

internal fun chatDeckDragPosition(position: Float, delta: Float, lastPage: Int): Float {
    val next = position + delta
    val edge = when {
        delta < 0f && next < 0f -> minOf(position, 0f)
        delta > 0f && next > lastPage -> maxOf(position, lastPage.toFloat())
        else -> return next
    }
    return (edge + (next - edge) * 0.32f).coerceIn(-0.22f, lastPage + 0.22f)
}

internal fun chatDeckReleasePage(
    position: Float,
    velocity: Float,
    origin: Int,
    lastPage: Int,
    looping: Boolean = false,
): Int {
    val projected = position + (velocity * 0.15f).coerceIn(-0.44f, 0.44f)
    val adjusted = when {
        projected > origin -> projected + 0.20f
        projected < origin -> projected - 0.20f
        else -> projected
    }
    val slot = adjusted.roundToInt()
    return if (looping) slot else slot.coerceIn(0, lastPage)
}

internal fun chatDeckSpring(velocity: Float, gentle: Boolean = false): SpringSpec<Float> = spring(
    dampingRatio = if (gentle) 0.81f else 0.48f,
    stiffness = if (gentle) 225f + 65f * (abs(velocity) / 3f).coerceAtMost(1f)
        else 165f + 165f * (abs(velocity) / 4f).coerceAtMost(1f),
    visibilityThreshold = 0.002f,
)
