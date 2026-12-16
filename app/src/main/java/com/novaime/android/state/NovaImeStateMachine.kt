package com.novaime.android.state

import com.novaime.android.engine.BoundaryDirection
import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.NovaEngineBridge
import com.novaime.android.model.Chunk
import com.novaime.android.model.CursorDirection
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.ImeUiState
import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage
import com.novaime.android.model.ScrollDirective
import com.novaime.android.model.ShiftState
import com.novaime.android.model.TextContextAction
import com.novaime.android.model.TopBarMode
import com.novaime.android.settings.NovaSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * 宿主输入框通信端口，解耦状态机与 Android `InputConnection`，
 * 同时支持真实 IME 服务、沙盒内嵌实时预览以及纯 JVM 单元测试。
 */
interface ImeHostPort {
    fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean)
    fun clearComposing()
    fun commitText(text: String)
    fun deleteSurroundingText(beforeLength: Int, afterLength: Int)
    fun moveCursorBy(deltaChars: Int)
    fun moveCursorDirection(direction: CursorDirection, selecting: Boolean) {}
    fun performContextMenuAction(action: TextContextAction) {}
    fun getTextBeforeCursor(maxChars: Int = 24): String = ""
    fun performEditorAction(action: ImeActionType)
    fun requestHideKeyboard()
}

