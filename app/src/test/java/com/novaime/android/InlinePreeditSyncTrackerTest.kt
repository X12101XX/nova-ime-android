package com.novaime.android

import com.novaime.android.state.InlinePreeditSyncTracker
import com.novaime.android.state.InlinePreeditSyncTracker.SelectionDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InlinePreeditSyncTrackerTest {

    @Test
    fun `host returning -1 candidate bounds on echo never degrades or stops subsequent chars`() {
        val tracker = InlinePreeditSyncTracker(echoWindowMs = 450L)

        // 第 1 字输入：宿主只回传 (-1, -1)（如部分 Compose / WebView / 自定义编辑器）
        tracker.onComposingSent("你", nowMs = 1000L)
        val firstEcho = tracker.onSelectionUpdated(
            newSelStart = 1,
            newSelEnd = 1,
            candidatesStart = -1,
            candidatesEnd = -1,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1020L,
            checkHostAlreadyCommitted = { true }
        )
        assertEquals(SelectionDecision.Ignore, firstEcho)
        assertFalse(tracker.hostReportedValidCandidates)

        // 即使停顿超过回声窗口后再收到 (-1, -1)，也不得误判为强行上屏而清缓冲或停更第 2+ 字
        val laterUpdate = tracker.onSelectionUpdated(
            newSelStart = 1,
            newSelEnd = 1,
            candidatesStart = -1,
            candidatesEnd = -1,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1700L,
            checkHostAlreadyCommitted = { true }
        )
        assertEquals(SelectionDecision.Ignore, laterUpdate)

        // 第 2 字输入仍保持正常跟踪
        tracker.onComposingSent("你好", nowMs = 1800L)
        assertEquals("你好", tracker.expectedComposingText)
    }

    @Test
    fun `delayed or duplicate internal echoes at composing end never reset buffer or jump to tap`() {
        val tracker = InlinePreeditSyncTracker(echoWindowMs = 450L)

        tracker.onComposingSent("你好", nowMs = 1000L)
        // 正常回声
        val echo1 = tracker.onSelectionUpdated(
            newSelStart = 2,
            newSelEnd = 2,
            candidatesStart = 0,
            candidatesEnd = 2,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1030L,
            checkHostAlreadyCommitted = { false }
        )
        assertEquals(SelectionDecision.Ignore, echo1)

        // 超过 450ms 的重复/延迟内部回声，光标仍在 candidatesEnd
        val echo2 = tracker.onSelectionUpdated(
            newSelStart = 2,
            newSelEnd = 2,
            candidatesStart = 0,
            candidatesEnd = 2,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1600L,
            checkHostAlreadyCommitted = { false }
        )
        assertEquals(SelectionDecision.Ignore, echo2)

        // 异步旧长度区间回声（例如刚打第 3 字时收到旧的 0..2 且光标在 3），不得误清缓冲
        tracker.onComposingSent("你好吗", nowMs = 1650L)
        val staleOutOfOrder = tracker.onSelectionUpdated(
            newSelStart = 3,
            newSelEnd = 3,
            candidatesStart = 0,
            candidatesEnd = 2,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 2200L,
            checkHostAlreadyCommitted = { false }
        )
        assertEquals(SelectionDecision.Ignore, staleOutOfOrder)
    }

    @Test
    fun `user tapping inside composing text reverse-maps offset and tapping outside resets buffer`() {
        val tracker = InlinePreeditSyncTracker(echoWindowMs = 450L)

        tracker.onComposingSent("我想去北京", nowMs = 1000L)
        // 宿主已追上最新预编辑长度且光标在末尾 -> 清零 pendingInternalUpdates
        assertEquals(
            SelectionDecision.Ignore,
            tracker.onSelectionUpdated(
                newSelStart = 5,
                newSelEnd = 5,
                candidatesStart = 0,
                candidatesEnd = 5,
                hasComposingContent = true,
                inlinePreeditEnabled = true,
                inlineDegraded = false,
                nowMs = 1020L,
                checkHostAlreadyCommitted = { false }
            )
        )

        // 用户立刻点正文「北」(offset = 3) -> 即使不到 450ms 也能立即反推选词
        val tapDecision = tracker.onSelectionUpdated(
            newSelStart = 3,
            newSelEnd = 3,
            candidatesStart = 0,
            candidatesEnd = 5,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1150L,
            checkHostAlreadyCommitted = { false }
        )
        assertEquals(SelectionDecision.TapChunk(3), tapDecision)

        // 用户点正文预编辑区间之外（如前文已有 2 字，现光标移至 0）-> 清空缓冲区
        tracker.onComposingSent("我想去北京", nowMs = 2000L)
        assertEquals(
            SelectionDecision.Ignore,
            tracker.onSelectionUpdated(
                newSelStart = 7,
                newSelEnd = 7,
                candidatesStart = 2,
                candidatesEnd = 7,
                hasComposingContent = true,
                inlinePreeditEnabled = true,
                inlineDegraded = false,
                nowMs = 2015L,
                checkHostAlreadyCommitted = { false }
            )
        )
        val outsideDecision = tracker.onSelectionUpdated(
            newSelStart = 0,
            newSelEnd = 0,
            candidatesStart = 2,
            candidatesEnd = 7,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 2600L,
            checkHostAlreadyCommitted = { false }
        )
        assertEquals(SelectionDecision.ResetBuffer, outsideDecision)
    }

    @Test
    fun `restricted host forcibly removing composing spans on tap triggers DegradeHostCommitted`() {
        val tracker = InlinePreeditSyncTracker(echoWindowMs = 450L)

        // 先正常建立 composing 区间（宿主上报过有效区间）
        tracker.onComposingSent("星语输入法", nowMs = 1000L)
        assertEquals(
            SelectionDecision.Ignore,
            tracker.onSelectionUpdated(
                newSelStart = 5,
                newSelEnd = 5,
                candidatesStart = 0,
                candidatesEnd = 5,
                hasComposingContent = true,
                inlinePreeditEnabled = true,
                inlineDegraded = false,
                nowMs = 1020L,
                checkHostAlreadyCommitted = { false }
            )
        )
        assertTrue(tracker.hostReportedValidCandidates)

        // 随后用户点击受限宿主正文，宿主强行移除 composing span 但保留文字
        val decision = tracker.onSelectionUpdated(
            newSelStart = 2,
            newSelEnd = 2,
            candidatesStart = -1,
            candidatesEnd = -1,
            hasComposingContent = true,
            inlinePreeditEnabled = true,
            inlineDegraded = false,
            nowMs = 1600L,
            checkHostAlreadyCommitted = { expected -> expected == "星语输入法" }
        )
        assertEquals(SelectionDecision.DegradeHostCommitted, decision)
    }
}
