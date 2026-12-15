package com.novaime.android.ui.topbar

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Height
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novaime.android.engine.BoundaryDirection
import com.novaime.android.model.Chunk
import com.novaime.android.model.ChunkConfidence
import com.novaime.android.model.ImeUiState
import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage
import com.novaime.android.model.ScrollDirective
import com.novaime.android.model.TopBarMode
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.ToolbarAction

/**
 * Nova 顶部候选与功能区：
 * - 输入状态下在 44dp 候选栏上方平滑展开一行 22dp 的「原始按键组合条」（参考 Gboard 对比视频），
 *   清楚展示用户敲下的全拼/双拼编码，且点击任意编码段即可直接原地改拼音纠错。
 * - 空闲状态下移除了多余的「收回输入法」按钮（由系统原生左下角 `v` 承担），保留清爽实用的工具入口。
 * - 符号页下顶栏自动切换为高频常用符号快捷条。
 */
@Composable
fun NovaTopBar(
    uiState: ImeUiState,
    settings: NovaSettings,
    onChunkClicked: (chunkIndex: Int, savedScrollIndex: Int, savedScrollOffset: Int) -> Unit,
    onRawCodeChunkTapped: (chunkIndex: Int) -> Unit,
    onOverflowLowConfidenceClicked: (chunkIndex: Int) -> Unit,
    onCandidateSelected: (String) -> Unit,
    onExitSelection: () -> Unit,
    onAnchorWordClicked: () -> Unit,
    onAdjustBoundary: (BoundaryDirection) -> Unit,
    onSetPinyinCursor: (Int) -> Unit,
    onMovePinyinCursor: (Int) -> Unit,
    onExitPinyinEditToCandidates: () -> Unit,
    onQuickSymbol: (String) -> Unit,
    onToolbarAction: (ToolbarAction) -> Unit,
    onToggleQuickSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val stagingListState = rememberLazyListState()

    LaunchedEffect(uiState.scrollDirective.revision, uiState.topBarMode) {
        if (uiState.topBarMode !is TopBarMode.Staging) return@LaunchedEffect
        val lastIdx = uiState.chunks.lastIndex
        if (lastIdx < 0) return@LaunchedEffect

        when (val directive = uiState.scrollDirective) {
            is ScrollDirective.AutoScrollToEnd -> {
                stagingListState.animateScrollToItem(lastIdx)
            }
            is ScrollDirective.KeepAnchor -> {
                val safeIdx = directive.savedScrollIndex.coerceIn(0, lastIdx)
                stagingListState.scrollToItem(safeIdx, directive.savedScrollOffset.coerceAtLeast(0))
            }
            is ScrollDirective.ScrollToChunk -> {
                val safeIdx = directive.chunkIndex.coerceIn(0, lastIdx)
                stagingListState.animateScrollToItem(safeIdx)
            }
        }
    }

    val focusedChunkIdx = when (val m = uiState.topBarMode) {
        is TopBarMode.CandidateSelect -> m.chunkIndex
        is TopBarMode.PinyinEdit -> m.chunkIndex
        else -> null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(cs.surfaceContainerLow)
    ) {
        // 原始按键组合条（仅在输入中平滑滑出 22dp，参考 Gboard 顶部拼音条，点击任意编码段可立即纠错）
        AnimatedVisibility(
            visible = uiState.hasComposingContent && uiState.chunks.isNotEmpty(),
            enter = expandVertically(
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
            ) + fadeIn(tween(90)),
            exit = shrinkVertically(
                animationSpec = spring(stiffness = Spring.StiffnessMedium)
            ) + fadeOut(tween(70))
        ) {
            RawKeystrokeBar(
                chunks = uiState.chunks,
                focusedChunkIndex = focusedChunkIdx,
                onTapChunkRaw = onRawCodeChunkTapped
            )
        }

        // 44dp 主顶栏（原地变形切换）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
        ) {
            val isSymbolModeIdle = uiState.topBarMode == TopBarMode.Idle &&
                (uiState.keyboardPage == KeyboardPage.SYMBOLS_PRIMARY ||
                    uiState.keyboardPage == KeyboardPage.SYMBOLS_SECONDARY)

            if (isSymbolModeIdle) {
                QuickSymbolBar(
                    inputMode = uiState.inputMode,
                    onSymbol = onQuickSymbol
                )
            } else {
                AnimatedContent(
                    targetState = uiState.topBarMode,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(durationMillis = 105)) togetherWith
                            fadeOut(animationSpec = tween(durationMillis = 80))
                    },
                    contentKey = { mode ->
                        when (mode) {
                            TopBarMode.Idle -> "idle"
                            TopBarMode.Staging -> "staging"
                            is TopBarMode.CandidateSelect -> "select"
                            is TopBarMode.PinyinEdit -> "pinyin_edit"
                        }
                    },
                    label = "NovaTopBarMorph"
                ) { mode ->
                    when (mode) {
                        TopBarMode.Idle -> IdleToolbar(
                            actions = settings.toolbarActions,
                            activePage = uiState.keyboardPage,
                            oneHandedMode = settings.oneHandedMode,
                            floatingMode = settings.floatingMode,
                            onAction = onToolbarAction,
                            onToggleQuickSettings = onToggleQuickSettings
                        )

                        TopBarMode.Staging -> StagingBarContent(
                            chunks = uiState.chunks,
                            listState = stagingListState,
                            settings = settings,
                            refreshedFromIndex = uiState.refreshedFromIndex,
                            refreshToken = uiState.refreshToken,
                            onChunkClicked = onChunkClicked,
                            onOverflowLowConfidenceClicked = onOverflowLowConfidenceClicked
                        )

                        is TopBarMode.CandidateSelect -> CandidateSelectBarContent(
                            chunks = uiState.chunks,
                            chunkIndex = mode.chunkIndex,
                            onExitSelection = onExitSelection,
                            onAnchorWordClicked = onAnchorWordClicked,
                            onAdjustBoundary = onAdjustBoundary,
                            onCandidateSelected = onCandidateSelected
                        )

                        is TopBarMode.PinyinEdit -> PinyinEditBarContent(
                            chunks = uiState.chunks,
                            mode = mode,
                            onBackToCandidates = onExitPinyinEditToCandidates,
                            onSetCursor = onSetPinyinCursor,
                            onMoveCursor = onMovePinyinCursor,
                            onConfirm = onExitSelection
                        )
                    }
                }
            }
        }
    }
}

