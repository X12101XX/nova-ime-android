package com.novaime.android.engine

import android.content.Context
import com.novaime.android.settings.PinyinScheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader

/**
 * 词典词条（按对数概率量化分数排序，分值越大越高频，例如 -168 > -450）。
 */
data class LexiconEntry(
    val word: String,
    val logScore: Int
)

/**
 * 本地高速词库 + 二元语法（Bigram）+ 外部导入词库 + 自定义短语 + 持久化词库自学习仓库。
 *
 * - 词库资产：`assets/nova_lexicon.tsv`（142,806 条万象 + Nova 60M 语料高频词条）
 * - 二元语法：`assets/nova_bigrams.tsv`（35,000 条真实高频词对上下文转移加权）
 * - 双拼表：`assets/schemes/{zrm,flypy,mspy,sogou}.tsv`
 * - 外部词库：`CustomDictStore`（支持导入 `.txt` / `.tsv` / `.dict.yaml` / `.novaplugin`，实时启用/停用）
 * - 自定义短语：`CustomPhraseStore`（精确码置顶，支持长句/符号与时间日期模板）
 * - 自学习持久化：`UserLearningStore`（重启不丢失，支持手动添加 2～6 字词条与自动学习个人新词与搭配）
 */
class NovaLexiconStore private constructor(
    private val openAsset: (String) -> InputStream,
    val userLearning: UserLearningStore,
    val customDicts: CustomDictStore,
    val customPhrases: CustomPhraseStore
) {
    private val entries = HashMap<String, List<LexiconEntry>>(120_000)
    private val validSyllables = HashSet<String>(512)
    private val abbrEntries = HashMap<String, MutableList<LexiconEntry>>(10_000)
    private val bigrams = HashMap<String, Int>(40_000)
    private val shuangpinTables = HashMap<PinyinScheme, ShuangpinTable>()
    /** 标准全拼音节 -> 2 位 ZRM 编码反查表（供 GPT-2 charmap 字符级 Beam Search 统一使用）。 */
    private val quanpinToZrm = HashMap<String, String>(512)
    /** 2 位 ZRM 编码 -> 标准全拼音节正查表（供手动添加整句词条支持自然码输入）。 */
    private val zrmToQuanpin = HashMap<String, String>(512)

    private val _lexiconVersion = MutableStateFlow(0L)
    val lexiconVersion: StateFlow<Long> = _lexiconVersion.asStateFlow()

    @Volatile
    var isLoaded: Boolean = false
        private set

    var entryCount: Int = 0
        private set

    var bigramCount: Int = 0
        private set

    val maxCustomSyllables: Int
        get() = maxOf(customDicts.snapshot.maxSyllables, userLearning.maxPhraseSyllables)

    @Synchronized
    fun ensureLoaded() {
        if (isLoaded) return
        loadShuangpinTables()
        loadLexicon()
        loadBigrams()
        isLoaded = true
    }

    fun shuangpinTable(scheme: PinyinScheme): ShuangpinTable? {
        ensureLoaded()
        return shuangpinTables[scheme]
    }

    fun syllableToZrmCode(syllable: String): String? {
        ensureLoaded()
        return quanpinToZrm[syllable]
    }

    fun isValidSyllable(syl: String): Boolean {
        ensureLoaded()
        return validSyllables.contains(syl)
    }

    fun isSyllablePrefix(prefix: String): Boolean {
        ensureLoaded()
        if (prefix.isEmpty() || prefix.length > 6) return false
        return validSyllables.any { it.startsWith(prefix) }
    }

    fun isProtectedCustomEntry(pinyinKey: String, word: String): Boolean {
        return customDicts.isProtectedEntry(pinyinKey, word) || userLearning.isUserPhrase(pinyinKey, word)
    }

    fun lookupExact(pinyinKey: String): List<LexiconEntry> {
        ensureLoaded()
        val base = entries[pinyinKey]
        val custom = customDicts.lookupExact(pinyinKey)
        val learned = userLearning.lookupUserPhrases(pinyinKey)
        if (base == null && custom.isEmpty() && learned.isEmpty()) return emptyList()

        if (custom.isEmpty() && learned.isEmpty() && userLearning.learnedWordCount == 0) {
            return base ?: emptyList()
        }

        val merged = LinkedHashMap<String, LexiconEntry>()
        if (base != null) {
            for (e in base) {
                val boost = userLearning.wordBoost(e.word)
                merged[e.word] = if (boost == 0) e else e.copy(logScore = e.logScore + boost)
            }
        }
        for (c in custom) {
            val boost = userLearning.wordBoost(c.word)
            val scored = if (boost == 0) c else c.copy(logScore = c.logScore + boost)
            val cur = merged[c.word]
            if (cur == null || scored.logScore > cur.logScore) {
                merged[c.word] = scored
            }
        }
        for (u in learned) {
            val cur = merged[u.word]
            if (cur == null || u.logScore > cur.logScore) {
                merged[u.word] = u
            }
        }
        return merged.values.sortedByDescending { it.logScore }
    }

    fun lookupAbbreviation(initials: String): List<LexiconEntry> {
        ensureLoaded()
        val base = abbrEntries[initials]
        val custom = customDicts.lookupAbbreviation(initials)
        val learned = userLearning.lookupAbbreviation(initials)
        if (custom.isEmpty() && learned.isEmpty()) {
            return base ?: emptyList()
        }
        val merged = LinkedHashMap<String, LexiconEntry>()
        base?.forEach { merged[it.word] = it }
        custom.forEach { entry ->
            val cur = merged[entry.word]
            if (cur == null || entry.logScore > cur.logScore) {
                merged[entry.word] = entry
            }
        }
        learned.forEach { entry ->
            val cur = merged[entry.word]
            if (cur == null || entry.logScore > cur.logScore) {
                merged[entry.word] = entry
            }
        }
        return merged.values.sortedByDescending { it.logScore }
    }

    fun bigramBoost(prevWord: String?, currWord: String): Int {
        if (prevWord.isNullOrEmpty()) return 0
        ensureLoaded()
        val staticBoost = bigrams["$prevWord\t$currWord"] ?: 0
        val learnedBoost = userLearning.bigramBoost(prevWord, currWord)
        return (staticBoost + learnedBoost).coerceAtMost(280)
    }

    fun recordUserWordSelection(word: String, weight: Int = 2) {
        userLearning.recordWordSelection(word, weight)
    }

    fun recordUserPhrase(spaceSeparatedPinyin: String, phrase: String, weight: Int = 1) {
        userLearning.recordPhrase(spaceSeparatedPinyin, phrase, weight)
    }

    fun recordUserBigram(prevWord: String, currWord: String, weight: Int = 1) {
        userLearning.recordBigram(prevWord, currWord, weight)
    }

    // -------------------------------------------------------------------------
    // 词库与短语管理接口（设置页调用后即时同步至输入法引擎）
    // -------------------------------------------------------------------------

    fun importDictFromStream(
        inputStream: InputStream,
        fileName: String,
        displayName: String? = null
    ): DictImportResult {
        ensureLoaded()
        val result = customDicts.importFromStream(
            inputStream = inputStream,
            fileName = fileName,
            displayName = displayName,
            isValidSyllable = { validSyllables.contains(it) }
        )
        bumpVersion()
        return result
    }

    fun importDictFromText(
        rawText: String,
        fileName: String = "pasted_dict.txt",
        displayName: String? = null
    ): DictImportResult {
        ensureLoaded()
        val result = customDicts.importFromText(
            rawText = rawText,
            fileName = fileName,
            displayName = displayName,
            isValidSyllable = { validSyllables.contains(it) }
        )
        bumpVersion()
        return result
    }

    fun setCustomDictEnabled(id: String, enabled: Boolean): Boolean {
        val changed = customDicts.setDictEnabled(id, enabled)
        if (changed) bumpVersion()
        return changed
    }

    fun deleteCustomDict(id: String): Boolean {
        val deleted = customDicts.deleteDict(id)
        if (deleted) bumpVersion()
        return deleted
    }

    fun resolveToSpaceSeparatedPinyin(rawCode: String, expectedWordLength: Int): String {
        ensureLoaded()
        val raw = rawCode.trim()
            .lowercase()
            .replace("ü", "v")
            .replace("u:", "v")
        require(raw.isNotEmpty()) { "请输入空格分隔全拼或自然码双拼编码。" }

        val parts = raw.split(Regex("[\\s']+")).filter { it.isNotEmpty() }
        if (parts.size == expectedWordLength) {
            val normalized = parts.map { part ->
                CustomDictStore.normalizeSyllable(part) { validSyllables.contains(it) }
            }
            if (normalized.all { it != null }) {
                return normalized.filterNotNull().joinToString(" ")
            }
        }
        if (parts.size == 1 && raw.all { it in 'a'..'z' } && raw.length == expectedWordLength * 2) {
            val mapped = ArrayList<String>(expectedWordLength)
            var ok = true
            for (i in 0 until expectedWordLength) {
                val pair = raw.substring(i * 2, i * 2 + 2)
                val syl = zrmToQuanpin[pair]
                if (syl == null) {
                    ok = false
                    break
                }
                mapped.add(syl)
            }
            if (ok) {
                return mapped.joinToString(" ")
            }
        }
        throw IllegalArgumentException(
            "编码与字数（${expectedWordLength} 字）不匹配：请用空格分隔全拼（如 yong jie），或输入 ${expectedWordLength * 2} 位自然码。"
        )
    }

    fun addManualWord(word: String, rawCode: String): String {
        val cleanWord = word.trim()
        require(cleanWord.length in 2..6 && cleanWord.none { it == '\t' || it == '\r' || it == '\n' || it == ' ' }) {
            "整句词条需为 2～6 个字（不含空格）。更长或含符号请用「自定义短语」。"
        }
        val spacePinyin = resolveToSpaceSeparatedPinyin(rawCode, cleanWord.length)
        userLearning.addManualWord(spacePinyin, cleanWord)
        bumpVersion()
        return spacePinyin
    }

    fun removeLearnedWord(pinyinKey: String, word: String): Boolean {
        val removed = userLearning.removeLearnedPhrase(pinyinKey, word)
        if (removed) bumpVersion()
        return removed
    }

    fun clearUserLearning() {
        userLearning.clearAll()
        bumpVersion()
    }

    fun addCustomPhrase(text: String, code: String): CustomPhraseEntry {
        val added = customPhrases.addPhrase(text, code)
        bumpVersion()
        return added
    }

    fun deleteCustomPhrase(text: String, code: String): Boolean {
        val removed = customPhrases.deletePhrase(text, code)
        if (removed) bumpVersion()
        return removed
    }

    fun lookupCustomPhrases(code: String, nowMillis: Long = System.currentTimeMillis()): List<String> {
        return customPhrases.lookup(code, nowMillis)
    }

    fun hasCustomPhraseCode(code: String): Boolean = customPhrases.hasCode(code)

    private fun bumpVersion() {
        _lexiconVersion.value = _lexiconVersion.value + 1L
    }

    private fun loadShuangpinTables() {
        for (scheme in PinyinScheme.entries) {
            val path = scheme.assetFile ?: continue
            runCatching {
                openAsset(path).use { stream ->
                    shuangpinTables[scheme] = ShuangpinTable.parseTsv(scheme, stream)
                }
            }
        }
        // 构建全拼音节 <-> 2 位 ZRM 编码双向查表
        runCatching {
            openAsset("schemes/zrm.tsv").use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { raw ->
                        val line = raw.trim()
                        val tab = line.indexOf('\t')
                        if (tab == 2) {
                            val code = line.substring(0, 2).lowercase()
                            val syl = line.substring(tab + 1).trim().lowercase()
                            if (syl.isNotEmpty()) {
                                if (!quanpinToZrm.containsKey(syl)) {
                                    quanpinToZrm[syl] = code
                                }
                                if (!zrmToQuanpin.containsKey(code)) {
                                    zrmToQuanpin[code] = syl
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadLexicon() {
        var count = 0
        runCatching {
            openAsset("nova_lexicon.tsv").use { raw ->
                BufferedReader(InputStreamReader(raw, Charsets.UTF_8), 32 * 1024).use { reader ->
                    reader.forEachLine { line ->
                        val tab = line.indexOf('\t')
                        if (tab <= 0) return@forEachLine
                        val key = line.substring(0, tab)
                        val payload = line.substring(tab + 1)
                        val list = parsePayload(payload)
                        if (list.isEmpty()) return@forEachLine

                        entries[key] = list
                        count += list.size

                        val hasSpace = key.indexOf(' ') >= 0
                        if (!hasSpace) {
                            validSyllables.add(key)
                        } else {
                            val top = list[0]
                            if (top.logScore >= -385) {
                                val abbr = buildInitialsKey(key)
                                if (abbr.length in 2..5) {
                                    val bucket = abbrEntries.getOrPut(abbr) { ArrayList(4) }
                                    if (bucket.size < 6) {
                                        bucket.add(top)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (bucket in abbrEntries.values) {
            bucket.sortByDescending { it.logScore }
        }
        entryCount = count
    }

    private fun loadBigrams() {
        var count = 0
        runCatching {
            openAsset("nova_bigrams.tsv").use { raw ->
                BufferedReader(InputStreamReader(raw, Charsets.UTF_8), 32 * 1024).use { reader ->
                    reader.forEachLine { line ->
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) return@forEachLine
                        val t2 = line.indexOf('\t', t1 + 1)
                        if (t2 <= t1) return@forEachLine
                        val pairKey = line.substring(0, t2)
                        val boost = line.substring(t2 + 1).toIntOrNull() ?: return@forEachLine
                        bigrams[pairKey] = boost
                        count++
                    }
                }
            }
        }
        bigramCount = count
    }

    private fun parsePayload(payload: String): List<LexiconEntry> {
        val result = ArrayList<LexiconEntry>(4)
        var start = 0
        val len = payload.length
        while (start < len) {
            val comma = payload.indexOf(',', start).let { if (it < 0) len else it }
            val colon = payload.lastIndexOf(':', comma - 1)
            if (colon > start) {
                val word = payload.substring(start, colon)
                val score = payload.substring(colon + 1, comma).toIntOrNull()
                if (score != null) {
                    result.add(LexiconEntry(word, score))
                }
            }
            start = comma + 1
        }
        return result
    }

    private fun buildInitialsKey(spaceSeparatedPinyin: String): String {
        val sb = StringBuilder(6)
        var takeNext = true
        for (ch in spaceSeparatedPinyin) {
            if (ch == ' ') {
                takeNext = true
            } else if (takeNext) {
                sb.append(ch)
                takeNext = false
            }
        }
        return sb.toString()
    }

    companion object {
        @Volatile
        private var androidInstance: NovaLexiconStore? = null

        fun getInstance(context: Context): NovaLexiconStore {
            return androidInstance ?: synchronized(this) {
                androidInstance ?: NovaLexiconStore(
                    openAsset = { path -> context.applicationContext.assets.open(path) },
                    userLearning = UserLearningStore.getInstance(context),
                    customDicts = CustomDictStore.getInstance(context),
                    customPhrases = CustomPhraseStore.getInstance(context)
                ).also { androidInstance = it }
            }
        }

        fun fromDirectory(
            assetsDir: File,
            userLearning: UserLearningStore = UserLearningStore.inMemory(),
            customDicts: CustomDictStore = CustomDictStore.inMemory(),
            customPhrases: CustomPhraseStore = CustomPhraseStore.inMemory()
        ): NovaLexiconStore {
            return NovaLexiconStore(
                openAsset = { path -> FileInputStream(File(assetsDir, path)) },
                userLearning = userLearning,
                customDicts = customDicts,
                customPhrases = customPhrases
            ).apply { ensureLoaded() }
        }
    }
}
