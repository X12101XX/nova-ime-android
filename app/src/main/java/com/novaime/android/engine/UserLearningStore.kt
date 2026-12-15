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

/**
 * 持久化本地词库自学习引擎（断电/重启后依然保留用户习惯）。
 *
 * 自动学习三类个人输入习惯：
 * 1. **词频偏好（Word Boost）**：用户手动点选或频繁上屏的词，自动提高优先级。
 * 2. **自造新词组（User Phrase）**：将用户连续提交的相邻词块按标准拼音组合学入个人词库
 *    （例如多次输入「星语 + 键盘」后自动学会 `xing yu jian pan -> 星语键盘`）。
 * 3. **上下文二元搭配（User Bigram）**：学习用户专属词对共现关系，显著提升后续整句首句命中率。
 */
class UserLearningStore(
    private val storageFile: File?
) {
    private val wordCounts = ConcurrentHashMap<String, Int>()
    private val learnedPhrases = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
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

    fun wordBoost(word: String): Int {
        val count = wordCounts[word] ?: return 0
        // 对数平滑加权，防止单次误选过度统治词库，上限 +220
        return (kotlin.math.ln(count.toDouble() + 1.0) * 58.0).toInt().coerceAtMost(220)
    }

    fun lookupUserPhrases(pinyinKey: String): List<LexiconEntry> {
        val bucket = learnedPhrases[pinyinKey] ?: return emptyList()
        return bucket.entries
            .map { (word, cnt) ->
                val score = (-295 + (kotlin.math.ln(cnt.toDouble() + 1.0) * 65.0).toInt()).coerceAtMost(-140)
                LexiconEntry(word, score)
            }
            .sortedByDescending { it.logScore }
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
        userBigrams.clear()
        storageFile?.let { f ->
            saveScope.launch { runCatching { if (f.exists()) f.delete() } }
        }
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
                var phraseWritten = 0
                for ((py, bucket) in learnedPhrases) {
                    for ((word, cnt) in bucket) {
                        if (phraseWritten >= 3000) break
                        w.write("P\t$py\t$word\t$cnt\n")
                        phraseWritten++
                    }
                }
                userBigrams.entries.sortedByDescending { it.value }.take(4000).forEach { (k, cnt) ->
                    w.write("B\t$k\t$cnt\n")
                }
            }
            tmp.renameTo(file)
        }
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