/**
 * 候选词上方的 22dp 原始按键组合条（参考 Gboard 顶部拼音/双拼按键行）：
 * 清晰展示用户刚敲下的按键组合，便于实时发现错键并一键跳入原位拼音编辑。
 */
@Composable
private fun RawKeystrokeBar(
    chunks: List<Chunk>,
    focusedChunkIndex: Int?,
    onTapChunkRaw: (Int) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val rawListState = rememberLazyListState()

    LaunchedEffect(chunks.size, focusedChunkIndex) {
        val target = focusedChunkIndex ?: chunks.lastIndex
        if (target in chunks.indices) {
            rawListState.animateScrollToItem(target)
        }
    }

    LazyRow(
        state = rawListState,
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .background(cs.surfaceContainerLow)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(
            items = chunks,
            key = { i, c -> "raw_${i}_${c.rawRange.first}" }
        ) { idx, chunk ->
            val isFocused = focusedChunkIndex == idx
            val isLow = chunk.confidence == ChunkConfidence.LOW_CONFIDENCE && !chunk.isLocked
            val color = when {
                isFocused -> cs.primary
                isLow -> cs.error
                else -> cs.onSurfaceVariant.copy(alpha = 0.82f)
            }
            Text(
                text = chunk.rawPinyin,
                color = color,
                style = CompactTopBarTextStyle,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (isFocused || isLow) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (isFocused) cs.primaryContainer.copy(alpha = 0.5f) else Color.Transparent)
                    .instantTap { onTapChunkRaw(idx) }
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            )
        }
    }
}

/**
 * 符号页下的高频符号快捷滑动条。
 */
