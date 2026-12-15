package com.novaime.android.service

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.text.Spanned
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.novaime.android.MainActivity
import com.novaime.android.engine.NeuralModelManager
import com.novaime.android.engine.NovaEngineBridge
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.model.Chunk
import com.novaime.android.model.CursorDirection
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage
import com.novaime.android.model.TextContextAction
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.ThemeMode
import com.novaime.android.state.ClipboardHistoryStore
import com.novaime.android.state.ImeHostPort
import com.novaime.android.state.InlinePreeditRenderer
import com.novaime.android.state.InlineSpanPalette
import com.novaime.android.state.NovaImeStateMachine
import com.novaime.android.ui.keyboard.NovaKeyboardSurface
import com.novaime.android.ui.theme.NovaImeTheme
import com.novaime.android.ui.topbar.RAW_KEYSTROKE_BAR_HEIGHT_DP
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Nova 星语输入法 Android 系统 IME 服务（v0.3）。
 *
 * 关键升级：
 * 1. **彻底修复 Android 15 底部系统按键重叠问题**：显式启用 edge-to-edge 并通过 `ViewCompat.setOnApplyWindowInsetsListener`
 *    实时读取系统底部 `navigationBars` 精确高度（兼容 Android 15 / ColorOS / HyperOS 原生左下 `v` + 手势条 + 右下 `🌐`），
 *    确保键盘底行按键 100% 位于原生底部栏之上，与 Gboard 严丝合缝一致。
 * 2. **内置真神经网络（`ggml` + `gpt2.gguf` `TreeLM`）**：后台 IO 线程自动准备并加载基础 GPT-2 模型，
 *    叠加 142k 词库 + 35k Bigram + 持久化词库自学习。
 */
class NovaInputMethodService : InputMethodService() {

    private val imeLifecycleOwner = ComposeImeLifecycleOwner()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var settingsRepo: NovaSettingsRepository
    private lateinit var lexiconStore: NovaLexiconStore
    private lateinit var modelManager: NeuralModelManager
    private lateinit var clipboardStore: ClipboardHistoryStore
    private lateinit var engine: NovaEngineBridge
    private lateinit var stateMachine: NovaImeStateMachine

    private val navBarBottomPx = mutableIntStateOf(0)
    private val safeInsetLeftPx = mutableIntStateOf(0)
    private val safeInsetRightPx = mutableIntStateOf(0)
    private var rootContainerView: View? = null
    private val floatingCardWindowRect = Rect()

    private var expectedComposingText: String = ""
    private var lastSyncedAtMs: Long = 0L
    private var pendingInternalUpdates: Int = 0
    private var currentImeActionRaw: Int = EditorInfo.IME_ACTION_UNSPECIFIED
    private var currentInputTypeRaw: Int = InputType.TYPE_NULL

    private val hostPort = object : ImeHostPort {
        override fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean) {
            val ic = currentInputConnection ?: return
            val palette = InlineSpanPalette(
                rewrittenBgArgb = 0x336D5E9E,
                lowConfidenceBgArgb = 0x38D96B27,
                lowConfidenceLineArgb = 0xFFD96B27.toInt(),
                lockedTintArgb = 0x162E6B5E
            )
            val text = InlinePreeditRenderer.buildComposingSpannable(
                chunks = chunks,
                palette = palette,
                enableSpans = enableSpans
            )
            expectedComposingText = text.toString()
            lastSyncedAtMs = System.currentTimeMillis()
            pendingInternalUpdates++
            val accepted = ic.setComposingText(text, 1)
            if (!accepted) {
                pendingInternalUpdates = (pendingInternalUpdates - 1).coerceAtLeast(0)
                stateMachine.onInlineDegraded(
                    reason = "宿主拒绝 setComposingText，已退化为 44dp 顶栏独立模式",
                    hostAlreadyCommittedText = false
                )
            }
        }

        override fun clearComposing() {
            val ic = currentInputConnection ?: return
            if (expectedComposingText.isNotEmpty()) {
                expectedComposingText = ""
                lastSyncedAtMs = System.currentTimeMillis()
                pendingInternalUpdates++
                ic.setComposingText("", 1)
            }
            ic.finishComposingText()
        }

