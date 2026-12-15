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
    private val knownMultiWords = HashMap<String, Int>(120_000)
    private val validSyllables = HashSet<String>(512)
    private val abbrEntries = HashMap<String, MutableList<LexiconEntry>>(10_000)
    private val bigrams = HashMap<String, Int>(40_000)
    private val shuangpinTables = HashMap<PinyinScheme, ShuangpinTable>()
    /** 标准全拼音节 -> 2 位 ZRM 编码反查表（供 GPT-2 charmap 字符级 Beam Search 统一使用）。 */
    private val quanpinToZrm = HashMap<String, String>(512)
    /** 2 位 ZRM 编码 -> 标准全拼音节正查表（供手动添加整句词条支持自然码输入）。 */
    private val zrmToQuanpin = HashMap<String, String>(512)
    /** 多音字词合法 ZRM 读音序列（来自桌面端 nova_word_readings.txt）。 */
    private val wordReadings = HashMap<String, List<String>>(72_000)
    private val polyphoneChars = HashSet<Char>(4_096)
    private val rarePairs = HashSet<String>(256)
    private val readingLogProbs = HashMap<String, Float>(12_000)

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
        loadRareReadings()
        loadWordReadings()
        isLoaded = true
    }

    fun shuangpinTable(scheme: PinyinScheme): ShuangpinTable? {
        ensureLoaded()
        return shuangpinTables[scheme]
    }

    fun syllableToZrmCode(syllable: String): String? {
        ensureLoaded()
        return quanpinToZrm[canonicalizeSyllable(syllable)]
    }

    fun isValidSyllable(syl: String): Boolean {
        ensureLoaded()
        return validSyllables.contains(canonicalizeSyllable(syl))
    }

    fun isSyllablePrefix(prefix: String): Boolean {
        ensureLoaded()
        if (prefix.isEmpty() || prefix.length > 6) return false
        val canonicalPrefix = canonicalizeSyllablePrefix(prefix)
        return validSyllables.any { it.startsWith(canonicalPrefix) }
    }

    fun canonicalizeSyllable(syl: String): String {
        return when (syl) {
            "lue" -> "lve"
            "nue" -> "nve"
            "jv" -> "ju"
            "jve" -> "jue"
            "jvan" -> "juan"
            "jvn" -> "jun"
            "qv" -> "qu"
            "qve" -> "que"
            "qvan" -> "quan"
            "qvn" -> "qun"
            "xv" -> "xu"
            "xve" -> "xue"
            "xvan" -> "xuan"
            "xvn" -> "xun"
            "yv" -> "yu"
            "yve" -> "yue"
            "yvan" -> "yuan"
            "yvn" -> "yun"
            else -> syl
        }
    }

    private fun canonicalizeSyllablePrefix(prefix: String): String {
        if (prefix.length >= 2 && prefix[0] in charArrayOf('j', 'q', 'x', 'y') && prefix[1] == 'v') {
            return prefix[0] + "u" + prefix.substring(2)
        }
        return when {
            prefix == "lu" -> "lu"
            prefix.startsWith("lue") -> "lve" + prefix.substring(3)
            prefix.startsWith("nue") -> "nve" + prefix.substring(3)
            else -> prefix
        }
    }

    fun isKnownLexiconWord(word: String): Boolean {
        ensureLoaded()
        if (word.length < 2) return false
        return knownMultiWords.containsKey(word) || userLearning.wordBoost(word) > 0
    }

    fun isRareReading(zrmCode: String, ch: Char): Boolean {
        ensureLoaded()
        if (rarePairs.isEmpty() || zrmCode.length < 2) return false
        return rarePairs.contains("${zrmCode.substring(0, 2)}\t$ch")
    }

    fun readingLogProb(zrmCode: String, ch: Char): Float {
        ensureLoaded()
        if (readingLogProbs.isEmpty() || zrmCode.length < 2) return 0f
        return readingLogProbs["${zrmCode.substring(0, 2)}\t$ch"] ?: 0f
    }

    /**
     * 对齐桌面端 `nova_lm.cc::word_reading_penalty()`：
     * 按词典词频对候选句做词边界切分，若切出的多字多音词读音与用户实际输入码不匹配（如用「六安」的 lù 拼出「六级」），
     * 施加 -20.0 nats 罚分。
     */
    fun wordReadingPenalty(
        sentence: String,
        zrmCodes: List<String>,
        lockedChars: List<String> = emptyList()
    ): Float {
        ensureLoaded()
        val n = sentence.length
        if (wordReadings.isEmpty() || n < 2 || zrmCodes.size != n) return 0f

        var hasPoly = false
        for (k in 0 until n) {
            val isLocked = k < lockedChars.size && lockedChars[k].isNotEmpty()
            if (!isLocked && zrmCodes[k].length == 2 && polyphoneChars.contains(sentence[k])) {
                hasPoly = true
                break
            }
        }
        if (!hasPoly) return 0f

        val dp = IntArray(n + 1) { Int.MIN_VALUE / 4 }
        val prev = IntArray(n + 1)
        dp[0] = 0
        for (i in 0 until n) {
            if (dp[i] <= Int.MIN_VALUE / 8) continue
            val limit = minOf(n, i + 4)
            for (j in (i + 1)..limit) {
                val w = if (j == i + 1) {
                    -950
                } else {
                    knownMultiWords[sentence.substring(i, j)] ?: continue
                }
                val cand = dp[i] + w
                if (cand > dp[j]) {
                    dp[j] = cand
                    prev[j] = i
                }
            }
        }

        var penalty = 0f
        var j = n
        while (j > 0) {
            val i = prev[j]
            if (j - i >= 2) {
                var allTyped = true
                var allLocked = true
                for (k in i until j) {
                    if (zrmCodes[k].length != 2) {
                        allTyped = false
                        break
                    }
                    val locked = k < lockedChars.size && lockedChars[k].isNotEmpty()
                    if (!locked) allLocked = false
                }
                if (allTyped && !allLocked) {
                    val word = sentence.substring(i, j)
                    val validCodes = wordReadings[word]
                    if (validCodes != null) {
                        val typedSeq = (i until j).joinToString("") { zrmCodes[it] }
                        if (typedSeq !in validCodes) {
                            penalty -= 20.0f
                        }
                    }
                }
            }
            j = i
        }
        return penalty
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
                            for (e in list) {
                                if (e.word.length >= 2) {
                                    val old = knownMultiWords[e.word]
                                    if (old == null || e.logScore > old) {
                                        knownMultiWords[e.word] = e.logScore
                                    }
                                }
                            }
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

    private fun loadRareReadings() {
        runCatching {
            openAsset("nova_lm/nova_rare.txt").use { raw ->
                BufferedReader(InputStreamReader(raw, Charsets.UTF_8), 16 * 1024).use { reader ->
                    var rareShare = 0.0
                    reader.forEachLine { line ->
                        if (line.isEmpty() || line[0] == '#') return@forEachLine
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) return@forEachLine
                        val f0 = line.substring(0, t1)
                        val t2 = line.indexOf('\t', t1 + 1)
                        if (t2 < 0) {
                            if (f0 == "rare_share") {
                                rareShare = line.substring(t1 + 1).toDoubleOrNull() ?: 0.0
                            }
                            return@forEachLine
                        }
                        if (f0.length != 2) return@forEachLine
                        val chStr = line.substring(t1 + 1, t2)
                        val share = line.substring(t2 + 1).toDoubleOrNull() ?: return@forEachLine
                        if (share <= 0.0 || chStr.isEmpty()) return@forEachLine
                        if (chStr.length == 1) {
                            polyphoneChars.add(chStr[0])
                        }
                        val key = "$f0\t$chStr"
                        readingLogProbs[key] = kotlin.math.ln(share).toFloat()
                        if (share < rareShare) {
                            rarePairs.add(key)
                        }
                    }
                }
            }
        }
    }

    private fun loadWordReadings() {
        runCatching {
            openAsset("nova_lm/nova_word_readings.txt").use { raw ->
                BufferedReader(InputStreamReader(raw, Charsets.UTF_8), 32 * 1024).use { reader ->
                    reader.forEachLine { line ->
                        if (line.isEmpty() || line[0] == '#') return@forEachLine
                        val tab = line.indexOf('\t')
                        if (tab <= 1) return@forEachLine
                        val word = line.substring(0, tab)
                        val expectedLen = word.length * 2
                        val codes = line.substring(tab + 1)
                            .split(',')
                            .map { it.trim() }
                            .filter { it.length == expectedLen }
                        if (codes.isNotEmpty()) {
                            wordReadings[word] = codes
                        }
                    }
                }
            }
        }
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
