package com.novaime.android.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LearnedPhraseItem(
    val pinyinKey: String,
    val word: String,
    val count: Int,
    val isManual: Boolean
)

/**
 * 持久化本地词库自学习引擎（断电/重启后依然保留用户习惯）。
 *
 * 自动学习与手动维护四类个人输入习惯：
 * 1. **词频偏好（Word Boost）**：用户手动点选或频繁上屏的词，自动提高优先级。
 * 2. **自造新词组（User Phrase）**：将用户连续提交的相邻词块按标准拼音组合学入个人词库
 *    （例如多次输入「星语 + 键盘」后自动学会 `xing yu jian pan -> 星语键盘`）。
 * 3. **手动整句词条（Manual Phrase）**：用户在词库管理中快速添加的 2～6 字全/双拼通用词条。
 * 4. **上下文二元搭配（User Bigram）**：学习用户专属词对共现关系，显著提升后续整句首句命中率。
 */
class UserLearningStore(
    private val storageFile: File?
) {
    private val wordCounts = ConcurrentHashMap<String, Int>()
    private val learnedPhrases = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
    private val manualPhraseKeys = ConcurrentHashMap<String, Boolean>()
    private val userBigrams = ConcurrentHashMap<String, Int>()
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val savePending = AtomicBoolean(false)

    init {
        loadFromDisk()
    }

    val learnedWordCount: Int
        get() = wordCounts.size

    val learnedPhraseCount: Int
        get() = learnedPhrases.values.sumOf { it.size }

    val learnedBigramCount: Int
        get() = userBigrams.size

    val maxPhraseSyllables: Int
        get() = learnedPhrases.keys.maxOfOrNull { it.count { ch -> ch == ' ' } + 1 }?.coerceIn(0, 6) ?: 0

    fun isUserPhrase(pinyinKey: String, word: String): Boolean =
        learnedPhrases[pinyinKey]?.containsKey(word) == true

    fun wordBoost(word: String): Int {
        val count = wordCounts[word] ?: return 0
        // 对数平滑加权，防止单次误选过度统治词库，上限 +220
        return (kotlin.math.ln(count.toDouble() + 1.0) * 58.0).toInt().coerceAtMost(220)
    }

    fun lookupUserPhrases(pinyinKey: String): List<LexiconEntry> {
        val bucket = learnedPhrases[pinyinKey] ?: return emptyList()
        return bucket.entries
            .map { (word, cnt) ->
                val isManual = manualPhraseKeys["$pinyinKey\t$word"] == true
                val base = if (isManual) -260 else -295
                val cap = if (isManual) -125 else -140
                val score = (base + (kotlin.math.ln(cnt.toDouble() + 1.0) * 65.0).toInt()).coerceAtMost(cap)
                LexiconEntry(word, score)
            }
            .sortedByDescending { it.logScore }
    }

    fun lookupAbbreviation(initials: String): List<LexiconEntry> {
        if (initials.length !in 2..5 || learnedPhrases.isEmpty()) return emptyList()
        val hits = ArrayList<LexiconEntry>(4)
        for ((pyKey, bucket) in learnedPhrases) {
            if (buildInitialsKey(pyKey) != initials) continue
            for ((word, cnt) in bucket) {
                val isManual = manualPhraseKeys["$pyKey\t$word"] == true
                val base = if (isManual) -260 else -295
                val cap = if (isManual) -125 else -140
                val score = (base + (kotlin.math.ln(cnt.toDouble() + 1.0) * 65.0).toInt()).coerceAtMost(cap)
                hits.add(LexiconEntry(word, score))
            }
        }
        return hits.sortedByDescending { it.logScore }.take(6)
    }

    fun bigramBoost(prevWord: String?, currWord: String): Int {
        if (prevWord.isNullOrEmpty()) return 0
        val count = userBigrams["$prevWord\t$currWord"] ?: return 0
        return (kotlin.math.ln(count.toDouble() + 1.0) * 62.0).toInt().coerceAtMost(180)
    }

    fun recordWordSelection(word: String, weight: Int = 2) {
        if (word.isEmpty() || word.length > 8) return
        wordCounts.compute(word) { _, old -> ((old ?: 0) + weight).coerceAtMost(500) }
        scheduleSave()
    }

    fun recordPhrase(spaceSeparatedPinyin: String, phrase: String, weight: Int = 1) {
        if (spaceSeparatedPinyin.isBlank() || phrase.length !in 2..6) return
        if (!phrase.all { it.code in 0x4E00..0x9FFF }) return
        val bucket = learnedPhrases.getOrPut(spaceSeparatedPinyin) { ConcurrentHashMap() }
        bucket.compute(phrase) { _, old -> ((old ?: 0) + weight).coerceAtMost(200) }
        scheduleSave()
    }

    fun addManualWord(spaceSeparatedPinyin: String, word: String) {
        val cleanWord = word.trim()
        require(cleanWord.length in 2..6 && cleanWord.none { it == '\t' || it == '\r' || it == '\n' || it == ' ' }) {
            "整句词条需为 2～6 个字（不含空格）。更长或含符号请用「自定义短语」。"
        }
        require(spaceSeparatedPinyin.isNotBlank()) { "拼音不能为空。" }
        val bucket = learnedPhrases.getOrPut(spaceSeparatedPinyin) { ConcurrentHashMap() }
        bucket.compute(cleanWord) { _, old -> maxOf(old ?: 0, 8).coerceAtMost(200) }
        manualPhraseKeys["$spaceSeparatedPinyin\t$cleanWord"] = true
        flushNow()
    }

    fun removeLearnedPhrase(spaceSeparatedPinyin: String, word: String): Boolean {
        val bucket = learnedPhrases[spaceSeparatedPinyin] ?: return false
        val removed = bucket.remove(word) != null
        manualPhraseKeys.remove("$spaceSeparatedPinyin\t$word")
        if (bucket.isEmpty()) {
            learnedPhrases.remove(spaceSeparatedPinyin)
        }
        if (removed) {
            flushNow()
        }
        return removed
    }

    fun listLearnedPhrases(): List<LearnedPhraseItem> {
        val out = ArrayList<LearnedPhraseItem>()
        for ((pyKey, bucket) in learnedPhrases) {
            for ((word, cnt) in bucket) {
                val manual = manualPhraseKeys["$pyKey\t$word"] == true
                out.add(LearnedPhraseItem(pinyinKey = pyKey, word = word, count = cnt, isManual = manual))
            }
        }
        return out.sortedWith(
            compareByDescending<LearnedPhraseItem> { it.isManual }
                .thenByDescending { it.count }
                .thenBy { it.word }
        )
    }

    fun recordBigram(prevWord: String, currWord: String, weight: Int = 1) {
        if (prevWord.isEmpty() || currWord.isEmpty()) return
        if (prevWord.length > 4 || currWord.length > 4) return
        val key = "$prevWord\t$currWord"
        userBigrams.compute(key) { _, old -> ((old ?: 0) + weight).coerceAtMost(200) }
        scheduleSave()
    }

    fun clearAll() {
        wordCounts.clear()
        learnedPhrases.clear()
        manualPhraseKeys.clear()
        userBigrams.clear()
        storageFile?.let { f ->
            saveScope.launch { runCatching { if (f.exists()) f.delete() } }
        }
    }

    private fun flushNow() {
        val file = storageFile ?: return
        savePending.set(false)
        writeToDisk(file)
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        runCatching {
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                reader.forEachLine { line ->
                    val parts = line.split('\t')
                    when (parts.firstOrNull()) {
                        "W" -> if (parts.size >= 3) {
                            parts[2].toIntOrNull()?.let { wordCounts[parts[1]] = it }
                        }
                        "P" -> if (parts.size >= 4) {
                            val py = parts[1]
                            val word = parts[2]
                            val cnt = parts[3].toIntOrNull() ?: return@forEachLine
                            learnedPhrases.getOrPut(py) { ConcurrentHashMap() }[word] = cnt
                        }
                        "M" -> if (parts.size >= 4) {
                            val py = parts[1]
                            val word = parts[2]
                            val cnt = parts[3].toIntOrNull() ?: return@forEachLine
                            learnedPhrases.getOrPut(py) { ConcurrentHashMap() }[word] = cnt
                            manualPhraseKeys["$py\t$word"] = true
                        }
                        "B" -> if (parts.size >= 4) {
                            val cnt = parts[3].toIntOrNull() ?: return@forEachLine
                            userBigrams["${parts[1]}\t${parts[2]}"] = cnt
                        }
                    }
                }
            }
        }
    }

    private fun scheduleSave() {
        val file = storageFile ?: return
        if (!savePending.compareAndSet(false, true)) return
        saveScope.launch {
            try {
                kotlinx.coroutines.delay(400L)
                savePending.set(false)
                writeToDisk(file)
            } catch (_: Throwable) {
                savePending.set(false)
            }
        }
    }

    @Synchronized
    private fun writeToDisk(file: File) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8)).use { w ->
                wordCounts.entries.sortedByDescending { it.value }.take(4000).forEach { (word, cnt) ->
                    w.write("W\t$word\t$cnt\n")
                }
                val manualItems = ArrayList<Triple<String, String, Int>>()
                val autoItems = ArrayList<Triple<String, String, Int>>()
                for ((py, bucket) in learnedPhrases) {
                    for ((word, cnt) in bucket) {
                        if (manualPhraseKeys["$py\t$word"] == true) {
                            manualItems.add(Triple(py, word, cnt))
                        } else {
                            autoItems.add(Triple(py, word, cnt))
                        }
                    }
                }
                for ((py, word, cnt) in manualItems) {
                    w.write("M\t$py\t$word\t$cnt\n")
                }
                autoItems.sortedByDescending { it.third }.take(3000).forEach { (py, word, cnt) ->
                    w.write("P\t$py\t$word\t$cnt\n")
                }
                userBigrams.entries.sortedByDescending { it.value }.take(4000).forEach { (k, cnt) ->
                    w.write("B\t$k\t$cnt\n")
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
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
        private var instance: UserLearningStore? = null

        fun getInstance(context: Context): UserLearningStore {
            return instance ?: synchronized(this) {
                instance ?: UserLearningStore(
                    File(context.applicationContext.filesDir, "nova_user_dict.tsv")
                ).also { instance = it }
            }
        }

        fun inMemory(): UserLearningStore = UserLearningStore(null)
    }
}
