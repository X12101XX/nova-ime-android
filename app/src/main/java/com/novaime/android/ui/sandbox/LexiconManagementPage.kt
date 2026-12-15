package com.novaime.android.ui.sandbox

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novaime.android.engine.ImportedDictInfo
import com.novaime.android.engine.NovaLexiconStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LexiconManagementPage(
    lexiconStore: NovaLexiconStore
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val lexiconVersion by lexiconStore.lexiconVersion.collectAsState()

    LaunchedEffect(Unit) {
        if (!lexiconStore.isLoaded) {
            withContext(Dispatchers.IO) { lexiconStore.ensureLoaded() }
        }
    }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isErrorStatus by remember { mutableStateOf(false) }
    var isImporting by remember { mutableStateOf(false) }

    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteDictName by remember { mutableStateOf("") }
    var pasteDictContent by remember { mutableStateOf("") }

    var pendingDeleteDict by remember { mutableStateOf<ImportedDictInfo?>(null) }
    var showClearLearningConfirm by remember { mutableStateOf(false) }

    var wordInput by remember { mutableStateOf("") }
    var wordCodeInput by remember { mutableStateOf("") }

    var phraseTextInput by remember { mutableStateOf("") }
    var phraseCodeInput by remember { mutableStateOf("") }

    var searchQuery by remember { mutableStateOf("") }

    fun report(message: String, isError: Boolean = false) {
        statusMessage = message
        isErrorStatus = isError
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImporting = true
        report("正在导入词库文件，请稍候…", isError = false)
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = resolveDisplayName(context, uri) ?: "custom_dict.txt"
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: error("无法读取所选文件，请确认文件权限。")
                    stream.use { input ->
                        lexiconStore.importDictFromStream(input, fileName)
                    }
                }
            }
            isImporting = false
            outcome.onSuccess { res ->
                val skippedPart = if (res.skippedCount > 0) "（跳过 ${res.skippedCount} 条格式不符项）" else ""
                report("已导入词库「${res.dict.name}」：成功 ${res.importedCount} 条${skippedPart}，已立即启用。")
            }.onFailure { err ->
                report(err.message ?: "导入词库失败。", isError = true)
            }
        }
    }

    val dicts = remember(lexiconVersion) { lexiconStore.customDicts.listDicts() }
    val phrases = remember(lexiconVersion) { lexiconStore.customPhrases.listPhrases() }
    val learnedList = remember(lexiconVersion) { lexiconStore.userLearning.listLearnedPhrases() }
    val learnedWordsCount = remember(lexiconVersion) { lexiconStore.userLearning.learnedWordCount }
    val learnedBigramsCount = remember(lexiconVersion) { lexiconStore.userLearning.learnedBigramCount }

    Text(
        text = "所有修改均实时生效，无需重启输入法；全拼与自然码/小鹤/微软/搜狗双拼共用同一套个人词库。",
        fontSize = 12.sp,
        color = cs.onSurfaceVariant,
        lineHeight = 18.sp
    )

    if (statusMessage != null) {
        Surface(
            color = if (isErrorStatus) cs.errorContainer else cs.secondaryContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = statusMessage!!,
                    fontSize = 13.sp,
                    color = if (isErrorStatus) cs.onErrorContainer else cs.onSecondaryContainer,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { statusMessage = null },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭提示",
                        tint = if (isErrorStatus) cs.onErrorContainer else cs.onSecondaryContainer,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }

    if (isImporting) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    // 1. 外部词库导入
    LexiconSectionHeader("外部词库导入（.txt / .tsv / .dict.yaml / .novaplugin）")

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Button(
            onClick = { filePickerLauncher.launch(arrayOf("*/*")) },
            enabled = !isImporting,
            modifier = Modifier.weight(1f)
        ) {
            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("导入词库文件…")
        }
        OutlinedButton(
            onClick = { showPasteDialog = true },
            enabled = !isImporting
        ) {
            Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("粘贴导入")
        }
    }

    Text(
        text = "支持 Rime .dict.yaml、万象/萌娘百科文本词库（每行：词条<Tab>空格全拼[<Tab>权重]）及桌面端 .novaplugin 词库包。",
        fontSize = 12.sp,
        color = cs.onSurfaceVariant,
        lineHeight = 17.sp
    )

    if (dicts.isEmpty()) {
        Text(
            text = "暂未导入外部词库。",
            fontSize = 13.sp,
            color = cs.onSurfaceVariant
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            dicts.forEach { dict ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = dict.name,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurface
                        )
                        Text(
                            text = "${dict.entryCount} 条词条 · ${dict.sourceFileName}",
                            fontSize = 12.sp,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = dict.enabled,
                        onCheckedChange = { checked ->
                            lexiconStore.setCustomDictEnabled(dict.id, checked)
                            report(
                                if (checked) "已启用词库「${dict.name}」。" else "已停用词库「${dict.name}」。"
                            )
                        }
                    )
                    IconButton(onClick = { pendingDeleteDict = dict }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "删除词库",
                            tint = cs.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    // 2. 快速添加整句词条（2~6字，全/双拼通用）
    LexiconSectionHeader("快速添加整句词条（2～6 字，全/双拼通用）")

    OutlinedTextField(
        value = wordInput,
        onValueChange = { wordInput = it },
        label = { Text("词条内容") },
        placeholder = { Text("如：永劫无间") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = wordCodeInput,
        onValueChange = { wordCodeInput = it },
        label = { Text("拼音或自然码编码") },
        placeholder = { Text("空格全拼如 yong jie wu jian，或自然码 ysjxwujm") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = {
            runCatching {
                lexiconStore.addManualWord(wordInput, wordCodeInput)
            }.onSuccess { resolvedPy ->
                val addedWord = wordInput.trim()
                wordInput = ""
                wordCodeInput = ""
                report("已添加整句词条「$addedWord」（拼音 $resolvedPy），即时生效。")
            }.onFailure { err ->
                report(err.message ?: "添加词条失败。", isError = true)
            }
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("添加到整句词库")
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    // 3. 快速添加自定义短语
    LexiconSectionHeader("快速添加自定义短语（精确码置顶，支持长句/符号/模板）")

    OutlinedTextField(
        value = phraseTextInput,
        onValueChange = { phraseTextInput = it },
        label = { Text("上屏内容") },
        placeholder = { Text("如：永劫无间 或 {{date_cn}} {{time}}") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = phraseCodeInput,
        onValueChange = { phraseCodeInput = it },
        label = { Text("触发编码（纯小写字母）") },
        placeholder = { Text("如：yj、rq、email") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        listOf(
            "{{date}}" to "日期",
            "{{date_cn}}" to "中文日期",
            "{{time}}" to "时间",
            "{{weekday}}" to "星期"
        ).forEach { (tpl, label) ->
            AssistChip(
                onClick = { phraseTextInput += tpl },
                label = { Text("$label $tpl", fontSize = 11.sp) }
            )
        }
    }
    Button(
        onClick = {
            runCatching {
                lexiconStore.addCustomPhrase(phraseTextInput, phraseCodeInput)
            }.onSuccess { added ->
                phraseTextInput = ""
                phraseCodeInput = ""
                report("已添加自定义短语「${added.text}」（编码 ${added.code}），即时生效。")
            }.onFailure { err ->
                report(err.message ?: "添加短语失败。", isError = true)
            }
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("添加自定义短语")
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    // 4. 搜索筛选与条目管理
    OutlinedTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = {
            if (searchQuery.isNotEmpty()) {
                IconButton(onClick = { searchQuery = "" }) {
                    Icon(Icons.Rounded.Close, contentDescription = "清除搜索")
                }
            }
        },
        placeholder = { Text("搜索自定义短语或个人词条…") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )

    val needle = searchQuery.trim().lowercase()

    // 自定义短语列表
    val filteredPhrases = remember(phrases, needle) {
        if (needle.isEmpty()) phrases
        else phrases.filter {
            it.text.lowercase().contains(needle) || it.code.lowercase().contains(needle)
        }
    }
    LexiconSectionHeader("自定义短语（${filteredPhrases.size} / ${phrases.size} 条）")
    if (filteredPhrases.isEmpty()) {
        Text(
            text = "暂无自定义短语。",
            fontSize = 13.sp,
            color = cs.onSurfaceVariant
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            filteredPhrases.take(40).forEach { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(cs.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.text,
                            fontSize = 14.sp,
                            color = cs.onSurface
                        )
                        Text(
                            text = "编码：${item.code}",
                            fontSize = 12.sp,
                            color = cs.primary
                        )
                    }
                    IconButton(onClick = {
                        lexiconStore.deleteCustomPhrase(item.text, item.code)
                        report("已删除短语「${item.text}」。")
                    }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "删除短语",
                            tint = cs.onSurfaceVariant
                        )
                    }
                }
            }
            if (filteredPhrases.size > 40) {
                Text(
                    text = "仅展示前 40 条，请使用上方搜索框精确筛选（共 ${filteredPhrases.size} 条）。",
                    fontSize = 12.sp,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }

    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

    // 个人词库与自学习词条
    val filteredLearned = remember(learnedList, needle) {
        if (needle.isEmpty()) learnedList
        else learnedList.filter {
            it.word.lowercase().contains(needle) || it.pinyinKey.lowercase().contains(needle)
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        LexiconSectionHeader("个人词库与自学习（${filteredLearned.size} / ${learnedList.size} 条）")
        if (learnedList.isNotEmpty() || learnedWordsCount > 0 || learnedBigramsCount > 0) {
            TextButton(onClick = { showClearLearningConfirm = true }) {
                Text("清空自学习", fontSize = 12.sp)
            }
        }
    }
    Text(
        text = "词频偏好 $learnedWordsCount 词 · 上下文搭配 $learnedBigramsCount 组",
        fontSize = 12.sp,
        color = cs.onSurfaceVariant
    )
    if (filteredLearned.isEmpty()) {
        Text(
            text = "暂无个人词条。在输入时手动选词上屏，或使用上方「添加到整句词库」即可加入。",
            fontSize = 13.sp,
            color = cs.onSurfaceVariant
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            filteredLearned.take(40).forEach { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(cs.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.word,
                            fontSize = 14.sp,
                            color = cs.onSurface
                        )
                        val tag = if (item.isManual) "手动添加" else "自动记忆 ${item.count} 次"
                        Text(
                            text = "${item.pinyinKey} · $tag",
                            fontSize = 12.sp,
                            color = cs.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = {
                        lexiconStore.removeLearnedWord(item.pinyinKey, item.word)
                        report("已删除词条「${item.word}」。")
                    }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "删除词条",
                            tint = cs.onSurfaceVariant
                        )
                    }
                }
            }
            if (filteredLearned.size > 40) {
                Text(
                    text = "仅展示前 40 条，请使用上方搜索框精确筛选（共 ${filteredLearned.size} 条）。",
                    fontSize = 12.sp,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("粘贴词库文本导入") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = pasteDictName,
                        onValueChange = { pasteDictName = it },
                        label = { Text("词库名称（可选）") },
                        placeholder = { Text("如：游戏术语") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pasteDictContent,
                        onValueChange = { pasteDictContent = it },
                        label = { Text("词库内容（每行：词条<Tab>空格全拼[<Tab>权重]）") },
                        placeholder = { Text("永劫无间\tyong jie wu jian\t200\n星语键盘\txing yu jian pan\t150") },
                        minLines = 5,
                        maxLines = 9,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val content = pasteDictContent
                        val name = pasteDictName.trim().ifEmpty { null }
                        showPasteDialog = false
                        isImporting = true
                        scope.launch {
                            val outcome = withContext(Dispatchers.IO) {
                                runCatching {
                                    lexiconStore.importDictFromText(
                                        rawText = content,
                                        fileName = "${name ?: "pasted_dict"}.txt",
                                        displayName = name
                                    )
                                }
                            }
                            isImporting = false
                            outcome.onSuccess { res ->
                                pasteDictName = ""
                                pasteDictContent = ""
                                val skippedPart = if (res.skippedCount > 0) "（跳过 ${res.skippedCount} 条格式不符项）" else ""
                                report("已导入词库「${res.dict.name}」：成功 ${res.importedCount} 条${skippedPart}，已立即启用。")
                            }.onFailure { err ->
                                report(err.message ?: "粘贴导入失败。", isError = true)
                            }
                        }
                    }
                ) {
                    Text("导入")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    pendingDeleteDict?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteDict = null },
            title = { Text("删除外部词库") },
            text = { Text("确定要移除「${target.name}」（共 ${target.entryCount} 条词条）吗？此操作不可撤销。") },
            confirmButton = {
                Button(onClick = {
                    lexiconStore.deleteCustomDict(target.id)
                    pendingDeleteDict = null
                    report("已移除词库「${target.name}」。")
                }) {
                    Text("移除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteDict = null }) {
                    Text("取消")
                }
            }
        )
    }

    if (showClearLearningConfirm) {
        AlertDialog(
            onDismissRequest = { showClearLearningConfirm = false },
            title = { Text("清空自学习词库") },
            text = { Text("确定要清空所有个人自学习词条、词频偏好与上下文搭配吗？（已导入的外部词库与自定义短语不受影响）") },
            confirmButton = {
                Button(onClick = {
                    lexiconStore.clearUserLearning()
                    showClearLearningConfirm = false
                    report("已清空个人自学习词库。")
                }) {
                    Text("清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearLearningConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun LexiconSectionHeader(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
}
