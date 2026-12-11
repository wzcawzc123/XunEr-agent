/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.mangi.eta.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val ChatDeckArtworkRatio = 0.742f

/** Front card width as a fraction of the deck's available width. */
/**
 * 卡片占可用宽度的比例。
 *
 * 与搜图卡（`PixivDeckTileFraction = 0.86f`）取同一值：两类牌堆共用 [ChatImageDeck]，
 * 比例不一致会让「查看图片」明显比搜图卡窄一截、缩在中间（真机对比发现）。
 * 剩 14% 留给后方卡片的露边。
 */
internal const val ChatDeckTileFraction = 0.86f

/** 图片高度上限，与搜图卡共用，避免同一组件出现两套尺寸语言。 */
internal val ChatDeckArtworkMaxHeight = 294.dp

/**
 * 图片卡片容器的最大宽度。看图卡与搜图卡共用同一个值——
 * 两张卡片会在同一条消息流里上下相邻排列，宽度哪怕差 20dp 也能一眼看出来是两套语言。
 */
internal val ChatCardMaxWidth = 300.dp

/**
 * 参与卡片尺寸计算的宽高比范围。
 *
 * 超宽全景（Commons 常见 6:1～19:1）若按真实比例算高度，卡片会被压成几十 dp 的薄片，
 * 比后方卡片的露边偏移还矮，于是被相邻卡片压住、内容完全看不清（真机实证：Kazbeg 11.8:1、
 * Edo 6.6:1 均复现）。这里把比例钳到合理区间，超出部分由内容按 Fit 留白呈现，
 * 保证任何比例都能看清整幅画面。
 */
internal const val ChatDeckArtworkRatioMin = 0.5f
internal const val ChatDeckArtworkRatioMax = 3.5f

/** Extra room under the front card for the peeking rear cards. */
private val ChatDeckRearCardSlack = 12.dp

/** Inset of the page indicator from the artwork's bottom-right corner. */
private val ChatDeckPagerInset = 6.dp

/** Height reserved for the page indicator when it sits under the artwork instead of on it. */
private val ChatDeckPagerRowHeight = 24.dp

/** Side room a rear card needs so it can peek past an edge-aligned front card without clipping. */
internal val ChatDeckRearCardRoom = 10.dp

/** Where a deck puts its page indicator. */
internal enum class ChatDeckPagerPlacement {
    /** Rides on the artwork's bottom-right corner. */
    Overlay,

    /** Centered in its own row directly under the artwork. */
    Below,
}

@Composable
internal fun ChatLocalImageDeck(
    groupId: String,
    pageCount: Int,
    modifier: Modifier = Modifier,
    tileFraction: Float = ChatDeckTileFraction,
    tileAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    showPager: Boolean = true,
    pagerPlacement: ChatDeckPagerPlacement = ChatDeckPagerPlacement.Overlay,
    artworkRatios: List<Float>? = null,
    maxArtworkHeight: Dp = ChatDeckArtworkMaxHeight,
    loop: Boolean = true,
    onSelected: (Int) -> Unit = {},
    content: @Composable (page: Int, active: Boolean, modifier: Modifier) -> Unit,
) {
    // pageCount<=0 时下面的 coerceIn(0, pageCount - 1) 会因 min>max 直接抛异常。
    // 三个调用方都自守了空列表，但契约应写在这里；状态类本身也已归一化（见 ChatDeckMotionState）。
    if (pageCount <= 0) return
    var savedPage by rememberSaveable(groupId) { mutableIntStateOf(0) }
    val state = remember(groupId, pageCount, loop) {
        ChatDeckMotionState(savedPage.coerceIn(0, pageCount - 1), pageCount - 1, loop = loop)
    }
    val selected by rememberUpdatedState(onSelected)
    LaunchedEffect(state) {
        snapshotFlow { state.settledPage }.collect { page ->
            savedPage = page
            selected(page)
        }
    }
    ChatImageDeck(pageCount, state, modifier, tileFraction = tileFraction, showPager = showPager,
        pagerPlacement = pagerPlacement, tileAlignment = tileAlignment,
        artworkRatios = artworkRatios, maxArtworkHeight = maxArtworkHeight) { index, active, _, tile ->
        content(index, active, tile)
    }
}

