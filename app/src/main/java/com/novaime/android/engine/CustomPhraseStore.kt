package com.novaime.android.engine

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

data class CustomPhraseEntry(
    val text: String,
    val code: String
)

/**
 * 自定义短语仓库（与桌面端 `nova_phrases.txt` 规则与模板占位符完全对齐）。
 *
 * - 存储格式：`text<Tab>code`（UTF-8）
 * - 支持动态时间日期模板：`{{date}}`、`{{date_cn}}`、`{{time}}`、`{{time_sec}}`、`{{weekday}}` 等
 */
class CustomPhraseStore(
    private val storageFile: File?
) {
    private val lock = Any()
    private val entries = ArrayList<CustomPhraseEntry>()

    @Volatile
    private var byCode: Map<String, List<CustomPhraseEntry>> = emptyMap()

    init {
        loadFromDisk()
    }

    val count: Int
        get() = synchronized(lock) { entries.size }

    fun listPhrases(): List<CustomPhraseEntry> = synchronized(lock) { entries.toList() }

    fun hasCode(code: String): Boolean {
        val clean = code.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false
        return byCode.containsKey(clean)
    }

    fun lookup(code: String, nowMillis: Long = System.currentTimeMillis()): List<String> {
        val clean = code.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return emptyList()
        val hits = byCode[clean] ?: return emptyList()
        val seen = LinkedHashSet<String>(hits.size)
        for (item in hits) {
            val expanded = expandTemplate(item.text, nowMillis)
            if (expanded.isNotEmpty()) {
                seen.add(expanded)
            }
        }
        return seen.toList()
    }

    fun addPhrase(text: String, code: String): CustomPhraseEntry {
        val cleanText = text.trim()
        val cleanCode = code.trim().lowercase(Locale.ROOT)
        require(cleanText.isNotEmpty() && cleanText.none { it == '\t' || it == '\r' || it == '\n' }) {
            "短语内容不能为空，也不能包含换行或制表符。"
        }
        require(CODE_REGEX.matches(cleanCode)) {
            "短语编码只能包含小写英文字母（如 yj、email）。"
        }

        val added = CustomPhraseEntry(text = cleanText, code = cleanCode)
        synchronized(lock) {
            entries.removeAll { it.text == cleanText && it.code == cleanCode }
            entries.add(added)
            rebuildIndexLocked()
            writeToDiskLocked()
        }
        return added
    }

    fun deletePhrase(text: String, code: String): Boolean {
        val cleanCode = code.trim().lowercase(Locale.ROOT)
        synchronized(lock) {
            val removed = entries.removeAll { it.text == text && it.code == cleanCode }
            if (removed) {
                rebuildIndexLocked()
                writeToDiskLocked()
            }
            return removed
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            rebuildIndexLocked()
            writeToDiskLocked()
        }
    }

    private fun rebuildIndexLocked() {
        val map = HashMap<String, MutableList<CustomPhraseEntry>>()
        for (e in entries) {
            map.getOrPut(e.code) { ArrayList(2) }.add(e)
        }
        byCode = map
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.isFile) return
        synchronized(lock) {
            entries.clear()
            runCatching {
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { raw ->
                        val line = raw.removePrefix("\uFEFF")
                        if (line.isBlank() || line.trimStart().startsWith("#")) return@forEachLine
                        val parts = line.split('\t')
                        if (parts.size < 2) return@forEachLine
                        val text = parts[0]
                        val code = parts[1].trim().lowercase(Locale.ROOT)
                        if (text.isNotEmpty() && CODE_REGEX.matches(code)) {
                            entries.add(CustomPhraseEntry(text = text, code = code))
                        }
                    }
                }
            }
            rebuildIndexLocked()
        }
    }

    private fun writeToDiskLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8)).use { w ->
                for (e in entries) {
                    w.write(e.text)
                    w.write('\t'.code)
                    w.write(e.code)
                    w.write('\n'.code)
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private val CODE_REGEX = Regex("^[a-z]+$")
        private val TEMPLATE_REGEX = Regex("\\{\\{([a-zA-Z0-9_]+)\\}\\}")
        private val WEEKDAYS = arrayOf("一", "二", "三", "四", "五", "六", "日")
        private val CN_DIGITS = charArrayOf('〇', '一', '二', '三', '四', '五', '六', '七', '八', '九')

        @Volatile
        private var instance: CustomPhraseStore? = null

        fun getInstance(context: Context): CustomPhraseStore {
            return instance ?: synchronized(this) {
                instance ?: CustomPhraseStore(
                    File(context.applicationContext.filesDir, "nova_phrases.txt")
                ).also { instance = it }
            }
        }

        fun inMemory(): CustomPhraseStore = CustomPhraseStore(null)

        fun expandTemplate(
            rawText: String,
            nowMillis: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): String {
            if (!rawText.contains("{{")) return rawText
            val dt = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
            val year = dt.year
            val month = dt.monthValue
            val day = dt.dayOfMonth
            val hour = dt.hour
            val minute = dt.minute
            val second = dt.second
            val weekday = WEEKDAYS[(dt.dayOfWeek.value - 1).coerceIn(0, 6)]
            val epochSec = nowMillis / 1000L

            return TEMPLATE_REGEX.replace(rawText) { match ->
                when (match.groupValues[1]) {
                    "date" -> String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)
                    "date_cn" -> "${year}年${month}月${day}日"
                    "time" -> String.format(Locale.ROOT, "%02d:%02d", hour, minute)
                    "time_sec" -> String.format(Locale.ROOT, "%02d:%02d:%02d", hour, minute, second)
                    "weekday" -> "星期$weekday"
                    "weekday_short" -> "周$weekday"
                    "year" -> String.format(Locale.ROOT, "%04d", year)
                    "month" -> String.format(Locale.ROOT, "%02d", month)
                    "day" -> String.format(Locale.ROOT, "%02d", day)
                    "timestamp" -> epochSec.toString()
                    "date_slash" -> String.format(Locale.ROOT, "%04d/%02d/%02d", year, month, day)
                    "date_compact" -> String.format(Locale.ROOT, "%04d%02d%02d", year, month, day)
                    "date_md_cn" -> "${month}月${day}日"
                    "date_zh" -> "${digitsToCn(year)}年${numberToCn(month)}月${numberToCn(day)}日"
                    "time_cn" -> String.format(Locale.ROOT, "%d点%02d分", hour, minute)
                    else -> match.value
                }
            }
        }

        private fun digitsToCn(number: Int): String {
            return number.toString().map { ch ->
                val d = ch - '0'
                if (d in 0..9) CN_DIGITS[d] else ch
            }.joinToString("")
        }

        private fun numberToCn(n: Int): String {
            if (n < 10) return CN_DIGITS[n.coerceIn(0, 9)].toString()
            val tens = n / 10
            val ones = n % 10
            return buildString {
                if (tens > 1) append(CN_DIGITS[tens])
                append('十')
                if (ones > 0) append(CN_DIGITS[ones])
            }
        }
    }
}