@Composable
private fun QuickSymbolBar(
    inputMode: InputMode,
    onSymbol: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val symbols = if (inputMode == InputMode.CHINESE) {
        listOf("，", "。", "？", "！", "、", "：", "；", "“", "”", "（", "）", "【", "】", "《", "》", "……", "——", "·", "~", "@", "#")
    } else {
        listOf(",", ".", "?", "!", ":", ";", "\"", "'", "(", ")", "[", "]", "{", "}", "/", "\\", "@", "#", "$", "%", "&", "*")
    }
    LazyRow(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(symbols) { _, sym ->
            InstantPressPill(
                normalColor = Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = RoundedCornerShape(8.dp),
                onClick = { onSymbol(sym) },
                modifier = Modifier.height(34.dp)
            ) {
                Text(
                    text = sym,
                    color = cs.onSurface,
                    fontSize = 16.sp,
                    modifier = Modifier.padding(horizontal = 10.dp)
                )
            }
        }
    }
}

/**
 * 用户完全可自由定制的 44dp 顶部快捷功能栏（最多 5 个自选工具 + 右侧固定键盘内小设置按钮）。
 * 不再占用顶部空间显示当前中文输入方案名称（已由空格键承载）。
 */
@Composable
private fun IdleToolbar(
    actions: List<ToolbarAction>,
    activePage: KeyboardPage,
    oneHandedMode: OneHandedMode,
    floatingMode: Boolean,
    onAction: (ToolbarAction) -> Unit,
    onToggleQuickSettings: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val visibleActions = actions.take(5)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        visibleActions.forEach { action ->
            val isActive = when (action) {
                ToolbarAction.CLIPBOARD -> activePage == KeyboardPage.CLIPBOARD
                ToolbarAction.TEXT_EDIT -> activePage == KeyboardPage.TEXT_EDIT
                ToolbarAction.FLOATING -> floatingMode
                ToolbarAction.NUMPAD -> activePage == KeyboardPage.NUMPAD
                ToolbarAction.SYMBOLS -> activePage == KeyboardPage.SYMBOLS_PRIMARY || activePage == KeyboardPage.SYMBOLS_SECONDARY
                ToolbarAction.ONE_HANDED -> oneHandedMode != OneHandedMode.OFF
                else -> false
            }
            val icon = when (action) {
                ToolbarAction.CLIPBOARD -> Icons.Rounded.ContentPaste
                ToolbarAction.TEXT_EDIT -> Icons.Rounded.OpenWith
                ToolbarAction.FLOATING -> Icons.Rounded.PictureInPictureAlt
                ToolbarAction.NUMPAD -> Icons.Rounded.Dialpad
                ToolbarAction.RESIZE -> Icons.Rounded.Height
                ToolbarAction.ONE_HANDED -> Icons.Rounded.Smartphone
                ToolbarAction.SYMBOLS -> Icons.Rounded.Tag
                ToolbarAction.LANGUAGE -> Icons.Rounded.Translate
                ToolbarAction.CLEAR_BUFFER -> Icons.AutoMirrored.Rounded.Backspace
            }

            InstantPressPill(
                normalColor = if (isActive) cs.secondaryContainer else Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = CircleShape,
                onClick = { onAction(action) },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = action.label,
                    tint = if (isActive) cs.onSecondaryContainer else cs.onSurfaceVariant,
                    modifier = Modifier.size(21.dp)
                )
            }
        }

        // 右侧固定入口：点开键盘内部小设置 & 顶栏自由定制面板
        val settingsOpen = activePage == KeyboardPage.QUICK_SETTINGS
        InstantPressPill(
            normalColor = if (settingsOpen) cs.secondaryContainer else Color.Transparent,
            pressedColor = cs.surfaceContainerHigh,
            shape = CircleShape,
            onClick = onToggleQuickSettings,
            modifier = Modifier.size(38.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = "快捷设置与顶栏自定义",
                tint = if (settingsOpen) cs.onSecondaryContainer else cs.onSurfaceVariant,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun StagingBarContent(
    chunks: List<Chunk>,
    listState: LazyListState,
    settings: NovaSettings,
    refreshedFromIndex: Int?,
    refreshToken: Long,
    onChunkClicked: (Int, Int, Int) -> Unit,
    onOverflowLowConfidenceClicked: (Int) -> Unit
) {
    val cs = MaterialTheme.colorScheme

    val hiddenLeftLowConfidenceIndex by remember(chunks, listState) {
        derivedStateOf {
            val firstIdx = listState.firstVisibleItemIndex
            val firstOffset = listState.firstVisibleItemScrollOffset
            chunks.indices.firstOrNull { idx ->
                val c = chunks[idx]
                val isLow = c.confidence == ChunkConfidence.LOW_CONFIDENCE && !c.isLocked
                val isHiddenLeft = idx < firstIdx || (idx == firstIdx && firstOffset > 20)
                isLow && isHiddenLeft
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            itemsIndexed(
                items = chunks,
                key = { index, chunk -> "chunk_${index}_${chunk.rawRange.first}" }
            ) { index, chunk ->
                val shouldFadeRefresh = refreshedFromIndex != null && index >= refreshedFromIndex
                StagingChunkItem(
                    chunk = chunk,
                    showRewrittenHighlight = settings.showRewrittenHighlight,
                    shouldFadeRefresh = shouldFadeRefresh,
                    refreshToken = refreshToken,
                    onClick = {
                        onChunkClicked(
                            index,
                            listState.firstVisibleItemIndex,
                            listState.firstVisibleItemScrollOffset
                        )
                    }
                )
            }
        }

        val targetHiddenIdx = hiddenLeftLowConfidenceIndex
        if (settings.leftOverflowWarning && targetHiddenIdx != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .width(42.dp)
                    .background(
                        Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0.0f to cs.errorContainer.copy(alpha = 0.96f),
                                0.58f to cs.errorContainer.copy(alpha = 0.72f),
                                1.0f to Color.Transparent
                            )
                        )
                    )
                    .instantTap { onOverflowLowConfidenceClicked(targetHiddenIdx) },
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    modifier = Modifier.padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(cs.error)
                    )
                }
            }
        }
    }
}

