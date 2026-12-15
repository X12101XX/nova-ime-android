package com.novaime.android.ui.sandbox

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.LibraryBooks
import androidx.compose.material.icons.rounded.Gesture
import androidx.compose.material.icons.rounded.Height
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Spellcheck
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novaime.android.BuildConfig
import com.novaime.android.engine.NeuralModelManager
import com.novaime.android.engine.NeuralModelTier
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.PinyinScheme
import com.novaime.android.settings.ThemeMode
import kotlin.math.roundToInt

/**
 * 参照 Gboard 截图（图一、图二）重构的两级设置目录，清爽克制、查找直观。
 */
enum class SettingsDestination(val title: String) {
    HOME("Nova 星语设置"),
    LANGUAGE("语言与输入方案"),
    PREFERENCES("偏好设置"),
    THEME("主题与外观"),
    CORRECTION("更正与星语引擎"),
    LEXICON("词库与短语管理"),
    GESTURES("滑行控制"),
    ABOUT("关于与重置")
}

@Composable
fun SettingsScreen(
    currentDestination: SettingsDestination,
    onNavigate: (SettingsDestination) -> Unit,
    onOpenSandbox: (startInResizeMode: Boolean) -> Unit,
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository,
    lexiconStore: NovaLexiconStore,
    modelManager: NeuralModelManager,
    modifier: Modifier = Modifier
) {
    BackHandler(enabled = currentDestination != SettingsDestination.HOME) {
        onNavigate(SettingsDestination.HOME)
    }

    AnimatedContent(
        targetState = currentDestination,
        transitionSpec = {
            fadeIn(tween(130)) togetherWith fadeOut(tween(100))
        },
        modifier = modifier.fillMaxSize(),
        label = "GboardStyleSettingsNav"
    ) { dest ->
        when (dest) {
            SettingsDestination.HOME -> SettingsHomeList(
                settings = settings,
                lexiconStore = lexiconStore,
                onNavigate = onNavigate,
                onOpenSandbox = { onOpenSandbox(false) }
            )

            SettingsDestination.LANGUAGE -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                LanguageSettingsPage(settings = settings, settingsRepo = settingsRepo)
            }

            SettingsDestination.PREFERENCES -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                PreferencesSettingsPage(
                    settings = settings,
                    settingsRepo = settingsRepo,
                    onLaunchInteractiveResize = { onOpenSandbox(true) }
                )
            }

            SettingsDestination.THEME -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                ThemeSettingsPage(settings = settings, settingsRepo = settingsRepo)
            }

            SettingsDestination.CORRECTION -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                CorrectionAndEnginePage(
                    settings = settings,
                    settingsRepo = settingsRepo,
                    lexiconStore = lexiconStore,
                    modelManager = modelManager,
                    onOpenLexiconManagement = { onNavigate(SettingsDestination.LEXICON) }
                )
            }

            SettingsDestination.LEXICON -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                LexiconManagementPage(lexiconStore = lexiconStore)
            }

            SettingsDestination.GESTURES -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                GesturesSettingsPage(settings = settings, settingsRepo = settingsRepo)
            }

            SettingsDestination.ABOUT -> SubSettingsContainer(
                title = dest.title,
                onBack = { onNavigate(SettingsDestination.HOME) }
            ) {
                AboutSettingsPage(settingsRepo = settingsRepo, lexiconStore = lexiconStore)
            }
        }
    }
}

/**
 * 一级设置首页：精确对标 Gboard 图一/图二的留白与清爽列表结构。
 */
