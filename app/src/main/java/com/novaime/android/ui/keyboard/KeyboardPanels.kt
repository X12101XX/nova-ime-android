package com.novaime.android.ui.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.LastPage
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FirstPage
import androidx.compose.material.icons.rounded.Height
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novaime.android.model.CursorDirection
import com.novaime.android.model.TextContextAction
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.PinyinScheme
import com.novaime.android.settings.ToolbarAction
import com.novaime.android.state.ClipboardEntry
import com.novaime.android.state.ClipboardHistoryStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Gboard 同款「文本编辑与光标选择」面板：
 * - 左侧：选择模式开关（点亮后按方向键精准扩选文本）、全选、剪切
 * - 中央：四向光标导航键（支持长按连移）+ 行首/行尾 + 复制/粘贴
 * - 右侧：退格 + 返回 ABC
 */
@Composable
fun TextEditPanel(
    onMoveCursor: (CursorDirection, Boolean) -> Unit,
    onContextAction: (TextContextAction) -> Unit,
    onBackspace: () -> Unit,
    onBackToAlpha: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    var selecting by remember { mutableStateOf(false) }
    val gap = 6.dp

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(gap)
    ) {
        // 左侧操作列：选择开关 / 全选 / 剪切
        Column(
            modifier = Modifier
                .weight(1.05f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(gap)
        ) {
            PanelActionButton(
                normalColor = if (selecting) cs.primary else cs.secondaryContainer,
                pressedColor = cs.surfaceContainerHigh,
                shape = RoundedCornerShape(10.dp),
                onClick = { selecting = !selecting },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Text(
                    text = if (selecting) "选择中" else "选择",
                    color = if (selecting) cs.onPrimary else cs.onSecondaryContainer,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            PanelActionButton(
                normalColor = cs.surfaceContainerHighest,
                pressedColor = cs.surfaceContainerHigh,
                shape = RoundedCornerShape(10.dp),
                onClick = { onContextAction(TextContextAction.SELECT_ALL) },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(Icons.Rounded.SelectAll, null, tint = cs.onSurface, modifier = Modifier.size(16.dp))
                    Text("全选", color = cs.onSurface, fontSize = 13.sp)
                }
            }

            PanelActionButton(
                normalColor = cs.surfaceContainerHighest,
                pressedColor = cs.surfaceContainerHigh,
                shape = RoundedCornerShape(10.dp),
                onClick = {
                    onContextAction(TextContextAction.CUT)
                    selecting = false
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(Icons.Rounded.ContentCut, null, tint = cs.onSurface, modifier = Modifier.size(16.dp))
                    Text("剪切", color = cs.onSurface, fontSize = 13.sp)
                }
            }
        }

        // 中央 3×3 光标与复制/粘贴网格
        Column(
            modifier = Modifier
                .weight(2.2f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(gap)
        ) {
            // 行 1：行首 | ↑ | 行尾
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap)
            ) {
                PanelActionButton(
                    normalColor = cs.surfaceContainerHighest,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = { onMoveCursor(CursorDirection.LINE_START, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(Icons.Rounded.FirstPage, "行首", tint = cs.onSurface, modifier = Modifier.size(20.dp))
                }
                RepeatableDirectionButton(
                    icon = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "上移",
                    onStep = { onMoveCursor(CursorDirection.UP, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                PanelActionButton(
                    normalColor = cs.surfaceContainerHighest,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = { onMoveCursor(CursorDirection.LINE_END, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Icon(Icons.AutoMirrored.Rounded.LastPage, "行尾", tint = cs.onSurface, modifier = Modifier.size(20.dp))
                }
            }

            // 行 2：← | 复制 | →
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap)
            ) {
                RepeatableDirectionButton(
                    icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = "左移",
                    onStep = { onMoveCursor(CursorDirection.LEFT, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                PanelActionButton(
                    normalColor = cs.secondaryContainer,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = {
                        onContextAction(TextContextAction.COPY)
                        selecting = false
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.ContentCopy, "复制", tint = cs.onSecondaryContainer, modifier = Modifier.size(17.dp))
                        Text("复制", color = cs.onSecondaryContainer, fontSize = 11.sp)
                    }
                }
                RepeatableDirectionButton(
                    icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "右移",
                    onStep = { onMoveCursor(CursorDirection.RIGHT, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }

            // 行 3：粘贴 | ↓ | 返回 ABC
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap)
            ) {
                PanelActionButton(
                    normalColor = cs.secondaryContainer,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = { onContextAction(TextContextAction.PASTE) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.ContentPaste, "粘贴", tint = cs.onSecondaryContainer, modifier = Modifier.size(17.dp))
                        Text("粘贴", color = cs.onSecondaryContainer, fontSize = 11.sp)
                    }
                }
                RepeatableDirectionButton(
                    icon = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "下移",
                    onStep = { onMoveCursor(CursorDirection.DOWN, selecting) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                PanelActionButton(
                    normalColor = cs.primary,
                    pressedColor = cs.primary.copy(alpha = 0.8f),
                    shape = RoundedCornerShape(10.dp),
                    onClick = onBackToAlpha,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    Text("ABC", color = cs.onPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        // 右侧退格列
        Column(
            modifier = Modifier
                .weight(0.75f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(gap)
        ) {
            RepeatableDirectionButton(
                icon = Icons.AutoMirrored.Rounded.Backspace,
                contentDescription = "退格",
                containerColor = cs.secondaryContainer,
                iconTint = cs.onSecondaryContainer,
                onStep = onBackspace,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        }
    }
}

/**
 * Gboard 同款「剪贴板历史与置顶」面板。
 */
@Composable
fun ClipboardPanel(
    clipboardStore: ClipboardHistoryStore?,
    historyEnabled: Boolean,
    onToggleHistory: (Boolean) -> Unit,
    onPasteText: (String) -> Unit,
    onBackToAlpha: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val entries = clipboardStore?.entries?.collectAsState()?.value ?: emptyList()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        // 紧凑头栏：返回 | 剪贴板开关 | 清空未置顶
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PanelActionButton(
                normalColor = Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = CircleShape,
                onClick = onBackToAlpha,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "剪贴板 (${entries.size})",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (entries.any { !it.pinned }) {
                PanelActionButton(
                    normalColor = Color.Transparent,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(8.dp),
                    onClick = { clipboardStore?.clearUnpinned() },
                    modifier = Modifier.height(26.dp)
                ) {
                    Text(
                        text = "清空未置顶",
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Switch(
                checked = historyEnabled,
                onCheckedChange = onToggleHistory
            )
        }

        Spacer(Modifier.height(4.dp))

        if (!historyEnabled) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("已暂停记录剪贴板，打开右上角开关即可自动保存复制内容", fontSize = 12.sp, color = cs.onSurfaceVariant)
            }
        } else if (entries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无剪贴板记录，复制任意文本后将自动显示在此处", fontSize = 12.sp, color = cs.onSurfaceVariant)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 4.dp)
            ) {
                items(items = entries, key = { it.id }) { item ->
                    ClipboardCard(
                        entry = item,
                        onPaste = { onPasteText(item.text) },
                        onTogglePin = { clipboardStore?.togglePin(item.id) },
                        onDelete = { clipboardStore?.delete(item.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ClipboardCard(
    entry: ClipboardEntry,
    onPaste: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) cs.surfaceContainerHigh else cs.surfaceContainerHighest)
            .then(
                if (entry.pinned) {
                    Modifier.border(1.dp, cs.primary.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                } else Modifier
            )
            .padding(horizontal = 9.dp, vertical = 7.dp)
    ) {
        // 仅正文区域响应粘贴点击，与底部「置顶/删除」按钮手势完全隔离，绝不会删除/置顶时误触发粘贴！
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = "粘贴：${entry.text.take(32)}"
                    onClick(label = "粘贴") {
                        onPaste()
                        true
                    }
                }
                .pointerInput(onPaste) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()
                        pressed = true
                        var released = false
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) {
                                ch.consume()
                                released = true
                                break
                            }
                        }
                        pressed = false
                        if (released) onPaste()
                    }
                }
        ) {
            Text(
                text = entry.text,
                color = cs.onSurface,
                fontSize = 13.sp,
                lineHeight = 17.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PanelActionButton(
                normalColor = if (entry.pinned) cs.primaryContainer else Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = CircleShape,
                onClick = onTogglePin,
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PushPin,
                    contentDescription = "置顶",
                    tint = if (entry.pinned) cs.onPrimaryContainer else cs.onSurfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.size(13.dp)
                )
            }
            Spacer(Modifier.width(4.dp))
            PanelActionButton(
                normalColor = Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = CircleShape,
                onClick = onDelete,
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "删除",
                    tint = cs.onSurfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

/**
 * 键盘内嵌小设置与「顶部工具栏自由自定义」面板（点击顶栏设置图标直接原地打开，不跳离当前聊天 App！）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickSettingsPanel(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository?,
    onEnterResize: () -> Unit,
    onOpenFullSettings: () -> Unit,
    onBackToAlpha: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        // 标题行
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PanelActionButton(
                normalColor = Color.Transparent,
                pressedColor = cs.surfaceContainerHigh,
                shape = CircleShape,
                onClick = onBackToAlpha,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "快捷设置 · 顶栏自定义",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                modifier = Modifier.weight(1f)
            )
            PanelActionButton(
                normalColor = cs.secondaryContainer,
                pressedColor = cs.surfaceContainerHigh,
                shape = RoundedCornerShape(8.dp),
                onClick = onOpenFullSettings,
                modifier = Modifier.height(26.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text("完整设置", fontSize = 11.sp, color = cs.onSecondaryContainer, fontWeight = FontWeight.Medium)
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = cs.onSecondaryContainer, modifier = Modifier.size(12.dp))
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 1. 自由勾选顶部 44dp 功能栏控件（最多 5 个）
            Text(
                text = "顶部功能栏控件（已选 ${settings.toolbarActions.size}/5，点击开关）",
                fontSize = 11.sp,
                color = cs.primary,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ToolbarAction.entries.forEach { action ->
                    val selected = action in settings.toolbarActions
                    ToggleChipPill(
                        label = action.label,
                        selected = selected,
                        onClick = {
                            settingsRepo?.update { cur ->
                                val next = if (selected) {
                                    if (cur.toolbarActions.size > 1) cur.toolbarActions - action else cur.toolbarActions
                                } else {
                                    (cur.toolbarActions + action).takeLast(5)
                                }
                                cur.copy(toolbarActions = next)
                            }
                        }
                    )
                }
            }

            // 2. 一键切换输入方案
            Text(
                text = "中文方案",
                fontSize = 11.sp,
                color = cs.primary,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                PinyinScheme.entries.forEach { scheme ->
                    ToggleChipPill(
                        label = scheme.shortLabel,
                        selected = settings.pinyinScheme == scheme,
                        onClick = { settingsRepo?.update { it.copy(pinyinScheme = scheme) } }
                    )
                }
            }

            // 3. 常用快捷键开关
            Text(
                text = "常用开关",
                fontSize = 11.sp,
                color = cs.primary,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ToggleChipPill(
                    label = "悬浮键盘",
                    selected = settings.floatingMode,
                    onClick = {
                        settingsRepo?.update {
                            it.copy(
                                floatingMode = !it.floatingMode,
                                oneHandedMode = if (!it.floatingMode) OneHandedMode.OFF else it.oneHandedMode
                            )
                        }
                    }
                )
                ToggleChipPill(
                    label = "按键气泡",
                    selected = settings.keyPreviewPopup,
                    onClick = { settingsRepo?.update { it.copy(keyPreviewPopup = !it.keyPreviewPopup) } }
                )
                ToggleChipPill(
                    label = "按键边框",
                    selected = settings.showKeyBorders,
                    onClick = { settingsRepo?.update { it.copy(showKeyBorders = !it.showKeyBorders) } }
                )
                ToggleChipPill(
                    label = "数字行",
                    selected = settings.showNumberRow,
                    onClick = { settingsRepo?.update { it.copy(showNumberRow = !it.showNumberRow) } }
                )
                ToggleChipPill(
                    label = "双拼提示",
                    selected = settings.showShuangpinHints,
                    onClick = { settingsRepo?.update { it.copy(showShuangpinHints = !it.showShuangpinHints) } }
                )
                ToggleChipPill(
                    label = "振动",
                    selected = settings.hapticFeedback,
                    onClick = { settingsRepo?.update { it.copy(hapticFeedback = !it.hapticFeedback) } }
                )
                PanelActionButton(
                    normalColor = cs.surfaceContainerHighest,
                    pressedColor = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    onClick = onEnterResize,
                    modifier = Modifier.height(30.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.Height, null, tint = cs.onSurface, modifier = Modifier.size(14.dp))
                        Text("调整大小", fontSize = 12.sp, color = cs.onSurface)
                    }
                }
            }

            // 4. 气泡停留时长快捷微调（无需跳出当前 App 即可实时微调测试）
            if (settings.keyPreviewPopup) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "气泡停留时长",
                        fontSize = 11.sp,
                        color = cs.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${settings.keyPreviewDurationMs} ms",
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariant,
                        fontWeight = FontWeight.Medium
                    )
                }
                Slider(
                    value = settings.keyPreviewDurationMs.toFloat(),
                    onValueChange = { v ->
                        val snapped = (kotlin.math.round(v / 10f).toInt() * 10).coerceIn(30, 300)
                        settingsRepo?.update { it.copy(keyPreviewDurationMs = snapped) }
                    },
                    valueRange = 30f..300f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                )
            }
        }
    }
}

@Composable
private fun ToggleChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    PanelActionButton(
        normalColor = if (selected) cs.primaryContainer else cs.surfaceContainerHighest,
        pressedColor = cs.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        onClick = onClick,
        modifier = Modifier.height(30.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (selected) {
                Icon(Icons.Rounded.Check, null, tint = cs.onPrimaryContainer, modifier = Modifier.size(13.dp))
            }
            Text(
                text = label,
                fontSize = 12.sp,
                color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
            )
        }
    }
}

@Composable
private fun RepeatableDirectionButton(
    icon: ImageVector,
    contentDescription: String,
    onStep: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    iconTint: Color = MaterialTheme.colorScheme.onSurface
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) cs.surfaceContainerHigh else containerColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
                onClick(label = contentDescription) {
                    onStep()
                    true
                }
            }
            .pointerInput(onStep) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    down.consume()
                    pressed = true
                    var repeated = false
                    val job = scope.launch {
                        delay(320L)
                        while (true) {
                            repeated = true
                            onStep()
                            delay(65L)
                        }
                    }
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                    }
                    job.cancel()
                    pressed = false
                    if (!repeated) onStep()
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription, tint = iconTint, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun PanelActionButton(
    normalColor: Color,
    pressedColor: Color,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (pressed) pressedColor else normalColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    onClick()
                    true
                }
            }
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    down.consume()
                    pressed = true
                    var released = false
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) {
                            ch.consume()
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