        override fun commitText(text: String) {
            val ic = currentInputConnection ?: return
            expectedComposingText = ""
            lastSyncedAtMs = System.currentTimeMillis()
            pendingInternalUpdates++
            ic.commitText(text, 1)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
            val ic = currentInputConnection ?: return
            ic.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun moveCursorBy(deltaChars: Int) {
            val ic = currentInputConnection ?: return
            val keyCode = if (deltaChars < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            repeat(kotlin.math.abs(deltaChars)) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }

        override fun moveCursorDirection(direction: CursorDirection, selecting: Boolean) {
            val ic = currentInputConnection ?: return
            val keyCode = when (direction) {
                CursorDirection.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
                CursorDirection.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                CursorDirection.UP -> KeyEvent.KEYCODE_DPAD_UP
                CursorDirection.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                CursorDirection.LINE_START -> KeyEvent.KEYCODE_MOVE_HOME
                CursorDirection.LINE_END -> KeyEvent.KEYCODE_MOVE_END
            }
            val meta = if (selecting) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
            val now = android.os.SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
        }

        override fun performContextMenuAction(action: TextContextAction) {
            val ic = currentInputConnection ?: return
            val id = when (action) {
                TextContextAction.SELECT_ALL -> android.R.id.selectAll
                TextContextAction.CUT -> android.R.id.cut
                TextContextAction.COPY -> android.R.id.copy
                TextContextAction.PASTE -> android.R.id.paste
            }
            ic.performContextMenuAction(id)
            if (action == TextContextAction.COPY || action == TextContextAction.CUT) {
                if (settingsRepo.settings.value.clipboardHistoryEnabled) {
                    clipboardStore.captureCurrentSystemClip(enabled = true)
                }
            }
        }

        override fun getTextBeforeCursor(maxChars: Int): String {
            val ic = currentInputConnection ?: return ""
            return runCatching {
                ic.getTextBeforeCursor(maxChars, 0)?.toString().orEmpty()
            }.getOrDefault("")
        }

        override fun performEditorAction(action: ImeActionType) {
            val ic = currentInputConnection ?: return
            val noEnterAction = (currentImeActionRaw and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
            val isMultiLine = (currentInputTypeRaw and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            val actionId = currentImeActionRaw and EditorInfo.IME_MASK_ACTION

            // 默认换行逻辑（对齐 Gboard / Android IME 规范）：
            // QQ、微信、备忘录等多行聊天框会携带 IME_FLAG_NO_ENTER_ACTION 或 TYPE_TEXT_FLAG_MULTI_LINE，
            // 此时绝不调用 performEditorAction(IME_ACTION_DONE)（否则系统会直接收起键盘），而是直接插入换行符！
            if (action == ImeActionType.ENTER || noEnterAction) {
                if (isMultiLine || noEnterAction) {
                    ic.commitText("\n", 1)
                } else {
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                }
                return
            }

            val handled = if (actionId != EditorInfo.IME_ACTION_NONE &&
                actionId != EditorInfo.IME_ACTION_UNSPECIFIED
            ) {
                ic.performEditorAction(actionId)
            } else {
                false
            }
            if (!handled) {
                ic.commitText("\n", 1)
            }
        }

        override fun requestHideKeyboard() {
            requestHideSelf(0)
        }
    }

    override fun onCreate() {
        super.onCreate()
        settingsRepo = NovaSettingsRepository.getInstance(this)
        lexiconStore = NovaLexiconStore.getInstance(this)
        modelManager = NeuralModelManager.getInstance(this)
        clipboardStore = ClipboardHistoryStore.getInstance(this)
        // 严格遵守用户剪贴板历史开关，绝不在关闭时擅自监听剪贴板
        clipboardStore.setHistoryEnabled(settingsRepo.settings.value.clipboardHistoryEnabled)
        engine = NovaSentenceEngine(lexiconStore, modelManager.neuralLm)
        stateMachine = NovaImeStateMachine(
            engine = engine,
            hostPort = hostPort,
            settingsProvider = { settingsRepo.settings.value }
        )
        // 后台异步预热 191k 词库与内置基础 GPT-2 神经语言模型，同时实时同步剪贴板监听开关
        serviceScope.launch { lexiconStore.ensureLoaded() }
        serviceScope.launch {
            settingsRepo.settings.collect { s ->
                clipboardStore.setHistoryEnabled(s.clipboardHistoryEnabled)
            }
        }
        // 仅在「空闲 <-> 输入中」边界切换顶部 22dp 原始码槽位的点击穿透属性，不触发键盘物理高度变化
        serviceScope.launch(Dispatchers.Main) {
            stateMachine.uiState
                .map { it.hasComposingContent && it.chunks.isNotEmpty() }
                .distinctUntilChanged()
                .collect {
                    rootContainerView?.requestLayout()
                }
        }
        modelManager.ensureInitializedAsync()
        imeLifecycleOwner.onCreate()
    }

    override fun onCreateInputView(): View {
        val decorView = window?.window?.decorView
        imeLifecycleOwner.attachToView(decorView)

        // Android 15 (targetSdk 35) 强制 edge-to-edge，我们显式声明并精确采集 navigationBars 底部高度，
        // 把底部键行严格抬升到系统原生「v / 手势条 / 🌐」区域上方！
        window?.window?.let { win ->
            runCatching {
                WindowCompat.setDecorFitsSystemWindows(win, false)
            }
        }

        val container = FrameLayout(this)
        rootContainerView = container
        imeLifecycleOwner.attachToView(container)

        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val gestureInsets = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
            val cutoutInsets = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val effectiveBottom = maxOf(navInsets.bottom, gestureInsets.bottom)
            val effectiveLeft = maxOf(navInsets.left, cutoutInsets.left)
            val effectiveRight = maxOf(navInsets.right, cutoutInsets.right)
            if (effectiveBottom != navBarBottomPx.intValue) {
                navBarBottomPx.intValue = effectiveBottom
            }
            if (effectiveLeft != safeInsetLeftPx.intValue) {
                safeInsetLeftPx.intValue = effectiveLeft
            }
            if (effectiveRight != safeInsetRightPx.intValue) {
                safeInsetRightPx.intValue = effectiveRight
            }
            insets
        }

        val composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            imeLifecycleOwner.attachToView(this)
            setContent {
                val settings by settingsRepo.settings.collectAsState()
                val uiState by stateMachine.uiState.collectAsState()
                val density = LocalDensity.current
                val darkTheme = when (settings.themeMode) {
                    ThemeMode.SYSTEM -> isSystemInDarkTheme()
                    ThemeMode.LIGHT -> false
                    ThemeMode.DARK -> true
                }

                // 若系统在 Android 15 IME 窗口中尚未回报 navigationBars 像素，按安全最低值保底（避免首帧重叠）
                val reportedBottomDp = with(density) { navBarBottomPx.intValue.toDp() }
                val safeBottomInsetDp = if (reportedBottomDp > 0.dp) {
                    reportedBottomDp
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    44.dp
                } else {
                    0.dp
                }
                val safeLeftInsetDp = with(density) { safeInsetLeftPx.intValue.toDp() }
                val safeRightInsetDp = with(density) { safeInsetRightPx.intValue.toDp() }

                NovaImeTheme(
                    themeMode = settings.themeMode,
                    dynamicColor = settings.dynamicColor
                ) {
                    val navBgArgb = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
                    LaunchedEffect(navBgArgb, darkTheme) {
                        runCatching {
                            window?.window?.let { win ->
                                @Suppress("DEPRECATION")
                                win.navigationBarColor = android.graphics.Color.TRANSPARENT
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    win.isNavigationBarContrastEnforced = false
                                }
                                WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars = !darkTheme
                            }
                        }
                    }

                    NovaKeyboardSurface(
                        uiState = uiState,
                        settings = settings,
                        settingsRepo = settingsRepo,
                        clipboardStore = clipboardStore,
                        stateMachine = stateMachine,
                        systemBottomInsetDp = safeBottomInsetDp,
                        systemLeftInsetDp = safeLeftInsetDp,
                        systemRightInsetDp = safeRightInsetDp,
                        allowFloatingWindow = true,
                        onFloatingBoundsChanged = { left, top, right, bottom ->
                            val changed = floatingCardWindowRect.left != left ||
                                floatingCardWindowRect.top != top ||
                                floatingCardWindowRect.right != right ||
                                floatingCardWindowRect.bottom != bottom
                            if (changed) {
                                floatingCardWindowRect.set(left, top, right, bottom)
                                // 刷新 IME 可触摸区域，保证悬浮键盘外的透明区域完美穿透点击到宿主 App！
                                rootContainerView?.requestLayout()
                            }
                        },
                        onPerformHaptic = { performConfiguredFeedback(isDeleteOrSpecial = it) },
                        onToggleOneHanded = {
                            settingsRepo.update { current ->
                                val next = when (current.oneHandedMode) {
                                    OneHandedMode.OFF -> OneHandedMode.RIGHT
                                    OneHandedMode.RIGHT -> OneHandedMode.LEFT
                                    OneHandedMode.LEFT -> OneHandedMode.OFF
                                }
                                current.copy(oneHandedMode = next, floatingMode = false)
                            }
                        },
                        onSaveCustomGeometry = { heightDp, bottomOffsetDp ->
                            settingsRepo.update { current ->
                                current.copy(
                                    keyboardHeightDp = heightDp,
                                    keyboardBottomOffsetDp = bottomOffsetDp
                                )
                            }
                        },
                        onOpenFullSettings = {
                            val intent = Intent(this@NovaInputMethodService, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                putExtra(MainActivity.EXTRA_OPEN_SETTINGS_TAB, true)
                            }
                            startActivity(intent)
                        }
                    )
                }
            }
        }

        container.addView(composeView)
        ViewCompat.requestApplyInsets(container)
        return container
    }

