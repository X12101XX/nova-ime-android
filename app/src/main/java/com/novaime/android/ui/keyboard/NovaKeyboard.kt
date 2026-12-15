package com.novaime.android.ui.keyboard

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.KeyboardCapslock
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.North
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SpaceBar
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.novaime.android.engine.ShuangpinTable
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.ImeUiState
import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage
import com.novaime.android.model.ShiftState
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.PinyinScheme
import com.novaime.android.settings.ToolbarAction
import com.novaime.android.state.ClipboardHistoryStore
import com.novaime.android.state.NovaImeStateMachine
import com.novaime.android.ui.topbar.NovaTopBar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 统一消除 Android 默认文字上下多余 fontPadding 的紧凑排版样式，
 * 确保键帽字母、双拼提示、数字键与符号键在所有字号与高度下均严格视觉居中。
 */
private val CompactKeyTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both
    )
)

/**
 * Nova 星语输入法完整键盘面板：
 * - 精准避让 Android 15 系统原生底部导航/收起栏（`systemBottomInsetDp`）与横屏挖孔屏对称左右安全区。
 * - 支持 Gboard 同款「真悬浮窗口模式（Floating Mode）」：横竖屏均可自由拖拽位置与缩放尺寸，外部区域自动点击穿透宿主 App。
 * - 极速渲染架构：键区与 `ImeUiState` 词块流彻底解耦，连续打字时 26 字母键零重组；零 IPC 平面气泡支持长按高亮与拖拽取消。
 */
