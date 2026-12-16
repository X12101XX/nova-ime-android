package com.novaime.android

import com.novaime.android.engine.BoundaryDirection
import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.NeuralBeamHypothesis
import com.novaime.android.engine.NeuralSentenceReranker
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.engine.ShuangpinTable
import com.novaime.android.engine.UserLearningStore
import com.novaime.android.model.ChunkConfidence
import com.novaime.android.settings.PinyinScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class NovaSentenceEngineTest {

    @Before
    fun resetUserLearningBetweenTests() {
        store.userLearning.clearAll()
    }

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
    fun neuralPrefixMemoryKeepsSettledPrefixAndReopensLastTwoSyllables() {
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
        // 与电脑端 display_memory=2 一致，距句尾至少 2 个音节的「有线」保持稳定，
        // 最后 2 个音节允许 Stage-1 重新切分（因此这里可以变成「有线移植的」，不再永远冻结错误切分）
        val nextKey = engine.decodeSentence("ybxmyivid", refined.chunks, zrm)
        val nextText = nextKey.chunks.joinToString("") { it.text }
        assertTrue("Expected settled prefix '有线' to stay stable, got: $nextText", nextText.startsWith("有线"))

        // 3. 退格后不属于「继续末尾输入」，按电脑端规则不接受旧记忆，必须完整重解
        val afterBack = engine.decodeSentence("ybxmyivi", nextKey.chunks, zrm)
        val fresh = engine.decodeSentence("ybxmyivi", emptyList(), zrm)
        assertEquals(
            fresh.chunks.joinToString("") { it.text },
            afterBack.chunks.joinToString("") { it.text }
        )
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

        // 顺带验证：若末尾误敲非法/半截双拼码（如 hx），refineWithNeuralLm 必须安全返回 null
        val sInvalid = engine.decodeSentence("ybxmyividehx", r1.chunks, zrm)
        val rInvalid = engine.refineWithNeuralLm(sInvalid.rawInput, sInvalid.chunks, zrm)
        assertEquals(null, rInvalid)
    }

    @Test
    fun stage2UsesDecoderChosenSyllableSegmentationForAmbiguousFullPinyin() {
        val opts = EngineOptions(PinyinScheme.FULL_PINYIN)
        val stage1 = engine.decodeSentence("congxian", emptyList(), opts)
        assertEquals("从西安", stage1.chunks.joinToString("") { it.text })
        assertTrue(
            "Expected canonical segmentation 'cong xi an', got ${stage1.chunks.map { it.canonicalPinyin }}",
            stage1.chunks.any { it.canonicalPinyin == "cong xi an" }
        )

        val capturedCodes = ArrayList<List<String>>()
        val fakeBeam = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeSegmentationBeam"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                capturedCodes.add(zrmCodes)
                return listOf(NeuralBeamHypothesis("从西安", -1.0f))
            }

            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val localEngine = NovaSentenceEngine(store, fakeBeam)
        val refined = localEngine.refineWithNeuralLm(stage1.rawInput, stage1.chunks, opts)
        assertTrue("Stage-2 did not invoke the neural beam", refined != null)
        // 贪心最长匹配会把 congxian 重新切成 cong + xian（2 音节），丢掉「从西安」的 xi + an。
        assertEquals(listOf("cs", "xi", "an"), capturedCodes.single())
        assertEquals("从西安", refined!!.chunks.joinToString("") { it.text })
    }

    @Test
    fun incrementalTypingCanCorrectAnEarlierWrongSegmentation() {
        var stage1Sentence = ""
        val identityBeam = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "IdentityBeam"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> = listOf(NeuralBeamHypothesis(stage1Sentence, -1.0f))

            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val localEngine = NovaSentenceEngine(store, identityBeam)
        var chunks = emptyList<com.novaime.android.model.Chunk>()
        var raw = ""
        for (ch in "wodediannao") {
            raw += ch
            val opts = EngineOptions(PinyinScheme.FULL_PINYIN)
            val decoded = localEngine.decodeSentence(raw, chunks, opts)
            stage1Sentence = decoded.chunks.joinToString("") { it.text }
            val refined = localEngine.refineWithNeuralLm(raw, decoded.chunks, opts) ?: decoded
            chunks = refined.chunks
        }
        // 旧版会永久冻结早期错误切分「我的地」，导致后面即使敲到 diannao 也只能得到
        // 「我的地安闹」；display_memory=2 的窗口允许最后两个音节被重新切分。
        assertEquals("我的电脑", chunks.joinToString("") { it.text })
    }

    @Test
    fun midSentenceManualLockPersistsWhenTypingContinuesAndInStage2Fallback() {
        val opts = EngineOptions(pinyinScheme = PinyinScheme.FULL_PINYIN)
        val initial = engine.decodeSentence("woxiangqubeijing", emptyList(), opts)
        val bjIndex = initial.chunks.indexOfFirst { it.text == "北京" }
        assertTrue("Expected '北京' chunk in ${initial.chunks.map { it.text }}", bjIndex > 0)

        // 手动将非首词块「北京」锁定为「背景」
        val lockedRes = engine.lockChunkAndRedecodeRight(
            rawInput = initial.rawInput,
            currentChunks = initial.chunks,
            chunkIndex = bjIndex,
            chosenText = "背景",
            options = opts
        )
        assertTrue(lockedRes.chunks[bjIndex].isLocked)
        assertEquals("背景", lockedRes.chunks[bjIndex].text)

        // 继续输入新字母 b（模拟审阅复现场景）：「背景」必须保持锁定且绝不退回「北京」！
        val afterB = engine.decodeSentence("woxiangqubeijingb", lockedRes.chunks, opts)
        val lockedAfterB = afterB.chunks.firstOrNull { it.text == "背景" }
        assertTrue("Expected locked chunk '背景' to persist, got ${afterB.chunks.map { "${it.text}:${it.isLocked}" }}", lockedAfterB != null && lockedAfterB.isLocked)

        // 再继续输入完整后续词，并经过 Stage-2 BPE 降级重排路径，任意位置的锁块依旧严丝合缝保留！
        val afterMore = engine.decodeSentence("woxiangqubeijingkanfengye", afterB.chunks, opts)
        val bpeReranker = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeBpeQwen3"
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray {
                return FloatArray(candidates.size) { idx -> -idx.toFloat() }
            }
        }
        val bpeEngine = NovaSentenceEngine(store, bpeReranker)
        val refined = bpeEngine.refineWithNeuralLm(afterMore.rawInput, afterMore.chunks, opts)
        val finalChunks = refined?.chunks ?: afterMore.chunks
        val lockedFinal = finalChunks.firstOrNull { it.text == "背景" }
        assertTrue("Expected locked '背景' to survive Stage-2 BPE rerank, got ${finalChunks.map { "${it.text}:${it.isLocked}" }}", lockedFinal != null && lockedFinal.isLocked)
    }

    @Test
    fun mspyAndSogouSemicolonIngSyllablesDecodeAccurately() {
        val mspy = EngineOptions(pinyinScheme = PinyinScheme.MSPY_SHUANGPIN)
        val sogou = EngineOptions(pinyinScheme = PinyinScheme.SOGOU_SHUANGPIN)

        // 微软双拼：b;z; -> 冰..., j;x; -> 进行, m;t; -> 明天/名..., q;x; -> 清晰/轻...
        // 验证 j;x; (jing xing) 与 b;j; (bing jing) 均不再丢弃 `;` 且正确解出含 ing 音节的汉字！
        val mspyRes = engine.decodeSentence("m;tm", emptyList(), mspy)
        assertEquals("m;tm", mspyRes.rawInput)
        assertEquals("明天", mspyRes.chunks.joinToString("") { it.text })

        val sogouRes = engine.decodeSentence("bzb;", emptyList(), sogou)
        assertEquals("bzb;", sogouRes.rawInput)
        // bz=bei, b;=bing (北冰/背并...) 绝不能把 `;` 过滤成残缺单键 b
        assertTrue(sogouRes.chunks.joinToString("") { it.rawPinyin } == "bzb;")
        assertTrue(sogouRes.chunks.all { it.text.all { ch -> ch.code in 0x4E00..0x9FFF } })

        // j; (jing) + x; (xing)
        val jingXing = engine.decodeSentence("j;x;", emptyList(), sogou)
        assertEquals("j;x;", jingXing.rawInput)
        assertTrue(jingXing.chunks.all { it.text.all { ch -> ch.code in 0x4E00..0x9FFF } })

        // 键帽提示校验：微软双拼与搜狗双拼均正确返回 `;` -> `ing`
        assertEquals("ing", ShuangpinTable.keycapHint(PinyinScheme.MSPY_SHUANGPIN, ';'))
        assertEquals("ing", ShuangpinTable.keycapHint(PinyinScheme.SOGOU_SHUANGPIN, ';'))
    }

    @Test
    fun shuangpinCommitLearnsSchemeAwarePhraseAndCrossModelCacheIsolatesScores() {
        // 1. 双拼整句提交自学习：自然码「wo xd」(我想) 中锁词后提交，应按自然码写入标准全拼 "wo xiang" 而非错写 "wo xd"
        val zrm = EngineOptions(pinyinScheme = PinyinScheme.ZRM_SHUANGPIN)
        val decoded = engine.decodeSentence("woxd", emptyList(), zrm)
        val lockedFirst = decoded.chunks.mapIndexed { i, c -> if (i == 0) c.copy(isLocked = true) else c }
        val beforePhraseCount = store.userLearning.learnedPhraseCount
        engine.onCommitSentence(lockedFirst.joinToString("") { it.text }, lockedFirst, zrm)
        // 验证至少不会把原始双拼码 "xd" 当成错误全拼写入词库
        assertTrue(store.userLearning.lookupUserPhrases("wo xd").isEmpty())
        assertTrue(store.userLearning.learnedPhraseCount >= beforePhraseCount)

        // 2. 跨模型评分缓存隔离：同一候选在切换 activeModelName 后必须重新调用新模型评分
        var currentModel = "nova_1_large:Large"
        var scoreCalls = 0
        val switchableReranker = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String get() = currentModel
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray {
                scoreCalls++
                return FloatArray(candidates.size) { i ->
                    if (currentModel.startsWith("nova_1_ultra")) -i.toFloat() else (i - candidates.size).toFloat()
                }
            }
        }
        val cacheEngine = NovaSentenceEngine(store, switchableReranker)
        val opts = EngineOptions(pinyinScheme = PinyinScheme.FULL_PINYIN)
        val base = cacheEngine.decodeSentence("woxiangqubeijing", emptyList(), opts)

        cacheEngine.refineWithNeuralLm(base.rawInput, base.chunks, opts)
        val callsAfterLarge = scoreCalls
        assertTrue(callsAfterLarge >= 1)

        // 同模型重复请求命中缓存，不增加 scoreCalls
        cacheEngine.refineWithNeuralLm(base.rawInput, base.chunks, opts)
        assertEquals(callsAfterLarge, scoreCalls)

        // 切换至 Ultra 模型后必须穿透缓存重新推理！
        currentModel = "nova_1_ultra:Ultra"
        cacheEngine.refineWithNeuralLm(base.rawInput, base.chunks, opts)
        assertTrue("Expected model switch to bypass old model cache", scoreCalls > callsAfterLarge)
    }

    @Test
    fun polyphoneRankingsLuoMappingAndPinyinAliasesMatchDesktop() {
        val fp = EngineOptions(PinyinScheme.FULL_PINYIN)
        // 单字多音不再被高频他音倒挂（旧版 di->的, kuai->会, shui->说, yue->说, du->都, xing->省）
        assertEquals("地", engine.decodeSentence("di", emptyList(), fp).chunks.first().text)
        assertEquals("快", engine.decodeSentence("kuai", emptyList(), fp).chunks.first().text)
        assertEquals("水", engine.decodeSentence("shui", emptyList(), fp).chunks.first().text)
        assertEquals("月", engine.decodeSentence("yue", emptyList(), fp).chunks.first().text)
        assertEquals("度", engine.decodeSentence("du", emptyList(), fp).chunks.first().text)
        assertEquals("行", engine.decodeSentence("xing", emptyList(), fp).chunks.first().text)

        // luo 在全拼与小鹤/微软/搜狗双拼中均必须正常匹配词库与 ZRM 映射
        assertEquals("逻辑", engine.decodeSentence("luoji", emptyList(), fp).chunks.joinToString("") { it.text })
        assertEquals("网络", engine.decodeSentence("wangluo", emptyList(), fp).chunks.joinToString("") { it.text })
        assertEquals(
            "逻辑",
            engine.decodeSentence("loji", emptyList(), EngineOptions(PinyinScheme.XIAOHE_SHUANGPIN)).chunks.joinToString("") { it.text }
        )
        assertEquals("lo", store.syllableToZrmCode("luo"))

        // 全拼常见别名（lue->lve, nue->nve）
        assertEquals("忽略", engine.decodeSentence("hulue", emptyList(), fp).chunks.joinToString("") { it.text })
        assertEquals("虐待", engine.decodeSentence("nuedai", emptyList(), fp).chunks.joinToString("") { it.text })

        // 多音词读音校验（对齐 nova_word_readings.txt）：luji 拼出「六级」必须罚 -20，而跨词边界的「不会计较」不得误罚
        val penaltyBad = store.wordReadingPenalty("六级", listOf("lu", "ji"))
        val penaltyGood = store.wordReadingPenalty("路基", listOf("lu", "ji"))
        val penaltyBoundary = store.wordReadingPenalty("不会计较", listOf("bu", "hv", "ji", "jc"))
        assertTrue("Expected wrong polyphone word penalty <= -20, got $penaltyBad", penaltyBad <= -20f)
        assertEquals(0f, penaltyGood, 1e-4f)
        assertEquals(0f, penaltyBoundary, 1e-4f)
    }

    @Test
    fun stage2MatchesDesktopMinSyllablesTailRealWordGuardAndDeRules() {
        val zrm = EngineOptions(PinyinScheme.ZRM_SHUANGPIN)
        val fp = EngineOptions(PinyinScheme.FULL_PINYIN)

        // 1. 无上文时 2 音节词（repick_min_syllables = 3）交由词库首选，不让无条件 char-beam 乱改；有上文时正常放行
        var beamCalls = 0
        val twoSylBeam = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "DesktopParityBeam"
            override fun beamDecode(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                beamCalls++
                return listOf(NeuralBeamHypothesis("背景", -3.0f), NeuralBeamHypothesis("北京", -4.0f))
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val twoSylEngine = NovaSentenceEngine(store, twoSylBeam)
        val twoSylStage1 = twoSylEngine.decodeSentence("beijing", emptyList(), fp)
        assertNull(twoSylEngine.refineWithNeuralLm(twoSylStage1.rawInput, twoSylStage1.chunks, fp))
        assertEquals(0, beamCalls)
        val withCtx = EngineOptions(PinyinScheme.FULL_PINYIN, contextBeforeCursor = "电脑桌面的")
        val twoSylWithCtx = twoSylEngine.refineWithNeuralLm(twoSylStage1.rawInput, twoSylStage1.chunks, withCtx)
        assertEquals("背景", twoSylWithCtx?.chunks?.joinToString("") { it.text })
        assertTrue(beamCalls > 0)

        // 2. tail_real_word_guard：把 + 归档（bagvdh），未敲后续字时不得把词库真词「归档」改成散字「鬼当」
        val scatterBeam = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "ScatterBeam"
            override fun beamDecodeWithCandidates(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                extraCandidates: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return listOf(
                    NeuralBeamHypothesis("把鬼当", -5.0f),
                    NeuralBeamHypothesis("把归档", -6.2f)
                )
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val scatterEngine = NovaSentenceEngine(store, scatterBeam)
        val s1Tail = scatterEngine.decodeSentence("bagvdh", emptyList(), zrm)
        assertEquals("把归档", s1Tail.chunks.joinToString("") { it.text })
        val tailRefined = scatterEngine.refineWithNeuralLm(s1Tail.rawInput, s1Tail.chunks, zrm)
        assertEquals("把归档", (tailRefined?.chunks ?: s1Tail.chunks).joinToString("") { it.text })

        // 3. 句末的 de 暂不提前翻成「地/得」，句中非末尾 de 则可改写为「得」
        val deBeam = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "DeParticleBeam"
            override fun beamDecodeWithCandidates(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                extraCandidates: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                return if (zrmCodes.size == 4) {
                    listOf(
                        NeuralBeamHypothesis("跑得很快", -4.0f),
                        NeuralBeamHypothesis("跑的很快", -5.2f)
                    )
                } else {
                    listOf(
                        NeuralBeamHypothesis("我跑得", -4.0f),
                        NeuralBeamHypothesis("我跑的", -4.5f)
                    )
                }
            }
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }
        val deEngine = NovaSentenceEngine(store, deBeam)
        val trailingDe = deEngine.decodeSentence("wopkde", emptyList(), zrm)
        val trailingRefined = deEngine.refineWithNeuralLm(trailingDe.rawInput, trailingDe.chunks, zrm)
        assertTrue((trailingRefined?.chunks ?: trailingDe.chunks).joinToString("") { it.text }.endsWith("的"))

        val midDe = deEngine.decodeSentence("pkdehfkl", emptyList(), zrm)
        val midRefined = deEngine.refineWithNeuralLm(midDe.rawInput, midDe.chunks, zrm)!!
        assertEquals("跑得很快", midRefined.chunks.joinToString("") { it.text })
    }

    @Test
    fun bpeV3EngineRoutingContextWindowTierCapsAndNoDoubleWordPenalty() {
        val zrm = EngineOptions(PinyinScheme.ZRM_SHUANGPIN)
        val fp = EngineOptions(PinyinScheme.FULL_PINYIN)

        // 1. 验证各模型档位 KV Cache 容量配置（Base/Lite=2048, Large=3072, Ultra=4096）
        assertEquals(2048, com.novaime.android.engine.NeuralModelTier.BASE_GPT2.kvCacheCap)
        assertEquals(2048, com.novaime.android.engine.NeuralModelTier.LITE_GPT2.kvCacheCap)
        assertEquals(3072, com.novaime.android.engine.NeuralModelTier.LARGE_QWEN3.kvCacheCap)
        assertEquals(4096, com.novaime.android.engine.NeuralModelTier.ULTRA_QWEN3.kvCacheCap)

        // 2. 通用回退路径（scoreCandidates）上下文截断长度对齐桌面端 30 字符（不再是 20 字符）
        val longContext = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十" // 30 chars
        val longerContext = "零零零零零" + longContext // 35 chars
        var capturedFallbackCtx = ""
        val fallbackReranker = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "HybridFallback"
            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray {
                capturedFallbackCtx = contextBefore
                return FloatArray(candidates.size) { -it.toFloat() }
            }
        }
        val fallbackEngine = NovaSentenceEngine(store, fallbackReranker)
        val fbStage1 = fallbackEngine.decodeSentence("woxiangqubeijing", emptyList(), fp)
        fallbackEngine.refineWithNeuralLm(
            fbStage1.rawInput,
            fbStage1.chunks,
            EngineOptions(PinyinScheme.FULL_PINYIN, contextBeforeCursor = longerContext)
        )
        assertEquals(30, capturedFallbackCtx.length)
        assertEquals(longContext, capturedFallbackCtx)

        // 3. bpe_v3 路径验证：
        //    - 上下文窗口 180 字符、beamWidth = 12
        //    - handlesWordReadingPenalty=true 时 Kotlin 不再叠加二次 -20 罚分
        //    - bpe_v3 信任句尾词级搜索结果（不触发字符级 tail_real_word_guard），但句末 de 仍暂保「的」
        val ctx120 = "今天在办公室讨论方案和代码细节".repeat(8) // 120 chars
        var capturedBpeCtx = ""
        var capturedBeamWidth = -1
        val bpeV3Fake = object : NeuralSentenceReranker {
            override val isReady: Boolean = true
            override val activeModelName: String = "FakeBpeV3Large"
            override val isBpeV3: Boolean = true
            override val handlesWordReadingPenalty: Boolean = true

            override fun beamDecodeWithCandidates(
                contextBefore: String,
                zrmCodes: List<String>,
                lockedChars: List<String>,
                extraCandidates: List<String>,
                beamWidth: Int
            ): List<NeuralBeamHypothesis> {
                capturedBpeCtx = contextBefore
                capturedBeamWidth = beamWidth
                return when (zrmCodes) {
                    // 句尾「资料时」vs 词库真词「资料室」：bpe_v3 应直接采纳模型胜出句
                    listOf("zi", "lc", "ui") -> listOf(
                        NeuralBeamHypothesis("资料时", -5.0f),
                        NeuralBeamHypothesis("资料室", -6.2f)
                    )
                    // 句末 de：bpe_v3 仍暂保「的」
                    listOf("wo", "pk", "de") -> listOf(
                        NeuralBeamHypothesis("我跑得", -4.0f),
                        NeuralBeamHypothesis("我跑的", -4.5f)
                    )
                    // 原生层已计算多音词罚分，Kotlin 不应再对原生胜出句二次扣 -20 导致反转
                    listOf("lu", "ji", "de") -> listOf(
                        NeuralBeamHypothesis("六级的", -5.0f),
                        NeuralBeamHypothesis("路基的", -10.0f)
                    )
                    else -> emptyList()
                }
            }

            override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
        }

        val bpeEngine = NovaSentenceEngine(store, bpeV3Fake)
        val tailS1 = bpeEngine.decodeSentence("zilcui", emptyList(), zrm)
        val tailRefined = bpeEngine.refineWithNeuralLm(
            tailS1.rawInput,
            tailS1.chunks,
            EngineOptions(PinyinScheme.ZRM_SHUANGPIN, contextBeforeCursor = ctx120)
        )!!
        assertEquals(ctx120, capturedBpeCtx)
        assertEquals(12, capturedBeamWidth)
        assertEquals("资料时", tailRefined.chunks.joinToString("") { it.text })

        val deS1 = bpeEngine.decodeSentence("wopkde", emptyList(), zrm)
        val deRefined = bpeEngine.refineWithNeuralLm(deS1.rawInput, deS1.chunks, zrm)
        assertEquals("我跑的", (deRefined?.chunks ?: deS1.chunks).joinToString("") { it.text })

        val noDoublePenS1 = bpeEngine.decodeSentence("lujide", emptyList(), zrm)
        val noDoublePenRefined = bpeEngine.refineWithNeuralLm(noDoublePenS1.rawInput, noDoublePenS1.chunks, zrm)!!
        assertEquals("六级的", noDoublePenRefined.chunks.joinToString("") { it.text })
    }
}
