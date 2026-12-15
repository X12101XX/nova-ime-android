package com.novaime.android.ui.sandbox

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText

/**
 * 测试沙盒专用 `EditText`：
 * - 当 `restrictedMode == false` 时：表现完全等同于标准常规 Android `EditText`（支持彩色 Span 内联预编辑与光标反推）。
 * - 当 `restrictedMode == true` 时：精准模拟受限宿主 App（如终端、游戏、部分 WebView / Flutter）：
 *   1. 在 `setComposingText` 中主动剥离所有 `Spannable` 样式，仅保留纯文本；
 *   2. 用户点击正文时强制调用 `finishComposingText()` 将未上屏预编辑强行上屏，验证状态机无缝降级且不崩溃不死循环。
 */
class RestrictedHostEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : EditText(context, attrs) {

    var restrictedMode: Boolean = false
    var onHostEventLogged: ((String) -> Unit)? = null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (restrictedMode && text != null) {
                    val plain = text.toString()
                    onHostEventLogged?.invoke("受限宿主：剥离内联 Span，仅接收纯文本「$plain」")
                    return super.setComposingText(plain, newCursorPosition)
                }
                return super.setComposingText(text, newCursorPosition)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (restrictedMode && event?.action == MotionEvent.ACTION_DOWN) {
            val editable = text
            if (editable != null) {
                val composingStart = BaseInputConnection.getComposingSpanStart(editable)
                val composingEnd = BaseInputConnection.getComposingSpanEnd(editable)
                if (composingStart >= 0 && composingEnd > composingStart) {
                    BaseInputConnection.removeComposingSpans(editable)
                    onHostEventLogged?.invoke("受限宿主：点击正文触发强制上屏（已移除 composing 区间）")
                }
            }
        }
        return super.onTouchEvent(event)
    }
}