@Composable
private fun SettingsHomeList(
    settings: NovaSettings,
    lexiconStore: NovaLexiconStore,
    onNavigate: (SettingsDestination) -> Unit,
    onOpenSandbox: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val lexiconVersion by lexiconStore.lexiconVersion.collectAsState()
    val dictCount = remember(lexiconVersion) { lexiconStore.customDicts.listDicts().size }
    val phraseCount = remember(lexiconVersion) { lexiconStore.customPhrases.count }
    val learnedPhraseCount = remember(lexiconVersion) { lexiconStore.userLearning.learnedPhraseCount }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp)
    ) {
        Text(
            text = "Nova 星语设置",
            fontSize = 28.sp,
            fontWeight = FontWeight.Normal,
            color = cs.onSurface,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 18.dp)
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Language,
            title = "语言与输入方案",
            subtitle = "简体中文（${settings.pinyinScheme.label}）、English (QWERTY)",
            onClick = { onNavigate(SettingsDestination.LANGUAGE) }
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Tune,
            title = "偏好设置",
            subtitle = "键盘高度 ${settings.keyboardHeightDp.roundToInt()}dp · 振动 · 音效 · 长按",
            onClick = { onNavigate(SettingsDestination.PREFERENCES) }
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Palette,
            title = "主题与外观",
            subtitle = buildString {
                append(if (settings.dynamicColor) "Material You 动态取色" else "中性蓝灰")
                append(" · ${settings.themeMode.label}")
                append(" · 字体 ${(settings.keyFontScale * 100).roundToInt()}%")
            },
            onClick = { onNavigate(SettingsDestination.THEME) }
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Spellcheck,
            title = "更正与星语引擎",
            subtitle = "内置 GPT-2 神经网络 · 142k 词库自学习 · 按需模型管理",
            onClick = { onNavigate(SettingsDestination.CORRECTION) }
        )

        GboardCategoryRow(
            icon = Icons.AutoMirrored.Rounded.LibraryBooks,
            title = "词库与短语管理",
            subtitle = if (dictCount > 0 || phraseCount > 0 || learnedPhraseCount > 0) {
                "$dictCount 个外部词库 · $phraseCount 条短语 · $learnedPhraseCount 个个人词条"
            } else {
                "导入 .dict.yaml / .txt 词库 · 添加整句词条 · 自定义短语"
            },
            onClick = { onNavigate(SettingsDestination.LEXICON) }
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Gesture,
            title = "滑行控制",
            subtitle = "空格滑行光标 · 退格左滑删除词块",
            onClick = { onNavigate(SettingsDestination.GESTURES) }
        )

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 24.dp),
            color = cs.outlineVariant.copy(alpha = 0.45f)
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Science,
            title = "交互测试沙盒",
            subtitle = "全拼 / 双拼实时试用 · 拖拽调高 · 受限宿主降级验收",
            onClick = onOpenSandbox
        )

        GboardCategoryRow(
            icon = Icons.Rounded.Info,
            title = "关于与重置",
            subtitle = "版本 ${BuildConfig.VERSION_NAME} · 恢复默认设置",
            onClick = { onNavigate(SettingsDestination.ABOUT) }
        )

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun GboardCategoryRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(24.dp)
        )
        Spacer(Modifier.width(24.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Normal,
                color = cs.onSurface
            )
            if (!subtitle.isNullOrEmpty()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SubSettingsContainer(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = cs.onSurface
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                fontSize = 20.sp,
                fontWeight = FontWeight.Normal,
                color = cs.onSurface
            )
        }
        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            content()
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun LanguageSettingsPage(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository
) {
    val cs = MaterialTheme.colorScheme
    SectionLabel("中文拼音方案（完整可用）")

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PinyinScheme.entries.forEach { scheme ->
            val selected = settings.pinyinScheme == scheme
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { settingsRepo.update { it.copy(pinyinScheme = scheme) } }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (selected) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = scheme.label,
                        fontSize = 16.sp,
                        color = cs.onSurface,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                    )
                    Text(
                        text = when (scheme) {
                            PinyinScheme.FULL_PINYIN -> "DAG 多路径音节切分 + 简拼支持"
                            PinyinScheme.ZRM_SHUANGPIN -> "标准自然码双拼（Nova 官方 zrm 码表）"
                            PinyinScheme.XIAOHE_SHUANGPIN -> "小鹤双拼（Nova 官方 flypy 码表）"
                            PinyinScheme.MSPY_SHUANGPIN -> "微软双拼（Nova 官方 mspy 码表）"
                            PinyinScheme.SOGOU_SHUANGPIN -> "搜狗双拼（Nova 官方 sogou 码表）"
                        },
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant
                    )
                }
            }
        }
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    SwitchPreferenceRow(
        title = "键帽显示双拼韵母提示",
        subtitle = "启用双拼方案时在键帽底部显示轻量韵母/声母助记",
        checked = settings.showShuangpinHints,
        enabled = settings.pinyinScheme.isShuangpin,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showShuangpinHints = v) } }
    )

    SwitchPreferenceRow(
        title = "模糊音容错",
        subtitle = "支持 zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing 容错匹配",
        checked = settings.fuzzyPinyin,
        onCheckedChange = { v -> settingsRepo.update { it.copy(fuzzyPinyin = v) } }
    )

    SwitchPreferenceRow(
        title = "英文双击空格输入句号",
        subtitle = "英文模式下快速双击空格自动输出「. 」",
        checked = settings.doubleSpacePeriod,
        onCheckedChange = { v -> settingsRepo.update { it.copy(doubleSpacePeriod = v) } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreferencesSettingsPage(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository,
    onLaunchInteractiveResize: () -> Unit
) {
    val cs = MaterialTheme.colorScheme

    SectionLabel("键盘尺寸与位置（完全自由自定义）")

    Button(
        onClick = onLaunchInteractiveResize,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Rounded.Height, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("在键盘上自由拖拽调整大小与位置")
    }

    Text(
        text = "也可在任意 App 弹出键盘时，直接点击 44dp 顶栏上的「↕」图标进入同款拖拽调节",
        fontSize = 12.sp,
        color = cs.onSurfaceVariant
    )

    SliderPreferenceRow(
        title = "自定义键盘总高度",
        valueText = "${settings.keyboardHeightDp.roundToInt()} dp",
        value = settings.keyboardHeightDp,
        valueRange = NovaSettings.MIN_KEYBOARD_HEIGHT_DP..NovaSettings.MAX_KEYBOARD_HEIGHT_DP,
        onValueChange = { v -> settingsRepo.update { it.copy(keyboardHeightDp = v) } }
    )

    SliderPreferenceRow(
        title = "键盘底部抬高偏移",
        valueText = "${settings.keyboardBottomOffsetDp.roundToInt()} dp",
        value = settings.keyboardBottomOffsetDp,
        valueRange = 0f..NovaSettings.MAX_BOTTOM_OFFSET_DP,
        onValueChange = { v -> settingsRepo.update { it.copy(keyboardBottomOffsetDp = v) } }
    )

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    SectionLabel("布局")

    SwitchPreferenceRow(
        title = "悬浮键盘模式（Gboard 同款）",
        subtitle = "将键盘转为可自由拖动、缩放的悬浮窗口，彻底避免横屏挖孔屏两侧不对称",
        checked = settings.floatingMode,
        onCheckedChange = { v ->
            settingsRepo.update {
                it.copy(
                    floatingMode = v,
                    oneHandedMode = if (v) OneHandedMode.OFF else it.oneHandedMode
                )
            }
        }
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("单手模式", fontSize = 15.sp, color = cs.onSurface)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OneHandedMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.oneHandedMode == mode,
                    onClick = { settingsRepo.update { it.copy(oneHandedMode = mode) } },
                    label = { Text(mode.label) }
                )
            }
        }
    }

    SwitchPreferenceRow(
        title = "独立数字行",
        subtitle = "在字母键盘上方常驻 1–0 数字行",
        checked = settings.showNumberRow,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showNumberRow = v) } }
    )

    SwitchPreferenceRow(
        title = "长按符号提示",
        subtitle = "在键帽右上角显示长按数字/符号微提示",
        checked = settings.showLongPressHints,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showLongPressHints = v) } }
    )

    SwitchPreferenceRow(
        title = "显示语言切换键",
        subtitle = "在底行保留地球图标一键切换中英文",
        checked = settings.showLanguageSwitchKey,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showLanguageSwitchKey = v) } }
    )

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    SectionLabel("按键反馈")

    SwitchPreferenceRow(
        title = "按键弹出气泡（Key Preview）",
        subtitle = "无阴影平面弹出气泡，零 Ripple 瞬时反馈",
        checked = settings.keyPreviewPopup,
        onCheckedChange = { v -> settingsRepo.update { it.copy(keyPreviewPopup = v) } }
    )

    if (settings.keyPreviewPopup) {
        SliderPreferenceRow(
            title = "气泡停留时长",
            valueText = "${settings.keyPreviewDurationMs} ms",
            value = settings.keyPreviewDurationMs.toFloat(),
            valueRange = 30f..300f,
            onValueChange = { v ->
                val snapped = (v / 10f).roundToInt() * 10
                settingsRepo.update { it.copy(keyPreviewDurationMs = snapped.coerceIn(30, 300)) }
            }
        )
    }

    SwitchPreferenceRow(
        title = "按键振动反馈",
        subtitle = "按下键帽时提供干脆短促的触感反馈",
        checked = settings.hapticFeedback,
        onCheckedChange = { v -> settingsRepo.update { it.copy(hapticFeedback = v) } }
    )

    if (settings.hapticFeedback) {
        SliderPreferenceRow(
            title = "振动时长",
            valueText = "${settings.hapticDurationMs} ms",
            value = settings.hapticDurationMs.toFloat(),
            valueRange = 5f..60f,
            onValueChange = { v -> settingsRepo.update { it.copy(hapticDurationMs = v.roundToInt()) } }
        )
    }

    SwitchPreferenceRow(
        title = "按键音效",
        subtitle = "按压键帽时播放系统按键轻音",
        checked = settings.soundOnKeypress,
        onCheckedChange = { v -> settingsRepo.update { it.copy(soundOnKeypress = v) } }
    )

    if (settings.soundOnKeypress) {
        SliderPreferenceRow(
            title = "按键音量",
            valueText = "${settings.soundVolumePercent}%",
            value = settings.soundVolumePercent.toFloat(),
            valueRange = 5f..100f,
            onValueChange = { v -> settingsRepo.update { it.copy(soundVolumePercent = v.roundToInt()) } }
        )
    }

    SliderPreferenceRow(
        title = "长按触发延迟",
        valueText = "${settings.longPressDelayMs} ms",
        value = settings.longPressDelayMs.toFloat(),
        valueRange = 150f..700f,
        onValueChange = { v -> settingsRepo.update { it.copy(longPressDelayMs = (v / 10f).roundToInt() * 10) } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemeSettingsPage(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository
) {
    val cs = MaterialTheme.colorScheme

    SwitchPreferenceRow(
        title = "动态取色（Material You）",
        subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "自动提取系统壁纸色阶，关闭后使用精致中性蓝灰调色板"
        } else {
            "需要 Android 12+，当前已回退中性蓝灰调色板"
        },
        checked = settings.dynamicColor,
        enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        onCheckedChange = { v -> settingsRepo.update { it.copy(dynamicColor = v) } }
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("深浅模式", fontSize = 15.sp, color = cs.onSurface)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.themeMode == mode,
                    onClick = { settingsRepo.update { it.copy(themeMode = mode) } },
                    label = { Text(mode.label) }
                )
            }
        }
    }

    SwitchPreferenceRow(
        title = "按键边框",
        subtitle = "显示独立键帽色块边界（对齐 Gboard 视觉分层）",
        checked = settings.showKeyBorders,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showKeyBorders = v) } }
    )

    SliderPreferenceRow(
        title = "键帽字体大小缩放",
        valueText = "${(settings.keyFontScale * 100).roundToInt()}%",
        value = settings.keyFontScale,
        valueRange = 0.85f..1.25f,
        onValueChange = { v -> settingsRepo.update { it.copy(keyFontScale = (v * 20f).roundToInt() / 20f) } }
    )
}