    override fun onEvaluateFullscreenMode(): Boolean {
        // 禁用老式全屏提取框（与 Gboard 对齐）：横屏正常停靠或悬浮模式下都能直接看到宿主 App 正文，绝不遮挡聊天界面！
        return false
    }

    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        if (outInsets == null) return
        val isFloating = ::settingsRepo.isInitialized && settingsRepo.settings.value.floatingMode
        if (isFloating && !floatingCardWindowRect.isEmpty) {
            val decorHeight = window?.window?.decorView?.height ?: 0
            if (decorHeight > 0) {
                outInsets.contentTopInsets = decorHeight
                outInsets.visibleTopInsets = decorHeight
            }
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.set(floatingCardWindowRect)
        } else {
            // 停靠模式：把顶部恒定 22dp 原始码槽位排除在宿主内容区之外（与 Gboard 顶栏拼音条完全一致）：
            // 1. 键盘物理高度与宿主 App 布局 0px 变化，彻底杜绝打字颤动；
            // 2. 空闲时该 22dp 透明槽位自动点击穿透给宿主 App，输入时立即可点击纠错！
            val rawSlotPx = (RAW_KEYSTROKE_BAR_HEIGHT_DP * resources.displayMetrics.density).roundToInt()
            outInsets.contentTopInsets += rawSlotPx
            outInsets.visibleTopInsets += rawSlotPx
            val hasRawBar = ::stateMachine.isInitialized &&
                stateMachine.uiState.value.hasComposingContent &&
                stateMachine.uiState.value.chunks.isNotEmpty()
            outInsets.touchableInsets = if (hasRawBar) {
                Insets.TOUCHABLE_INSETS_FRAME
            } else {
                Insets.TOUCHABLE_INSETS_CONTENT
            }
        }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        imeLifecycleOwner.attachToView(window?.window?.decorView)
        imeLifecycleOwner.onResume()
        rootContainerView?.let { ViewCompat.requestApplyInsets(it) }
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        imeLifecycleOwner.onPause()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        imeLifecycleOwner.attachToView(window?.window?.decorView)
        imeLifecycleOwner.onResume()
        rootContainerView?.let { ViewCompat.requestApplyInsets(it) }