@Composable
fun NovaKeyboardSurface(
    uiState: ImeUiState,
    settings: NovaSettings,
    stateMachine: NovaImeStateMachine,
    onPerformHaptic: (isSpecial: Boolean) -> Unit,
    onToggleOneHanded: () -> Unit,
    onSaveCustomGeometry: (heightDp: Float, bottomOffsetDp: Float) -> Unit,
    onOpenFullSettings: () -> Unit,
    settingsRepo: NovaSettingsRepository? = null,
    clipboardStore: ClipboardHistoryStore? = null,
    systemBottomInsetDp: Dp = 0.dp,
    systemLeftInsetDp: Dp = 0.dp,
    systemRightInsetDp: Dp = 0.dp,
    allowFloatingWindow: Boolean = false,
    onFloatingBoundsChanged: ((left: Int, top: Int, right: Int, bottom: Int) -> Unit)? = null,
    initialResizeMode: Boolean = false,
    onResizeModeChanged: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useFloating = settings.floatingMode && allowFloatingWindow

    var isResizing by remember(initialResizeMode) { mutableStateOf(initialResizeMode) }
    var draftHeightDp by remember(settings.keyboardHeightDp) {
        mutableFloatStateOf(settings.keyboardHeightDp)
    }
    var draftBottomOffsetDp by remember(settings.keyboardBottomOffsetDp) {
        mutableFloatStateOf(settings.keyboardBottomOffsetDp)
    }

    // 悬浮模式拖拽/缩放本地草稿（拖动中零磁盘写入，松手瞬间持久化）
    var draftFloatingWidthDp by remember(settings.floatingWidthDp) {
        mutableFloatStateOf(settings.floatingWidthDp)
    }
    var draftFloatingHeightDp by remember(settings.floatingHeightDp) {
        mutableFloatStateOf(settings.floatingHeightDp)
    }
    var draftFloatingXFrac by remember(settings.floatingOffsetXFraction) {
        mutableFloatStateOf(settings.floatingOffsetXFraction)
    }
    var draftFloatingYDp by remember(settings.floatingOffsetYDp) {
        mutableFloatStateOf(settings.floatingOffsetYDp)
    }

    val safeScreenWidthDp = (config.screenWidthDp - systemLeftInsetDp.value - systemRightInsetDp.value - 12f)
        .coerceAtLeast(NovaSettings.MIN_FLOATING_WIDTH_DP)
    val floatingMaxWidthDp = minOf(NovaSettings.MAX_FLOATING_WIDTH_DP, safeScreenWidthDp)
    val effectiveFloatingWidthDp = draftFloatingWidthDp.coerceIn(NovaSettings.MIN_FLOATING_WIDTH_DP, floatingMaxWidthDp)

    val activeTotalHeightDp = when {
        useFloating -> draftFloatingHeightDp.coerceIn(
            NovaSettings.MIN_FLOATING_HEIGHT_DP,
            if (isLandscape) minOf(NovaSettings.MAX_FLOATING_HEIGHT_DP, config.screenHeightDp * 0.62f)
            else NovaSettings.MAX_FLOATING_HEIGHT_DP
        )
        isLandscape -> (config.screenHeightDp * 0.45f).coerceIn(184f, 224f)
        else -> (if (isResizing) draftHeightDp else settings.keyboardHeightDp)
            .coerceIn(NovaSettings.MIN_KEYBOARD_HEIGHT_DP, NovaSettings.MAX_KEYBOARD_HEIGHT_DP)
    }
    val activeBottomOffsetDp = if (isLandscape || useFloating) {
        0f
    } else {
        (if (isResizing) draftBottomOffsetDp else settings.keyboardBottomOffsetDp)
            .coerceIn(0f, NovaSettings.MAX_BOTTOM_OFFSET_DP)
    }

    // 停靠横屏对称挖孔安全区：取左右最大 inset 对称留白，彻底消除挖孔屏导致的两侧不对称偏移！
    val dockedSymmetricHorizontalPadding: Dp = if (!useFloating && isLandscape) {
        maxOf(systemLeftInsetDp, systemRightInsetDp, 10.dp)
    } else {
        0.dp
    }

    // 数学上严格保证键区零溢出（覆盖竖屏 192dp、横屏 184dp、数字行开启以及 22dp 原始码条展开全部边界！）
    val rawCodeBarHeightDp = if (uiState.hasComposingContent && uiState.chunks.isNotEmpty()) 22f else 0f
    val topBarTotalDp = 44f + rawCodeBarHeightDp
    val keysBoxHeightDp = (activeTotalHeightDp - topBarTotalDp).coerceAtLeast(116f)
    val hasNumberRow = settings.showNumberRow && uiState.keyboardPage == KeyboardPage.ALPHA
    val keyAreaRows = if (hasNumberRow) 5 else 4

    val isTightHeight = keysBoxHeightDp < 168f || isLandscape || useFloating
    val verticalPadding = if (isTightHeight) 3.dp else 6.dp
    val rowSpacing = when {
        keysBoxHeightDp < 145f -> 3.dp
        isTightHeight -> 4.dp
        else -> 7.dp
    }

    val bodyAvailableDp = (keysBoxHeightDp - verticalPadding.value * 2f - rowSpacing.value * (keyAreaRows - 1))
        .coerceAtLeast(96f)
    val numberRowHeight: Dp = if (hasNumberRow) {
        (bodyAvailableDp * 0.175f).coerceIn(20f, if (isLandscape || useFloating) 27f else 32f).dp
    } else {
        0.dp
    }
    val standardKeyHeight: Dp = if (hasNumberRow) {
        ((bodyAvailableDp - numberRowHeight.value) / 4f).coerceAtLeast(20f).dp
    } else {
        (bodyAvailableDp / 4f).coerceAtLeast(22f).dp
    }

    val keyFontSize: TextUnit = remember(standardKeyHeight, settings.keyFontScale, useFloating) {
        val baseRatio = if (useFloating) 0.49f else 0.51f
        val proportional = (standardKeyHeight.value * baseRatio).coerceIn(15f, 26f)
        (proportional * settings.keyFontScale).coerceIn(14f, 29f).sp
    }

    val keysBoxHeight = keysBoxHeightDp.dp
    val previewController = remember { KeyPreviewController() }

    // 稳定回调引用（避免每次 uiState.chunks 更新都导致 26 个字母键重组！）
    val onLetterAction = remember(stateMachine, onPerformHaptic) {
        { ch: Char ->
            onPerformHaptic(false)
            stateMachine.onLetterInput(ch)
        }
    }
    val onSymbolAction = remember(stateMachine, onPerformHaptic) {
        { sym: String ->
            onPerformHaptic(false)
            stateMachine.onSymbolInput(sym)
        }
    }
    val onLongPressHaptic = remember(onPerformHaptic) {
        { onPerformHaptic(true) }
    }
    val onShiftAction = remember(stateMachine, onPerformHaptic) {
        { doubleTap: Boolean ->
            onPerformHaptic(true)
            stateMachine.onShiftPressed(doubleTap)
        }
    }
    val onBackspaceAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.onBackspacePressed()
        }
    }
    val onBackspaceSwipeAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.onBackspaceSwipeDeleteChunk()
        }
    }
    val onToggleSymbolsAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.setKeyboardPage(KeyboardPage.SYMBOLS_PRIMARY)
        }
    }
    val onToggleLanguageAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.toggleInputMode()
        }
    }
    val onSpaceAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(false)
            stateMachine.onSpacePressed()
        }
    }
    val onSpaceSwipeAction = remember(stateMachine) {
        { delta: Int -> stateMachine.onSpacebarSwipeCursor(delta) }
    }
    val onEnterAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.onEnterPressed()
        }
    }
    val onBackToAlphaAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.setKeyboardPage(KeyboardPage.ALPHA)
        }
    }
    val onOpenNumpadAction = remember(stateMachine, onPerformHaptic) {
        {
            onPerformHaptic(true)
            stateMachine.setKeyboardPage(KeyboardPage.NUMPAD)
        }
    }

    val coreKeyboardBody: @Composable (Modifier) -> Unit = { containerMod ->
        Box(
            modifier = containerMod
                .onGloballyPositioned { coords ->
                    // 仅写入普通字段，零重组！
                    previewController.overlayOriginInRoot = coords.positionInRoot()
                    previewController.overlayWidthPx = coords.size.width.toFloat()
                }
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 顶栏（含输入中自动展开的 22dp 原始按键组合条 + 44dp 待输出/选词/功能栏）
                NovaTopBar(
                    uiState = uiState,
                    settings = settings,
                    onChunkClicked = { idx, scrollIdx, scrollOff ->
                        onPerformHaptic(false)
                        stateMachine.onChunkClicked(idx, scrollIdx, scrollOff)
                    },
                    onRawCodeChunkTapped = { idx ->
                        onPerformHaptic(false)
                        stateMachine.onChunkClicked(idx, 0, 0)
                        stateMachine.onAnchorWordClicked()
                    },
                    onOverflowLowConfidenceClicked = { idx ->
                        onPerformHaptic(false)
                        stateMachine.onOverflowLowConfidenceClicked(idx)
                    },
                    onCandidateSelected = { chosen ->
                        onPerformHaptic(false)
                        stateMachine.onCandidateSelected(chosen)
                    },
                    onExitSelection = {
                        onPerformHaptic(false)
                        stateMachine.onExitSelectionToStaging()
                    },
                    onAnchorWordClicked = {
                        onPerformHaptic(false)
                        stateMachine.onAnchorWordClicked()
                    },
                    onAdjustBoundary = { dir ->
                        onPerformHaptic(true)
                        stateMachine.onAdjustBoundary(dir)
                    },
                    onSetPinyinCursor = { pos ->
                        stateMachine.onSetPinyinCursor(pos)
                    },
                    onMovePinyinCursor = { delta ->
                        onPerformHaptic(false)
                        stateMachine.onMovePinyinCursor(delta)
                    },
                    onExitPinyinEditToCandidates = {
                        onPerformHaptic(false)
                        stateMachine.onExitPinyinEditToCandidates()
                    },
                    onQuickSymbol = onSymbolAction,
                    onToolbarAction = { action ->
                        onPerformHaptic(true)
                        when (action) {
                            ToolbarAction.CLIPBOARD -> {
                                if (settings.clipboardHistoryEnabled) {
                                    clipboardStore?.captureCurrentSystemClip(enabled = true)
                                }
                                val next = if (uiState.keyboardPage == KeyboardPage.CLIPBOARD) KeyboardPage.ALPHA else KeyboardPage.CLIPBOARD
                                stateMachine.setKeyboardPage(next)
                            }
                            ToolbarAction.TEXT_EDIT -> {
                                val next = if (uiState.keyboardPage == KeyboardPage.TEXT_EDIT) KeyboardPage.ALPHA else KeyboardPage.TEXT_EDIT
                                stateMachine.setKeyboardPage(next)
                            }
                            ToolbarAction.FLOATING -> {
                                settingsRepo?.update { cur ->
                                    val nextFloating = !cur.floatingMode
                                    cur.copy(
                                        floatingMode = nextFloating,
                                        oneHandedMode = if (nextFloating) OneHandedMode.OFF else cur.oneHandedMode
                                    )
                                }
                            }
                            ToolbarAction.NUMPAD -> {
                                val next = if (uiState.keyboardPage == KeyboardPage.NUMPAD) KeyboardPage.ALPHA else KeyboardPage.NUMPAD
                                stateMachine.setKeyboardPage(next)
                            }
                            ToolbarAction.RESIZE -> {
                                if (useFloating) {
                                    // 悬浮模式自带右下角拖拽缩放与底部移动手柄，点击后可重置居中
                                    draftFloatingWidthDp = NovaSettings.DEFAULT_FLOATING_WIDTH_DP
                                    draftFloatingHeightDp = NovaSettings.DEFAULT_FLOATING_HEIGHT_DP
                                    draftFloatingXFrac = 0.5f
                                    draftFloatingYDp = 24f
                                    settingsRepo?.update {
                                        it.copy(
                                            floatingWidthDp = draftFloatingWidthDp,
                                            floatingHeightDp = draftFloatingHeightDp,
                                            floatingOffsetXFraction = draftFloatingXFrac,
                                            floatingOffsetYDp = draftFloatingYDp
                                        )
                                    }
                                } else {
                                    draftHeightDp = settings.keyboardHeightDp
                                    draftBottomOffsetDp = settings.keyboardBottomOffsetDp
                                    isResizing = true
                                    onResizeModeChanged?.invoke(true)
                                }
                            }
                            ToolbarAction.ONE_HANDED -> onToggleOneHanded()
                            ToolbarAction.SYMBOLS -> {
                                val next = if (uiState.keyboardPage == KeyboardPage.SYMBOLS_PRIMARY) KeyboardPage.ALPHA else KeyboardPage.SYMBOLS_PRIMARY
                                stateMachine.setKeyboardPage(next)
                            }
                            ToolbarAction.LANGUAGE -> stateMachine.toggleInputMode()
                            ToolbarAction.CLEAR_BUFFER -> stateMachine.onResetBuffer(clearHostComposing = true)
                        }
                    },
                    onToggleQuickSettings = {
                        onPerformHaptic(true)
                        val next = if (uiState.keyboardPage == KeyboardPage.QUICK_SETTINGS) {
                            KeyboardPage.ALPHA
                        } else {
                            KeyboardPage.QUICK_SETTINGS
                        }
                        stateMachine.setKeyboardPage(next)
                    }
                )

                // 主按键区（固定用户设定高度，不因顶栏展开拼音行而跳动或缩放）
                val oneHanded = if (isLandscape || useFloating) OneHandedMode.OFF else settings.oneHandedMode
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(keysBoxHeight)
                        .padding(horizontal = 4.dp, vertical = verticalPadding),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (oneHanded == OneHandedMode.RIGHT) {
                        OneHandedSideRail(
                            onSwitchSide = onToggleOneHanded,
                            onExpandFull = onToggleOneHanded,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    AnimatedContent(
                        targetState = uiState.keyboardPage,
                        transitionSpec = {
                            (fadeIn(tween(95)) + scaleIn(
                                initialScale = 0.98f,
                                animationSpec = spring(stiffness = Spring.StiffnessMedium)
                            )) togetherWith fadeOut(tween(65))
                        },
                        modifier = Modifier.weight(1f),
                        label = "KeyboardPageTransition"
                    ) { page ->
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(rowSpacing)
                        ) {
                            when (page) {
                                KeyboardPage.ALPHA -> AlphaKeyboardRows(
                                    inputMode = uiState.inputMode,
                                    shiftState = uiState.shiftState,
                                    hasComposingContent = uiState.hasComposingContent,
                                    imeAction = uiState.imeAction,
                                    pinyinScheme = settings.pinyinScheme,
                                    showNumberRow = settings.showNumberRow,
                                    showLongPressHints = settings.showLongPressHints,
                                    showShuangpinHints = settings.showShuangpinHints,
                                    showKeyBorders = settings.showKeyBorders,
                                    showLanguageSwitchKey = settings.showLanguageSwitchKey,
                                    keyPreviewPopup = settings.keyPreviewPopup,
                                    longPressDelayMs = settings.longPressDelayMs,
                                    deleteSwipeChunk = settings.deleteSwipeChunk,
                                    spacebarCursorControl = settings.spacebarCursorControl,
                                    keyHeight = standardKeyHeight,
                                    numberRowHeight = numberRowHeight,
                                    keyFontSize = keyFontSize,
                                    onLetter = onLetterAction,
                                    onSymbol = onSymbolAction,
                                    onLongPressHaptic = onLongPressHaptic,
                                    onShift = onShiftAction,
                                    onBackspace = onBackspaceAction,
                                    onBackspaceSwipe = onBackspaceSwipeAction,
                                    onToggleSymbols = onToggleSymbolsAction,
                                    onToggleLanguage = onToggleLanguageAction,
                                    onSpace = onSpaceAction,
                                    onSpaceSwipeCursor = onSpaceSwipeAction,
                                    onEnter = onEnterAction
                                )

                                KeyboardPage.SYMBOLS_PRIMARY, KeyboardPage.SYMBOLS_SECONDARY -> SymbolKeyboardRows(
                                    keyboardPage = page,
                                    inputMode = uiState.inputMode,
                                    hasComposingContent = uiState.hasComposingContent,
                                    imeAction = uiState.imeAction,
                                    showKeyBorders = settings.showKeyBorders,
                                    keyPreviewPopup = settings.keyPreviewPopup,
                                    longPressDelayMs = settings.longPressDelayMs,
                                    deleteSwipeChunk = settings.deleteSwipeChunk,
                                    keyHeight = standardKeyHeight,
                                    keyFontSize = keyFontSize,
                                    onSymbol = onSymbolAction,
                                    onLongPressHaptic = onLongPressHaptic,
                                    onToggleSymbolPage = {
                                        onPerformHaptic(true)
                                        val next = if (page == KeyboardPage.SYMBOLS_PRIMARY) {
                                            KeyboardPage.SYMBOLS_SECONDARY
                                        } else {
                                            KeyboardPage.SYMBOLS_PRIMARY
                                        }
                                        stateMachine.setKeyboardPage(next)
                                    },
                                    onOpenNumpad = onOpenNumpadAction,
                                    onBackToAlpha = onBackToAlphaAction,
                                    onBackspace = onBackspaceAction,
                                    onBackspaceSwipe = onBackspaceSwipeAction,
                                    onSpace = onSpaceAction,
                                    onEnter = onEnterAction
                                )

                                KeyboardPage.NUMPAD -> NumpadKeyboardRows(
                                    hasComposingContent = uiState.hasComposingContent,
                                    imeAction = uiState.imeAction,
                                    showKeyBorders = settings.showKeyBorders,
                                    longPressDelayMs = settings.longPressDelayMs,
                                    deleteSwipeChunk = settings.deleteSwipeChunk,
                                    keyHeight = standardKeyHeight,
                                    keyFontSize = keyFontSize,
                                    onDigitOrSymbol = onSymbolAction,
                                    onLongPressHaptic = onLongPressHaptic,
                                    onBackToAlpha = onBackToAlphaAction,
                                    onOpenSymbols = onToggleSymbolsAction,
                                    onBackspace = onBackspaceAction,
                                    onBackspaceSwipe = onBackspaceSwipeAction,
                                    onSpace = onSpaceAction,
                                    onEnter = onEnterAction
                                )

                                KeyboardPage.TEXT_EDIT -> TextEditPanel(
                                    onMoveCursor = { dir, sel ->
                                        onPerformHaptic(false)
                                        stateMachine.onTextEditMove(dir, sel)
                                    },
                                    onContextAction = { act ->
                                        onPerformHaptic(true)
                                        stateMachine.onTextEditContextAction(act)
                                    },
                                    onBackspace = onBackspaceAction,
                                    onBackToAlpha = onBackToAlphaAction
                                )

                                KeyboardPage.CLIPBOARD -> ClipboardPanel(
                                    clipboardStore = clipboardStore,
                                    historyEnabled = settings.clipboardHistoryEnabled,
                                    onToggleHistory = { enabled ->
                                        settingsRepo?.update { it.copy(clipboardHistoryEnabled = enabled) }
                                        if (enabled) clipboardStore?.startListening() else clipboardStore?.stopListening()
                                    },
                                    onPasteText = { text ->
                                        onPerformHaptic(false)
                                        stateMachine.onPasteClipboardText(text)
                                        stateMachine.setKeyboardPage(KeyboardPage.ALPHA)
                                    },
                                    onBackToAlpha = onBackToAlphaAction
                                )

                                KeyboardPage.QUICK_SETTINGS -> QuickSettingsPanel(
                                    settings = settings,
                                    settingsRepo = settingsRepo,
                                    onEnterResize = {
                                        onPerformHaptic(true)
                                        stateMachine.setKeyboardPage(KeyboardPage.ALPHA)
                                        if (!useFloating) {
                                            draftHeightDp = settings.keyboardHeightDp
                                            draftBottomOffsetDp = settings.keyboardBottomOffsetDp
                                            isResizing = true
                                            onResizeModeChanged?.invoke(true)
                                        }
                                    },
                                    onOpenFullSettings = {
                                        stateMachine.setKeyboardPage(KeyboardPage.ALPHA)
                                        onOpenFullSettings()
                                    },
                                    onBackToAlpha = onBackToAlphaAction
                                )
                            }
                        }
                    }

                    if (oneHanded == OneHandedMode.LEFT) {
                        OneHandedSideRail(
                            onSwitchSide = onToggleOneHanded,
                            onExpandFull = onToggleOneHanded,
                            modifier = Modifier.width(44.dp)
                        )
                    }
                }
            }

            // 停靠模式下的图四同款交互式自由拖拽调整大小叠层
            if (isResizing && !isLandscape && !useFloating) {
                KeyboardResizeOverlay(
                    currentHeightDp = draftHeightDp,
                    currentBottomOffsetDp = draftBottomOffsetDp,
                    onTopHandleDragDp = { deltaDp ->
                        draftHeightDp = (draftHeightDp - deltaDp)
                            .coerceIn(NovaSettings.MIN_KEYBOARD_HEIGHT_DP, NovaSettings.MAX_KEYBOARD_HEIGHT_DP)
                    },
                    onBottomHandleDragDp = { deltaDp ->
                        draftBottomOffsetDp = (draftBottomOffsetDp - deltaDp)
                            .coerceIn(0f, NovaSettings.MAX_BOTTOM_OFFSET_DP)
                    },
                    onMoveVerticalDp = { deltaDp ->
                        draftBottomOffsetDp = (draftBottomOffsetDp - deltaDp)
                            .coerceIn(0f, NovaSettings.MAX_BOTTOM_OFFSET_DP)
                    },
                    onReset = {
                        onPerformHaptic(true)
                        draftHeightDp = NovaSettings.DEFAULT_KEYBOARD_HEIGHT_DP
                        draftBottomOffsetDp = 0f
                    },
                    onDone = {
                        onPerformHaptic(true)
                        onSaveCustomGeometry(draftHeightDp, draftBottomOffsetDp)
                        isResizing = false
                        onResizeModeChanged?.invoke(false)
                    },
                    modifier = Modifier.matchParentSize()
                )
            }

            // 零 PopupWindow IPC 的 Gboard 级平面按键气泡叠层（支持用户自定义停留时长与长按高亮）
            KeyPreviewOverlayLayer(
                controller = previewController,
                lingerDurationMs = settings.keyPreviewDurationMs,
                modifier = Modifier
                    .matchParentSize()
                    .zIndex(20f)
            )
        }
    }

    CompositionLocalProvider(LocalKeyPreviewController provides previewController) {
        if (useFloating) {
            // Gboard 同款真悬浮窗口模式：外层透明画布 + 独立圆角悬浮卡片（可自由拖动与右下角缩放，外部点击穿透宿主 App）
            val canvasHeightDp = (config.screenHeightDp * if (isLandscape) 0.88f else 0.72f)
                .coerceAtLeast(activeTotalHeightDp + 72f)
            val safeHorizontalSpanDp = (config.screenWidthDp - systemLeftInsetDp.value - systemRightInsetDp.value - effectiveFloatingWidthDp - 12f)
                .coerceAtLeast(0f)
            val cardOffsetXDp = systemLeftInsetDp.value + 6f + safeHorizontalSpanDp * draftFloatingXFrac.coerceIn(0f, 1f)
            val maxBottomLiftDp = (canvasHeightDp - activeTotalHeightDp - systemBottomInsetDp.value - 52f)
                .coerceAtLeast(0f)
            val cardBottomLiftDp = draftFloatingYDp.coerceIn(0f, maxBottomLiftDp)
            val floatingShape = RoundedCornerShape(18.dp)

            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .height(canvasHeightDp.dp)
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .offset {
                            IntOffset(
                                x = with(density) { cardOffsetXDp.dp.roundToPx() },
                                y = with(density) { -(systemBottomInsetDp.toPx() + cardBottomLiftDp.dp.toPx()).roundToInt() }
                            )
                        }
                        .width(effectiveFloatingWidthDp.dp)
                        .onGloballyPositioned { coords ->
                            val r = coords.boundsInWindow()
                            onFloatingBoundsChanged?.invoke(
                                r.left.roundToInt(),
                                r.top.roundToInt(),
                                r.right.roundToInt(),
                                r.bottom.roundToInt()
                            )
                        }
                        .shadow(elevation = 6.dp, shape = floatingShape, clip = false)
                        .clip(floatingShape)
                        .background(cs.surfaceContainerLow)
                        .border(1.dp, cs.outlineVariant.copy(alpha = 0.65f), floatingShape)
                ) {
                    coreKeyboardBody(Modifier.fillMaxWidth())

                    // Gboard 同款悬浮窗口底部手柄栏：左侧一键停靠 · 中间自由拖拽移动 · 右下角缩放宽高
                    FloatingKeyboardHandleBar(
                        onDockBack = {
                            onPerformHaptic(true)
                            settingsRepo?.update { it.copy(floatingMode = false) }
                        },
                        onDragMovePx = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            if (safeHorizontalSpanDp > 1f) {
                                draftFloatingXFrac = (draftFloatingXFrac + dxDp / safeHorizontalSpanDp).coerceIn(0f, 1f)
                            }
                            draftFloatingYDp = (draftFloatingYDp - dyDp).coerceIn(0f, maxBottomLiftDp)
                        },
                        onDragResizePx = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            draftFloatingWidthDp = (draftFloatingWidthDp + dxDp)
                                .coerceIn(NovaSettings.MIN_FLOATING_WIDTH_DP, floatingMaxWidthDp)
                            draftFloatingHeightDp = (draftFloatingHeightDp + dyDp)
                                .coerceIn(NovaSettings.MIN_FLOATING_HEIGHT_DP, NovaSettings.MAX_FLOATING_HEIGHT_DP)
                        },
                        onCommitGeometry = {
                            settingsRepo?.update {
                                it.copy(
                                    floatingWidthDp = draftFloatingWidthDp,
                                    floatingHeightDp = draftFloatingHeightDp,
                                    floatingOffsetXFraction = draftFloatingXFrac,
                                    floatingOffsetYDp = draftFloatingYDp
                                )
                            }
                        }
                    )
                }
            }
        } else {
            // 标准停靠模式（横屏自动对称避让挖孔屏与侧边安全区，底部严格避让 Android 15 原生导航栏）
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainerLow)
            ) {
                coreKeyboardBody(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = dockedSymmetricHorizontalPadding)
                )

                // 用户自定义底距抬升偏移
                if (activeBottomOffsetDp > 0.5f) {
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(activeBottomOffsetDp.dp)
                            .background(cs.surfaceContainerLow)
                    )
                }

                // 系统原生底部导航/IME 收起栏安全避让区（让底部键行 100% 位于系统原生 v / 手势条 / 🌐 之上！）
                if (systemBottomInsetDp > 0.dp) {
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(systemBottomInsetDp)
                            .background(cs.surfaceContainerLow)
                    )
                }
            }
        }
    }
}

