package io.github.mangi.eta.ui.state

import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.ui.model.AgentChatUiState
import io.github.mangi.eta.ui.model.MessageEditUiState
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.PendingImageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 编辑重发被前缀守卫拦截后退出编辑态的取舍：
 *
 * - keepCurrentInput=true（拦截路径）：用户刚编辑的文本必须留在输入框，
 *   否则「本次未发送」之后连改短重发的底稿都没了；
 * - 默认取消：恢复进入编辑前的草稿（与旧行为一致）。
 */
class AgentMessageEditCancelTest {
    private val edit = MessageEditUiState(
        targetMessageId = "m-2",
        previousInput = "进入编辑前的草稿",
        previousImages = emptyList(),
        previousFileReferences = listOf(
            PendingFileReferenceUi(
                "f-prev",
                AgentFileReference("prev.txt", "/sdcard/prev.txt", AgentFileReferenceKind.File),
            ),
        ),
        hasLaterTurns = true,
    )

    private val editing = AgentChatUiState(
        messages = emptyList(),
        input = "用户正在编辑的长文本",
        isStreaming = false,
        thinkingEnabled = false,
        pendingImages = listOf(
            PendingImageUi(id = "img-edit", uri = "content://x/1", dataUrl = "data:image/png;base64,AA", mimeType = "image/png"),
        ),
        messageEdit = edit,
    )

    @Test
    fun keepCurrentInputKeepsEditedComposerContentAndOnlyExitsEditMode() {
        val next = editCancelState(editing, edit, keepCurrentInput = true)

        assertEquals("用户正在编辑的长文本", next.input)
        assertEquals(editing.pendingImages, next.pendingImages)
        assertEquals(editing.pendingFileReferences, next.pendingFileReferences)
        assertNull(next.messageEdit)
    }

    @Test
    fun defaultCancelRestoresDraftFromBeforeEditing() {
        val next = editCancelState(editing, edit, keepCurrentInput = false)

        assertEquals("进入编辑前的草稿", next.input)
        assertEquals(edit.previousImages, next.pendingImages)
        assertEquals(edit.previousFileReferences, next.pendingFileReferences)
        assertNull(next.messageEdit)
    }
}