        currentImeActionRaw = info?.imeOptions ?: EditorInfo.IME_ACTION_UNSPECIFIED
        currentInputTypeRaw = info?.inputType ?: InputType.TYPE_NULL
        expectedComposingText = ""
        pendingInternalUpdates = 0

        val mappedAction = mapEditorAction(info)
        val routing = resolveInputFieldRouting(
            inputType = currentInputTypeRaw,
            subtypeLocale = currentSubtypeLocale()
        )
        stateMachine.onStartSession(
            imeAction = mappedAction,
            resetDegraded = true,
            inputModeOverride = routing.inputModeOverride,
            initialKeyboardPage = routing.initialPage,
            isPasswordField = routing.isPassword
        )
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        val locale = newSubtype?.locale.orEmpty()
        if (locale.startsWith("en", ignoreCase = true)) {
            stateMachine.onSubtypeInputModeChanged(InputMode.ENGLISH)
        } else if (locale.startsWith("zh", ignoreCase = true)) {
            stateMachine.onSubtypeInputModeChanged(InputMode.CHINESE)
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        // 隐藏键盘或离开输入框前显式结束宿主 composing 区间，防止残留悬空下划线/脏预编辑文本
        if (expectedComposingText.isNotEmpty() || stateMachine.uiState.value.hasComposingContent) {
            runCatching { currentInputConnection?.finishComposingText() }
        }
        expectedComposingText = ""
        pendingInternalUpdates = 0
        stateMachine.onResetBuffer(clearHostComposing = false)
    }