/**
 * Gboard 同款悬浮窗口底部交互手柄栏：
 * - 左侧：一键停靠恢复全宽键盘；
 * - 中央：直观拖拽移动悬浮键盘至屏幕任意位置（避让挖孔屏与内容区）；
 * - 右侧：拖拽缩放悬浮键盘的宽与高。
 */
@Composable
private fun FloatingKeyboardHandleBar(
    onDockBack: () -> Unit,
    onDragMovePx: (dxPx: Float, dyPx: Float) -> Unit,
    onDragResizePx: (dxPx: Float, dyPx: Float) -> Unit,
    onCommitGeometry: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(cs.surfaceContainer)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 一键停靠恢复常规模式
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .pointerInput(onDockBack) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var released = false
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) {
                                released = true
                                break
                            }
                        }
                        if (released) onDockBack()
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.FitScreen,
                contentDescription = "停靠恢复全宽键盘",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }

        // 中央宽大自由拖动区域
        Box(
            modifier = Modifier
                .weight(1f)
                .height(28.dp)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = onCommitGeometry,
                        onDragCancel = onCommitGeometry
                    ) { change, dragAmount ->
                        change.consume()
                        onDragMovePx(dragAmount.x, dragAmount.y)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(46.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(cs.onSurfaceVariant.copy(alpha = 0.45f))
            )
        }

        // 右下角拖拽缩放手柄
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = onCommitGeometry,
                        onDragCancel = onCommitGeometry
                    ) { change, dragAmount ->
                        change.consume()
                        onDragResizePx(dragAmount.x, dragAmount.y)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.OpenInFull,
                contentDescription = "拖拽调整悬浮键盘大小",
                tint = cs.onSurfaceVariant.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

/**
 * 零 WindowManager IPC 的按键气泡控制器：
 * 彻底替代每次按键创建/销毁 Android `PopupWindow` 的旧方案，保证 0ms 即时弹出、
 * 快打时也能稳定留存可见（至少 95ms 可见 + 抬手后 75ms 停留 + 60ms 平滑淡出），同时支持连打多气泡顺滑衔接。
 */
private data class KeyPreviewItem(
    val id: Long,
    val label: String,
    val baseLabel: String,
    val centerXInRoot: Float,
    val topYInRoot: Float,
    val keyWidthPx: Float,
    val isHeld: Boolean,
    val isLongPressActive: Boolean = false,
    val shownAtMs: Long,
    val releasedAtMs: Long? = null
)

private class KeyBoundsHolder {
    var centerXInRoot: Float = 0f
    var topYInRoot: Float = 0f
    var widthPx: Float = 0f
}

private class KeyPreviewController {
    private var nextId = 1L
    var overlayOriginInRoot: Offset = Offset.Zero
    var overlayWidthPx: Float = 0f
    val items = mutableStateListOf<KeyPreviewItem>()

    fun show(label: String, centerXInRoot: Float, topYInRoot: Float, keyWidthPx: Float): Long {
        val now = android.os.SystemClock.uptimeMillis()
        val id = nextId++
        if (items.size >= 3) {
            items.removeAt(0)
        }
        items.add(
            KeyPreviewItem(
                id = id,
                label = label,
                baseLabel = label,
                centerXInRoot = centerXInRoot,
                topYInRoot = topYInRoot,
                keyWidthPx = keyWidthPx,
                isHeld = true,
                isLongPressActive = false,
                shownAtMs = now
            )
        )
        return id
    }

    fun activateLongPress(id: Long, longPressSymbol: String) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            items[idx] = items[idx].copy(label = longPressSymbol, isLongPressActive = true)
        }
    }

    fun release(id: Long, immediateCancel: Boolean = false) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            if (immediateCancel) {
                items.removeAt(idx)
            } else {
                val now = android.os.SystemClock.uptimeMillis()
                items[idx] = items[idx].copy(isHeld = false, releasedAtMs = now)
            }
        }
    }

    fun remove(id: Long) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            items.removeAt(idx)
        }
    }
}

