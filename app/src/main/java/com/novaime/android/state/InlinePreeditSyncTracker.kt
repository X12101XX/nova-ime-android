package com.novaime.android.state

/**
 * 协调 `NovaInputMethodService` 与宿主 `InputConnection` 之间的内联预编辑（Inline Preedit）状态同步。
 *
 * 解决两类经典 Android `InputConnection` 兼容性问题：
 * 1. **首字后卡死 / 后续整句不显示**：Jetpack Compose（如 Gemini）、WebView、Chrome 等宿主会剥离
 *    `Spannable` 样式（`getExtractedText` 返回纯 `String`）或不回传 `candidatesStart/End`。
 *    此类宿主依然支持纯文本 `setComposingText`，绝不能因此把 `inlineDegraded` 置为 `true` 而停更第 2+ 字。
 * 2. **错位/延迟 `onUpdateSelection` 误清缓冲区**：宿主可能发送多次或超过 180ms 的回调，或回传旧长度的
 *    `candidatesStart..candidatesEnd`。仅在非内部回声、宿主曾报告过有效区间且区间长度与当前预编辑严格匹配时，
 *    才触发点击反推选词、光标移出清缓冲或强行上屏降级。
 */
internal class InlinePreeditSyncTracker(
    private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS
) {
    sealed interface SelectionDecision {
        data object Ignore : SelectionDecision
        data class TapChunk(val relativeOffset: Int) : SelectionDecision
        data object ResetBuffer : SelectionDecision
        data object DegradeHostCommitted : SelectionDecision
    }

    var expectedComposingText: String = ""
        private set

    var hostStrippedSpans: Boolean = false
        private set

    var hostReportedValidCandidates: Boolean = false
        private set

    private var lastSyncedAtMs: Long = 0L
    private var pendingInternalUpdates: Int = 0

    fun reset() {
        expectedComposingText = ""
        lastSyncedAtMs = 0L
        pendingInternalUpdates = 0
        hostStrippedSpans = false
        hostReportedValidCandidates = false
    }

    fun onComposingSent(plainText: String, nowMs: Long) {
        expectedComposingText = plainText
        lastSyncedAtMs = nowMs
        pendingInternalUpdates++
    }

    fun markHostStrippedSpans() {
        hostStrippedSpans = true
    }

    fun onComposingRejected() {
        pendingInternalUpdates = (pendingInternalUpdates - 1).coerceAtLeast(0)
        expectedComposingText = ""
    }

    fun onClearOrCommitSent(hadExpected: Boolean, nowMs: Long) {
        expectedComposingText = ""
        lastSyncedAtMs = nowMs
        if (hadExpected) {
            pendingInternalUpdates++
        }
    }

    fun onSelectionUpdated(
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        hasComposingContent: Boolean,
        inlinePreeditEnabled: Boolean,
        inlineDegraded: Boolean,
        nowMs: Long,
        checkHostAlreadyCommitted: (expectedText: String) -> Boolean
    ): SelectionDecision {
        if (!hasComposingContent || !inlinePreeditEnabled || inlineDegraded || expectedComposingText.isEmpty()) {
            pendingInternalUpdates = 0
            return SelectionDecision.Ignore
        }

        val hasValidCandidates = candidatesStart >= 0 && candidatesEnd > candidatesStart
        if (hasValidCandidates) {
            hostReportedValidCandidates = true
        }

        val composingLen = if (hasValidCandidates) candidatesEnd - candidatesStart else -1
        val isExpectedEndCursor = hasValidCandidates &&
            composingLen == expectedComposingText.length &&
            newSelStart == newSelEnd &&
            newSelStart == candidatesEnd

        val isRecentInternalEcho = pendingInternalUpdates > 0 &&
            (nowMs - lastSyncedAtMs) < echoWindowMs
        if (isRecentInternalEcho) {
            pendingInternalUpdates = if (isExpectedEndCursor) {
                0
            } else {
                (pendingInternalUpdates - 1).coerceAtLeast(0)
            }
            return SelectionDecision.Ignore
        }

        // 光标正常停留在当前预编辑文本末尾（包括延迟或重复的内部回声）：安全忽略
        if (isExpectedEndCursor) {
            pendingInternalUpdates = 0
            return SelectionDecision.Ignore
        }

        if (!hasValidCandidates) {
            // 若宿主从未上报过有效 composing 区间（如部分 WebView / 自定义输入框），
            // 说明其不通过 onUpdateSelection 暴露区间，绝不能误判为“丢失/强行上屏”而停更后续字
            if (!hostReportedValidCandidates) {
                return SelectionDecision.Ignore
            }
            val committedAlready = checkHostAlreadyCommitted(expectedComposingText)
            if (committedAlready) {
                expectedComposingText = ""
                pendingInternalUpdates = 0
                return SelectionDecision.DegradeHostCommitted
            }
            return SelectionDecision.Ignore
        }

        if (composingLen != expectedComposingText.length) {
            // 宿主回传的区间长度与当前最新预编辑文本不一致（常见于异步批处理中的旧回声），安全忽略
            return SelectionDecision.Ignore
        }

        if (newSelStart == newSelEnd && newSelStart in candidatesStart until candidatesEnd) {
            return SelectionDecision.TapChunk(newSelStart - candidatesStart)
        }

        if (newSelStart >= 0 && newSelEnd >= 0 &&
            (newSelStart < candidatesStart || newSelStart > candidatesEnd ||
                newSelEnd < candidatesStart || newSelEnd > candidatesEnd)
        ) {
            expectedComposingText = ""
            pendingInternalUpdates = 0
            return SelectionDecision.ResetBuffer
        }

        return SelectionDecision.Ignore
    }

    companion object {
        const val DEFAULT_ECHO_WINDOW_MS = 450L
    }
}