    private fun currentSubtypeLocale(): String {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return ""
        return runCatching { imm.currentInputMethodSubtype?.locale.orEmpty() }.getOrDefault("")
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd
        )

        val state = stateMachine.uiState.value
        val settings = settingsRepo.settings.value
        if (!state.hasComposingContent || !settings.inlinePreeditEnabled || state.inlineDegraded) {
            pendingInternalUpdates = 0
            return
        }

        val isRecentInternalEcho = pendingInternalUpdates > 0 &&
            (System.currentTimeMillis() - lastSyncedAtMs) < 180L

        if (isRecentInternalEcho) {
            pendingInternalUpdates--
            if (candidatesStart < 0 || candidatesEnd <= candidatesStart) {
                stateMachine.onInlineDegraded(
                    reason = "宿主未返回有效 composing 区间，已降级为 44dp 顶栏模式",
                    hostAlreadyCommittedText = false
                )
            } else if (settings.inlineConfidenceSpans && detectSpanStrippedByHost()) {
                stateMachine.onInlineDegraded(
                    reason = "检测到宿主剥离了内联 Span，已静默退化为 44dp 顶栏模式",
                    hostAlreadyCommittedText = false
                )
            }
            return
        }

        if (candidatesStart < 0 || candidatesEnd <= candidatesStart) {
            val committedAlready = checkIfHostAlreadyCommitted(expectedComposingText)
            expectedComposingText = ""
            stateMachine.onInlineDegraded(
                reason = if (committedAlready) {
                    "宿主在点击正文时强行提交了预编辑文本，已清理缓冲区防重复"
                } else {
                    "宿主丢失了 composing 区间，已无缝切换至 44dp 顶栏独立校对"
                },
                hostAlreadyCommittedText = committedAlready
            )
            return
        }