private val LocalKeyPreviewController = compositionLocalOf<KeyPreviewController?> { null }

@Composable
private fun KeyPreviewOverlayLayer(
    controller: KeyPreviewController,
    lingerDurationMs: Int,
    modifier: Modifier = Modifier
) {
    if (controller.items.isEmpty()) return
    Box(modifier = modifier) {
        controller.items.forEach { item ->
            androidx.compose.runtime.key(item.id) {
                GboardStylePreviewBubble(
                    item = item,
                    overlayOriginInRoot = controller.overlayOriginInRoot,
                    overlayWidthPx = controller.overlayWidthPx,
                    lingerDurationMs = lingerDurationMs,
                    onFinished = { controller.remove(item.id) }
                )
            }
        }
    }
}

/**
 * 对标 Gboard 对比视频校准的平面胶囊弹出气泡：
 * - 普通轻敲：高胶囊圆角 + 明度分层 + 0ms 首帧即现 + 按用户设定 `lingerDurationMs` 留存后平滑淡出；
 * - 长按触发：立刻切换为强调色 `primaryContainer` + 清脆微脉冲放大（1.10 -> 1.03x）并展示主符号与底角原键微标，
 *   让长按输入符号所见即所得，清晰直观。
 */
@Composable
private fun GboardStylePreviewBubble(
    item: KeyPreviewItem,
    overlayOriginInRoot: Offset,
    overlayWidthPx: Float,
    lingerDurationMs: Int,
    onFinished: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val isDark = cs.surface.luminance() < 0.5f

    val alphaAnim = remember { Animatable(1f) }
    val scaleAnim = remember { Animatable(0.88f) }
    val slideYAnim = remember { Animatable(with(density) { 6.dp.toPx() }) }

    // 弹出瞬间：45ms 弹性跃起，首帧满不透明度
    LaunchedEffect(item.id) {
        launch {
            scaleAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 48, easing = FastOutSlowInEasing)
            )
        }
        launch {
            slideYAnim.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 48, easing = FastOutSlowInEasing)
            )
        }
    }

    // 长按激活瞬间：清脆微脉冲提示「松手即输入长按符号」
    LaunchedEffect(item.isLongPressActive) {
        if (item.isLongPressActive) {
            scaleAnim.animateTo(1.10f, animationSpec = tween(durationMillis = 55, easing = FastOutSlowInEasing))
            scaleAnim.animateTo(1.03f, animationSpec = tween(durationMillis = 70, easing = FastOutSlowInEasing))
        }
    }

    // 抬手留存与丝滑收落：完全遵循用户自定义的 keyPreviewDurationMs（30..300 ms）
    LaunchedEffect(item.isHeld, item.releasedAtMs, lingerDurationMs) {
        if (!item.isHeld) {
            val targetHold = lingerDurationMs.coerceIn(30, 300).toLong()
            val now = android.os.SystemClock.uptimeMillis()
            val minTotalHoldLeft = (item.shownAtMs + targetHold + 15L) - now
            val lingerMs = maxOf(minTotalHoldLeft, targetHold).coerceIn(30L, 340L)
            delay(lingerMs)

            val fadeOutMs = (targetHold * 0.45f).roundToInt().coerceIn(40, 90)
            val settleDownPx = with(density) { 5.dp.toPx() }
            val fadeJob = launch {
                alphaAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = fadeOutMs, easing = FastOutSlowInEasing)
                )
            }
            val scaleJob = launch {
                scaleAnim.animateTo(
                    targetValue = 0.90f,
                    animationSpec = tween(durationMillis = fadeOutMs, easing = FastOutSlowInEasing)
                )
            }
            val slideJob = launch {
                slideYAnim.animateTo(
                    targetValue = settleDownPx,
                    animationSpec = tween(durationMillis = fadeOutMs, easing = FastOutSlowInEasing)
                )
            }
            fadeJob.join()
            scaleJob.join()
            slideJob.join()
            onFinished()
        }
    }

    val bubbleWidthDp = with(density) { (item.keyWidthPx * if (item.isLongPressActive) 1.38f else 1.28f).toDp() }
        .coerceIn(44.dp, 58.dp)
    val bubbleHeightDp = if (item.isLongPressActive) 58.dp else 54.dp
    val bubbleWidthPx = with(density) { bubbleWidthDp.toPx() }
    val bubbleHeightPx = with(density) { bubbleHeightDp.toPx() }
    val gapAboveKeyPx = with(density) { 6.dp.toPx() }
    val edgeMarginPx = with(density) { 4.dp.toPx() }

    val localCenterX = item.centerXInRoot - overlayOriginInRoot.x
    val maxLeft = (overlayWidthPx - bubbleWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val leftPx = (localCenterX - bubbleWidthPx / 2f).coerceIn(edgeMarginPx, maxLeft)
    val topPx = (item.topYInRoot - overlayOriginInRoot.y - bubbleHeightPx - gapAboveKeyPx)
        .coerceAtLeast(with(density) { 2.dp.toPx() })

    val targetBubbleBg = when {
        item.isLongPressActive -> cs.primaryContainer
        isDark -> lerp(cs.surfaceContainerHighest, cs.onSurface, 0.14f)
        else -> cs.surfaceContainerLowest
    }
    val bubbleBg by animateColorAsState(
        targetValue = targetBubbleBg,
        animationSpec = tween(durationMillis = 80),
        label = "BubbleBg"
    )
    val bubbleBorder = when {
        item.isLongPressActive -> cs.primary.copy(alpha = 0.6f)
        isDark -> cs.outlineVariant.copy(alpha = 0.45f)
        else -> cs.outlineVariant.copy(alpha = 0.65f)
    }
    val textColor = if (item.isLongPressActive) cs.onPrimaryContainer else cs.onSurface
    val pillShape = RoundedCornerShape(percent = 50)

    Box(
        modifier = Modifier
            .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
            .size(width = bubbleWidthDp, height = bubbleHeightDp)
            .graphicsLayer {
                alpha = alphaAnim.value
                scaleX = scaleAnim.value
                scaleY = scaleAnim.value
                translationY = slideYAnim.value
            }
            .clip(pillShape)
            .background(bubbleBg)
            .border(1.dp, bubbleBorder, pillShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = item.label,
            color = textColor,
            style = CompactKeyTextStyle,
            fontSize = 27.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(bottom = if (item.isLongPressActive) 6.dp else 1.dp)
        )
        if (item.isLongPressActive && item.baseLabel != item.label) {
            Text(
                text = item.baseLabel,
                color = textColor.copy(alpha = 0.65f),
                style = CompactKeyTextStyle,
                fontSize = 10.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 5.dp)
            )
        }
    }
}