/**
 * Nova 星语输入法单向数据流交互状态机。
 *
 * 负责统一编排：
 * - 26 键/符号输入与整句流式解码
 * - 44dp 顶栏在「Idle / 待输出区 / 原地选词 / 原位拼音编辑」间的状态流转
 * - 锁词后局部重解码的视觉防跳动（KeepAnchor 滚动锁定 + 右侧刷新代次）
 * - 正文内联预编辑同步、光标点击反推词块、以及受限宿主 App 的无感降级
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NovaImeStateMachine(
    private val engine: NovaEngineBridge,
    private val hostPort: ImeHostPort,
    private val settingsProvider: () -> NovaSettings = { NovaSettings() },
    private val enableAsyncNeuralRefine: Boolean = true
) {
    private val revisionCounter = AtomicLong(1L)
    private val decodeSequence = AtomicLong(0L)
    private val neuralDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val neuralScope = CoroutineScope(SupervisorJob() + neuralDispatcher)
    private var neuralRefineJob: Job? = null
    private var lastSpaceCommitTimeMs: Long = 0L
    @Volatile
    private var isPasswordFieldSession: Boolean = false
    /**
     * 本轮组合开始前的已上屏上下文。
     *
     * 注意：Android 的 `InputConnection.getTextBeforeCursor()` 会把当前正在组合的预编辑文本也算进去
     * （例如已经显示成「今天」的 `jintian`）。如果每次按键都把它当作模型上下文，模型会看到
     * 「今天 + jintian」，既重复当前句子又会一字一换地刷新上下文，导致 TreeLM 的增量 KV-Cache
     * 每键失效、准确率和速度同时下降。上下文只在本轮组合开始时读取一次，并在组合期间保持不变。
     */
    private var cachedContextBeforeCursor: String? = null

    private val _uiState = MutableStateFlow(
        ImeUiState(engineLabel = engine.engineName)
    )
    val uiState: StateFlow<ImeUiState> = _uiState.asStateFlow()

    fun close() {
        cancelPendingNeuralRefine()
        neuralScope.cancel()
    }

    private fun cancelPendingNeuralRefine() {
        decodeSequence.incrementAndGet()
        neuralRefineJob?.cancel()
        neuralRefineJob = null
    }

    /**
     * 后台异步触发 Stage-2 神经网络精排（18ms 极速合并防抖 + 令牌校验）：
     * - 连续打字时旧任务立即取消，绝不阻塞主线程按键；
     * - 双拼奇数半截音节跳过无效推理；
     * - 仅当展示文字或置信度真正变化时才触发顶栏微淡入与宿主同步，消除无意义的来回跳动。
     */
    private fun scheduleAsyncNeuralRefine(
        rawInput: String,
        stage1Chunks: List<Chunk>,
        options: EngineOptions
    ) {
        val seq = decodeSequence.incrementAndGet()
        neuralRefineJob?.cancel()
        if (!enableAsyncNeuralRefine || rawInput.length < 2 || stage1Chunks.isEmpty()) {
            return
        }
        if (options.pinyinScheme.isShuangpin && rawInput.length % 2 != 0) {
            return
        }
        neuralRefineJob = neuralScope.launch {
            delay(18L)
            if (decodeSequence.get() != seq) return@launch
            val refined = runCatching {
                engine.refineWithNeuralLm(rawInput, stage1Chunks, options)
            }.getOrNull() ?: return@launch

            if (decodeSequence.get() != seq) return@launch

            withContext(Dispatchers.Main.immediate) {
                val cur = _uiState.value
                if (decodeSequence.get() != seq ||
                    cur.rawInput != rawInput ||
                    cur.topBarMode !is TopBarMode.Staging
                ) {
                    return@withContext
                }
                val textChanged = cur.chunks.joinToString("") { it.text } !=
                    refined.chunks.joinToString("") { it.text }
                val visualChanged = textChanged ||
                    cur.chunks.size != refined.chunks.size ||
                    cur.chunks.indices.any { i -> cur.chunks[i].confidence != refined.chunks[i].confidence }

                val rev = if (visualChanged && refined.redecodedFromIndex != null) nextRev() else cur.refreshToken
                _uiState.update {
                    it.copy(
                        chunks = refined.chunks,
                        refreshedFromIndex = if (visualChanged) refined.redecodedFromIndex else null,
                        refreshToken = rev
                    )
                }
                if (visualChanged) {
                    syncComposingToHost(_uiState.value)
                }
            }
        }
    }

    private fun nextRev(): Long = revisionCounter.incrementAndGet()

    private fun currentEngineOptions(contextBefore: String = ""): EngineOptions {
        val s = settingsProvider()
        val state = _uiState.value
        val contextWindowChars = engine.preferredContextChars.coerceAtLeast(DEFAULT_CONTEXT_CHARS)
        val ctx = when {
            contextBefore.isNotEmpty() -> contextBefore
            !state.hasComposingContent || cachedContextBeforeCursor == null -> {
                val hostText = runCatching {
                    hostPort.getTextBeforeCursor(contextWindowChars + state.composedSentence.length)
                }.getOrDefault("")
                val composed = state.composedSentence
                // 兜底：某些宿主/测试桩不会把组合文本从 getTextBeforeCursor 中剔除。
                val committed = if (composed.isNotEmpty() && hostText.endsWith(composed)) {
                    hostText.dropLast(composed.length)
                } else {
                    hostText
                }
                committed.takeLast(contextWindowChars).also { cachedContextBeforeCursor = it }
            }

            else -> cachedContextBeforeCursor!!
        }
        return EngineOptions(
            pinyinScheme = s.pinyinScheme,
            contextBeforeCursor = ctx
        )
    }

    /**
     * 新编辑会话启动时调用（对应 `onStartInputView`）：
     * 支持接入 IME Subtype（中/英切换）、`EditorInfo.inputType`（数字/电话/密码/邮箱自动路由）
     * 以及英文句首自动大写（`autoCapitalizeEnglish`）。
     */
    fun onStartSession(
        imeAction: ImeActionType,
        resetDegraded: Boolean = true,
        inputModeOverride: InputMode? = null,
        initialKeyboardPage: KeyboardPage = KeyboardPage.ALPHA,
        isPasswordField: Boolean = false
    ) {
        cancelPendingNeuralRefine()
        cachedContextBeforeCursor = null
        engine.resetSession()
        isPasswordFieldSession = isPasswordField
        val settings = settingsProvider()
        _uiState.update { prev ->
            val targetMode = inputModeOverride ?: prev.inputMode
            val autoCap = targetMode == InputMode.ENGLISH &&
                !isPasswordField &&
                settings.autoCapitalizeEnglish &&
                shouldAutoCapitalizeBeforeCursor()
            prev.copy(
                rawInput = "",
                chunks = emptyList(),
                topBarMode = TopBarMode.Idle,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev()),
                refreshedFromIndex = null,
                inputMode = targetMode,
                shiftState = if (autoCap) ShiftState.ONCE else ShiftState.OFF,
                keyboardPage = initialKeyboardPage,
                imeAction = imeAction,
                inlineDegraded = if (resetDegraded) false else prev.inlineDegraded,
                degradedReason = if (resetDegraded) null else prev.degradedReason
            )
        }
    }

    /**
     * 响应系统切换 IME Subtype（如 `zh_CN` <-> `en_US`）。
     */
    fun onSubtypeInputModeChanged(targetMode: InputMode) {
        val state = _uiState.value
        if (state.inputMode == targetMode) return
        if (state.hasComposingContent) {
            commitSentenceInternal(state.composedSentence, state.chunks)
        }
        val settings = settingsProvider()
        val autoCap = targetMode == InputMode.ENGLISH &&
            !isPasswordFieldSession &&
            settings.autoCapitalizeEnglish &&
            shouldAutoCapitalizeBeforeCursor()
        _uiState.update {
            it.copy(
                inputMode = targetMode,
                shiftState = if (autoCap) ShiftState.ONCE else ShiftState.OFF
            )
        }
    }

    private fun shouldAutoCapitalizeBeforeCursor(): Boolean {
        val before = runCatching { hostPort.getTextBeforeCursor(8) }.getOrDefault("")
        if (before.isEmpty()) return true
        val trimmed = before.trimEnd(' ')
        if (trimmed.isEmpty()) return true
        val last = trimmed.last()
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    /**
     * 结束当前输入会话或切换焦点时清理缓冲区。
     */
    fun onResetBuffer(clearHostComposing: Boolean = true) {
        cancelPendingNeuralRefine()
        if (clearHostComposing) {
            hostPort.clearComposing()
        }
        engine.resetSession()
        cachedContextBeforeCursor = null
        _uiState.update {
            it.copy(
                rawInput = "",
                chunks = emptyList(),
                topBarMode = TopBarMode.Idle,
                refreshedFromIndex = null,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev())
            )
        }
    }

    /**
     * 供测试沙盒一键注入测试语料（模拟逐字连续输入后的完整待输出态）。
     */
    fun injectRawPinyinForDemo(pinyin: String) {
        val opts = currentEngineOptions()
        val allowSemi = opts.pinyinScheme.usesSemicolonKey
        val clean = pinyin.lowercase().filter { it in 'a'..'z' || (allowSemi && it == ';') }
        if (clean.isEmpty()) return
        val decoded = engine.decodeSentence(clean, emptyList(), opts)
        _uiState.update {
            it.copy(
                inputMode = InputMode.CHINESE,
                keyboardPage = KeyboardPage.ALPHA,
                rawInput = decoded.rawInput,
                chunks = decoded.chunks,
                topBarMode = if (decoded.chunks.isEmpty()) TopBarMode.Idle else TopBarMode.Staging,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev()),
                refreshedFromIndex = null
            )
        }
        syncComposingToHost(_uiState.value)
        scheduleAsyncNeuralRefine(decoded.rawInput, decoded.chunks, opts)
    }

    /**
     * 字母键输入处理。
     */
    fun onLetterInput(rawChar: Char) {
        val state = _uiState.value

        // 英文模式直接上屏
        if (state.inputMode == InputMode.ENGLISH && state.topBarMode !is TopBarMode.PinyinEdit) {
            val outChar = when (state.shiftState) {
                ShiftState.OFF -> rawChar.lowercaseChar()
                ShiftState.ONCE, ShiftState.CAPS_LOCK -> rawChar.uppercaseChar()
            }
            hostPort.commitText(outChar.toString())
            if (state.shiftState == ShiftState.ONCE) {
                _uiState.update { it.copy(shiftState = ShiftState.OFF) }
            }
            return
        }

        val lower = rawChar.lowercaseChar()

        // 原位拼音编辑态：向当前词块的原始拼音光标处插入字母并实时重解码
        val mode = state.topBarMode
        if (mode is TopBarMode.PinyinEdit) {
            val pos = mode.cursorPosition.coerceIn(0, mode.editingPinyin.length)
            val nextPinyin = buildString {
                append(mode.editingPinyin.substring(0, pos))
                append(lower)
                append(mode.editingPinyin.substring(pos))
            }
            applyInlinePinyinEdit(mode, nextPinyin, pos + 1)
            return
        }

        // 常规中文整句流式输入（Stage-1 极速同步 < 1.5ms + Stage-2 后台异步 GPT-2 精排）
        val nextRaw = state.rawInput + lower
        val opts = currentEngineOptions()
        val decoded = engine.decodeSentence(
            rawInput = nextRaw,
            previousChunks = state.chunks,
            options = opts
        )
        _uiState.update {
            it.copy(
                rawInput = decoded.rawInput,
                chunks = decoded.chunks,
                topBarMode = if (decoded.chunks.isEmpty()) TopBarMode.Idle else TopBarMode.Staging,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev()),
                refreshedFromIndex = null
            )
        }
        syncComposingToHost(_uiState.value)
        scheduleAsyncNeuralRefine(decoded.rawInput, decoded.chunks, opts)
    }

    /**
     * 数字或标点符号输入。
     * 若当前有待输出整句，先无缝提交整句再追加符号，保证连续输入流不断裂。
     */
    fun onSymbolInput(symbol: String) {
        val state = _uiState.value
        val settings = settingsProvider()
        if (state.hasComposingContent) {
            val sentence = state.composedSentence
            commitSentenceInternal(sentence + symbol, state.chunks)
        } else {
            val appendSpace = state.inputMode == InputMode.ENGLISH &&
                !isPasswordFieldSession &&
                settings.autoSpaceAfterEnglish &&
                symbol in setOf(",", ".", "!", "?", ";", ":")
            val out = if (appendSpace) "$symbol " else symbol
            hostPort.commitText(out)
            if (state.inputMode == InputMode.ENGLISH &&
                !isPasswordFieldSession &&
                settings.autoCapitalizeEnglish &&
                symbol in setOf(".", "!", "?")
            ) {
                _uiState.update {
                    if (it.shiftState == ShiftState.OFF) it.copy(shiftState = ShiftState.ONCE) else it
                }
            }
        }
    }

    /**
     * 空格键规则：
     * - 在待输出态（包含刚刚修改并锁定句中某词返回待输出态后）或选词态下，
     *   默认直接将**整句立刻上屏**并清空缓冲区，绝不卡光标在句中。
     * - 在原位拼音编辑态下，退出拼音编辑回到备选态以供最后一眼确认。
     * - 空缓冲区时直接输出空格（支持 Gboard 双击空格转句号）。
     */
    fun onSpacePressed(nowMs: Long = System.currentTimeMillis()) {
        val state = _uiState.value
        when (val mode = state.topBarMode) {
            is TopBarMode.PinyinEdit -> {
                _uiState.update {
                    it.copy(
                        topBarMode = TopBarMode.CandidateSelect(
                            chunkIndex = mode.chunkIndex.coerceIn(0, (it.chunks.lastIndex).coerceAtLeast(0)),
                            savedScrollIndex = mode.savedScrollIndex,
                            savedScrollOffset = mode.savedScrollOffset
                        )
                    )
                }
            }

            is TopBarMode.Staging, is TopBarMode.CandidateSelect -> {
                if (state.hasComposingContent) {
                    commitSentenceInternal(state.composedSentence, state.chunks)
                } else {
                    hostPort.commitText(" ")
                }
            }

            TopBarMode.Idle -> {
                val settings = settingsProvider()
                if (settings.doubleSpacePeriod &&
                    state.inputMode == InputMode.ENGLISH &&
                    nowMs - lastSpaceCommitTimeMs in 1..420
                ) {
                    hostPort.deleteSurroundingText(1, 0)
                    hostPort.commitText(". ")
                    lastSpaceCommitTimeMs = 0L
                } else {
                    hostPort.commitText(" ")
                    lastSpaceCommitTimeMs = nowMs
                }
            }
        }
    }

    /**
     * 退格键处理。
     */
    fun onBackspacePressed() {
        val state = _uiState.value
        when (val mode = state.topBarMode) {
            is TopBarMode.PinyinEdit -> {
                val pos = mode.cursorPosition.coerceIn(0, mode.editingPinyin.length)
                if (pos > 0) {
                    val nextPinyin = mode.editingPinyin.removeRange(pos - 1, pos)
                    applyInlinePinyinEdit(mode, nextPinyin, pos - 1)
                } else if (mode.editingPinyin.isEmpty()) {
                    onExitSelectionToStaging()
                }
            }

            is TopBarMode.CandidateSelect -> {
                // 选词态下按退格：平滑退回待输出态，避免误删整句
                onExitSelectionToStaging()
            }

            TopBarMode.Staging -> {
                if (state.rawInput.isNotEmpty()) {
                    val nextRaw = state.rawInput.dropLast(1)
                    if (nextRaw.isEmpty()) {
                        onResetBuffer(clearHostComposing = true)
                    } else {
                        val opts = currentEngineOptions()
                        val decoded = engine.decodeSentence(
                            rawInput = nextRaw,
                            previousChunks = state.chunks,
                            options = opts
                        )
                        _uiState.update {
                            it.copy(
                                rawInput = decoded.rawInput,
                                chunks = decoded.chunks,
                                topBarMode = if (decoded.chunks.isEmpty()) TopBarMode.Idle else TopBarMode.Staging,
                                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev()),
                                refreshedFromIndex = null
                            )
                        }
                        syncComposingToHost(_uiState.value)
                        scheduleAsyncNeuralRefine(decoded.rawInput, decoded.chunks, opts)
                    }
                } else {
                    hostPort.deleteSurroundingText(1, 0)
                }
            }

            TopBarMode.Idle -> {
                hostPort.deleteSurroundingText(1, 0)
            }
        }
    }

    /**
     * Gboard 风格退格键左滑手势：删除最后一个词块或删除光标前字符。
     */
    fun onBackspaceSwipeDeleteChunk() {
        if (!settingsProvider().deleteSwipeChunk) return
        val state = _uiState.value
        if (!state.hasComposingContent) {
            hostPort.deleteSurroundingText(2, 0)
            return
        }
        if (state.chunks.size <= 1) {
            onResetBuffer(clearHostComposing = true)
            return
        }
        val remainingChunks = state.chunks.dropLast(1)
        val nextRaw = remainingChunks.joinToString("") { it.rawPinyin }
        val decoded = engine.decodeSentence(
            rawInput = nextRaw,
            previousChunks = remainingChunks,
            options = currentEngineOptions()
        )
        _uiState.update {
            it.copy(
                rawInput = decoded.rawInput,
                chunks = decoded.chunks,
                topBarMode = if (decoded.chunks.isEmpty()) TopBarMode.Idle else TopBarMode.Staging,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev()),
                refreshedFromIndex = null
            )
        }
        syncComposingToHost(_uiState.value)
    }

    /**
     * Gboard 风格空格键左右滑动控制光标。
     */
    fun onSpacebarSwipeCursor(deltaSteps: Int) {
        if (!settingsProvider().spacebarCursorControl) return
        val state = _uiState.value
        if (state.topBarMode is TopBarMode.PinyinEdit) {
            onMovePinyinCursor(deltaSteps)
            return
        }
        if (!state.hasComposingContent && deltaSteps != 0) {
            hostPort.moveCursorBy(deltaSteps)
        }
    }

    /**
     * 回车 / 主操作键处理。
     */
    fun onEnterPressed() {
        val state = _uiState.value
        when (val mode = state.topBarMode) {
            is TopBarMode.PinyinEdit -> {
                // 确认拼音编辑，回到待输出态
                _uiState.update {
                    it.copy(
                        topBarMode = TopBarMode.Staging,
                        scrollDirective = ScrollDirective.KeepAnchor(
                            anchorChunkIndex = mode.chunkIndex,
                            savedScrollIndex = mode.savedScrollIndex,
                            savedScrollOffset = mode.savedScrollOffset,
                            revision = nextRev()
                        )
                    )
                }
            }

            is TopBarMode.Staging, is TopBarMode.CandidateSelect -> {
                if (state.hasComposingContent) {
                    // 中文输入法惯例：有预编辑时按回车将原始字母串上屏（快速输英文），避免打断流程
                    commitSentenceInternal(state.rawInput, emptyList())
                } else {
                    hostPort.performEditorAction(state.imeAction)
                }
            }

            TopBarMode.Idle -> {
                hostPort.performEditorAction(state.imeAction)
            }
        }
    }

    /**
     * Shift 键处理：
     * - 英文模式下切换 OFF -> ONCE -> CAPS_LOCK -> OFF
     * - 中文模式下：若缓冲区为空则快捷切换中英（与 Nova 桌面端保持一致）
     */
    fun onShiftPressed(isDoubleTap: Boolean = false) {
        val state = _uiState.value
        if (state.inputMode == InputMode.CHINESE && !state.hasComposingContent) {
            toggleInputMode()
            return
        }
        val nextShift = when {
            isDoubleTap -> ShiftState.CAPS_LOCK
            state.shiftState == ShiftState.OFF -> ShiftState.ONCE
            else -> ShiftState.OFF
        }
        _uiState.update { it.copy(shiftState = nextShift) }
    }

    fun toggleInputMode() {
        val state = _uiState.value
        if (state.hasComposingContent) {
            commitSentenceInternal(state.composedSentence, state.chunks)
        }
        _uiState.update {
            val next = if (it.inputMode == InputMode.CHINESE) InputMode.ENGLISH else InputMode.CHINESE
            it.copy(
                inputMode = next,
                shiftState = ShiftState.OFF,
                keyboardPage = KeyboardPage.ALPHA
            )
        }
    }

    fun setKeyboardPage(page: KeyboardPage) {
        _uiState.update { it.copy(keyboardPage = page) }
    }

    fun onTextEditMove(direction: CursorDirection, selecting: Boolean) {
        if (_uiState.value.hasComposingContent) {
            commitSentenceInternal(_uiState.value.composedSentence, _uiState.value.chunks)
        }
        hostPort.moveCursorDirection(direction, selecting)
    }

    fun onTextEditContextAction(action: TextContextAction) {
        if (_uiState.value.hasComposingContent) {
            commitSentenceInternal(_uiState.value.composedSentence, _uiState.value.chunks)
        }
        hostPort.performContextMenuAction(action)
    }

    fun onPasteClipboardText(text: String) {
        if (text.isEmpty()) return
        if (_uiState.value.hasComposingContent) {
            commitSentenceInternal(_uiState.value.composedSentence + text, _uiState.value.chunks)
        } else {
            hostPort.commitText(text)
        }
    }

    fun requestHideKeyboard() {
        hostPort.requestHideKeyboard()
    }

    // -------------------------------------------------------------------------
    // 44dp 单行顶栏核心交互：原地变形选词、锁词重算、边界微调、原位改拼音
    // -------------------------------------------------------------------------

    /**
     * 状态 A -> 状态 B：点击待输出区中的任意词块，原地切换为备选条。
     */
    fun onChunkClicked(
        chunkIndex: Int,
        savedScrollIndex: Int = 0,
        savedScrollOffset: Int = 0
    ) {
        val state = _uiState.value
        if (chunkIndex !in state.chunks.indices) return
        cancelPendingNeuralRefine()
        _uiState.update {
            it.copy(
                topBarMode = TopBarMode.CandidateSelect(
                    chunkIndex = chunkIndex,
                    savedScrollIndex = savedScrollIndex,
                    savedScrollOffset = savedScrollOffset
                )
            )
        }
    }

    /**
     * 状态 B -> 状态 A：点击左侧返回箭头，取消选词并保持原有滚动位置。
     */
    fun onExitSelectionToStaging() {
        val state = _uiState.value
        val (anchor, scrollIdx, scrollOff) = when (val mode = state.topBarMode) {
            is TopBarMode.CandidateSelect -> Triple(mode.chunkIndex, mode.savedScrollIndex, mode.savedScrollOffset)
            is TopBarMode.PinyinEdit -> Triple(mode.chunkIndex, mode.savedScrollIndex, mode.savedScrollOffset)
            else -> return
        }
        _uiState.update {
            it.copy(
                topBarMode = if (it.hasComposingContent) TopBarMode.Staging else TopBarMode.Idle,
                scrollDirective = ScrollDirective.KeepAnchor(
                    anchorChunkIndex = anchor,
                    savedScrollIndex = scrollIdx,
                    savedScrollOffset = scrollOff,
                    revision = nextRev()
                )
            )
        }
    }

    /**
     * 状态 B：点选某个备选词。
     * 1. 将当前词块标记为 `LOCKED`
     * 2. 调用引擎**仅对其右侧词块重新解码**
     * 3. 瞬间切回状态 A（待输出区）
     * 4. 通过 `ScrollDirective.KeepAnchor` 锁死左侧滚动偏移防跳动，仅右侧变化词块淡入刷新
     */
    fun onCandidateSelected(chosenText: String) {
        val state = _uiState.value
        val mode = state.topBarMode as? TopBarMode.CandidateSelect ?: return
        if (mode.chunkIndex !in state.chunks.indices) return

        val opts = currentEngineOptions()
        val result = engine.lockChunkAndRedecodeRight(
            rawInput = state.rawInput,
            currentChunks = state.chunks,
            chunkIndex = mode.chunkIndex,
            chosenText = chosenText,
            options = opts
        )
        val rev = nextRev()
        _uiState.update {
            it.copy(
                rawInput = result.rawInput,
                chunks = result.chunks,
                topBarMode = TopBarMode.Staging,
                scrollDirective = ScrollDirective.KeepAnchor(
                    anchorChunkIndex = mode.chunkIndex,
                    savedScrollIndex = mode.savedScrollIndex,
                    savedScrollOffset = mode.savedScrollOffset,
                    revision = rev
                ),
                refreshedFromIndex = result.redecodedFromIndex,
                refreshToken = rev
            )
        }
        syncComposingToHost(_uiState.value)
        scheduleAsyncNeuralRefine(result.rawInput, result.chunks, opts)
    }

    /**
     * 状态 B 精细纠错 1：再次点击左侧「原词胶囊」锚点，原地进入该词块的原始拼音字母编辑态。
     */
    fun onAnchorWordClicked() {
        val state = _uiState.value
        val mode = state.topBarMode as? TopBarMode.CandidateSelect ?: return
        val chunk = state.chunks.getOrNull(mode.chunkIndex) ?: return
        _uiState.update {
            it.copy(
                topBarMode = TopBarMode.PinyinEdit(
                    chunkIndex = mode.chunkIndex,
                    editingPinyin = chunk.rawPinyin,
                    cursorPosition = chunk.rawPinyin.length,
                    savedScrollIndex = mode.savedScrollIndex,
                    savedScrollOffset = mode.savedScrollOffset
                )
            )
        }
    }

    /**
     * 原位拼音编辑态：点击或左右微调拼音光标。
     */
    fun onSetPinyinCursor(position: Int) {
        val mode = _uiState.value.topBarMode as? TopBarMode.PinyinEdit ?: return
        _uiState.update {
            it.copy(
                topBarMode = mode.copy(cursorPosition = position.coerceIn(0, mode.editingPinyin.length))
            )
        }
    }

    fun onMovePinyinCursor(delta: Int) {
        val mode = _uiState.value.topBarMode as? TopBarMode.PinyinEdit ?: return
        onSetPinyinCursor(mode.cursorPosition + delta)
    }

    fun onExitPinyinEditToCandidates() {
        val state = _uiState.value
        val mode = state.topBarMode as? TopBarMode.PinyinEdit ?: return
        if (state.chunks.isEmpty()) {
            _uiState.update { it.copy(topBarMode = TopBarMode.Idle) }
        } else {
            _uiState.update {
                it.copy(
                    topBarMode = TopBarMode.CandidateSelect(
                        chunkIndex = mode.chunkIndex.coerceIn(0, state.chunks.lastIndex),
                        savedScrollIndex = mode.savedScrollIndex,
                        savedScrollOffset = mode.savedScrollOffset
                    )
                )
            }
        }
    }

    /**
     * 状态 B 精细纠错 2：调分词边界（左并一字 / 右拆一字）。
     */
    fun onAdjustBoundary(direction: BoundaryDirection) {
        val state = _uiState.value
        val mode = state.topBarMode as? TopBarMode.CandidateSelect ?: return
        val result = engine.adjustChunkBoundary(
            rawInput = state.rawInput,
            currentChunks = state.chunks,
            chunkIndex = mode.chunkIndex,
            direction = direction,
            options = currentEngineOptions()
        )
        if (!result.changed) return

        val rev = nextRev()
        _uiState.update {
            it.copy(
                rawInput = result.rawInput,
                chunks = result.chunks,
                topBarMode = mode.copy(chunkIndex = result.focusedChunkIndex),
                refreshedFromIndex = result.focusedChunkIndex,
                refreshToken = rev
            )
        }
        syncComposingToHost(_uiState.value)
    }

    /**
     * 长句溢出左边缘提示点击：平滑滚动定位到左侧隐藏的 `LOW_CONFIDENCE` 词块。
     */
    fun onOverflowLowConfidenceClicked(targetChunkIndex: Int) {
        val state = _uiState.value
        if (targetChunkIndex !in state.chunks.indices) return
        _uiState.update {
            it.copy(
                topBarMode = TopBarMode.Staging,
                scrollDirective = ScrollDirective.ScrollToChunk(
                    chunkIndex = targetChunkIndex,
                    revision = nextRev()
                )
            )
        }
    }

    // -------------------------------------------------------------------------
    // 正文光标联动（Inline Preedit）与受限宿主降级机制
    // -------------------------------------------------------------------------

    /**
     * 正文点击反推：宿主通知光标落在未上屏 composing 区间内相对偏移 `relativeOffset` 处，
     * 自动反推命中的词块并将 44dp 顶栏原地变形为该词块的选词态。
     */
    fun onInlineCursorTapped(relativeOffset: Int): Boolean {
        val state = _uiState.value
        if (!state.hasComposingContent || state.inlineDegraded) return false
        val hitIndex = state.findChunkIndexAtTextOffset(relativeOffset) ?: return false

        val rev = nextRev()
        _uiState.update {
            it.copy(
                topBarMode = TopBarMode.CandidateSelect(chunkIndex = hitIndex),
                scrollDirective = ScrollDirective.ScrollToChunk(
                    chunkIndex = hitIndex,
                    revision = rev
                )
            )
        }
        return true
    }

    /**
     * 检测到宿主 App 剥离 Span、不返回有效 composing 区间、或在点击正文时强行提交了预编辑文本。
     * 无缝降级为仅依赖 44dp 顶栏待输出区完成全部校对与上屏操作，绝不崩溃或死循环。
     *
     * @param hostAlreadyCommittedText 若为 true，说明宿主已把刚才的预编辑文字硬性写入正文，
     *        此时立即清空本地缓冲区避免后续按空格二次重复上屏；若为 false（如仅剥离 Span
     *        或忽略 composing 区间），则完整保留本地词块，继续在 44dp 顶栏校对并上屏。
     */
    fun onInlineDegraded(
        reason: String,
        hostAlreadyCommittedText: Boolean
    ) {
        if (hostAlreadyCommittedText) {
            engine.resetSession()
            _uiState.update {
                it.copy(
                    rawInput = "",
                    chunks = emptyList(),
                    topBarMode = TopBarMode.Idle,
                    refreshedFromIndex = null,
                    inlineDegraded = true,
                    degradedReason = reason
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    inlineDegraded = true,
                    degradedReason = reason
                )
            }
        }
    }

    fun clearDegradedStateForTesting() {
        _uiState.update { it.copy(inlineDegraded = false, degradedReason = null) }
    }

    // -------------------------------------------------------------------------
    // 内部辅助
    // -------------------------------------------------------------------------

    private fun applyInlinePinyinEdit(
        mode: TopBarMode.PinyinEdit,
        nextPinyin: String,
        nextCursor: Int
    ) {
        val state = _uiState.value
        val result = engine.editChunkRawPinyin(
            rawInput = state.rawInput,
            currentChunks = state.chunks,
            chunkIndex = mode.chunkIndex,
            newRawPinyin = nextPinyin,
            options = currentEngineOptions()
        )
        val rev = nextRev()
        if (result.chunks.isEmpty()) {
            onResetBuffer(clearHostComposing = true)
            return
        }

        val focusedChunk = result.chunks.getOrNull(result.focusedChunkIndex)
        val syncedPinyin = focusedChunk?.rawPinyin ?: nextPinyin
        _uiState.update {
            it.copy(
                rawInput = result.rawInput,
                chunks = result.chunks,
                topBarMode = mode.copy(
                    chunkIndex = result.focusedChunkIndex,
                    editingPinyin = syncedPinyin,
                    cursorPosition = nextCursor.coerceIn(0, syncedPinyin.length)
                ),
                refreshedFromIndex = result.focusedChunkIndex,
                refreshToken = rev
            )
        }
        syncComposingToHost(_uiState.value)
    }

    private fun commitSentenceInternal(text: String, chunks: List<Chunk>) {
        cancelPendingNeuralRefine()
        if (text.isNotEmpty()) {
            hostPort.commitText(text)
            if (!isPasswordFieldSession) {
                engine.onCommitSentence(text, chunks, currentEngineOptions())
            }
        }
        engine.resetSession()
        cachedContextBeforeCursor = null
        _uiState.update {
            it.copy(
                rawInput = "",
                chunks = emptyList(),
                topBarMode = TopBarMode.Idle,
                refreshedFromIndex = null,
                scrollDirective = ScrollDirective.AutoScrollToEnd(nextRev())
            )
        }
    }

    private fun syncComposingToHost(state: ImeUiState) {
        val settings = settingsProvider()
        if (isPasswordFieldSession || !settings.inlinePreeditEnabled || state.inlineDegraded) {
            return
        }
        if (state.chunks.isEmpty()) {
            hostPort.clearComposing()
        } else {
            hostPort.setComposingChunks(state.chunks, enableSpans = settings.inlineConfidenceSpans)
        }
    }

    private companion object {
        /** 默认上下文字符数下限，与电脑端 `nova_lm/context: 30` 对齐；`bpe_v3` 由 `engine.preferredContextChars` 动态扩展至 180。 */
        const val DEFAULT_CONTEXT_CHARS = 30
    }
}