@Composable
private fun StagingChunkItem(
    chunk: Chunk,
    showRewrittenHighlight: Boolean,
    shouldFadeRefresh: Boolean,
    refreshToken: Long,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val fadeAlpha = remember { Animatable(1f) }

    LaunchedEffect(refreshToken, shouldFadeRefresh) {
        if (shouldFadeRefresh && refreshToken > 0L) {
            fadeAlpha.snapTo(0.32f)
            fadeAlpha.animateTo(1f, animationSpec = tween(durationMillis = 160))
        } else {
            fadeAlpha.snapTo(1f)
        }
    }

    val effectiveConfidence = if (chunk.isLocked) ChunkConfidence.LOCKED else chunk.confidence

    val containerColor = when (effectiveConfidence) {
        ChunkConfidence.HIGH_CONFIDENCE -> Color.Transparent
        ChunkConfidence.MODEL_REWRITTEN -> if (showRewrittenHighlight) cs.tertiaryContainer else Color.Transparent
        ChunkConfidence.LOW_CONFIDENCE -> cs.errorContainer
        ChunkConfidence.LOCKED -> Color.Transparent
    }
    val pressedColor = when (effectiveConfidence) {
        ChunkConfidence.LOW_CONFIDENCE -> cs.errorContainer.copy(alpha = 0.78f)
        else -> cs.surfaceContainerHigh
    }
    val textColor = when (effectiveConfidence) {
        ChunkConfidence.HIGH_CONFIDENCE -> cs.onSurface
        ChunkConfidence.MODEL_REWRITTEN -> if (showRewrittenHighlight) cs.onTertiaryContainer else cs.onSurface
        ChunkConfidence.LOW_CONFIDENCE -> cs.onErrorContainer
        ChunkConfidence.LOCKED -> cs.onSurface
    }
    val dashColor = cs.error

    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .alpha(fadeAlpha.value)
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) pressedColor else containerColor)
            .then(
                if (effectiveConfidence == ChunkConfidence.LOW_CONFIDENCE) {
                    Modifier.drawBehind {
                        val stroke = 1.5.dp.toPx()
                        val y = size.height - 2.5.dp.toPx()
                        drawLine(
                            color = dashColor,
                            start = Offset(7.dp.toPx(), y),
                            end = Offset(size.width - 7.dp.toPx(), y),
                            strokeWidth = stroke,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                        )
                    }
                } else {
                    Modifier
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "词块 ${chunk.text}"
                onClick(label = "选择 ${chunk.text} 的备选词") {
                    onClick()
                    true
                }
            }
            .pointerInput(onClick) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    val up = waitForUpOrCancellation()
                    pressed = false
                    if (up != null) {
                        onClick()
                    }
                }
            }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (chunk.isLocked || effectiveConfidence == ChunkConfidence.LOCKED) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .height(14.dp)
                        .clip(CircleShape)
                        .background(cs.primary)
                )
            }
            Text(
                text = chunk.text,
                color = textColor,
                style = CompactTopBarTextStyle,
                fontSize = 18.sp,
                fontWeight = if (effectiveConfidence == ChunkConfidence.LOW_CONFIDENCE) {
                    FontWeight.Medium
                } else {
                    FontWeight.Normal
                },
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun CandidateSelectBarContent(
    chunks: List<Chunk>,
    chunkIndex: Int,
    onExitSelection: () -> Unit,
    onAnchorWordClicked: () -> Unit,
    onAdjustBoundary: (BoundaryDirection) -> Unit,
    onCandidateSelected: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val chunk = chunks.getOrNull(chunkIndex) ?: return

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InstantPressPill(
            normalColor = Color.Transparent,
            pressedColor = cs.surfaceContainerHigh,
            shape = CircleShape,
            onClick = onExitSelection,
            modifier = Modifier.size(32.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "返回待输出区",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(Modifier.width(3.dp))

        InstantPressPill(
            normalColor = cs.secondaryContainer,
            pressedColor = cs.secondaryContainer.copy(alpha = 0.72f),
            shape = RoundedCornerShape(10.dp),
            onClick = onAnchorWordClicked,
            modifier = Modifier.height(32.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = chunk.text,
                    color = cs.onSecondaryContainer,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = "修改原始拼音",
                    tint = cs.onSecondaryContainer.copy(alpha = 0.72f),
                    modifier = Modifier.size(12.dp)
                )
            }
        }

        Spacer(Modifier.width(4.dp))

        InstantPressPill(
            normalColor = if (chunk.canMergeLeft) cs.surfaceContainerHighest else cs.surfaceContainer,
            pressedColor = cs.surfaceContainerHigh,
            shape = RoundedCornerShape(8.dp),
            enabled = chunk.canMergeLeft,
            onClick = { onAdjustBoundary(BoundaryDirection.MERGE_LEFT) },
            modifier = Modifier.height(28.dp)
        ) {
            Text(
                text = "←+",
                color = if (chunk.canMergeLeft) cs.onSurface else cs.onSurfaceVariant.copy(alpha = 0.35f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 6.dp)
            )
        }

        Spacer(Modifier.width(3.dp))

        InstantPressPill(
            normalColor = if (chunk.canSplitRight) cs.surfaceContainerHighest else cs.surfaceContainer,
            pressedColor = cs.surfaceContainerHigh,
            shape = RoundedCornerShape(8.dp),
            enabled = chunk.canSplitRight,
            onClick = { onAdjustBoundary(BoundaryDirection.SPLIT_RIGHT) },
            modifier = Modifier.height(28.dp)
        ) {
            Text(
                text = "-→",
                color = if (chunk.canSplitRight) cs.onSurface else cs.onSurfaceVariant.copy(alpha = 0.35f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 6.dp)
            )
        }

        Box(
            modifier = Modifier
                .padding(horizontal = 6.dp)
                .width(1.dp)
                .height(20.dp)
                .background(cs.outlineVariant.copy(alpha = 0.7f))
        )

        LazyRow(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            contentPadding = PaddingValues(end = 6.dp)
        ) {
            itemsIndexed(
                items = chunk.candidates,
                key = { i, item -> "${i}_${item.text}" }
            ) { _, option ->
                val isCurrent = option.text == chunk.text
                InstantPressPill(
                    normalColor = if (isCurrent) cs.primaryContainer else cs.surfaceContainerHighest,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = { onCandidateSelected(option.text) },
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        text = option.text,
                        color = if (isCurrent) cs.onPrimaryContainer else cs.onSurface,
                        style = CompactTopBarTextStyle,
                        fontSize = 16.sp,
                        fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 11.dp),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun PinyinEditBarContent(
    chunks: List<Chunk>,
    mode: TopBarMode.PinyinEdit,
    onBackToCandidates: () -> Unit,
    onSetCursor: (Int) -> Unit,
    onMoveCursor: (Int) -> Unit,
    onConfirm: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val liveWord = chunks.getOrNull(mode.chunkIndex)?.text.orEmpty()
    val scrollState = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InstantPressPill(
            normalColor = Color.Transparent,
            pressedColor = cs.surfaceContainerHigh,
            shape = CircleShape,
            onClick = onBackToCandidates,
            modifier = Modifier.size(32.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "返回备选",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        InstantPressPill(
            normalColor = cs.surfaceContainer,
            pressedColor = cs.surfaceContainerHigh,
            shape = CircleShape,
            onClick = { onMoveCursor(-1) },
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                contentDescription = "光标左移",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(Modifier.width(4.dp))

        Row(
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(cs.surfaceContainerHighest)
                .border(1.dp, cs.primary.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                .horizontalScroll(scrollState)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val pinyin = mode.editingPinyin
            val cursor = mode.cursorPosition.coerceIn(0, pinyin.length)

            if (pinyin.isEmpty()) {
                PinyinCursorBar(cs.primary)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "输入拼音…",
                    color = cs.onSurfaceVariant.copy(alpha = 0.6f),
                    fontSize = 13.sp
                )
            } else {
                for (i in 0..pinyin.length) {
                    if (i == cursor) {
                        PinyinCursorBar(cs.primary)
                    }
                    if (i < pinyin.length) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .instantTap { onSetCursor(i + 1) }
                                .padding(horizontal = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = pinyin[i].toString(),
                                color = cs.onSurface,
                                fontSize = 16.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.width(4.dp))

        InstantPressPill(
            normalColor = cs.surfaceContainer,
            pressedColor = cs.surfaceContainerHigh,
            shape = CircleShape,
            onClick = { onMoveCursor(1) },
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "光标右移",
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(Modifier.width(6.dp))

        if (liveWord.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .height(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(cs.tertiaryContainer)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = liveWord,
                    color = cs.onTertiaryContainer,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(4.dp))
        }

        InstantPressPill(
            normalColor = cs.primary,
            pressedColor = cs.primary.copy(alpha = 0.8f),
            shape = CircleShape,
            onClick = onConfirm,
            modifier = Modifier.size(30.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "完成拼音修改",
                tint = cs.onPrimary,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

@Composable
private fun PinyinCursorBar(color: Color) {
    Box(
        modifier = Modifier
            .width(2.dp)
            .height(18.dp)
            .clip(CircleShape)
            .background(color)
    )
}

@Composable
private fun InstantPressPill(
    normalColor: Color,
    pressedColor: Color,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(shape)
            .background(if (pressed && enabled) pressedColor else normalColor)
            .then(
                if (enabled) {
                    Modifier
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            onClick {
                                onClick()
                                true
                            }
                        }
                        .pointerInput(onClick) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                pressed = true
                                val up = waitForUpOrCancellation()
                                pressed = false
                                if (up != null) {
                                    onClick()
                                }
                            }
                        }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

private val CompactTopBarTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both
    )
)

private fun Modifier.instantTap(onTap: () -> Unit): Modifier = pointerInput(onTap) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        val up = waitForUpOrCancellation()
        if (up != null) onTap()
    }
}