/**
 * 对标 Gboard 的 3×4 大按键九宫格数字输入键盘：
 * - 左侧运算与常用符列：`+` `-` `*` `/`
 * - 中央 3×4 宽大数字键：`1 2 3` / `4 5 6` / `7 8 9` / `, 0 .`（大字号易盲按）
 * - 右侧功能列：`退格` / `空格` / `=` / `回车(主色)`
 * - 左下 `ABC` & `?123` 随时秒切回字母/符号页
 */
@Composable
private fun NumpadKeyboardRows(
    hasComposingContent: Boolean,
    imeAction: ImeActionType,
    showKeyBorders: Boolean,
    longPressDelayMs: Int,
    deleteSwipeChunk: Boolean,
    keyHeight: Dp,
    keyFontSize: TextUnit,
    onDigitOrSymbol: (String) -> Unit,
    onLongPressHaptic: () -> Unit,
    onBackToAlpha: () -> Unit,
    onOpenSymbols: () -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipe: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val gap = 6.dp
    val digitFont = (keyFontSize.value * 1.06f).sp

    // Row 1: + | 1 2 3 | Backspace
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = { onDigitOrSymbol("+") },
            modifier = Modifier.weight(1.0f)
        ) {
            Text("+", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        }

        listOf("1", "2", "3").forEach { d ->
            LetterKeyCap(
                label = d,
                subHint = null,
                longPressPreviewSymbol = null,
                bottomHint = null,
                height = keyHeight,
                fontSize = digitFont,
                showBorders = showKeyBorders,
                showPreview = false,
                longPressDelayMs = longPressDelayMs,
                onTap = { onDigitOrSymbol(d) },
                onLongPress = null,
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1.45f)
            )
        }

        BackspaceKeyCap(
            height = keyHeight,
            enableSwipeDelete = deleteSwipeChunk,
            onBackspace = onBackspace,
            onSwipeDeleteChunk = onBackspaceSwipe,
            modifier = Modifier.weight(1.2f)
        )
    }

    // Row 2: - | 4 5 6 | Space
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = { onDigitOrSymbol("-") },
            modifier = Modifier.weight(1.0f)
        ) {
            Text("-", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 22.sp, fontWeight = FontWeight.Medium)
        }

        listOf("4", "5", "6").forEach { d ->
            LetterKeyCap(
                label = d,
                subHint = null,
                longPressPreviewSymbol = null,
                bottomHint = null,
                height = keyHeight,
                fontSize = digitFont,
                showBorders = showKeyBorders,
                showPreview = false,
                longPressDelayMs = longPressDelayMs,
                onTap = { onDigitOrSymbol(d) },
                onLongPress = null,
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1.45f)
            )
        }

        FunctionKeyCap(
            height = keyHeight,
            shape = CircleShape,
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onSpace,
            modifier = Modifier.weight(1.2f)
        ) {
            Icon(
                imageVector = Icons.Rounded.SpaceBar,
                contentDescription = "空格",
                tint = cs.onSecondaryContainer,
                modifier = Modifier.size(21.dp)
            )
        }
    }

    // Row 3: * | 7 8 9 | :
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = { onDigitOrSymbol("*") },
            modifier = Modifier.weight(1.0f)
        ) {
            Text("*", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        }

        listOf("7", "8", "9").forEach { d ->
            LetterKeyCap(
                label = d,
                subHint = null,
                longPressPreviewSymbol = null,
                bottomHint = null,
                height = keyHeight,
                fontSize = digitFont,
                showBorders = showKeyBorders,
                showPreview = false,
                longPressDelayMs = longPressDelayMs,
                onTap = { onDigitOrSymbol(d) },
                onLongPress = null,
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1.45f)
            )
        }

        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = { onDigitOrSymbol(":") },
            modifier = Modifier.weight(1.2f)
        ) {
            Text(":", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        }
    }

    // Row 4: ABC | ?123 | 0 | . | Enter
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        FunctionKeyCap(
            height = keyHeight,
            shape = CircleShape,
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onBackToAlpha,
            modifier = Modifier.weight(1.0f)
        ) {
            Text("ABC", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }

        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onOpenSymbols,
            modifier = Modifier.weight(1.45f)
        ) {
            Text("?123", color = cs.onSecondaryContainer, style = CompactKeyTextStyle, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }

        LetterKeyCap(
            label = "0",
            subHint = "+",
            longPressPreviewSymbol = "+",
            bottomHint = null,
            height = keyHeight,
            fontSize = digitFont,
            showBorders = showKeyBorders,
            showPreview = false,
            longPressDelayMs = longPressDelayMs,
            onTap = { onDigitOrSymbol("0") },
            onLongPress = { onDigitOrSymbol("+") },
            onLongPressHaptic = onLongPressHaptic,
            modifier = Modifier.weight(1.45f)
        )

        LetterKeyCap(
            label = ".",
            subHint = "/",
            longPressPreviewSymbol = "/",
            bottomHint = null,
            height = keyHeight,
            fontSize = digitFont,
            showBorders = showKeyBorders,
            showPreview = false,
            longPressDelayMs = longPressDelayMs,
            onTap = { onDigitOrSymbol(".") },
            onLongPress = { onDigitOrSymbol("/") },
            onLongPressHaptic = onLongPressHaptic,
            modifier = Modifier.weight(1.45f)
        )

        PrimaryActionKeyCap(
            height = keyHeight,
            actionType = imeAction,
            hasComposing = hasComposingContent,
            onClick = onEnter,
            modifier = Modifier.weight(1.2f)
        )
    }
}

