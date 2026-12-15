package com.novaime.android.engine

import android.content.Context
import com.novaime.android.settings.PinyinScheme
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
 * 本地高速词库 + 二元语法（Bigram）+ 持久化词库自学习仓库。
 *
 * - 词库资产：`assets/nova_lexicon.tsv`（142,806 条万象 + Nova 60M 语料高频词条）
 * - 二元语法：`assets/nova_bigrams.tsv`（35,000 条真实高频词对上下文转移加权）
 * - 双拼表：`assets/schemes/{zrm,flypy,mspy,sogou}.tsv`
 * - 自学习持久化：`UserLearningStore`（重启不丢失，自动学习个人新词与搭配）
 */
class NovaLexiconStore private constructor(
    private val openAsset: (String) -> InputStream,
    val userLearning: UserLearningStore
) {
    private val entries = HashMap<String, List<LexiconEntry>>(120_000)
    private val validSyllables = HashSet<String>(512)
    private val abbrEntries = HashMap<String, MutableList<LexiconEntry>>(10_000)
    private val bigrams = HashMap<String, Int>(40_000)
    private val shuangpinTables = HashMap<PinyinScheme, ShuangpinTable>()
    /** 标准全拼音节 -> 2 位 ZRM 编码反查表（供 GPT-2 charmap 字符级 Beam Search 统一使用）。 */
    private val quanpinToZrm = HashMap<String, String>(512)

    @Volatile
    var isLoaded: Boolean = false
        private set

    var entryCount: Int = 0
        private set

    var bigramCount: Int = 0
        private set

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

    fun lookupExact(pinyinKey: String): List<LexiconEntry> {
        ensureLoaded()
        val base = entries[pinyinKey]
        val learned = userLearning.lookupUserPhrases(pinyinKey)
        if (base == null && learned.isEmpty()) return emptyList()

        if (learned.isEmpty() && userLearning.learnedWordCount == 0) {
            return base ?: emptyList()
        }

        val merged = LinkedHashMap<String, LexiconEntry>()
        if (base != null) {
            for (e in base) {
                val boost = userLearning.wordBoost(e.word)
                merged[e.word] = if (boost == 0) e else e.copy(logScore = e.logScore + boost)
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
        return abbrEntries[initials] ?: emptyList()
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

    private fun loadShuangpinTables() {
        for (scheme in PinyinScheme.entries) {
            val path = scheme.assetFile ?: continue
            runCatching {
                openAsset(path).use { stream ->
                    shuangpinTables[scheme] = ShuangpinTable.parseTsv(scheme, stream)
                }
            }
        }
        // 构建全拼音节 -> 2 位 ZRM 编码反查表
        runCatching {
            openAsset("schemes/zrm.tsv").use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { raw ->
                        val line = raw.trim()
                        val tab = line.indexOf('\t')
                        if (tab == 2) {
                            val code = line.substring(0, 2).lowercase()
                            val syl = line.substring(tab + 1).trim().lowercase()
                            if (syl.isNotEmpty() && !quanpinToZrm.containsKey(syl)) {
                                quanpinToZrm[syl] = code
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
                    userLearning = UserLearningStore.getInstance(context)
                ).also { androidInstance = it }
            }
        }

        fun fromDirectory(
            assetsDir: File,
            userLearning: UserLearningStore = UserLearningStore.inMemory()
        ): NovaLexiconStore {
            return NovaLexiconStore(
                openAsset = { path -> FileInputStream(File(assetsDir, path)) },
                userLearning = userLearning
            ).apply { ensureLoaded() }
        }
    }
}