@Composable
private fun CorrectionAndEnginePage(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository,
    lexiconStore: NovaLexiconStore,
    modelManager: NeuralModelManager,
    onOpenLexiconManagement: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val modelStatus by modelManager.status.collectAsState()
    val lexiconVersion by lexiconStore.lexiconVersion.collectAsState()
    var learningRefreshTick by remember { mutableIntStateOf(0) }

    SectionLabel("神经网络模型管理（基础内置 · 快速/高级按需下载）")
    Text(
        text = modelStatus.statusMessage,
        fontSize = 13.sp,
        color = if (modelStatus.isLoaded) cs.primary else cs.onSurfaceVariant,
        fontWeight = FontWeight.Medium
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        NeuralModelTier.entries.forEach { tier ->
            val downloaded = tier in modelStatus.downloadedTiers
            val active = modelStatus.activeTier == tier && downloaded
            val isDownloading = modelStatus.downloadingTier == tier

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = downloaded && !isDownloading) {
                        modelManager.selectAndLoadTier(tier)
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (active) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (active) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tier.title,
                        fontSize = 15.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        color = cs.onSurface
                    )
                    Text(
                        text = "${tier.sizeDesc} · ${tier.subtitle}",
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant
                    )
                    if (isDownloading) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { modelStatus.downloadProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                if (!tier.isBundled) {
                    if (downloaded) {
                        OutlinedButton(
                            onClick = { modelManager.deleteDownloadedTier(tier) },
                            enabled = !isDownloading
                        ) {
                            Text("删除", fontSize = 12.sp)
                        }
                    } else {
                        Button(
                            onClick = { modelManager.downloadTier(tier) },
                            enabled = modelStatus.downloadingTier == null
                        ) {
                            Text(if (isDownloading) "下载中" else "下载", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    SectionLabel("持久化词库自学习")
    val learnedWords = remember(learningRefreshTick, lexiconVersion) { lexiconStore.userLearning.learnedWordCount }
    val learnedPhrases = remember(learningRefreshTick, lexiconVersion) { lexiconStore.userLearning.learnedPhraseCount }
    val learnedBigrams = remember(learningRefreshTick, lexiconVersion) { lexiconStore.userLearning.learnedBigramCount }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "已自动记住 $learnedWords 个常用词 · $learnedPhrases 个自造新词组 · $learnedBigrams 组个人搭配",
                fontSize = 13.sp,
                color = cs.onSurface
            )
            Text(
                text = "每次点选备选词或上屏整句都会在本地自动强化词频，重启不丢失",
                fontSize = 12.sp,
                color = cs.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
            onClick = {
                lexiconStore.clearUserLearning()
                learningRefreshTick++
            }
        ) {
            Text("清空", fontSize = 12.sp)
        }
    }
    OutlinedButton(
        onClick = onOpenLexiconManagement,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.AutoMirrored.Rounded.LibraryBooks, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("导入外部词库与管理自定义短语")
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    SectionLabel("正文内联预编辑与 44dp 顶栏增强")

    SwitchPreferenceRow(
        title = "正文内联预编辑（Inline Preedit）",
        subtitle = "通过 setComposingText 实时同步整句到正文光标并支持点击正文反推选词",
        checked = settings.inlinePreeditEnabled,
        onCheckedChange = { v -> settingsRepo.update { it.copy(inlinePreeditEnabled = v) } }
    )

    SwitchPreferenceRow(
        title = "内联语义底色与下划线 Span",
        subtitle = "在正文中轻量标注低把握与改写词块（遇到受限宿主自动无感降级）",
        checked = settings.inlineConfidenceSpans,
        enabled = settings.inlinePreeditEnabled,
        onCheckedChange = { v -> settingsRepo.update { it.copy(inlineConfidenceSpans = v) } }
    )

    SwitchPreferenceRow(
        title = "长句左侧溢出存疑提示",
        subtitle = "视区左侧隐藏低把握词块时在 44dp 顶栏左边缘显示暖色小橙点",
        checked = settings.leftOverflowWarning,
        onCheckedChange = { v -> settingsRepo.update { it.copy(leftOverflowWarning = v) } }
    )

    SwitchPreferenceRow(
        title = "模型改写轻提示底色",
        subtitle = "对上下文 Bigram 自动改写的词块展示极浅 tertiaryContainer 底色",
        checked = settings.showRewrittenHighlight,
        onCheckedChange = { v -> settingsRepo.update { it.copy(showRewrittenHighlight = v) } }
    )
}

@Composable
private fun GesturesSettingsPage(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository
) {
    SwitchPreferenceRow(
        title = "空格键滑动移动光标",
        subtitle = "左右滑动空格键精细移动正文光标或原位拼音编辑光标",
        checked = settings.spacebarCursorControl,
        onCheckedChange = { v -> settingsRepo.update { it.copy(spacebarCursorControl = v) } }
    )

    SwitchPreferenceRow(
        title = "退格键左滑删除词块",
        subtitle = "从退格键向左轻滑快速删除末尾整个词块",
        checked = settings.deleteSwipeChunk,
        onCheckedChange = { v -> settingsRepo.update { it.copy(deleteSwipeChunk = v) } }
    )
}

@Composable
private fun AboutSettingsPage(
    settingsRepo: NovaSettingsRepository,
    lexiconStore: NovaLexiconStore
) {
    val cs = MaterialTheme.colorScheme
    Text("Nova 星语输入法 Android", fontSize = 18.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
    Text(
        text = "版本：${BuildConfig.VERSION_NAME}\n" +
            "前端架构：Jetpack Compose + Material 3（44dp 固定顶栏原地变形 + 真悬浮窗口）\n" +
            "解码引擎：NovaSentenceEngine（191k 万象+Nova 词库 + 35k Bigram + 4 套官方双拼 + 内置 ggml/TreeLM 神经网络）\n" +
            "当前词库状态：${if (lexiconStore.isLoaded) "已就绪 (${lexiconStore.entryCount} 词条)" else "按需加载"}",
        fontSize = 13.sp,
        color = cs.onSurfaceVariant,
        lineHeight = 20.sp
    )

    Spacer(Modifier.height(8.dp))

    OutlinedButton(onClick = { settingsRepo.resetToDefaults() }) {
        Text("恢复全部默认设置")
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun SwitchPreferenceRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 16.sp,
                color = if (enabled) cs.onSurface else cs.onSurface.copy(alpha = 0.45f)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = cs.onSurfaceVariant.copy(alpha = if (enabled) 0.9f else 0.45f)
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun SliderPreferenceRow(
    title: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = title, fontSize = 15.sp, color = cs.onSurface)
            Text(
                text = valueText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = cs.primary
            )
        }
        Slider(
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange
        )
    }
}