@Composable
private fun KeyboardResizeOverlay(
    currentHeightDp: Float,
    currentBottomOffsetDp: Float,
    onTopHandleDragDp: (Float) -> Unit,
    onBottomHandleDragDp: (Float) -> Unit,
    onMoveVerticalDp: (Float) -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val borderShape = RoundedCornerShape(16.dp)

    Box(
        modifier = modifier
            .padding(horizontal = 2.dp, vertical = 1.dp)
            .clip(borderShape)
            .background(Color.Black.copy(alpha = 0.44f))
            .border(1.5.dp, Color.White.copy(alpha = 0.85f), borderShape)
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(34.dp)
                .pointerInput(Unit) {
                    detectVerticalDragGestures { _, dragAmount ->
                        val deltaDp = with(density) { dragAmount.toDp().value }
                        onTopHandleDragDp(deltaDp)
                    }
                },
            contentAlignment = Alignment.TopCenter
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp)
                    .width(50.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }

        Text(
            text = if (currentBottomOffsetDp >= 1f) {
                "高度 ${currentHeightDp.roundToInt()} dp · 抬升 ${currentBottomOffsetDp.roundToInt()} dp"
            } else {
                "高度 ${currentHeightDp.roundToInt()} dp · 上下拖动手柄自由调整"
            },
            color = Color.White.copy(alpha = 0.92f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 20.dp)
        )

        Row(
            modifier = Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OverlayActionPill(
                containerColor = cs.surfaceContainerHigh.copy(alpha = 0.95f),
                onClick = onReset
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "重置",
                    tint = cs.onSurface,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "重置",
                    color = cs.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(cs.surfaceContainerHighest.copy(alpha = 0.95f))
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { _, dragAmount ->
                            val deltaDp = with(density) { dragAmount.toDp().value }
                            onMoveVerticalDp(deltaDp)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenWith,
                    contentDescription = "上下移动键盘位置",
                    tint = cs.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }

            OverlayActionPill(
                containerColor = cs.primary,
                onClick = onDone
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "完成",
                    tint = cs.onPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "完成",
                    color = cs.onPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(34.dp)
                .pointerInput(Unit) {
                    detectVerticalDragGestures { _, dragAmount ->
                        val deltaDp = with(density) { dragAmount.toDp().value }
                        onBottomHandleDragDp(deltaDp)
                    }
                },
            contentAlignment = Alignment.BottomCenter
        ) {
            Box(
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .width(50.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}

@Composable
private fun OverlayActionPill(
    containerColor: Color,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .height(42.dp)
            .clip(CircleShape)
            .background(if (pressed) containerColor.copy(alpha = 0.78f) else containerColor)
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var released = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            released = true
                            break
                        }
                    }
                    pressed = false
                    if (released) onClick()
                }
            }
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        content()
    }
}

