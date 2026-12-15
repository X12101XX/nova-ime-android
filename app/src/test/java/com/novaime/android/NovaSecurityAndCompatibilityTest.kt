package com.novaime.android

import android.text.InputType
import com.novaime.android.engine.MockNovaEngine
import com.novaime.android.engine.NativeNeuralLm
import com.novaime.android.model.Chunk
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage
import com.novaime.android.model.ShiftState
import com.novaime.android.service.NovaInputMethodService
import com.novaime.android.settings.NovaSettings
import com.novaime.android.state.ClipboardEntry
import com.novaime.android.state.ClipboardHistoryPolicy
import com.novaime.android.state.ImeHostPort
import com.novaime.android.state.NovaImeStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovaSecurityAndCompatibilityTest {

    @Test
    fun clipboardPolicyRespectsToggleSensitiveFlagAnd20ItemCap() {
        assertFalse(ClipboardHistoryPolicy.shouldRecordClip(historyEnabled = false, isSensitive = false, rawText = "hello"))
        assertFalse(ClipboardHistoryPolicy.shouldRecordClip(historyEnabled = true, isSensitive = true, rawText = "MySecretPass123!"))
        assertFalse(ClipboardHistoryPolicy.shouldRecordClip(historyEnabled = true, isSensitive = false, rawText = "   "))
        assertTrue(ClipboardHistoryPolicy.shouldRecordClip(historyEnabled = true, isSensitive = false, rawText = "正常剪贴板文本"))

        // 25 条未置顶 + 25 条置顶 -> 统一裁剪并持久化保留 20 条置顶 + 20 条未置顶
        val mixed = (1..25).map { ClipboardEntry("p$it", "pin $it", it.toLong(), pinned = true) } +
            (1..25).map { ClipboardEntry("u$it", "clip $it", it.toLong(), pinned = false) }
        val trimmed = ClipboardHistoryPolicy.trimEntries(mixed)
        assertEquals(20, trimmed.count { it.pinned })
        assertEquals(20, trimmed.count { !it.pinned })
    }

    @Test
    fun armCpuFeatureParserDetectsDotprodAndFallsBackOnArmv80() {
        val snapdragon8Gen = """
            processor	: 0
            BogoMIPS	: 38.40
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp
            CPU implementer	: 0x41
        """.trimIndent()
        assertTrue(NativeNeuralLm.parseArmDotprodFp16Support(snapdragon8Gen))

        val cortexA53Armv80 = """
            processor	: 0
            BogoMIPS	: 38.40
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32
            CPU implementer	: 0x41
        """.trimIndent()
        assertFalse(NativeNeuralLm.parseArmDotprodFp16Support(cortexA53Armv80))
    }

    @Test
    fun inputFieldRoutingHandlesNumberPasswordEmailAndSubtypes() {
        val num = NovaInputMethodService.resolveInputFieldRouting(InputType.TYPE_CLASS_NUMBER, "zh_CN")
        assertEquals(KeyboardPage.NUMPAD, num.initialPage)
        assertEquals(InputMode.ENGLISH, num.inputModeOverride)
        assertFalse(num.isPassword)

        val pwd = NovaInputMethodService.resolveInputFieldRouting(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            "zh_CN"
        )
        assertEquals(InputMode.ENGLISH, pwd.inputModeOverride)
        assertTrue(pwd.isPassword)

        val email = NovaInputMethodService.resolveInputFieldRouting(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            "zh_CN"
        )
        assertEquals(InputMode.ENGLISH, email.inputModeOverride)
        assertFalse(email.isPassword)

        val enSub = NovaInputMethodService.resolveInputFieldRouting(InputType.TYPE_CLASS_TEXT, "en_US")
        assertEquals(InputMode.ENGLISH, enSub.inputModeOverride)
        assertEquals(KeyboardPage.ALPHA, enSub.initialPage)

        val zhSub = NovaInputMethodService.resolveInputFieldRouting(InputType.TYPE_CLASS_TEXT, "zh_CN")
        assertEquals(InputMode.CHINESE, zhSub.inputModeOverride)
    }

    @Test
    fun englishAutoCapitalizeAndAutoSpaceRespectSettingsAndPasswordFields() {
        val committed = StringBuilder()
        val host = object : ImeHostPort {
            override fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean) = Unit
            override fun clearComposing() = Unit
            override fun commitText(text: String) { committed.append(text) }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = Unit
            override fun moveCursorBy(deltaChars: Int) = Unit
            override fun getTextBeforeCursor(maxChars: Int): String = committed.toString().takeLast(maxChars)
            override fun performEditorAction(action: ImeActionType) = Unit
            override fun requestHideKeyboard() = Unit
        }

        val sm = NovaImeStateMachine(
            engine = MockNovaEngine(),
            hostPort = host,
            settingsProvider = { NovaSettings(autoCapitalizeEnglish = true, autoSpaceAfterEnglish = true) },
            enableAsyncNeuralRefine = false
        )

        // 普通英文输入框：句首自动大写 + 句号后自动补空格并再次自动大写
        sm.onStartSession(ImeActionType.ENTER, inputModeOverride = InputMode.ENGLISH, isPasswordField = false)
        assertEquals(ShiftState.ONCE, sm.uiState.value.shiftState)
        sm.onLetterInput('h')
        sm.onLetterInput('i')
        sm.onSymbolInput(".")
        assertEquals(ShiftState.ONCE, sm.uiState.value.shiftState)
        sm.onLetterInput('o')
        sm.onLetterInput('k')
        assertEquals("Hi. Ok", committed.toString())

        // 密码框：禁用自动大写与标点自动补空格
        committed.clear()
        sm.onStartSession(ImeActionType.DONE, inputModeOverride = InputMode.ENGLISH, isPasswordField = true)
        assertEquals(ShiftState.OFF, sm.uiState.value.shiftState)
        sm.onLetterInput('a')
        sm.onSymbolInput(".")
        sm.onLetterInput('b')
        assertEquals("a.b", committed.toString())
        sm.close()
    }
}