/**
 * Swipeable stack of artwork cards.
 *
 * The deck measures itself from the front card instead of a fixed aspect ratio, so the stack
 * stays compact. The page counter either rides on the artwork's bottom-right corner or sits in
 * its own centered row directly under the artwork, per [pagerPlacement].
 */
@Composable
internal fun ChatImageDeck(
    pageCount: Int,
    state: ChatDeckMotionState,
    modifier: Modifier = Modifier,
    tileFraction: Float = 0.75f,
    showPager: Boolean = true,
    pagerPlacement: ChatDeckPagerPlacement = ChatDeckPagerPlacement.Overlay,
    tileAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    artworkRatios: List<Float>? = null,
    maxArtworkHeight: Dp = Dp.Infinity,
    belowPagerEnd: (@Composable () -> Unit)? = null,
    content: @Composable (page: Int, active: Boolean, captionAlpha: () -> Float, modifier: Modifier) -> Unit,
) {
    // 过程刻度振动：拖动中每越过一页边界即刻振一次（VirtualKey，实体按键手感），
    // 在 dragBy 手势回调内直接触发，跟手无延迟；‹ › 箭头在 ChatDeckPagerArrow 按下即振。
    // 回调挂在本 deck 的 state 实例上，多 deck 共存互不干扰。
    val haptics = LocalHapticFeedback.current
    DisposableEffect(state) {
        state.tickHaptic = { haptics.performHapticFeedback(HapticFeedbackType.VirtualKey) }
        onDispose { state.tickHaptic = null }
    }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        // An edge-aligned deck keeps side room so a peeking rear card is not clipped.
        val edgeRoom = when (tileAlignment) {
            Alignment.End, Alignment.Start -> ChatDeckRearCardRoom
            else -> 0.dp
        }
        val availableWidth = (maxWidth - edgeRoom).coerceAtLeast(0.dp)
        val preferredWidth = availableWidth * tileFraction
        val tileWidth = preferredWidth
        val tileHeight = tileWidth / ChatDeckArtworkRatio
        val rearSlack = if (pageCount > 1) ChatDeckRearCardSlack else 0.dp
        // remember 必须无条件执行：写在 artworkRatios?.let 里属于条件性 remember，
        // nullability 翻转时后续 remember 槽位会整体错位。
        val ratiosForSizing = artworkRatios.orEmpty()
        val computedPageSizes = remember(ratiosForSizing, preferredWidth, maxArtworkHeight) {
            ratiosForSizing.map { ratio ->
                // 极端比例先钳到可排版区间：否则 6:1 以上的全景图高度只有几十 dp，
                // 会被后方卡片的露边压住（见 ChatDeckArtworkRatioMax 注释）。
                val safeRatio = ratio.coerceIn(ChatDeckArtworkRatioMin, ChatDeckArtworkRatioMax)
                val height = (preferredWidth / safeRatio).coerceAtMost(maxArtworkHeight)
                DpSize(height * safeRatio, height)
            }
        }
        val pageSizes = if (artworkRatios != null) computedPageSizes else null
        fun currentTileSize(): DpSize {
            if (pageSizes == null) return DpSize(tileWidth, tileHeight)
            val position = state.sizingPosition
            val lower = floor(position).toInt()
            val fraction = position - lower
            val eased = fraction * fraction * (3f - 2f * fraction)
            val from = pageSizes[state.pageAt(lower)]
            val to = pageSizes[state.pageAt(lower + 1)]
            return DpSize(lerp(from.width, to.width, eased), lerp(from.height, to.height, eased))
        }
        val stride = with(LocalDensity.current) { (availableWidth * 0.67f).toPx() }.coerceAtLeast(1f)
        val contentAlignment = when (tileAlignment) {
            Alignment.End -> Alignment.TopEnd
            Alignment.Start -> Alignment.TopStart
            else -> Alignment.TopCenter
        }
        val drag = rememberDraggableState { delta ->
            state.dragBy(-delta / stride)
        }
        val scope = rememberCoroutineScope()
        DisposableEffect(state) { onDispose { state.finish() } }
        val lastPage = pageCount - 1
        val currentSlot by remember(state) {
            derivedStateOf { state.position.roundToInt().let { if (state.looping) it else state.pageAt(it) } }
        }
        val page = state.pageAt(currentSlot)
        val visiblePages by remember(state, lastPage) {
            derivedStateOf {
                if (state.looping) {
                    val center = state.position
                    return@derivedStateOf ceil(center - 1.55f).toInt()..floor(center + 1.55f).toInt()
                }
                val center = state.position.coerceIn(0f, lastPage.toFloat())
                val first = if (center > lastPage - 0.4f) (lastPage - 2).coerceAtLeast(0)
                    else ceil(center - 1.55f).toInt().coerceAtLeast(0)
                val last = if (center < 0.4f) minOf(2, lastPage)
                    else floor(center + 1.55f).toInt().coerceAtMost(lastPage)
                first..last
            }
        }
        val pagerBelow = showPager && pageCount > 1 && pagerPlacement == ChatDeckPagerPlacement.Below
        Column(
            Modifier.fillMaxWidth().padding(
                start = if (tileAlignment == Alignment.Start) edgeRoom else 0.dp,
                end = if (tileAlignment == Alignment.End) edgeRoom else 0.dp,
            ),
            horizontalAlignment = tileAlignment,
        ) {
            Box(
                Modifier.fillMaxWidth().then(
                    if (pageSizes == null) Modifier.height(tileHeight + rearSlack)
                    else Modifier.layout { measurable, constraints ->
                        // Read drag progress during measurement, so only layout follows each frame.
                        val height = (currentTileSize().height + rearSlack).roundToPx()
                            .coerceIn(constraints.minHeight, constraints.maxHeight)
                        val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                        layout(placeable.width, height) { placeable.placeRelative(0, 0) }
                    },
                ).clipToBounds().draggable(
                    state = drag,
                    orientation = Orientation.Horizontal,
                    enabled = pageCount > 1,
                    startDragImmediately = state.isSettling,
                    onDragStarted = { state.startDrag() },
                    onDragStopped = { velocity -> state.release(-velocity / stride, scope) },
                ),
                contentAlignment = contentAlignment) {
                for (slot in visiblePages) {
                    val active = slot == currentSlot
                    key(slot) {
                        val tile = Modifier.zIndex(if (active) 1f else 0f)
                            .then(
                                if (pageSizes == null) Modifier.width(tileWidth).height(tileHeight)
                                else Modifier.layout { measurable, constraints ->
                                    val size = currentTileSize()
                                    val width = size.width.roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                                    val height = size.height.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
                                    val placeable = measurable.measure(Constraints.fixed(width, height))
                                    layout(width, height) { placeable.placeRelative(0, 0) }
                                },
                            )
                            .then(if (active) Modifier else Modifier.clearAndSetSemantics {})
                            .graphicsLayer {
                                val center = state.position
                                val offset = slot - center
                                val distance = abs(offset)
                                if (distance < 0.84f) {
                                    // One pixel of accepted drag moves the foreground one pixel.
                                    translationX = offset * stride
                                    translationY = 11.dp.toPx() * distance
                                    rotationZ = 6f * offset
                                    scaleX = 1f - 0.08f * distance
                                    alpha = ((0.84f - distance) / 0.18f).coerceIn(0f, 1f)
                                } else {
                                    // Rear cards appear only near a page anchor, after the moving card has faded.
                                    val nearest = center.roundToInt().let { if (state.looping) it else state.pageAt(it) }
                                    val difference = slot - nearest
                                    val extra = !state.looping && (
                                        (nearest == 0 && difference == 2) ||
                                            (nearest == lastPage && difference == -2)
                                        )
                                    val direction = difference.toFloat().sign * if (extra) -1f else 1f
                                    translationX = direction * size.width * 0.11f
                                    translationY = (if (extra) 18.dp else 13.dp).toPx()
                                    rotationZ = 7f * direction
                                    scaleX = if (extra) 0.89f else 0.93f
                                    alpha = if (extra || abs(difference) == 1) {
                                        ((0.16f - abs(center - nearest)) / 0.12f).coerceIn(0f, 1f)
                                    } else 0f
                                }
                                scaleY = scaleX
                            }
                        content(state.pageAt(slot), active,
                            { (1f - 1.75f * abs(slot - state.position)).coerceIn(0f, 1f) }, tile)
                    }
                }
                if (showPager && pageCount > 1 && !pagerBelow) {
                    // The counter rides on the artwork's bottom-right corner.
                    Box(
                        Modifier.zIndex(2f).width(tileWidth).height(tileHeight).align(contentAlignment),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        ChatDeckPager(
                            page = page,
                            pageCount = pageCount,
                            alpha = { (1f - 1.4f * abs(currentSlot - state.position)).coerceIn(0f, 1f) },
                            onPrevious = { state.step(-1, scope) },
                            onNext = { state.step(1, scope) },
                            looping = state.looping,
                            modifier = Modifier.padding(ChatDeckPagerInset),
                        )
                    }
                }
            }
            if (pagerBelow || belowPagerEnd != null) {
                Box(Modifier.fillMaxWidth().heightIn(min = ChatDeckPagerRowHeight), contentAlignment = Alignment.Center) {
                    if (pagerBelow) {
                        ChatDeckPager(
                            page = page,
                            pageCount = pageCount,
                            alpha = { (1f - 1.4f * abs(currentSlot - state.position)).coerceIn(0f, 1f) },
                            onPrevious = { state.step(-1, scope) },
                            onNext = { state.step(1, scope) },
                            looping = state.looping,
                            onSurface = true,
                        )
                    }
                    if (belowPagerEnd != null) {
                        Box(Modifier.align(Alignment.CenterEnd)) { belowPagerEnd() }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatDeckPager(
    page: Int,
    pageCount: Int,
    alpha: () -> Float,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    onSurface: Boolean = false,
    looping: Boolean = false,
) {
    val colors = MiuixTheme.colorScheme
    val contentColor = if (onSurface) colors.onSurface else Color.White
    Row(
        modifier.graphicsLayer { this.alpha = alpha() }
            .then(
                if (onSurface) Modifier
                else Modifier.clip(RoundedCornerShape(9.dp)).background(Color.Black.copy(alpha = 0.42f)),
            )
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatDeckPagerArrow(MiuixIcons.Symbol.ChevronBackward, stringResource(R.string.pixiv_previous_image), looping || page > 0,
            contentColor, onPrevious)
        Text(stringResource(R.string.pixiv_page_counter, page + 1, pageCount),
            fontSize = if (onSurface) 12.sp else 10.sp, color = contentColor,
            fontWeight = if (onSurface) FontWeight.SemiBold else FontWeight.Normal)
        ChatDeckPagerArrow(MiuixIcons.Symbol.ChevronForward, stringResource(R.string.pixiv_next_image), looping || page + 1 < pageCount,
            contentColor, onNext)
    }
}

@Composable
private fun ChatDeckPagerArrow(
    icon: VariableSymbol,
    label: String,
    enabled: Boolean,
    tint: Color,
    onClick: () -> Unit,
) {
    // 点击按下即振，不等翻页动画结束——等动画走完会失去按压反馈感。
    val haptics = LocalHapticFeedback.current
    Box(Modifier.size(26.dp).clickable(enabled = enabled, role = Role.Button) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        onClick()
    }, contentAlignment = Alignment.Center) {
        Icon(
            painter = rememberSymbolPainter(icon),
            contentDescription = label,
            modifier = Modifier.size(14.dp),
            tint = tint.copy(alpha = if (enabled) 1f else 0.34f),
        )
    }
}
