package com.novaime.android.ui.sandbox

import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.novaime.android.engine.NeuralModelManager
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.model.Chunk
import com.novaime.android.model.ChunkConfidence
import com.novaime.android.model.ImeActionType
import com.novaime.android.model.TopBarMode
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.OneHandedMode
import com.novaime.android.settings.PinyinScheme
import com.novaime.android.state.ClipboardHistoryStore
import com.novaime.android.state.ImeHostPort
import com.novaime.android.state.NovaImeStateMachine
import com.novaime.android.ui.keyboard.NovaKeyboardSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 交互测试沙盒页（直接挂载真实 92k 词库 + Bigram + 官方 4 套双拼引擎）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SandboxScreen(
    settings: NovaSettings,
    settingsRepo: NovaSettingsRepository,
    lexiconStore: NovaLexiconStore,
    modelManager: NeuralModelManager,
    startInResizeMode: Boolean,
    onConsumeResizeLaunchFlag: () -> Unit,
    onBackToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val lifecycleOwner = LocalLifecycleOwner.current

    var imeEnabled by remember { mutableStateOf(isNovaImeEnabled(context)) }
    var imeSelected by remember { mutableStateOf(isNovaImeSelected(context)) }
    var engineReady by remember { mutableStateOf(lexiconStore.isLoaded) }

    LaunchedEffect(Unit) {
        if (!lexiconStore.isLoaded) {
            withContext(Dispatchers.IO) { lexiconStore.ensureLoaded() }
            engineReady = true
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                imeEnabled = isNovaImeEnabled(context)
                imeSelected = isNovaImeSelected(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var restrictedHostMode by remember { mutableStateOf(false) }
    var showEmbeddedKeyboard by remember { mutableStateOf(true) }
    var resizeOverlayActive by remember(startInResizeMode) { mutableStateOf(startInResizeMode) }
    val diagnosticLogs = remember { mutableStateListOf<String>() }

    fun pushLog(msg: String) {
        if (diagnosticLogs.size >= 6) diagnosticLogs.removeAt(0)
        diagnosticLogs.add(msg)
    }

    var embeddedCommittedText by remember { mutableStateOf("") }
    var embeddedComposingChunks by remember { mutableStateOf<List<Chunk>>(emptyList()) }
    var embeddedComposingSpansStripped by remember { mutableStateOf(false) }
    var embeddedCursorHint by remember {
        mutableStateOf("当前方案：${settings.pinyinScheme.label} · 点击下方语料或直接用内嵌键盘试打")
    }

    val clipboardStore = remember { ClipboardHistoryStore.getInstance(context) }
    LaunchedEffect(settings.clipboardHistoryEnabled) {
        clipboardStore.setHistoryEnabled(settings.clipboardHistoryEnabled)
    }
    val embeddedEngine = remember { NovaSentenceEngine(lexiconStore, modelManager.neuralLm) }
    val embeddedHostPort = remember {
        object : ImeHostPort {
            override fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean) {
                embeddedComposingChunks = chunks
                if (restrictedHostMode) {
                    embeddedComposingSpansStripped = true
                    pushLog("受限宿主：已剥离内联 Span，仅接收纯文本预编辑")
                } else {
                    embeddedComposingSpansStripped = false
                }
            }

            override fun clearComposing() {
                embeddedComposingChunks = emptyList()
            }

            override fun commitText(text: String) {
                embeddedComposingChunks = emptyList()
                embeddedCommittedText += text
                pushLog("上屏提交：「$text」")
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
                if (embeddedCommittedText.isNotEmpty() && beforeLength > 0) {
                    embeddedCommittedText = embeddedCommittedText.dropLast(
                        beforeLength.coerceAtMost(embeddedCommittedText.length)
                    )
                }
            }

            override fun moveCursorBy(deltaChars: Int) {
                pushLog("空格滑行移光标：${if (deltaChars > 0) "+$deltaChars" else "$deltaChars"}")
            }

            override fun getTextBeforeCursor(maxChars: Int): String {
                return embeddedCommittedText.takeLast(maxChars)
            }

            override fun performEditorAction(action: ImeActionType) {
                embeddedCommittedText += "\n"
            }

            override fun requestHideKeyboard() {
                showEmbeddedKeyboard = false
            }
        }
    }

    val embeddedStateMachine = remember {
        NovaImeStateMachine(
            engine = embeddedEngine,
            hostPort = embeddedHostPort,
            settingsProvider = { settingsRepo.settings.value }
        )
    }
    val embeddedUiState by embeddedStateMachine.uiState.collectAsState()

    // 根据当前所选方案动态提供对应的快捷测试输入串（全拼 / 自然码 / 小鹤双拼）
    val demoSamples = remember(settings.pinyinScheme) {
        when (settings.pinyinScheme) {
            PinyinScheme.ZRM_SHUANGPIN -> listOf(
                "自然码：我想去北京看香山" to "woxdqubzjykjxdvj",
                "自然码：星语输入法很好用" to "xyyuuurufahfhkys",
                "自然码：我们明天去看电影" to "womfmytmqukjdmyy"
            )
            PinyinScheme.XIAOHE_SHUANGPIN -> listOf(
                "小鹤：我想去北京看香山" to "woxlqubwjkkjxlvj",
                "小鹤：星语输入法很好用" to "xkyuuurufahfhcys",
                "小鹤：我们明天去看电影" to "womfmktmqukjdmyk"
            )
            else -> listOf(
                "整句：我想去北京看香山枫叶" to "woxiangqubeijingkanxiangshanfengye",
                "长句：我们明天去看电影还是去吃火锅" to "womenmingtianqukandianyinghaishiquchihuoguo",
                "分词：这个方案真的很好" to "zhegefanganyouwentima",
                "日常：星语输入法在安卓手机上很好用" to "xingyushurufazaianzhuoshoujishanghenhaoyong"
            )
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // 顶部返回条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackToSettings) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回设置",
                    tint = cs.onSurface
                )
            }
            Text(
                text = "交互测试沙盒",
                fontSize = 19.sp,
                fontWeight = FontWeight.Normal,
                color = cs.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = settings.pinyinScheme.shortLabel,
                fontSize = 12.sp,
                color = cs.primary,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(end = 12.dp)
            )
        }
        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 1. 系统输入法启用卡片
            Card(
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainer),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (imeSelected) Icons.Rounded.CheckCircle else Icons.Rounded.Keyboard,
                            contentDescription = null,
                            tint = if (imeSelected) cs.primary else cs.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = when {
                                imeSelected -> "Nova 星语输入法已设为当前输入法"
                                imeEnabled -> "已启用，点击下方切换使用"
                                else -> "尚未在系统启用 Nova 星语输入法"
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurface
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!imeEnabled) {
                            Button(
                                onClick = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) { Text("1. 启用输入法", fontSize = 13.sp) }
                        }
                        FilledTonalButton(
                            onClick = {
                                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                imm.showInputMethodPicker()
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) { Text(if (imeEnabled) "切换输入法" else "2. 选择输入法", fontSize = 13.sp) }

                        OutlinedButton(
                            onClick = { showEmbeddedKeyboard = !showEmbeddedKeyboard },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) { Text(if (showEmbeddedKeyboard) "隐藏内嵌键盘" else "展开内嵌键盘", fontSize = 13.sp) }
                    }
                }
            }

            // 2. 模拟受限宿主开关
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (restrictedHostMode) cs.errorContainer.copy(alpha = 0.55f) else cs.surfaceContainer
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "模拟受限宿主 App（剥离 Span / 强行上屏）",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurface
                        )
                        Text(
                            text = "验证终端 / 游戏 / WebView 下点击正文无崩溃降级",
                            fontSize = 12.sp,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = restrictedHostMode,
                        onCheckedChange = { enabled ->
                            restrictedHostMode = enabled
                            if (!enabled) embeddedStateMachine.clearDegradedStateForTesting()
                        }
                    )
                }
            }

            // 3. 原生系统 EditText（验证真实系统 IME 布局、底部导航栏无重叠）
            Card(
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLowest),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.border(1.dp, cs.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "原生 EditText（点此调起系统 Nova 键盘真机实测）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = cs.primary
                    )
                    Spacer(Modifier.height(4.dp))
                    val textColorArgb = cs.onSurface.toArgb()
                    val hintColorArgb = cs.onSurfaceVariant.copy(alpha = 0.55f).toArgb()
                    AndroidView(
                        factory = { ctx ->
                            RestrictedHostEditText(ctx).apply {
                                hint = "点此调起系统输入法测试全拼/双拼、悬浮模式与换行…"
                                minLines = 2
                                maxLines = 4
                                gravity = Gravity.TOP or Gravity.START
                                setPadding(4, 6, 4, 6)
                                setLineSpacing(4f, 1.15f)
                                setBackgroundColor(AndroidColor.TRANSPARENT)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                                setTextColor(textColorArgb)
                                setHintTextColor(hintColorArgb)
                                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
                                onHostEventLogged = { msg -> pushLog(msg) }
                            }
                        },
                        update = { editText ->
                            editText.restrictedMode = restrictedHostMode
                            editText.setTextColor(textColorArgb)
                            editText.setHintTextColor(hintColorArgb)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                    )
                }
            }

            // 4. 内嵌实时预览编辑器 + 快捷语料
            Card(
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLowest),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.border(1.dp, cs.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (engineReady) "内嵌实时沙盒（191k 词库 + 神经网络）" else "词库加载中…",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = cs.primary
                            )
                            Text(embeddedCursorHint, fontSize = 11.sp, color = cs.onSurfaceVariant)
                        }
                        IconButton(
                            onClick = {
                                embeddedCommittedText = ""
                                embeddedComposingChunks = emptyList()
                                embeddedStateMachine.onResetBuffer(clearHostComposing = true)
                                embeddedStateMachine.clearDegradedStateForTesting()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "清空",
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    val composingStart = embeddedCommittedText.length
                    val annotated = buildAnnotatedString {
                        append(embeddedCommittedText)
                        val activeChunks = if (embeddedUiState.inlineDegraded) emptyList() else embeddedComposingChunks
                        activeChunks.forEach { chunk ->
                            val showSpans = settings.inlineConfidenceSpans && !embeddedComposingSpansStripped
                            val style = if (!showSpans) {
                                SpanStyle(color = cs.onSurface)
                            } else {
                                when {
                                    chunk.isLocked || chunk.confidence == ChunkConfidence.LOCKED -> SpanStyle(
                                        color = cs.onSurface,
                                        background = cs.primaryContainer.copy(alpha = 0.35f)
                                    )
                                    chunk.confidence == ChunkConfidence.LOW_CONFIDENCE -> SpanStyle(
                                        color = cs.onErrorContainer,
                                        background = cs.errorContainer.copy(alpha = 0.72f),
                                        textDecoration = TextDecoration.Underline
                                    )
                                    chunk.confidence == ChunkConfidence.MODEL_REWRITTEN -> SpanStyle(
                                        color = cs.onTertiaryContainer,
                                        background = cs.tertiaryContainer.copy(alpha = 0.68f)
                                    )
                                    else -> SpanStyle(
                                        color = cs.onSurface,
                                        textDecoration = TextDecoration.Underline
                                    )
                                }
                            }
                            withStyle(style) { append(chunk.text) }
                        }
                        if (embeddedCommittedText.isEmpty() && activeChunks.isEmpty()) {
                            withStyle(SpanStyle(color = cs.onSurfaceVariant.copy(alpha = 0.55f))) {
                                append("点下方测试语料，或直接用下方内嵌键盘输入…")
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(cs.surfaceContainerLow)
                            .padding(10.dp)
                    ) {
                        @Suppress("DEPRECATION")
                        ClickableText(
                            text = annotated,
                            style = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface, lineHeight = 23.sp),
                            onClick = { offset ->
                                val composingTextLen = embeddedComposingChunks.sumOf { it.text.length }
                                if (composingTextLen > 0 && offset in composingStart until (composingStart + composingTextLen)) {
                                    val rel = offset - composingStart
                                    if (restrictedHostMode) {
                                        val forced = embeddedComposingChunks.joinToString("") { it.text }
                                        embeddedCommittedText += forced
                                        embeddedComposingChunks = emptyList()
                                        embeddedStateMachine.onInlineDegraded(
                                            reason = "受限宿主点击正文强行上屏，已降级为 44dp 顶栏模式",
                                            hostAlreadyCommittedText = true
                                        )
                                        pushLog("降级成功：受限宿主强上屏「$forced」")
                                    } else {
                                        if (embeddedStateMachine.onInlineCursorTapped(rel)) {
                                            pushLog("正文点击偏移 $rel → 反推命中词块并变形选词")
                                        }
                                    }
                                }
                            }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusBadge(
                            label = when (val m = embeddedUiState.topBarMode) {
                                TopBarMode.Idle -> "Idle"
                                TopBarMode.Staging -> "待输出 (${embeddedUiState.chunks.size}块)"
                                is TopBarMode.CandidateSelect -> "选词 #${m.chunkIndex}"
                                is TopBarMode.PinyinEdit -> "改拼音 [${m.editingPinyin}]"
                            },
                            isAlert = false
                        )
                        if (embeddedUiState.inlineDegraded) {
                            StatusBadge(label = "已降级: 44dp 独立模式", isAlert = true)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        demoSamples.forEach { (title, code) ->
                            AssistChip(
                                onClick = {
                                    showEmbeddedKeyboard = true
                                    embeddedCursorHint = "输入码：$code"
                                    embeddedStateMachine.injectRawPinyinForDemo(code)
                                },
                                leadingIcon = {
                                    Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(15.dp))
                                },
                                label = { Text(title, fontSize = 12.sp) }
                            )
                        }
                    }

                    if (diagnosticLogs.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(cs.surfaceContainer)
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            diagnosticLogs.takeLast(3).forEach { log ->
                                Text("• $log", fontSize = 11.sp, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        // 内嵌实时键盘（支持点击 ↕ 或从设置跳入时直接激活图四同款自由拖拽调整大小！）
        if (showEmbeddedKeyboard) {
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
            NovaKeyboardSurface(
                uiState = embeddedUiState,
                settings = settings,
                settingsRepo = settingsRepo,
                clipboardStore = clipboardStore,
                stateMachine = embeddedStateMachine,
                onPerformHaptic = {},
                onToggleOneHanded = {
                    settingsRepo.update { cur ->
                        val next = when (cur.oneHandedMode) {
                            OneHandedMode.OFF -> OneHandedMode.RIGHT
                            OneHandedMode.RIGHT -> OneHandedMode.LEFT
                            OneHandedMode.LEFT -> OneHandedMode.OFF
                        }
                        cur.copy(oneHandedMode = next)
                    }
                },
                onSaveCustomGeometry = { heightDp, bottomOffsetDp ->
                    settingsRepo.update { cur ->
                        cur.copy(keyboardHeightDp = heightDp, keyboardBottomOffsetDp = bottomOffsetDp)
                    }
                    pushLog("已保存自定义高度：${heightDp.toInt()}dp，底部抬升：${bottomOffsetDp.toInt()}dp")
                },
                onOpenFullSettings = onBackToSettings,
                initialResizeMode = resizeOverlayActive,
                onResizeModeChanged = { active ->
                    resizeOverlayActive = active
                    if (!active) onConsumeResizeLaunchFlag()
                }
            )
        }
    }
}

@Composable
private fun StatusBadge(label: String, isAlert: Boolean) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (isAlert) cs.errorContainer else cs.secondaryContainer)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (isAlert) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = cs.onErrorContainer,
                modifier = Modifier.size(12.dp)
            )
        }
        Text(
            text = label,
            color = if (isAlert) cs.onErrorContainer else cs.onSecondaryContainer,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private fun isNovaImeEnabled(context: Context): Boolean {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    return imm.enabledInputMethodList.any { it.packageName == context.packageName }
}

private fun isNovaImeSelected(context: Context): Boolean {
    val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
    return current?.startsWith("${context.packageName}/") == true
}
