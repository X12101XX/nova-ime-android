package com.novaime.android

import com.novaime.android.engine.MockNovaEngine
import com.novaime.android.model.Chunk
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.ScrollDirective
import com.novaime.android.model.TopBarMode
import com.novaime.android.state.ImeHostPort
import com.novaime.android.state.NovaImeStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovaImeStateMachineTest {

    private class FakeHostPort : ImeHostPort {
        val committed = mutableListOf<String>()
        var lastComposing: String = ""
        var setComposingCalls = 0
        var clearCount = 0

        override fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean) {
            setComposingCalls++
            lastComposing = chunks.joinToString("") { it.text }
        }

        override fun clearComposing() {
            lastComposing = ""
            clearCount++
        }

        override fun commitText(text: String) {
            lastComposing = ""
            committed.add(text)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = Unit
        override fun moveCursorBy(deltaChars: Int) = Unit
        override fun performEditorAction(action: ImeActionType) = Unit
        override fun requestHideKeyboard() = Unit
    }

    @Test
    fun `candidate select locks chunk, keeps scroll anchor, and space commits whole sentence`() {
        val host = FakeHostPort()
        val sm = NovaImeStateMachine(MockNovaEngine(), host, enableAsyncNeuralRefine = false)

        sm.injectRawPinyinForDemo("woxiangqubeijingkanxiangshanfengye")
        assertEquals(TopBarMode.Staging, sm.uiState.value.topBarMode)

        // 点击「背景」（索引 2），记录滚动快照 (1, 42)
        sm.onChunkClicked(chunkIndex = 2, savedScrollIndex = 1, savedScrollOffset = 42)
        assertTrue(sm.uiState.value.topBarMode is TopBarMode.CandidateSelect)

        // 选「北京」-> 锁词 + 仅重解码右侧 + 瞬间回到状态 A + 锁死左侧滚动防跳动
        sm.onCandidateSelected("北京")
        val after = sm.uiState.value
        assertEquals(TopBarMode.Staging, after.topBarMode)
        assertEquals("我想去北京看香山枫叶", after.composedSentence)
        assertEquals(3, after.refreshedFromIndex)
        val directive = after.scrollDirective as ScrollDirective.KeepAnchor
        assertEquals(2, directive.anchorChunkIndex)
        assertEquals(1, directive.savedScrollIndex)
        assertEquals(42, directive.savedScrollOffset)

        // 在刚修改锁词回到待输出态后，按空格直接将整句立刻上屏并清空缓冲区
        sm.onSpacePressed()
        assertEquals(listOf("我想去北京看香山枫叶"), host.committed)
        assertEquals(TopBarMode.Idle, sm.uiState.value.topBarMode)
        assertFalse(sm.uiState.value.hasComposingContent)
    }

    @Test
    fun `inline cursor tap reverse-maps text offset to chunk and morphs topbar`() {
        val host = FakeHostPort()
        val sm = NovaImeStateMachine(MockNovaEngine(), host, enableAsyncNeuralRefine = false)

        sm.injectRawPinyinForDemo("woxiangqubeijingkanxiangshanfengye")
        // 「我(0)」「想去(1,2)」「背景(3,4)」「看(5)」 -> 点索引 4 应命中「背景」(chunkIndex = 2)
        val hit = sm.onInlineCursorTapped(4)
        assertTrue(hit)
        val mode = sm.uiState.value.topBarMode as TopBarMode.CandidateSelect
        assertEquals(2, mode.chunkIndex)
    }

    @Test
    fun `restricted host forced commit degrades cleanly without double commit`() {
        val host = FakeHostPort()
        val sm = NovaImeStateMachine(MockNovaEngine(), host, enableAsyncNeuralRefine = false)

        sm.injectRawPinyinForDemo("xingyusurufa")
        sm.onInlineDegraded(reason = "宿主强行上屏", hostAlreadyCommittedText = true)

        assertTrue(sm.uiState.value.inlineDegraded)
        assertFalse(sm.uiState.value.hasComposingContent)
        assertEquals(TopBarMode.Idle, sm.uiState.value.topBarMode)
        assertTrue(host.committed.isEmpty())

        // 降级后继续打字，不再调用宿主 setComposingText，但 44dp 顶栏仍可完整校对并空格上屏
        val callsBefore = host.setComposingCalls
        sm.injectRawPinyinForDemo("nihao")
        assertEquals(callsBefore, host.setComposingCalls)
        assertEquals("你好", sm.uiState.value.composedSentence)
        sm.onSpacePressed()
        assertEquals(listOf("你好"), host.committed)
    }
}
