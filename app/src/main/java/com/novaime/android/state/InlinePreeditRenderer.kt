package com.novaime.android.state

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.UnderlineSpan
import com.novaime.android.model.Chunk
import com.novaime.android.model.ChunkConfidence

/**
 * 正文内联预编辑（Inline Preedit）色阶配置，避免引入重装饰或视觉噪音。
 */
data class InlineSpanPalette(
    val rewrittenBgArgb: Int,
    val lowConfidenceBgArgb: Int,
    val lowConfidenceLineArgb: Int,
    val lockedTintArgb: Int
)

/**
 * 将待输出词块序列构建为带状态语义 Span 的 `SpannableString`，
 * 供 `InputConnection.setComposingText()` 实现「正文内联渐进增强」。
 *
 * 兼容性原则：
 * - 仅使用标准 `BackgroundColorSpan` 与 `UnderlineSpan`（绝不使用会改变字符宽度导致光标错位的 `ReplacementSpan`）。
 * - 即使宿主 App 剥离了全部 Span，纯文本内容与字符偏移仍严格保持一致。
 */
object InlinePreeditRenderer {

    fun buildComposingSpannable(
        chunks: List<Chunk>,
        palette: InlineSpanPalette,
        enableSpans: Boolean
    ): CharSequence {
        val fullText = chunks.joinToString(separator = "") { it.text }
        if (!enableSpans || fullText.isEmpty()) {
            return fullText
        }

        val spannable = SpannableString(fullText)
        var offset = 0
        for (chunk in chunks) {
            val start = offset
            val end = offset + chunk.text.length
            offset = end
            if (start >= end) continue

            when {
                chunk.isLocked || chunk.confidence == ChunkConfidence.LOCKED -> {
                    // 极克制：已锁定词块几乎无背景干扰，仅极微弱底色区分未上屏态
                    spannable.setSpan(
                        BackgroundColorSpan(palette.lockedTintArgb),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }

                chunk.confidence == ChunkConfidence.LOW_CONFIDENCE -> {
                    spannable.setSpan(
                        BackgroundColorSpan(palette.lowConfidenceBgArgb),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    spannable.setSpan(
                        UnderlineSpan(),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }

                chunk.confidence == ChunkConfidence.MODEL_REWRITTEN -> {
                    spannable.setSpan(
                        BackgroundColorSpan(palette.rewrittenBgArgb),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }

                chunk.confidence == ChunkConfidence.HIGH_CONFIDENCE -> {
                    // 高把握纯文本：附加系统标准 composing 轻下划线以区分正文已上屏文字
                    spannable.setSpan(
                        UnderlineSpan(),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }
        return spannable
    }

    /**
     * 辅助工具：绘制 44dp 顶栏中 `LOW_CONFIDENCE` 词块底部的细虚线 Paint。
     */
    fun createDashedUnderlinePaint(colorArgb: Int, strokeWidthPx: Float, dashPx: Float): Paint {
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorArgb
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            pathEffect = DashPathEffect(floatArrayOf(dashPx, dashPx * 0.8f), 0f)
        }
    }
}
