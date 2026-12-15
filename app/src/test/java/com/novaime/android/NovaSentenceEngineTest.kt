package com.novaime.android

import com.novaime.android.engine.BoundaryDirection
import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.NeuralBeamHypothesis
import com.novaime.android.engine.NeuralSentenceReranker
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.engine.UserLearningStore
import com.novaime.android.model.ChunkConfidence
import com.novaime.android.settings.PinyinScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class NovaSentenceEngineTest {

    companion object {
        private lateinit var store: NovaLexiconStore
        private lateinit var engine: NovaSentenceEngine

        @JvmStatic
        @BeforeClass
        fun setUp() {
            val assetsDir = File("src/main/assets")
            require(assetsDir.isDirectory) { "Expected assets dir at ${assetsDir.absolutePath}" }
            store = NovaLexiconStore.fromDirectory(assetsDir)
            engine = NovaSentenceEngine(store)
        }
    }

    @Test
    fun `full pinyin whole-sentence decoding accuracy on real everyday Chinese`() {
        val cases = listOf(
            "woxiangqubeijingkanxiangshanfengye" to "我想去北京看香山枫叶",
            "womenmingtianqukandianyinghaishiquchihuoguo" to "我们明天去看电影还是去吃火锅",
            "jintiantianqizhenhao" to "今天天气真好",
            "zhegefanganyouwentima" to "这个方案有问题吗",
            "xingyushurufazaianzhuoshoujishanghenhaoyong" to "星语输入法在安卓手机上很好用",
            "shuangpingongnengxianzaikeyishiyongle" to "双拼功能现在可以使用了"
        )

        val t0 = System.nanoTime()
        for ((pinyin, expected) in cases) {
            val res = engine.decodeSentence(pinyin, options = EngineOptions(PinyinScheme.FULL_PINYIN))
            val actual = res.chunks.joinToString("") { it.text }
            assertEquals("Failed for '$pinyin'", expected, actual)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        println("Decoded ${cases.size} full sentences in %.2f ms (avg %.2f ms/sentence)".format(elapsedMs, elapsedMs / cases.size))
        assertTrue("Decoding too slow: $elapsedMs ms", elapsedMs < 200.0)
    }

    @Test
    fun `zrm shuangpin decodes accurately including trailing partial initial`() {
        val zrm = EngineOptions(PinyinScheme.ZRM_SHUANGPIN)
        // ni hao -> ni hk; bei jing -> bz jy; xing yu shu ru fa -> xy yu uu ru fa
        assertEquals("你好", engine.decodeSentence("nihk", options = zrm).chunks.joinToString("") { it.text })
        assertEquals("北京", engine.decodeSentence("bzjy", options = zrm).chunks.joinToString("") { it.text })
        assertEquals("星语输入法", engine.decodeSentence("xyyuuurufa", options = zrm).chunks.joinToString("") { it.text })
        assertEquals("我们明天去看电影", engine.decodeSentence("womfmytmqukjdmyy", options = zrm).chunks.joinToString("") { it.text })

        // 奇数末位（刚敲下声母 h）不应崩溃，且前缀「你」保持稳定
        val partial = engine.decodeSentence("nih", options = zrm)
        assertTrue(partial.chunks.isNotEmpty())
        assertEquals("你", partial.chunks.first().text)
    }

    @Test
    fun `xiaohe flypy shuangpin decodes accurately`() {
        val flypy = EngineOptions(PinyinScheme.XIAOHE_SHUANGPIN)
        // 小鹤：hao=hc, bei=bw, jing=jk, xing=xk, yu=yu, shu=uu, ru=ru, fa=fa
        assertEquals("你好", engine.decodeSentence("nihc", options = flypy).chunks.joinToString("") { it.text })
        assertEquals("北京", engine.decodeSentence("bwjk", options = flypy).chunks.joinToString("") { it.text })
        assertEquals("星语输入法", engine.decodeSentence("xkyuuurufa", options = flypy).chunks.joinToString("") { it.text })
        assertEquals("我们明天去看电影", engine.decodeSentence("womfmktmqukjdmyk", options = flypy).chunks.joinToString("") { it.text })
    }

    @Test
    fun `mspy and sogou shuangpin schemes are loaded and operational`() {
        val mspy = EngineOptions(PinyinScheme.MSPY_SHUANGPIN)
        val sogou = EngineOptions(PinyinScheme.SOGOU_SHUANGPIN)
        assertEquals("你好", engine.decodeSentence("nihk", options = mspy).chunks.joinToString("") { it.text })
        assertEquals("你好", engine.decodeSentence("nihk", options = sogou).chunks.joinToString("") { it.text })
    }

    @Test
    fun `lock chunk redecodes right side and boundary split works on real lexicon`() {
        val initial = engine.decodeSentence("woxiangqubeijing")
        val targetIdx = initial.chunks.indexOfFirst { it.text == "北京" }
        assertTrue(targetIdx >= 0)

        val split = engine.adjustChunkBoundary(
            rawInput = initial.rawInput,
            currentChunks = initial.chunks,
            chunkIndex = targetIdx,
            direction = BoundaryDirection.SPLIT_RIGHT
        )
        assertTrue(split.changed)
        assertEquals("bei", split.chunks[targetIdx].rawPinyin)
        assertEquals("jing", split.chunks[targetIdx + 1].rawPinyin)

        val mergedBack = engine.adjustChunkBoundary(
            rawInput = split.rawInput,
            currentChunks = split.chunks,
            chunkIndex = targetIdx + 1,
            direction = BoundaryDirection.MERGE_LEFT
        )
        assertTrue(mergedBack.changed)
        assertEquals("北京", mergedBack.chunks[targetIdx].text)
    }

    @Test
    fun `in-place raw pinyin edit fixes typo xingyusurufa to xingyushurufa`() {
        val typo = engine.decodeSentence("xingyusurufa")
        val suIdx = typo.chunks.indexOfFirst { it.rawPinyin.contains("su") }
        assertTrue("Expected a chunk containing 'su' in ${typo.chunks}", suIdx >= 0)

        val updatedPiece = typo.chunks[suIdx].rawPinyin.replaceFirst("su", "shu")
        val fixed = engine.editChunkRawPinyin(
            rawInput = typo.rawInput,
            currentChunks = typo.chunks,
            chunkIndex = suIdx,
            newRawPinyin = updatedPiece
        )
        assertEquals("星语输入法", fixed.chunks.joinToString("") { it.text })
    }

    @Test
    fun `regression tests from user video phrases in full pinyin and zrm shuangpin`() {
        val qp = EngineOptions(PinyinScheme.FULL_PINYIN)
        val zrm = EngineOptions(PinyinScheme.ZRM_SHUANGPIN)

        assertEquals("动效", engine.decodeSentence("dongxiao", options = qp).chunks.joinToString("") { it.text })
        assertEquals("动效", engine.decodeSentence("dsxc", options = zrm).chunks.joinToString("") { it.text })
        assertEquals("候选词", engine.decodeSentence("houxuanci", options = qp).chunks.joinToString("") { it.text })
        assertEquals("这是用星语键盘的输入体验", engine.decodeSentence("zheshiyongxingyujianpandeshurutiyan", options = qp).chunks.joinToString("") { it.text })
        assertEquals("不理想", engine.decodeSentence("bulixiang", options = qp).chunks.joinToString("") { it.text })
        assertEquals("准确度还是不理想", engine.decodeSentence("zhunqueduhaisibulixiang".replace("haisi", "haishi"), options = qp).chunks.joinToString("") { it.text })
    }

    @Test
    fun `user learning store remembers custom phrases and stage2 neural reranker promotes natural sentence`() {
        val memLearning = UserLearningStore.inMemory()
        val isolatedStore = NovaLexiconStore.fromDirectory(File("src/main/assets"), memLearning)

        // 验证自学习新词组立即生效
        isolatedStore.recordUserPhrase("ce shi ci", "测试词", weight = 3)
        val localEngine = NovaSentenceEngine(isolatedStore)
        assertEquals("测试词", localEngine.decodeSentence("ceshici").chunks.joinToString("") { it.text })

        // 验证 Stage-2 神经语言模型重排器接管排序并标记 MODEL_REWRITTEN
        val fakeNeural = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeGPT2"
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray {
                return FloatArray(candidates.size) { i ->
                    if (candidates[i].contains("背景")) -1.0f else -20.0f
                }
            }
        }
        val neuralEngine = NovaSentenceEngine(isolatedStore, fakeNeural)
        val stage1 = neuralEngine.decodeSentence("beijing")
        assertEquals("北京", stage1.chunks.first().text)
        val refined = neuralEngine.refineWithNeuralLm(stage1.rawInput, stage1.chunks)
        assertTrue(refined != null)
        assertEquals("背景", refined!!.chunks.first().text)
        assertEquals(ChunkConfidence.MODEL_REWRITTEN, refined.chunks.first().confidence)
    }

    @Test
    fun `screenshot long sentence and rich candidate depth including yizhi and character-level GPT2 beam`() {
        val zrm = EngineOptions(PinyinScheme.ZRM_SHUANGPIN)

        // 1. 验证截图原句在 Stage-1 下不再把 jm vi 误拆成「见只」
        val stage1 = engine.decodeSentence("vedvuiystiyjlluojmviuijiqizkgkde", options = zrm)
        val s1Text = stage1.chunks.joinToString("") { it.text }
        assertTrue("Expected 简直 in Stage-1 output, got: $s1Text", s1Text.contains("简直"))
        assertTrue("Expected 糟糕 in Stage-1 output, got: $s1Text", s1Text.contains("糟糕"))

        // 2. 验证二级候选词不再匮乏（yi zhi 必须包含「移植」，ji qi 必须包含「极其」与「及其」）
        val yizhi = engine.decodeSentence("yivi", options = zrm)
        assertTrue(
            "Expected 移植 in yivi candidates: ${yizhi.chunks.first().candidates.map { it.text }}",
            yizhi.chunks.first().candidates.any { it.text == "移植" }
        )
        assertTrue(yizhi.chunks.first().candidates.size >= 15)

        val diannaoduan = engine.decodeSentence("dmnkdr", options = zrm)
        assertEquals("电脑端", diannaoduan.chunks.joinToString("") { it.text })

        // 3. 验证电脑端同源字符级 GPT-2 Beam Search 路径与词库重切分（把「及其」改写为「极其」或补充高置信分块）
        val fakeBeamLm = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeBeamGPT2"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return listOf(
                    NeuralBeamHypothesis("这对使用体验来说简直是极其糟糕的", -18.2f),
                    NeuralBeamHypothesis("这对使用体验来说简直是及其糟糕的", -22.5f)
                )
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val beamEngine = NovaSentenceEngine(store, fakeBeamLm)
        // 验证字符级 GPT-2 Beam Search 能真正推翻 Stage-1 并重切分出带丰富候选的词块
        val ambiguousInput = engine.decodeSentence("ybxmyivi", options = zrm)
        val fakeBeamLm2 = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeBeamGPT2"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return listOf(
                    NeuralBeamHypothesis("有线医治", -6.1f),
                    NeuralBeamHypothesis("优先移植", -11.4f)
                )
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val beamEngine2 = NovaSentenceEngine(store, fakeBeamLm2)
        val refined2 = beamEngine2.refineWithNeuralLm(ambiguousInput.rawInput, ambiguousInput.chunks, zrm)
        assertTrue(refined2 != null)
        assertEquals("有线医治", refined2!!.chunks.joinToString("") { it.text })
        val yizhiChunk = refined2.chunks.last()
        assertTrue(yizhiChunk.candidates.any { it.text == "一直" || it.text == "移植" })
        assertTrue(yizhiChunk.candidates.size >= 15)

        // 同时验证长句 Stage-1 + Stage-2 最终结果
        val finalLong = beamEngine.refineWithNeuralLm(stage1.rawInput, stage1.chunks, zrm)?.chunks ?: stage1.chunks
        assertEquals("这对使用体验来说简直是极其糟糕的", finalLong.joinToString("") { it.text })
    }

    @Test
    fun neuralPrefixStabilizerPreventsStage1RegressionOnNextKeystroke() {
        val zrm = EngineOptions(pinyinScheme = PinyinScheme.ZRM_SHUANGPIN)
        val fakeBeamLm = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeStabilizerBeam"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return listOf(
                    NeuralBeamHypothesis("有线医治", -5.0f),
                    NeuralBeamHypothesis("优先移植", -9.0f)
                )
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val engine = NovaSentenceEngine(store, fakeBeamLm)

        // 1. 先打 4 音节（自然码 you xian yi zhi = ybxmyivi）并经 Stage-2 精排得到「有线医治」
        val s1 = engine.decodeSentence("ybxmyivi", emptyList(), zrm)
        val refined = engine.refineWithNeuralLm(s1.rawInput, s1.chunks, zrm)!!
        assertEquals("有线医治", refined.chunks.joinToString("") { it.text })
        assertTrue(refined.chunks.all { it.isNeuralRefined })

        // 2. 用户紧接着敲下一个新键 'd'（准备打下一个词）：
        // 同步 Stage-1 必须稳固保留前面已经被模型优化过的「有线医治」，绝不能闪回粗糙的 Stage-1 句意！
        val nextKey = engine.decodeSentence("ybxmyivid", refined.chunks, zrm)
        val nextText = nextKey.chunks.joinToString("") { it.text }
        assertTrue("Expected prefix '有线医治' to stay stable, got: $nextText", nextText.startsWith("有线医治"))

        // 3. 退格删回完整音节边界时，同样稳定保留「有线医治」
        val afterBack = engine.decodeSentence("ybxmyivi", nextKey.chunks, zrm)
        assertEquals("有线医治", afterBack.chunks.joinToString("") { it.text })
    }

    @Test
    fun antiOscillationHysteresisPreventsSmallMarginHomophoneFlip() {
        val zrm = EngineOptions(pinyinScheme = PinyinScheme.ZRM_SHUANGPIN)
        var toggleStep = 0
        val jitteryBeamLm = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "JitteryBeam"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return if (toggleStep == 0) {
                    // 第一次精排：选择「有线医治」+ 尾字「的」
                    listOf(
                        NeuralBeamHypothesis("有线医治的", -5.0f),
                        NeuralBeamHypothesis("优先移植的", -6.5f)
                    )
                } else {
                    // 第二次精排（继续打字后 6 音节）：前文出现 49%/51% 极微弱噪声反转（概率差 < 18%）
                    listOf(
                        NeuralBeamHypothesis("优先移植的话", -5.00f),
                        NeuralBeamHypothesis("有线医治的话", -5.12f)
                    )
                }
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }

        val engine = NovaSentenceEngine(store, jitteryBeamLm)
        val s1 = engine.decodeSentence("ybxmyivide", emptyList(), zrm)
        val r1 = engine.refineWithNeuralLm(s1.rawInput, s1.chunks, zrm)!!
        assertEquals("有线医治的", r1.chunks.joinToString("") { it.text })

        // 继续打下个音节 hua（自然码 hw）
        toggleStep = 1
        val s2 = engine.decodeSentence("ybxmyividehw", r1.chunks, zrm)
        val r2 = engine.refineWithNeuralLm(s2.rawInput, s2.chunks, zrm)!!
        val finalSentence = r2.chunks.joinToString("") { it.text }
        // 抗抖动滞回生效：句首已稳固的「有线医治」不应因为 0.12 logp 的微弱噪声翻跳回「优先移植」！
        assertTrue("Expected anti-oscillation to keep '有线医治', got: $finalSentence", finalSentence.startsWith("有线医治"))

        // 顺带验证：若末尾误敲非法/半截双拼码（如 hx），refineWithNeuralLm 必须安全返回 null 而不拿 Stage-1 覆盖已精排前文！
        val sInvalid = engine.decodeSentence("ybxmyividehx", r1.chunks, zrm)
        assertTrue(sInvalid.chunks.joinToString("") { it.text }.startsWith("有线医治"))
        val rInvalid = engine.refineWithNeuralLm(sInvalid.rawInput, sInvalid.chunks, zrm)
        assertEquals(null, rInvalid)
    }
}
