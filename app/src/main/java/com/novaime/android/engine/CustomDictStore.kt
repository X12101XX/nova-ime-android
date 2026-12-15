package com.novaime.android.engine

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.ln

data class ImportedDictInfo(
    val id: String,
    val name: String,
    val sourceFileName: String,
    val entryCount: Int,
    val enabled: Boolean,
    val createdAtMs: Long,
    val description: String
)

data class DictImportResult(
    val dict: ImportedDictInfo,
    val importedCount: Int,
    val skippedCount: Int
)

class CustomDictSnapshot(
    val byPinyin: Map<String, List<LexiconEntry>>,
    val byAbbr: Map<String, List<LexiconEntry>>,
    val protectedKeys: Set<String>,
    val maxSyllables: Int
) {
    val isEmpty: Boolean
        get() = byPinyin.isEmpty()

    companion object {
        val EMPTY = CustomDictSnapshot(emptyMap(), emptyMap(), emptySet(), 0)
    }
}

/**
 * 外部词库导入与开关管理（对齐桌面端 `nova_dicts.lua` + `store.py`）。
 *
 * 支持导入：
 * - `.txt` / `.tsv` / `.dict.yaml` / `.yaml`（格式：`词条<Tab>空格分隔全拼[<Tab>权重]`，自动跳过 Rime YAML 头、注释及 `;辅助码` 后缀）
 * - `.novaplugin` 词库插件包（`type: dict`，内含 `manifest.yaml` 与 `words.tsv`）
 *
 * 导入后按统一规格保存至本地，任何全拼/双拼方案即时生效。
 */
