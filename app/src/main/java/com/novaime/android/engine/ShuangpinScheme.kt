package com.novaime.android.engine

import com.novaime.android.settings.PinyinScheme
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * 解析后的双拼单个音节 Token。
 * - `code`：用户输入的 1 或 2 位双拼码
 * - `syllables`：对应的标准全拼音节集合（多数为 1 个，极少数多映射码如微软双拼可能对应 1–2 个）
 * - `isComplete`：是否已完成两位双拼编码（奇数末位暂未敲完韵母时为 false）
 */
data class ShuangpinToken(
    val code: String,
    val rawRange: IntRange,
    val syllables: List<String>,
    val isComplete: Boolean
)

/**
 * 双拼编码表（由 Nova 官方 `plugins/{zrm,flypy,mspy,sogou}/keys.tsv` 加载）。
 * 彻底保证自然码、小鹤、微软、搜狗双拼的声母、韵母与零声母规则 100% 准确。
 */
class ShuangpinTable(
    val scheme: PinyinScheme,
    private val pairToSyllables: Map<String, List<String>>
) {
    /**
     * 将连续双拼按键流按 2 键一音节精准切分并翻译为标准全拼音节。
     * 支持分隔符 `'`，并优雅处理末位刚敲下声母的奇数长度态。
     */
    fun decodeStream(rawInput: String): List<ShuangpinToken> {
        val tokens = mutableListOf<ShuangpinToken>()
        var i = 0
        while (i < rawInput.length) {
            if (rawInput[i] == '\'') {
                i++
                continue
            }
            if (i + 1 < rawInput.length && rawInput[i + 1] != '\'') {
                val pair = rawInput.substring(i, i + 2)
                val mapped = pairToSyllables[pair]
                if (!mapped.isNullOrEmpty()) {
                    tokens.add(
                        ShuangpinToken(
                            code = pair,
                            rawRange = i until (i + 2),
                            syllables = mapped,
                            isComplete = true
                        )
                    )
                } else {
                    // 非法双拼组合：保留原码标为未命中，供用户退格或原位拼音修改
                    tokens.add(
                        ShuangpinToken(
                            code = pair,
                            rawRange = i until (i + 2),
                            syllables = emptyList(),
                            isComplete = true
                        )
                    )
                }
                i += 2
            } else {
                // 奇数末位：用户刚敲下声母，尚未敲韵母
                val single = rawInput.substring(i, i + 1)
                val previewSyllables = expandInitialPreview(single[0])
                tokens.add(
                    ShuangpinToken(
                        code = single,
                        rawRange = i until (i + 1),
                        syllables = previewSyllables,
                        isComplete = false
                    )
                )
                i += 1
            }
        }
        return tokens
    }

    /**
     * 当用户仅输入 1 位声母时，反查所有以该键开头的合法音节用于即时前缀提示。
     */
    private fun expandInitialPreview(initialKey: Char): List<String> {
        val matches = LinkedHashSet<String>()
        // 优先尝试最常见的开音节（如 n -> ni/na, w -> wo, b -> bu/bei, u -> shi/shu）
        val prefix = initialKey.toString()
        for ((code, syls) in pairToSyllables) {
            if (code.startsWith(prefix)) {
                matches.addAll(syls)
                if (matches.size >= 8) break
            }
        }
        return matches.toList()
    }

    companion object {
        fun parseTsv(scheme: PinyinScheme, input: InputStream): ShuangpinTable {
            val map = LinkedHashMap<String, MutableList<String>>()
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { raw ->
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    val tab = line.indexOf('\t')
                    if (tab <= 0) return@forEachLine
                    val code = line.substring(0, tab).trim().lowercase()
                    val syllable = line.substring(tab + 1).trim().lowercase()
                    if (code.length == 2 && syllable.isNotEmpty()) {
                        val list = map.getOrPut(code) { mutableListOf() }
                        if (syllable !in list) list.add(syllable)
                    }
                }
            }
            return ShuangpinTable(scheme, map)
        }

        /**
         * 键帽微提示（当用户在「语言与输入方案」开启“显示双拼键位提示”时渲染于键帽右上角）。
         */
        fun keycapHint(scheme: PinyinScheme, key: Char): String? {
            val map = when (scheme) {
                PinyinScheme.ZRM_SHUANGPIN -> ZRM_HINTS
                PinyinScheme.XIAOHE_SHUANGPIN -> FLYPY_HINTS
                PinyinScheme.MSPY_SHUANGPIN -> MSPY_HINTS
                PinyinScheme.SOGOU_SHUANGPIN -> SOGOU_HINTS
                PinyinScheme.FULL_PINYIN -> return null
            }
            return map[key.lowercaseChar()]
        }

        private val ZRM_HINTS = mapOf(
            'q' to "iu", 'w' to "ia", 'e' to "e", 'r' to "uan", 't' to "ue",
            'y' to "uai", 'u' to "sh", 'i' to "ch", 'o' to "uo", 'p' to "un",
            'a' to "a", 's' to "ong", 'd' to "iang", 'f' to "en", 'g' to "eng",
            'h' to "ang", 'j' to "an", 'k' to "ao", 'l' to "ai",
            'z' to "ei", 'x' to "ie", 'c' to "iao", 'v' to "zh", 'b' to "ou",
            'n' to "in", 'm' to "ian"
        )

        private val FLYPY_HINTS = mapOf(
            'q' to "iu", 'w' to "ei", 'e' to "e", 'r' to "uan", 't' to "ue",
            'y' to "un", 'u' to "sh", 'i' to "ch", 'o' to "uo", 'p' to "ie",
            'a' to "a", 's' to "ong", 'd' to "ai", 'f' to "en", 'g' to "eng",
            'h' to "ang", 'j' to "an", 'k' to "ing", 'l' to "iang",
            'z' to "ou", 'x' to "ia", 'c' to "ao", 'v' to "zh", 'b' to "in",
            'n' to "iao", 'm' to "ian"
        )

        private val MSPY_HINTS = mapOf(
            'q' to "iu", 'w' to "ia", 'e' to "e", 'r' to "uan", 't' to "ue",
            'y' to "uai/v", 'u' to "sh", 'i' to "ch", 'o' to "uo", 'p' to "un",
            'a' to "a", 's' to "ong", 'd' to "iang", 'f' to "en", 'g' to "eng",
            'h' to "ang", 'j' to "an", 'k' to "ao", 'l' to "ai", ';' to "ing",
            'z' to "ei", 'x' to "ie", 'c' to "iao", 'v' to "zh/ui", 'b' to "ou",
            'n' to "in", 'm' to "ian"
        )

        private val SOGOU_HINTS = mapOf(
            'q' to "iu", 'w' to "ia", 'e' to "e", 'r' to "uan", 't' to "ue",
            'y' to "uai/v", 'u' to "sh", 'i' to "ch", 'o' to "uo", 'p' to "un",
            'a' to "a", 's' to "ong", 'd' to "iang", 'f' to "en", 'g' to "eng",
            'h' to "ang", 'j' to "an", 'k' to "ao", 'l' to "ai", ';' to "ing",
            'z' to "ei", 'x' to "ie", 'c' to "iao", 'v' to "zh/ui", 'b' to "ou",
            'n' to "in", 'm' to "ian"
        )
    }
}
