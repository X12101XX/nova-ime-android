package com.novaime.android

import com.novaime.android.engine.CustomDictStore
import com.novaime.android.engine.CustomPhraseStore
import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.NeuralBeamHypothesis
import com.novaime.android.engine.NeuralSentenceReranker
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.engine.UserLearningStore
import com.novaime.android.settings.PinyinScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LexiconManagementTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun assetsDir(): File {
        val dir = File("src/main/assets")
        require(dir.isDirectory) { "Expected assets dir at ${dir.absolutePath}" }
        return dir
    }

    private fun createIsolatedStore(
        reranker: NeuralSentenceReranker? = null
    ): Triple<NovaLexiconStore, NovaSentenceEngine, File> {
        val root = tempFolder.newFolder()
        val userLearning = UserLearningStore(File(root, "nova_user_dict.tsv"))
        val customDicts = CustomDictStore(File(root, "nova_dicts"))
        val customPhrases = CustomPhraseStore(File(root, "nova_phrases.txt"))
        val store = NovaLexiconStore.fromDirectory(
            assetsDir = assetsDir(),
            userLearning = userLearning,
            customDicts = customDicts,
            customPhrases = customPhrases
        )
        return Triple(store, NovaSentenceEngine(store, reranker), root)
    }

    @Test
    fun `import rime dict yaml handles header aux suffixes weights and persists across reload`() {
        val (store, engine, root) = createIsolatedStore()

        val yamlDict = """
            ---
            name: 游戏与动漫术语
            version: "1.0"
            sort: by_weight
            ...
            # 注释行应忽略
            星穹铁道	xing;ab qiong;cd tie;ef dao;gh	5000
            绝区零	jue~ qu~ ling~	3000
            略微一试	lue wei yi shi	2500
            无效行无制表符
            坏拼音	notasyllable	100
        """.trimIndent()

        val result = store.importDictFromText(yamlDict, fileName = "game_terms.dict.yaml")
        assertEquals("游戏与动漫术语", result.dict.name)
        assertEquals(3, result.importedCount)
        assertEquals(2, result.skippedCount)
        assertTrue(result.dict.enabled)

        // 全拼与双拼均可立即解码导入词条（含 4 字词及 lue->lve 规范化）
        val qp = engine.decodeSentence("xingqiongtiedao", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertEquals("星穹铁道", qp.chunks.joinToString("") { it.text })

        val zrm = engine.decodeSentence("jtquly", options = EngineOptions(PinyinScheme.ZRM_SHUANGPIN))
        assertEquals("绝区零", zrm.chunks.joinToString("") { it.text })

        val flypy = engine.decodeSentence("ltwwyiui", options = EngineOptions(PinyinScheme.XIAOHE_SHUANGPIN))
        assertEquals("略微一试", flypy.chunks.joinToString("") { it.text })

        // 简拼也能命中导入词条
        val abbr = store.lookupAbbreviation("xqtd")
        assertTrue(abbr.any { it.word == "星穹铁道" })

        // 停用词库后立即失效，重新启用后立即恢复
        assertTrue(store.setCustomDictEnabled(result.dict.id, false))
        val disabledDecode = engine.decodeSentence("xingqiongtiedao", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertFalse(disabledDecode.chunks.any { it.text == "星穹铁道" })

        assertTrue(store.setCustomDictEnabled(result.dict.id, true))
        val reenabledDecode = engine.decodeSentence("xingqiongtiedao", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertEquals("星穹铁道", reenabledDecode.chunks.joinToString("") { it.text })

        // 模拟重启重建 Store 后仍保留导入词库
        val reloadedDicts = CustomDictStore(File(root, "nova_dicts"))
        assertEquals(1, reloadedDicts.listDicts().size)
        assertTrue(reloadedDicts.lookupExact("xing qiong tie dao").any { it.word == "星穹铁道" })

        // 删除词库
        assertTrue(store.deleteCustomDict(result.dict.id))
        assertTrue(store.customDicts.listDicts().isEmpty())
    }

    @Test
    fun `import novaplugin dict package works and rejects non-dict or zip-slip`() {
        val (store, engine, _) = createIsolatedStore()

        val validZip = buildZipBytes(
            "manifest.yaml" to """
                id: dict-scifi-01
                type: dict
                name: 科幻词库
                version: "1.0.0"
                author: "Tester"
                license: "CC0-1.0"
            """.trimIndent(),
            "words.tsv" to "三体舰队\tsan ti jian dui\t8000\n黑暗森林法则\thei an sen lin fa ze\t9000\n"
        )
        val res = store.importDictFromStream(ByteArrayInputStream(validZip), "scifi.novaplugin")
        assertEquals("科幻词库", res.dict.name)
        assertEquals("dict-scifi-01", res.dict.id)
        assertEquals(2, res.importedCount)

        // 支持超过 4 字的长词整句解码（6 字词）
        val sixChar = engine.decodeSentence("heiansenlinfaze", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertEquals("黑暗森林法则", sixChar.chunks.joinToString("") { it.text })

        // 拒绝非 dict 类型包
        val themeZip = buildZipBytes(
            "manifest.yaml" to "id: my-theme\ntype: theme\nname: 主题\n",
            "words.tsv" to "测试\tce shi\t100\n"
        )
        val themeErr = runCatching {
            store.importDictFromStream(ByteArrayInputStream(themeZip), "theme.novaplugin")
        }.exceptionOrNull()
        assertNotNull(themeErr)
        assertTrue(themeErr!!.message!!.contains("dict"))

        // 拒绝 zip-slip 路径穿越
        val evilZip = buildZipBytes("../evil.tsv" to "测试\tce shi\t100\n")
        val slipErr = runCatching {
            store.importDictFromStream(ByteArrayInputStream(evilZip), "evil.novaplugin")
        }.exceptionOrNull()
        assertNotNull(slipErr)
    }

    @Test
    fun `manual whole sentence word supports both space pinyin and zrm code and persists`() {
        val (store, engine, root) = createIsolatedStore()

        // 用自然码双拼添加 4 字词（yong=ys, jie=jx, wu=wu, jian=jm）
        val resolvedPy = store.addManualWord("永劫无间", "ysjxwujm")
        assertEquals("yong jie wu jian", resolvedPy)
        assertEquals(
            "永劫无间",
            engine.decodeSentence("yongjiewujian", options = EngineOptions(PinyinScheme.FULL_PINYIN))
                .chunks.joinToString("") { it.text }
        )

        // 用空格全拼添加 5 字词（含混合数字字母如 B站体验版）
        val resolved5 = store.addManualWord("极速星语版", "ji su xing yu ban")
        assertEquals("ji su xing yu ban", resolved5)
        assertEquals(
            "极速星语版",
            engine.decodeSentence("jisuxingyuban", options = EngineOptions(PinyinScheme.FULL_PINYIN))
                .chunks.joinToString("") { it.text }
        )

        // 重载后依然存在且标记为 manual
        val reloaded = UserLearningStore(File(root, "nova_user_dict.tsv"))
        val items = reloaded.listLearnedPhrases()
        assertTrue(items.any { it.word == "永劫无间" && it.isManual })
        assertTrue(items.any { it.word == "极速星语版" && it.isManual })

        // 删除后恢复普通解码
        assertTrue(store.removeLearnedWord("yong jie wu jian", "永劫无间"))
        assertFalse(store.userLearning.listLearnedPhrases().any { it.word == "永劫无间" })
    }

    @Test
    fun `custom phrases prioritize exact trigger code support templates and fallback when extended`() {
        val (store, engine, _) = createIsolatedStore()

        store.addCustomPhrase("user@novaime.org", "yx")
        store.addCustomPhrase("今天是 {{date_cn}} {{weekday}}", "rq")

        val fixedMillis = ZonedDateTime.of(2026, 12, 15, 14, 30, 0, 0, ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        assertEquals("今天是 2026年12月15日 星期二", CustomPhraseStore.expandTemplate("今天是 {{date_cn}} {{weekday}}", fixedMillis))

        // 精确输入编码 yx：自定义短语置顶，同时备选列表中保留常规拼音候选
        val hit = engine.decodeSentence("yx", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertEquals(1, hit.chunks.size)
        assertEquals("user@novaime.org", hit.chunks.first().text)
        assertTrue(hit.chunks.first().candidates.size > 1)
        assertEquals("user@novaime.org", hit.chunks.first().candidates.first().text)

        // 继续输入更多字母（不再精确等于 yx）：平滑回到正常整句解码
        val extended = engine.decodeSentence("yxyx", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertFalse(extended.chunks.any { it.text == "user@novaime.org" })

        // 删除短语
        assertTrue(store.deleteCustomPhrase("user@novaime.org", "yx"))
        assertFalse(store.hasCustomPhraseCode("yx"))
    }

    @Test
    fun `stage2 neural beam pins custom dict words without user lock and skips custom phrases`() {
        var capturedLocked: List<String>? = null
        val mockReranker = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "MockGPT2"

            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                capturedLocked = lockedChars
                // 即使模型倾向于其他字，凡是被 lockedChars 固定的位置都应原样保留
                val sentence = lockedChars.mapIndexed { idx, pin ->
                    pin.ifEmpty { if (idx == 0) "我" else "看" }
                }.joinToString("")
                return listOf(NeuralBeamHypothesis(sentence, -1.0f))
            }

            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }

        val (store, engine, _) = createIsolatedStore(reranker = mockReranker)
        store.addManualWord("星穹铁道", "xing qiong tie dao")
        store.addCustomPhrase("hello@novaime.org", "yx")

        // 1. 自定义短语激活时，Stage-2 不得覆盖短语
        val phraseStage1 = engine.decodeSentence("yx", options = EngineOptions(PinyinScheme.FULL_PINYIN))
        assertNull(engine.refineWithNeuralLm("yx", phraseStage1.chunks, EngineOptions(PinyinScheme.FULL_PINYIN)))

        // 2. 整句包含手动/导入词条时，Stage-2 应锁住该词条的字符并保持不显示绿色手锁标记
        val stage1 = engine.decodeSentence("wokanjingxiongtiedao".replace("jingxiongtiedao", "xingqiongtiedao"))
        val refined = engine.refineWithNeuralLm(stage1.rawInput, stage1.chunks, EngineOptions(PinyinScheme.FULL_PINYIN))
        assertNotNull(capturedLocked)
        assertTrue(capturedLocked!!.takeLast(4) == listOf("星", "穹", "铁", "道"))
        if (refined != null) {
            assertTrue(refined.chunks.any { it.text == "星穹铁道" && !it.isLocked })
        }
    }

    private fun buildZipBytes(vararg entries: Pair<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