@Composable
private fun OneHandedSideRail(
    onSwitchSide: () -> Unit,
    onExpandFull: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier.padding(horizontal = 3.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        FunctionKeyCap(
            height = 38.dp,
            shape = CircleShape,
            normalColor = cs.surfaceContainerHigh,
            pressedColor = cs.secondaryContainer,
            onClick = onSwitchSide,
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.SwapHoriz,
                contentDescription = "切换单手侧",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(19.dp)
            )
        }
        FunctionKeyCap(
            height = 38.dp,
            shape = CircleShape,
            normalColor = cs.surfaceContainerHigh,
            pressedColor = cs.secondaryContainer,
            onClick = onExpandFull,
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.OpenInFull,
                contentDescription = "恢复全宽",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

@Composable
private fun AlphaKeyboardRows(
    inputMode: InputMode,
    shiftState: ShiftState,
    hasComposingContent: Boolean,
    imeAction: ImeActionType,
    pinyinScheme: PinyinScheme,
    showNumberRow: Boolean,
    showLongPressHints: Boolean,
    showShuangpinHints: Boolean,
    showKeyBorders: Boolean,
    showLanguageSwitchKey: Boolean,
    keyPreviewPopup: Boolean,
    longPressDelayMs: Int,
    deleteSwipeChunk: Boolean,
    spacebarCursorControl: Boolean,
    keyHeight: Dp,
    numberRowHeight: Dp,
    keyFontSize: TextUnit,
    onLetter: (Char) -> Unit,
    onSymbol: (String) -> Unit,
    onLongPressHaptic: () -> Unit,
    onShift: (Boolean) -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipe: () -> Unit,
    onToggleSymbols: () -> Unit,
    onToggleLanguage: () -> Unit,
    onSpace: () -> Unit,
    onSpaceSwipeCursor: (Int) -> Unit,
    onEnter: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val keyGap = 5.dp
    val uppercase = inputMode == InputMode.ENGLISH && shiftState != ShiftState.OFF
    val showSpHints = inputMode == InputMode.CHINESE &&
        pinyinScheme.isShuangpin &&
        showShuangpinHints

    if (showNumberRow) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(keyGap)
        ) {
            KeyboardLayouts.numberRow.forEach { key ->
                LetterKeyCap(
                    label = key.label,
                    subHint = null,
                    longPressPreviewSymbol = null,
                    bottomHint = null,
                    height = numberRowHeight,
                    fontSize = (keyFontSize.value * 0.82f).sp,
                    showBorders = showKeyBorders,
                    showPreview = keyPreviewPopup,
                    longPressDelayMs = longPressDelayMs,
                    onTap = { onSymbol(key.output) },
                    onLongPress = null,
                    onLongPressHaptic = onLongPressHaptic,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(keyGap)
    ) {
        KeyboardLayouts.qwertyRow1.forEach { key ->
            val display = if (uppercase) key.label.uppercase() else key.label
            val topHint = if (showLongPressHints && !showNumberRow) key.longPressSymbol else null
            val spHint = if (showSpHints) ShuangpinTable.keycapHint(pinyinScheme, key.label[0]) else null
            LetterKeyCap(
                label = display,
                subHint = topHint,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = spHint,
                height = keyHeight,
                fontSize = keyFontSize,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onLetter(key.output.first()) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }
    }

    // 微软双拼 / 搜狗双拼在中文模式下第 2 行右侧自动展示专属 `;` (ing) 键，与第 1 行 10 键对齐！
    val showSemicolonKey = inputMode == InputMode.CHINESE && pinyinScheme.usesSemicolonKey
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (showSemicolonKey) 0.dp else 16.dp),
        horizontalArrangement = Arrangement.spacedBy(keyGap)
    ) {
        KeyboardLayouts.qwertyRow2.forEach { key ->
            val display = if (uppercase) key.label.uppercase() else key.label
            val topHint = if (showLongPressHints && !showSpHints) key.longPressSymbol else null
            val spHint = if (showSpHints) ShuangpinTable.keycapHint(pinyinScheme, key.label[0]) else null
            LetterKeyCap(
                label = display,
                subHint = topHint,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = spHint,
                height = keyHeight,
                fontSize = keyFontSize,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onLetter(key.output.first()) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }
        if (showSemicolonKey) {
            val spHint = if (showSpHints) ShuangpinTable.keycapHint(pinyinScheme, ';') else "ing"
            LetterKeyCap(
                label = ";",
                subHint = if (showLongPressHints) "：" else null,
                longPressPreviewSymbol = "：",
                bottomHint = spHint,
                height = keyHeight,
                fontSize = keyFontSize,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onLetter(';') },
                onLongPress = { onSymbol("：") },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(keyGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        var lastShiftClickMs by remember { mutableStateOf(0L) }
        val shiftActive = inputMode == InputMode.ENGLISH && shiftState != ShiftState.OFF
        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = if (shiftActive) cs.primaryContainer else cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = {
                val now = System.currentTimeMillis()
                val isDouble = now - lastShiftClickMs < 320L
                lastShiftClickMs = now
                onShift(isDouble)
            },
            modifier = Modifier.weight(1.45f)
        ) {
            Icon(
                imageVector = if (shiftState == ShiftState.CAPS_LOCK) {
                    Icons.Rounded.KeyboardCapslock
                } else {
                    Icons.Rounded.North
                },
                contentDescription = "Shift / 切换中英",
                tint = if (shiftActive) cs.onPrimaryContainer else cs.onSecondaryContainer,
                modifier = Modifier.size(21.dp)
            )
        }

        KeyboardLayouts.qwertyRow3.forEach { key ->
            val display = if (uppercase) key.label.uppercase() else key.label
            val topHint = if (showLongPressHints && !showSpHints) key.longPressSymbol else null
            val spHint = if (showSpHints) ShuangpinTable.keycapHint(pinyinScheme, key.label[0]) else null
            LetterKeyCap(
                label = display,
                subHint = topHint,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = spHint,
                height = keyHeight,
                fontSize = keyFontSize,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onLetter(key.output.first()) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }

        BackspaceKeyCap(
            height = keyHeight,
            enableSwipeDelete = deleteSwipeChunk,
            onBackspace = onBackspace,
            onSwipeDeleteChunk = onBackspaceSwipe,
            modifier = Modifier.weight(1.45f)
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(keyGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FunctionKeyCap(
            height = keyHeight,
            shape = CircleShape,
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onToggleSymbols,
            modifier = Modifier.weight(1.42f)
        ) {
            Text(
                text = "?123",
                color = cs.onSecondaryContainer,
                style = CompactKeyTextStyle,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }

        val comma = if (inputMode == InputMode.CHINESE) "，" else ","
        val commaLong = if (inputMode == InputMode.CHINESE) "、" else ";"
        val period = if (inputMode == InputMode.CHINESE) "。" else "."
        val periodLong = if (inputMode == InputMode.CHINESE) "？" else "?"

        LetterKeyCap(
            label = comma,
            subHint = if (showLongPressHints) commaLong else null,
            longPressPreviewSymbol = commaLong,
            bottomHint = null,
            height = keyHeight,
            fontSize = keyFontSize,
            showBorders = showKeyBorders,
            showPreview = false,
            showPreviewOnLongPress = true,
            longPressDelayMs = longPressDelayMs,
            onTap = { onSymbol(comma) },
            onLongPress = { onSymbol(commaLong) },
            onLongPressHaptic = onLongPressHaptic,
            modifier = Modifier.weight(0.95f)
        )

        if (showLanguageSwitchKey) {
            FunctionKeyCap(
                height = keyHeight,
                shape = CircleShape,
                normalColor = cs.secondaryContainer,
                pressedColor = cs.surfaceContainerHigh,
                onClick = onToggleLanguage,
                modifier = Modifier.weight(1.05f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Language,
                    contentDescription = "切换中英文",
                    tint = cs.onSecondaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        SpacebarKeyCap(
            height = keyHeight,
            label = when {
                hasComposingContent -> "上屏"
                inputMode == InputMode.CHINESE -> pinyinScheme.shortLabel
                else -> "English"
            },
            enableSwipeCursor = spacebarCursorControl,
            showBorders = showKeyBorders,
            onTap = onSpace,
            onSwipeSteps = onSpaceSwipeCursor,
            modifier = Modifier.weight(if (showLanguageSwitchKey) 3.7f else 4.75f)
        )

        LetterKeyCap(
            label = period,
            subHint = if (showLongPressHints) periodLong else null,
            longPressPreviewSymbol = periodLong,
            bottomHint = null,
            height = keyHeight,
            fontSize = keyFontSize,
            showBorders = showKeyBorders,
            showPreview = false,
            showPreviewOnLongPress = true,
            longPressDelayMs = longPressDelayMs,
            onTap = { onSymbol(period) },
            onLongPress = { onSymbol(periodLong) },
            onLongPressHaptic = onLongPressHaptic,
            modifier = Modifier.weight(0.95f)
        )

        PrimaryActionKeyCap(
            height = keyHeight,
            actionType = imeAction,
            hasComposing = hasComposingContent,
            onClick = onEnter,
            modifier = Modifier.weight(1.52f)
        )
    }
}

@Composable
private fun SymbolKeyboardRows(
    keyboardPage: KeyboardPage,
    inputMode: InputMode,
    hasComposingContent: Boolean,
    imeAction: ImeActionType,
    showKeyBorders: Boolean,
    keyPreviewPopup: Boolean,
    longPressDelayMs: Int,
    deleteSwipeChunk: Boolean,
    keyHeight: Dp,
    keyFontSize: TextUnit,
    onSymbol: (String) -> Unit,
    onLongPressHaptic: () -> Unit,
    onToggleSymbolPage: () -> Unit,
    onOpenNumpad: () -> Unit,
    onBackToAlpha: () -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipe: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val keyGap = 5.dp
    val (r1, r2, r3) = KeyboardLayouts.symbolRows(keyboardPage, inputMode)

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(keyGap)) {
        r1.forEach { key ->
            LetterKeyCap(
                label = key.label,
                subHint = key.longPressSymbol,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = null,
                height = keyHeight,
                fontSize = keyFontSize,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onSymbol(key.output) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }
    }

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(keyGap)) {
        r2.forEach { key ->
            LetterKeyCap(
                label = key.label,
                subHint = key.longPressSymbol,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = null,
                height = keyHeight,
                fontSize = (keyFontSize.value * 0.92f).sp,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onSymbol(key.output) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(keyGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FunctionKeyCap(
            height = keyHeight,
            shape = RoundedCornerShape(8.dp),
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onToggleSymbolPage,
            modifier = Modifier.weight(1.45f)
        ) {
            Text(
                text = if (keyboardPage == KeyboardPage.SYMBOLS_PRIMARY) "=\\<" else "?123",
                color = cs.onSecondaryContainer,
                style = CompactKeyTextStyle,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }

        r3.forEach { key ->
            LetterKeyCap(
                label = key.label,
                subHint = key.longPressSymbol,
                longPressPreviewSymbol = key.longPressSymbol,
                bottomHint = null,
                height = keyHeight,
                fontSize = (keyFontSize.value * 0.92f).sp,
                showBorders = showKeyBorders,
                showPreview = keyPreviewPopup,
                longPressDelayMs = longPressDelayMs,
                onTap = { onSymbol(key.output) },
                onLongPress = key.longPressSymbol?.let { sym -> { onSymbol(sym) } },
                onLongPressHaptic = onLongPressHaptic,
                modifier = Modifier.weight(1f)
            )
        }

        BackspaceKeyCap(
            height = keyHeight,
            enableSwipeDelete = deleteSwipeChunk,
            onBackspace = onBackspace,
            onSwipeDeleteChunk = onBackspaceSwipe,
            modifier = Modifier.weight(1.45f)
        )
    }

    // 符号页底行：ABC | 1234(九宫格数字键盘) | 空格 | 。 | 回车
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(keyGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FunctionKeyCap(
            height = keyHeight,
            shape = CircleShape,
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onBackToAlpha,
            modifier = Modifier.weight(1.45f)
        ) {
            Text(
                text = "ABC",
                color = cs.onSecondaryContainer,
                style = CompactKeyTextStyle,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }

        FunctionKeyCap(
            height = keyHeight,
            shape = CircleShape,
            normalColor = cs.secondaryContainer,
            pressedColor = cs.surfaceContainerHigh,
            onClick = onOpenNumpad,
            modifier = Modifier.weight(1.15f)
        ) {
            Icon(
                imageVector = Icons.Rounded.Dialpad,
                contentDescription = "九宫格数字键盘",
                tint = cs.onSecondaryContainer,
                modifier = Modifier.size(20.dp)
            )
        }

        SpacebarKeyCap(
            height = keyHeight,
            label = "空格",
            enableSwipeCursor = false,
            showBorders = showKeyBorders,
            onTap = onSpace,
            onSwipeSteps = {},
            modifier = Modifier.weight(3.8f)
        )

        val endPunc = if (inputMode == InputMode.CHINESE) "。" else "."
        LetterKeyCap(
            label = endPunc,
            subHint = null,
            longPressPreviewSymbol = null,
            bottomHint = null,
            height = keyHeight,
            fontSize = keyFontSize,
            showBorders = showKeyBorders,
            showPreview = false,
            longPressDelayMs = longPressDelayMs,
            onTap = { onSymbol(endPunc) },
            onLongPress = null,
            onLongPressHaptic = onLongPressHaptic,
            modifier = Modifier.weight(0.95f)
        )

        PrimaryActionKeyCap(
            height = keyHeight,
            actionType = imeAction,
            hasComposing = hasComposingContent,
            onClick = onEnter,
            modifier = Modifier.weight(1.52f)
        )
    }
}

@Composable
private fun LetterKeyCap(
    label: String,
    subHint: String?,
    longPressPreviewSymbol: String?,
    bottomHint: String?,
    height: Dp,
    fontSize: TextUnit,
    showBorders: Boolean,
    showPreview: Boolean,
    longPressDelayMs: Int,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    onLongPressHaptic: () -> Unit,
    showPreviewOnLongPress: Boolean = false,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val previewController = LocalKeyPreviewController.current
    val cancelDragDistancePx = with(density) { 58.dp.toPx() }

    var pressed by remember { mutableStateOf(false) }
    // 使用普通引用保存键帽坐标，杜绝 onGloballyPositioned 触发多余重组！
    val bounds = remember { KeyBoundsHolder() }

    val normalBg = if (showBorders) cs.surfaceContainerHighest else Color.Transparent
    val pressedBg = cs.surfaceContainerHigh
    val shape = RoundedCornerShape(8.dp)

    // 按下 0ms 瞬时变色、松手 75ms 丝滑回退底色（对齐 Gboard 零 Ripple 灵动回弹）
    val bgColor by animateColorAsState(
        targetValue = if (pressed) pressedBg else normalBg,
        animationSpec = if (pressed) snap() else tween(durationMillis = 75, easing = FastOutSlowInEasing),
        label = "KeyBgDecay"
    )
    // 克制微缩放触感：按下 0.965x 紧致贴合，松手 85ms 轻盈回弹
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        animationSpec = if (pressed) {
            tween(durationMillis = 36, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 85, easing = FastOutSlowInEasing)
        },
        label = "KeyPressScale"
    )

    Box(
        modifier = modifier
            .height(height)
            .onGloballyPositioned { coords ->
                val pos = coords.positionInRoot()
                val w = coords.size.width.toFloat()
                bounds.widthPx = w
                bounds.centerXInRoot = pos.x + w / 2f
                bounds.topYInRoot = pos.y
            }
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(bgColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = if (bottomHint != null) "$label ($bottomHint)" else label
                onClick(label = "输入 $label") {
                    onTap()
                    true
                }
            }
            .pointerInput(label, longPressPreviewSymbol, showPreview, showPreviewOnLongPress, longPressDelayMs, onTap, onLongPress) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var firedLongPress = false
                    var draggedOutCancelled = false

                    // 0ms 即时弹出零 IPC 平面气泡
                    var previewId: Long? = if (showPreview && previewController != null && bounds.widthPx > 0f) {
                        previewController.show(
                            label = label,
                            centerXInRoot = bounds.centerXInRoot,
                            topYInRoot = bounds.topYInRoot,
                            keyWidthPx = bounds.widthPx
                        )
                    } else null

                    val longPressJob: Job? = if (onLongPress != null) {
                        scope.launch {
                            delay(longPressDelayMs.toLong())
                            firedLongPress = true
                            onLongPressHaptic()
                            val sym = longPressPreviewSymbol ?: subHint
                            if (sym != null && previewController != null && bounds.widthPx > 0f) {
                                if (previewId == null && (showPreview || showPreviewOnLongPress)) {
                                    previewId = previewController.show(
                                        label = label,
                                        centerXInRoot = bounds.centerXInRoot,
                                        topYInRoot = bounds.topYInRoot,
                                        keyWidthPx = bounds.widthPx
                                    )
                                }
                                previewId?.let { previewController.activateLongPress(it, sym) }
                            }
                        }
                    } else null

                    var releasedNormally = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        // 手指拖离键帽超过阈值时安全取消长按，防止误输入符号
                        if (firedLongPress) {
                            val dist = (change.position - down.position).getDistance()
                            if (dist > cancelDragDistancePx) {
                                draggedOutCancelled = true
                                pressed = false
                                previewId?.let { previewController?.release(it, immediateCancel = true) }
                                previewId = null
                                break
                            }
                        }
                        if (!change.pressed) {
                            releasedNormally = true
                            break
                        }
                    }
                    longPressJob?.cancel()
                    pressed = false
                    if (previewId != null) {
                        previewController?.release(previewId!!)
                    }

                    if (releasedNormally && !draggedOutCancelled) {
                        if (firedLongPress && onLongPress != null) {
                            onLongPress()
                        } else {
                            onTap()
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (subHint != null) {
            Text(
                text = subHint,
                color = cs.onSurfaceVariant.copy(alpha = 0.70f),
                style = CompactKeyTextStyle,
                fontSize = 9.5.sp,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 3.dp, end = 4.dp)
            )
        }

        Text(
            text = label,
            color = cs.onSurface,
            style = CompactKeyTextStyle,
            fontSize = fontSize,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            modifier = when {
                bottomHint != null -> Modifier.padding(bottom = 7.dp)
                subHint != null -> Modifier.padding(top = 2.dp)
                else -> Modifier
            }
        )

        if (bottomHint != null) {
            Text(
                text = bottomHint,
                color = cs.primary.copy(alpha = 0.82f),
                style = CompactKeyTextStyle,
                fontSize = 8.5.sp,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 2.dp)
            )
        }
    }
}

@Composable
private fun FunctionKeyCap(
    height: Dp,
    shape: Shape,
    normalColor: Color,
    pressedColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val bgColor by animateColorAsState(
        targetValue = if (pressed) pressedColor else normalColor,
        animationSpec = if (pressed) snap() else tween(durationMillis = 75, easing = FastOutSlowInEasing),
        label = "FuncBgDecay"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        animationSpec = if (pressed) {
            tween(durationMillis = 36, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 85, easing = FastOutSlowInEasing)
        },
        label = "FuncPressScale"
    )

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(bgColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    onClick()
                    true
                }
            }
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var released = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            released = true
                            break
                        }
                    }
                    pressed = false
                    if (released) onClick()
                }
            },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun BackspaceKeyCap(
    height: Dp,
    enableSwipeDelete: Boolean,
    onBackspace: () -> Unit,
    onSwipeDeleteChunk: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val swipeThresholdPx = with(LocalDensity.current) { 36.dp.toPx() }
    var pressed by remember { mutableStateOf(false) }
    val bgColor by animateColorAsState(
        targetValue = if (pressed) cs.surfaceContainerHigh else cs.secondaryContainer,
        animationSpec = if (pressed) snap() else tween(durationMillis = 75, easing = FastOutSlowInEasing),
        label = "BackspaceBgDecay"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        animationSpec = if (pressed) tween(36) else tween(85, easing = FastOutSlowInEasing),
        label = "BackspacePressScale"
    )

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(bgColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "退格删除"
                onClick(label = "退格") {
                    onBackspace()
                    true
                }
            }
            .pointerInput(enableSwipeDelete, onBackspace, onSwipeDeleteChunk) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    val startX = down.position.x
                    var swipedLeft = false
                    var repeated = false

                    val repeatJob = scope.launch {
                        delay(380L)
                        while (true) {
                            if (swipedLeft) break
                            repeated = true
                            onBackspace()
                            delay(65L)
                        }
                    }

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (enableSwipeDelete && !swipedLeft && (startX - change.position.x) > swipeThresholdPx) {
                            swipedLeft = true
                            repeatJob.cancel()
                            onSwipeDeleteChunk()
                        }
                        if (!change.pressed) break
                    }

                    repeatJob.cancel()
                    pressed = false
                    if (!swipedLeft && !repeated) {
                        onBackspace()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.Backspace,
            contentDescription = "退格",
            tint = cs.onSecondaryContainer,
            modifier = Modifier.size(21.dp)
        )
    }
}

@Composable
private fun SpacebarKeyCap(
    height: Dp,
    label: String,
    enableSwipeCursor: Boolean,
    showBorders: Boolean,
    onTap: () -> Unit,
    onSwipeSteps: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val stepPx = with(LocalDensity.current) { 20.dp.toPx() }
    var pressed by remember { mutableStateOf(false) }
    val targetBg = when {
        pressed -> cs.surfaceContainerHigh
        showBorders -> cs.surfaceContainerHighest
        else -> cs.surfaceContainer
    }
    val bgColor by animateColorAsState(
        targetValue = targetBg,
        animationSpec = if (pressed) snap() else tween(durationMillis = 75, easing = FastOutSlowInEasing),
        label = "SpaceBgDecay"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = if (pressed) tween(36) else tween(85, easing = FastOutSlowInEasing),
        label = "SpacePressScale"
    )

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(bgColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "空格：$label"
                onClick(label = label) {
                    onTap()
                    true
                }
            }
            .pointerInput(enableSwipeCursor, onTap, onSwipeSteps) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var lastStepX = down.position.x
                    var movedCursor = false

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (enableSwipeCursor) {
                            val dx = change.position.x - lastStepX
                            if (abs(dx) >= stepPx) {
                                val steps = (dx / stepPx).toInt()
                                if (steps != 0) {
                                    movedCursor = true
                                    lastStepX += steps * stepPx
                                    onSwipeSteps(steps)
                                }
                            }
                        }
                        if (!change.pressed) break
                    }
                    pressed = false
                    if (!movedCursor) {
                        onTap()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = cs.onSurfaceVariant.copy(alpha = 0.85f),
            style = CompactKeyTextStyle,
            fontSize = 14.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
private fun PrimaryActionKeyCap(
    height: Dp,
    actionType: ImeActionType,
    hasComposing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val icon: ImageVector = when {
        hasComposing -> Icons.AutoMirrored.Rounded.KeyboardReturn
        actionType == ImeActionType.SEND -> Icons.AutoMirrored.Rounded.Send
        actionType == ImeActionType.SEARCH -> Icons.Rounded.Search
        actionType == ImeActionType.DONE -> Icons.Rounded.Check
        actionType == ImeActionType.NEXT || actionType == ImeActionType.GO -> Icons.AutoMirrored.Rounded.ArrowForward
        else -> Icons.AutoMirrored.Rounded.KeyboardReturn
    }

    FunctionKeyCap(
        height = height,
        shape = CircleShape,
        normalColor = cs.primary,
        pressedColor = cs.primary.copy(alpha = 0.80f),
        onClick = onClick,
        modifier = modifier
    ) {
        Icon(
            imageVector = icon,
            contentDescription = actionType.name,
            tint = cs.onPrimary,
            modifier = Modifier.size(21.dp)
        )
    }
}