class CustomDictStore(
    private val dictsRootDir: File?
) {
    private val lock = Any()
    private val dicts = ArrayList<ImportedDictInfo>()
    private val inMemoryWords = HashMap<String, List<String>>()

    @Volatile
    var snapshot: CustomDictSnapshot = CustomDictSnapshot.EMPTY
        private set

    init {
        loadIndexFromDisk()
        rebuildSnapshot()
    }

    fun listDicts(): List<ImportedDictInfo> = synchronized(lock) { dicts.toList() }

    fun lookupExact(pinyinKey: String): List<LexiconEntry> = snapshot.byPinyin[pinyinKey] ?: emptyList()

    fun lookupAbbreviation(initials: String): List<LexiconEntry> = snapshot.byAbbr[initials] ?: emptyList()

    fun isProtectedEntry(pinyinKey: String, word: String): Boolean {
        val snap = snapshot
        if (snap.protectedKeys.isEmpty()) return false
        return snap.protectedKeys.contains("$pinyinKey\t$word")
    }

    fun importFromText(
        rawText: String,
        fileName: String,
        displayName: String? = null,
        isValidSyllable: (String) -> Boolean
    ): DictImportResult {
        val bytes = rawText.toByteArray(Charsets.UTF_8)
        return importFromStream(ByteArrayInputStream(bytes), fileName, displayName, isValidSyllable)
    }

    fun importFromStream(
        inputStream: InputStream,
        fileName: String,
        displayName: String? = null,
        isValidSyllable: (String) -> Boolean
    ): DictImportResult {
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "custom_dict.txt" }
        val buffered = BufferedInputStream(inputStream, 32 * 1024)
        buffered.mark(4)
        val header = ByteArray(2)
        val headerRead = buffered.read(header)
        buffered.reset()

        val looksLikeZip = (headerRead == 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) ||
            cleanName.endsWith(".novaplugin", ignoreCase = true) ||
            cleanName.endsWith(".zip", ignoreCase = true)

        val parsed = if (looksLikeZip) {
            parseNovapluginZip(buffered, cleanName, isValidSyllable)
        } else {
            parseWordListStream(buffered, isValidSyllable)
        }

        if (parsed.rows.isEmpty()) {
            throw IllegalArgumentException("未在文件中识别到有效词条（格式需为：词条<Tab>空格分隔全拼[<Tab>权重]）。")
        }

        val stem = stripDictExtensions(cleanName)
        val resolvedName = (displayName?.takeIf { it.isNotBlank() } ?: parsed.yamlName ?: stem).trim()
            .replace('\t', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .ifEmpty { "导入词库" }
        val dictId = parsed.pluginId ?: buildDictId(stem)
        val desc = parsed.description?.takeIf { it.isNotBlank() }
            ?: "从 $cleanName 导入，共 ${parsed.rows.size} 条词条"
        val nowMs = System.currentTimeMillis()
        val info = ImportedDictInfo(
            id = dictId,
            name = resolvedName,
            sourceFileName = cleanName,
            entryCount = parsed.rows.size,
            enabled = true,
            createdAtMs = nowMs,
            description = desc.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        )

        synchronized(lock) {
            if (dictsRootDir != null) {
                val targetDir = File(dictsRootDir, dictId).apply { mkdirs() }
                val wordsFile = File(targetDir, "words.tsv")
                val tmp = File(targetDir, "words.tsv.tmp")
                BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8)).use { w ->
                    for (line in parsed.rows) {
                        w.write(line)
                        w.write('\n'.code)
                    }
                }
                if (!tmp.renameTo(wordsFile)) {
                    tmp.copyTo(wordsFile, overwrite = true)
                    tmp.delete()
                }
            } else {
                inMemoryWords[dictId] = parsed.rows
            }

            dicts.removeAll { it.id == dictId }
            dicts.add(0, info)
            writeIndexLocked()
            rebuildSnapshotLocked()
        }

        return DictImportResult(
            dict = info,
            importedCount = parsed.rows.size,
            skippedCount = parsed.skippedCount
        )
    }

    fun setDictEnabled(id: String, enabled: Boolean): Boolean {
        synchronized(lock) {
            val idx = dicts.indexOfFirst { it.id == id }
            if (idx < 0) return false
            if (dicts[idx].enabled == enabled) return true
            dicts[idx] = dicts[idx].copy(enabled = enabled)
            writeIndexLocked()
            rebuildSnapshotLocked()
            return true
        }
    }

    fun deleteDict(id: String): Boolean {
        synchronized(lock) {
            val removed = dicts.removeAll { it.id == id }
            if (!removed) return false
            inMemoryWords.remove(id)
            if (dictsRootDir != null) {
                File(dictsRootDir, id).deleteRecursively()
            }
            writeIndexLocked()
            rebuildSnapshotLocked()
            return true
        }
    }

    private fun rebuildSnapshot() {
        synchronized(lock) {
            rebuildSnapshotLocked()
        }
    }

    private fun rebuildSnapshotLocked() {
        val enabledDicts = dicts.filter { it.enabled }
        if (enabledDicts.isEmpty()) {
            snapshot = CustomDictSnapshot.EMPTY
            return
        }

        val mergedByPy = HashMap<String, MutableMap<String, Int>>(4096)
        val protectedSet = HashSet<String>(4096)
        var maxSyls = 0

        for (dict in enabledDicts) {
            forEachDictLine(dict.id) { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEachDictLine
                val parts = line.split('\t')
                if (parts.size < 2) return@forEachDictLine
                val word = parts[0]
                val pyKey = parts[1]
                val weight = parts.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(0) ?: 100
                val sylCount = pyKey.count { it == ' ' } + 1
                if (sylCount > maxSyls) maxSyls = sylCount

                val slot = mergedByPy.getOrPut(pyKey) { HashMap(4) }
                val existing = slot[word]
                if (existing == null || weight > existing) {
                    slot[word] = weight
                }
                protectedSet.add("$pyKey\t$word")
            }
        }

        if (mergedByPy.isEmpty()) {
            snapshot = CustomDictSnapshot.EMPTY
            return
        }

        val finalByPy = HashMap<String, List<LexiconEntry>>(mergedByPy.size)
        val abbrBuckets = HashMap<String, MutableList<LexiconEntry>>()

        for ((pyKey, wordWeights) in mergedByPy) {
            val isMulti = pyKey.indexOf(' ') >= 0
            val entries = wordWeights.entries
                .map { (word, weight) -> LexiconEntry(word, weightToLogScore(weight, isMulti)) }
                .sortedByDescending { it.logScore }
                .take(MAX_ENTRIES_PER_KEY)
            finalByPy[pyKey] = entries

            if (isMulti && entries.isNotEmpty()) {
                val initials = buildInitialsKey(pyKey)
                if (initials.length in 2..5) {
                    val bucket = abbrBuckets.getOrPut(initials) { ArrayList(4) }
                    if (bucket.size < 8) {
                        bucket.add(entries.first())
                    }
                }
            }
        }

        for (bucket in abbrBuckets.values) {
            bucket.sortByDescending { it.logScore }
        }

        snapshot = CustomDictSnapshot(
            byPinyin = finalByPy,
            byAbbr = abbrBuckets,
            protectedKeys = protectedSet,
            maxSyllables = maxSyls.coerceIn(0, MAX_MULTI_SYLLABLES)
        )
    }

    private inline fun forEachDictLine(dictId: String, crossinline action: (String) -> Unit) {
        if (dictsRootDir != null) {
            val wordsFile = File(File(dictsRootDir, dictId), "words.tsv")
            if (!wordsFile.isFile) return
            runCatching {
                BufferedReader(InputStreamReader(FileInputStream(wordsFile), Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { action(it) }
                }
            }
        } else {
            inMemoryWords[dictId]?.forEach { action(it) }
        }
    }

    private data class ParsedWordList(
        val rows: List<String>,
        val skippedCount: Int,
        val yamlName: String?,
        val pluginId: String?,
        val description: String?
    )

    private fun parseNovapluginZip(
        inputStream: InputStream,
        fileName: String,
        isValidSyllable: (String) -> Boolean
    ): ParsedWordList {
        var manifestText: String? = null
        var wordsBytes: ByteArray? = null
        var totalBytes = 0L

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rawEntryName = entry.name.replace('\\', '/')
                if (rawEntryName.startsWith("/") || rawEntryName.split('/').any { it == ".." }) {
                    throw IllegalArgumentException("插件包内包含非法路径：$rawEntryName")
                }
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val baseName = rawEntryName.substringAfterLast('/')
                if (baseName == "manifest.yaml" || baseName == "words.tsv") {
                    val buf = ByteArray(16 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_IMPORT_BYTES) {
                            throw IllegalArgumentException("词库包过大，解压后不能超过 32 MiB。")
                        }
                        out.write(buf, 0, n)
                    }
                    if (baseName == "manifest.yaml" && manifestText == null) {
                        manifestText = out.toByteArray().toString(Charsets.UTF_8)
                    } else if (baseName == "words.tsv" && wordsBytes == null) {
                        wordsBytes = out.toByteArray()
                    }
                }
                zis.closeEntry()
            }
        }

        val manifest = parseSimpleYamlKv(manifestText ?: throw IllegalArgumentException("词库包缺少 manifest.yaml。"))
        val ptype = manifest["type"]
        if (ptype != "dict") {
            throw IllegalArgumentException("「$fileName」类型为「${ptype ?: "未知"}」，词库管理仅支持导入 dict 类型词库包。")
        }
        if (manifest["lang"] == "en") {
            throw IllegalArgumentException("暂不支持纯英文词库包，请导入中文拼音词库（词条<Tab>空格全拼）。")
        }
        val payload = wordsBytes ?: throw IllegalArgumentException("词库包缺少 words.tsv。")
        val parsed = parseWordListStream(ByteArrayInputStream(payload), isValidSyllable)
        val pid = manifest["id"]?.takeIf { ID_REGEX.matches(it) }
        return parsed.copy(
            yamlName = manifest["name"] ?: parsed.yamlName,
            pluginId = pid,
            description = manifest["description"]
        )
    }

    private fun parseWordListStream(
        inputStream: InputStream,
        isValidSyllable: (String) -> Boolean
    ): ParsedWordList {
        val dedup = LinkedHashMap<Pair<String, String>, Int>()
        var skipped = 0
        var inYamlHeader = false
        var yamlName: String? = null
        var seenFirstLine = false
        var bytesRead = 0L

        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 32 * 1024).use { reader ->
            while (true) {
                val rawLine = reader.readLine() ?: break
                bytesRead += rawLine.length.toLong() + 1L
                if (bytesRead > MAX_IMPORT_BYTES) {
                    throw IllegalArgumentException("词库文件过大，不能超过 32 MiB。")
                }
                val line = if (!seenFirstLine) {
                    seenFirstLine = true
                    rawLine.removePrefix("\uFEFF")
                } else {
                    rawLine
                }
                val trimmed = line.trim()
                if (trimmed == "---" && !inYamlHeader && dedup.isEmpty() && skipped == 0) {
                    inYamlHeader = true
                    continue
                }
                if (inYamlHeader) {
                    if (trimmed == "...") {
                        inYamlHeader = false
                    } else if (trimmed.startsWith("name:")) {
                        val rawVal = trimmed.substringAfter("name:").trim()
                            .removeSurrounding("\"")
                            .removeSurrounding("'")
                        if (rawVal.isNotEmpty()) {
                            yamlName = rawVal
                        }
                    }
                    continue
                }
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                val parts = line.split('\t')
                if (parts.size < 2) {
                    skipped++
                    continue
                }
                val word = parts[0].trim()
                if (word.isEmpty() || word.length > 24 || word.any { it == '\t' || it == '\r' || it == '\n' }) {
                    skipped++
                    continue
                }

                val pyRaw = parts[1].trim()
                    .lowercase(Locale.ROOT)
                    .replace("ü", "v")
                    .replace("u:", "v")
                val rawTokens = pyRaw.split(SYLLABLE_SPLIT_REGEX).filter { it.isNotEmpty() }
                if (rawTokens.isEmpty() || rawTokens.size > MAX_MULTI_SYLLABLES) {
                    skipped++
                    continue
                }

                val syls = ArrayList<String>(rawTokens.size)
                var allValid = true
                for (tok in rawTokens) {
                    val cleanTok = tok.substringBefore(';').substringBefore('~')
                    val normalized = normalizeSyllable(cleanTok, isValidSyllable)
                    if (normalized == null) {
                        allValid = false
                        break
                    }
                    syls.add(normalized)
                }
                if (!allValid) {
                    skipped++
                    continue
                }

                val weight = parts.getOrNull(2)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 100
                val key = word to syls.joinToString(" ")
                val prev = dedup[key]
                if (prev == null || weight > prev) {
                    dedup[key] = weight
                }
            }
        }

        val rows = ArrayList<String>(dedup.size)
        for ((key, weight) in dedup) {
            rows.add("${key.first}\t${key.second}\t$weight")
        }
        return ParsedWordList(
            rows = rows,
            skippedCount = skipped,
            yamlName = yamlName,
            pluginId = null,
            description = null
        )
    }

    private fun loadIndexFromDisk() {
        val root = dictsRootDir ?: return
        val indexFile = File(root, "index.tsv")
        if (!indexFile.isFile) return
        synchronized(lock) {
            dicts.clear()
            runCatching {
                BufferedReader(InputStreamReader(FileInputStream(indexFile), Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { raw ->
                        val line = raw.removePrefix("\uFEFF")
                        if (line.isBlank()) return@forEachLine
                        val parts = line.split('\t')
                        if (parts.size < 7) return@forEachLine
                        val id = parts[0]
                        if (!ID_REGEX.matches(id)) return@forEachLine
                        val name = parts[1]
                        val source = parts[2]
                        val count = parts[3].toIntOrNull() ?: 0
                        val enabled = parts[4] == "1"
                        val created = parts[5].toLongOrNull() ?: 0L
                        val desc = parts[6]
                        if (File(File(root, id), "words.tsv").isFile) {
                            dicts.add(
                                ImportedDictInfo(
                                    id = id,
                                    name = name,
                                    sourceFileName = source,
                                    entryCount = count,
                                    enabled = enabled,
                                    createdAtMs = created,
                                    description = desc
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun writeIndexLocked() {
        val root = dictsRootDir ?: return
        runCatching {
            root.mkdirs()
            val indexFile = File(root, "index.tsv")
            val tmp = File(root, "index.tsv.tmp")
            BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8)).use { w ->
                for (d in dicts) {
                    w.write(
                        listOf(
                            d.id,
                            d.name.replace('\t', ' '),
                            d.sourceFileName.replace('\t', ' '),
                            d.entryCount.toString(),
                            if (d.enabled) "1" else "0",
                            d.createdAtMs.toString(),
                            d.description.replace('\t', ' ')
                        ).joinToString("\t")
                    )
                    w.write('\n'.code)
                }
            }
            if (!tmp.renameTo(indexFile)) {
                tmp.copyTo(indexFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 32L * 1024L * 1024L
        private const val MAX_ENTRIES_PER_KEY = 24
        const val MAX_MULTI_SYLLABLES = 8
        private val SYLLABLE_SPLIT_REGEX = Regex("[\\s']+")
        private val ID_REGEX = Regex("^[a-z0-9_-]{1,64}$")

        @Volatile
        private var instance: CustomDictStore? = null

        fun getInstance(context: Context): CustomDictStore {
            return instance ?: synchronized(this) {
                instance ?: CustomDictStore(
                    File(context.applicationContext.filesDir, "nova_dicts")
                ).also { instance = it }
            }
        }

        fun inMemory(): CustomDictStore = CustomDictStore(null)

        fun normalizeSyllable(raw: String, isValidSyllable: (String) -> Boolean): String? {
            if (raw.isEmpty()) return null
            if (isValidSyllable(raw)) return raw
            val alt = when {
                raw == "lue" -> "lve"
                raw == "nue" -> "nve"
                raw.length >= 2 && (raw[0] == 'j' || raw[0] == 'q' || raw[0] == 'x' || raw[0] == 'y') && raw[1] == 'v' ->
                    raw[0] + "u" + raw.substring(2)
                else -> return null
            }
            return if (isValidSyllable(alt)) alt else null
        }

        private fun weightToLogScore(weight: Int, isMultiChar: Boolean): Int {
            val bonus = (ln(weight.toDouble() + 1.0) * if (isMultiChar) 22.0 else 18.0).toInt()
            return if (isMultiChar) {
                (-320 + bonus).coerceIn(-320, -160)
            } else {
                (-360 + bonus).coerceIn(-360, -210)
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

        private fun stripDictExtensions(fileName: String): String {
            var stem = fileName
            for (suffix in listOf(".dict.yaml", ".yaml", ".yml", ".tsv", ".txt", ".novaplugin", ".zip")) {
                if (stem.endsWith(suffix, ignoreCase = true)) {
                    stem = stem.dropLast(suffix.length)
                    break
                }
            }
            return stem.ifBlank { "导入词库" }
        }

        private fun buildDictId(stem: String): String {
            val asciiSlug = stem.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(24)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(stem.toByteArray(Charsets.UTF_8))
            val hash8 = digest.take(4).joinToString("") { "%02x".format(it) }
            return if (asciiSlug.isNotEmpty()) "dict-$asciiSlug-$hash8" else "dict-$hash8"
        }

        private fun parseSimpleYamlKv(yamlText: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (raw in yamlText.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || raw.startsWith(" ") || raw.startsWith("\t")) continue
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                    .removeSurrounding("\"")
                    .removeSurrounding("'")
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    out[key] = value
                }
            }
            return out
        }
    }
}
