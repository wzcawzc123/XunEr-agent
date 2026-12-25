package io.github.mangi.eta.ui.components.chat

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.yukonga.miuix.kmp.basic.PopupPositionProvider

class InputPopupPositionProviderTest {
    @Test
    fun calculatePosition_alignsToWindowEndAboveInputContainer() {
        val result = InputPopupPositionProvider(
            inputContainerTopPx = 1_800,
            windowHorizontalInsetPx = 40,
        ).calculatePosition(
            anchorBounds = IntRect(left = 400, top = 1_850, right = 500, bottom = 1_900),
            windowBounds = IntRect(left = 0, top = 72, right = 1_080, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 300, height = 600),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(740, result.x)
        assertEquals(1_176, result.y)
    }

    @Test
    fun calculatePosition_clampsToSafeWindowBounds() {
        val result = InputPopupPositionProvider(inputContainerTopPx = 300).calculatePosition(
            anchorBounds = IntRect(left = 80, top = 320, right = 160, bottom = 360),
            windowBounds = IntRect(left = 24, top = 72, right = 1_056, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 400, height = 500),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(24, result.x)
        assertEquals(96, result.y)
    }

    @Test
    fun calculateInputBarPopupLayout_reservesWindowBelowInputContainerWhenKeyboardClosed() {
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 2_700f,
            windowHeightPx = 3_000f,
            statusBarTopPx = 120f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = 3f,
            defaultMaxHeightDp = 416.dp,
        )

        // 窗口底边 = 输入容器顶边 - margin + safeMargin；placeGlassPopup 再减 safeMargin 后
        // 面板底边被夹在输入容器顶边 - margin，与弹层实测高度无关。
        val windowBottomPx = 3_000 - layout.bottomInsetPx
        assertEquals(2_712, windowBottomPx)
        assertEquals(2_676, windowBottomPx - 36)
        assertEquals(416.dp, layout.maxHeight)
    }

    @Test
    fun calculateInputBarPopupLayout_reservesWindowBelowInputContainerWhenKeyboardOpen() {
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 1_500f,
            windowHeightPx = 3_000f,
            statusBarTopPx = 120f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = 3f,
            defaultMaxHeightDp = 416.dp,
        )

        val windowBottomPx = 3_000 - layout.bottomInsetPx
        assertEquals(1_512, windowBottomPx)
        assertEquals(1_476, windowBottomPx - 36)
        assertTrue(layout.maxHeight >= 96.dp && layout.maxHeight <= 416.dp)
    }

    @Test
    fun calculateInputBarPopupLayout_clampsMaxHeightWhenInputContainerNearStatusBar() {
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 200f,
            windowHeightPx = 3_000f,
            statusBarTopPx = 120f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = 3f,
            defaultMaxHeightDp = 416.dp,
        )

        assertEquals(96.dp, layout.maxHeight)
        assertEquals(2_788, layout.bottomInsetPx)
    }

    @Test
    fun calculateInputBarPopupLayout_reservesNothingBeforeFirstLayout() {
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 0f,
            windowHeightPx = 3_000f,
            statusBarTopPx = 120f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = 3f,
            defaultMaxHeightDp = 416.dp,
        )

        assertEquals(0, layout.bottomInsetPx)
        assertEquals(416.dp, layout.maxHeight)
    }
}