        if (newSelStart == newSelEnd && newSelStart in candidatesStart..candidatesEnd) {
            val relativeOffset = newSelStart - candidatesStart
            if (relativeOffset < (candidatesEnd - candidatesStart)) {
                stateMachine.onInlineCursorTapped(relativeOffset)
            }
        } else if (newSelStart < candidatesStart || newSelStart > candidatesEnd) {
            stateMachine.onResetBuffer(clearHostComposing = true)
        }
    }

    override fun onDestroy() {
        clipboardStore.stopListening()
        stateMachine.close()
        serviceScope.cancel()
        imeLifecycleOwner.onDestroy()
        super.onDestroy()
    }

    private fun detectSpanStrippedByHost(): Boolean {
        val ic = currentInputConnection ?: return false
        val extracted = runCatching {
            ic.getExtractedText(ExtractedTextRequest().apply { flags = 0 }, 0)
        }.getOrNull() ?: return false
        val text = extracted.text ?: return false
        if (expectedComposingText.isEmpty() || !text.toString().contains(expectedComposingText)) {
            return false
        }
        if (text !is Spanned) return true
        val spans = text.getSpans(0, text.length, Any::class.java)
        return spans.isNullOrEmpty()
    }

    private fun checkIfHostAlreadyCommitted(expected: String): Boolean {
        if (expected.isEmpty()) return false
        val ic = currentInputConnection ?: return false
        val before = ic.getTextBeforeCursor(expected.length + 4, 0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(expected.length + 4, 0)?.toString().orEmpty()
        return (before + after).contains(expected)
    }

    private fun mapEditorAction(info: EditorInfo?): ImeActionType {
        if (info == null) return ImeActionType.ENTER
        val imeOptions = info.imeOptions
        val inputType = info.inputType
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (noEnterAction) {
            return ImeActionType.ENTER
        }
        return when (imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEND -> ImeActionType.SEND
            EditorInfo.IME_ACTION_SEARCH -> ImeActionType.SEARCH
            EditorInfo.IME_ACTION_DONE -> if (isMultiLine) ImeActionType.ENTER else ImeActionType.DONE
            EditorInfo.IME_ACTION_NEXT -> ImeActionType.NEXT
            EditorInfo.IME_ACTION_GO -> ImeActionType.GO
            else -> ImeActionType.ENTER
        }
    }

    private fun performConfiguredFeedback(isDeleteOrSpecial: Boolean) {
        val settings = settingsRepo.settings.value
        if (settings.hapticFeedback) {
            val duration = settings.hapticDurationMs.toLong().coerceIn(5L, 60L)
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val amplitude = if (isDeleteOrSpecial) 105 else 75
                vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude))
            }
        }
        if (settings.soundOnKeypress && settings.soundVolumePercent > 0) {
            val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val volume = settings.soundVolumePercent / 100f
            val effect = if (isDeleteOrSpecial) {
                AudioManager.FX_KEYPRESS_DELETE
            } else {
                AudioManager.FX_KEYPRESS_STANDARD
            }
            audio?.playSoundEffect(effect, volume)
        }
    }

    internal data class InputFieldRouting(
        val inputModeOverride: InputMode?,
        val initialPage: KeyboardPage,
        val isPassword: Boolean
    )

    companion object {
        /**
         * 纯函数映射 `EditorInfo.inputType` 与 IME Subtype locale：
         * - 数字/电话/日期框自动打开九宫格数字键盘；
         * - 密码/邮箱/URL 框自动切英文模式（密码框额外禁用中文预编辑与词库自学习）；
         * - 系统 Subtype 为 `en_*` 时默认英文、`zh_*` 时默认中文。
         */
        internal fun resolveInputFieldRouting(
            inputType: Int,
            subtypeLocale: String
        ): InputFieldRouting {
            val typeClass = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION

            if (typeClass == InputType.TYPE_CLASS_NUMBER ||
                typeClass == InputType.TYPE_CLASS_PHONE ||
                typeClass == InputType.TYPE_CLASS_DATETIME
            ) {
                return InputFieldRouting(
                    inputModeOverride = InputMode.ENGLISH,
                    initialPage = KeyboardPage.NUMPAD,
                    isPassword = variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                )
            }

            if (typeClass == InputType.TYPE_CLASS_TEXT) {
                val isPassword = variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                if (isPassword) {
                    return InputFieldRouting(
                        inputModeOverride = InputMode.ENGLISH,
                        initialPage = KeyboardPage.ALPHA,
                        isPassword = true
                    )
                }
                val isAsciiField = variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_URI
                if (isAsciiField) {
                    return InputFieldRouting(
                        inputModeOverride = InputMode.ENGLISH,
                        initialPage = KeyboardPage.ALPHA,
                        isPassword = false
                    )
                }
            }

            val subtypeMode = when {
                subtypeLocale.startsWith("en", ignoreCase = true) -> InputMode.ENGLISH
                subtypeLocale.startsWith("zh", ignoreCase = true) -> InputMode.CHINESE
                else -> null
            }
            return InputFieldRouting(
                inputModeOverride = subtypeMode,
                initialPage = KeyboardPage.ALPHA,
                isPassword = false
            )
        }
    }
}
