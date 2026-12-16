package com.novaime.android

import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.HostNativeNeuralLm
import com.novaime.android.engine.NeuralBeamHypothesis
import com.novaime.android.engine.NeuralModelTier
import com.novaime.android.engine.NeuralSentenceReranker
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.engine.UserLearningStore
import com.novaime.android.model.Chunk
import com.novaime.android.model.ImeActionType
import com.novaime.android.settings.NovaSettings
import com.novaime.android.settings.PinyinScheme
import com.novaime.android.state.ImeHostPort
import com.novaime.android.state.NovaImeStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Real-GGUF replay and desktop-parity verification of the Android decoding stack on the host JVM.
 *
 * Enabled when `NOVA_HOST_LIB` points at the host-built `libnova_host_jni.so` (or when the default
 * `build/host-benchmark/cmake/libnova_host_jni.so` exists and `NOVA_HOST_LIB` is set).
 *
 * Build the host JNI library first:
 *   `./scripts/build_host_benchmark.sh`
 * Run all replay tests (Base GPT-2 + Qwen3 Large/Ultra `bpe_v3` when present):
 *   `NOVA_HOST_LIB=$PWD/build/host-benchmark/cmake/libnova_host_jni.so ./gradlew testDebugUnitTest --tests 'com.novaime.android.HostNeuralBenchmarkTest'`
 */
class HostNeuralBenchmarkTest {

    private class HostReranker(
        private val lm: HostNativeNeuralLm,
        override val activeModelName: String,
        private val forceScoreFallbackOnly: Boolean = false
    ) : NeuralSentenceReranker {
        override val isReady: Boolean = true
        override val isBpeV3: Boolean
            get() = !forceScoreFallbackOnly && lm.isBpeV3
        override val handlesWordReadingPenalty: Boolean
            get() = !forceScoreFallbackOnly && lm.handlesWordReadingPenalty

        override fun beamDecode(
            contextBefore: String,
            zrmCodes: List<String>,
            lockedChars: List<String>,
            beamWidth: Int
        ): List<NeuralBeamHypothesis>? {
            if (forceScoreFallbackOnly) return null
            return lm.beamDecodeWithCandidates(contextBefore, zrmCodes, lockedChars, emptyList(), beamWidth)
        }

        override fun beamDecodeWithCandidates(
            contextBefore: String,
            zrmCodes: List<String>,
            lockedChars: List<String>,
            extraCandidates: List<String>,
            beamWidth: Int
        ): List<NeuralBeamHypothesis>? {
            if (forceScoreFallbackOnly) return null
            return lm.beamDecodeWithCandidates(contextBefore, zrmCodes, lockedChars, extraCandidates, beamWidth)
        }

        override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? =
            lm.scoreCandidates(contextBefore, candidates)
    }

    private data class Case(
        val input: String,
        val expected: String,
        val scheme: PinyinScheme = PinyinScheme.FULL_PINYIN,
        val contextBefore: String = ""
    )

    private val cases = listOf(
        Case("nihao", "你好"),
        Case("jintiantianqizhenhao", "今天天气真好"),
        Case("womenmingtianqukandianying", "我们明天去看电影"),
        Case("woxiangqubeijingkanxiangshanfengye", "我想去北京看香山枫叶"),
        Case("zhegefanganyouwentima", "这个方案有问题吗"),
        Case("xingyushurufazaianzhuoshoujishanghenhaoyong", "星语输入法在安卓手机上很好用"),
        Case("shuangpingongnengxianzaikeyishiyongle", "双拼功能现在可以使用了"),
        Case("tashuomingtianhuixiayu", "他说明天会下雨"),
        Case("zhejianshiqingwobuzhidaogaizenmeban", "这件事情我不知道该怎么办"),
        Case("qingnibazhefenwenjianfageiwo", "请你把这份文件发给我"),
        Case("womenyinggaixianbashiqingzuowan", "我们应该先把事情做完"),
        Case("hennanwangqianzou", "很难往前走"),
        Case("wohenfanganzhegefangan", "我很反感这个方案"),
        Case("woyaoquxiankankan", "我要去西安看看"),
        Case("zhegerenshishei", "这个人是谁"),
        Case("nizaiganshenme", "你在干什么"),
        Case("woxianzaiyoudianshi", "我现在有点事"),
        Case("tayijingzoule", "他已经走了"),
        Case("wobutaiqingchu", "我不太清楚"),
        Case("xiangchishenmejiuquchi", "想吃什么就去吃"),
        Case("zhelidetianqibijiaohao", "这里的天气比较好"),
        Case("woxihuantingyinyue", "我喜欢听音乐"),
        Case("tashiwodepengyou", "他是我的朋友"),
        Case("jintianwanshangyoukongma", "今天晚上有空吗"),
        Case("womenyiqiquchifanba", "我们一起去吃饭吧"),
        Case("zhegewentihennan", "这个问题很难"),
        Case("nikanwanlema", "你看完了吗"),
        Case("wogangcaifadexiaoxinikanlema", "我刚才发的消息你看了吗"),
        Case("qingnidengyixia", "请你等一下"),
        Case("nichifanlema", "你吃饭了吗"),
        Case("woganggangdaojia", "我刚刚到家"),
        Case("zhegeshoujihenhaoyong", "这个手机很好用"),
        Case("tamenzaikandianshi", "他们在看电视"),
        Case("qingbangwodakaimen", "请帮我打开门"),
        Case("womingtianyaoqushangban", "我明天要去上班"),
        Case("jintianshixingqiji", "今天是星期几"),
        Case("zhegecaihenhaochi", "这个菜很好吃"),
        Case("woxiangheyibeikafei", "我想喝一杯咖啡"),
        Case("tazaigongsijiaban", "他在公司加班"),
        Case("womenxiazhouqulvyou", "我们下周去旅游"),
        Case("zhegewenjianxuyaoxiugai", "这个文件需要修改"),
        Case("niyoukongdehuageiwodagedianhua", "你有空的话给我打个电话"),
        Case("wodediannaochuledianwenti", "我的电脑出了点问题"),
        Case("qingnibaziliaofageiwo", "请你把资料发给我"),
        Case("zheciceshijieguohaibucuo", "这次测试结果还不错"),
        Case("womenyinggaizaodianchufa", "我们应该早点出发"),
        Case("tadeshengyinhenhaoting", "他的声音很好听"),
        Case("wozuijinhenmang", "我最近很忙"),
        Case("zhejiacanguandefuwuhenhao", "这家餐馆的服务很好"),
        Case("nikandaowodeyaoshilema", "你看到我的钥匙了吗"),
        Case("womenqugongyuansanbuba", "我们去公园散步吧"),
        Case("zhegedianyingfeichanghaokan", "这个电影非常好看"),
        Case("qingwenfujinyouditiezhanma", "请问附近有地铁站吗"),
        Case("tayijingdaole", "他已经到了"),
        Case("wobuxihuanchilade", "我不喜欢吃辣的"),
        Case("zhegeyansehenshiheni", "这个颜色很适合你"),
        Case("womenkaihuideshijiangaile", "我们开会的时间改了"),
        Case("ninengzaishuoyibianma", "你能再说一遍吗"),
        Case("zheshiwodiyicilaizheli", "这是我第一次来这里")
    )

    /**
     * Curated desktop-parity regression suite for `bpe_v3`:
     * - Stage-1 blind spots & cross-word resegmentation (`太长` vs `台长`, `把鬼当人看`, `很难往前走`)
     * - Polyphone `wr_pairs`-attested multi-char words (`会计`, `银行`, `目的`, `了解`, `成都`)
     * - Rare single-char reading protection (`失踪` vs rare `是从`)
     * - Context disambiguation beyond 20 chars & 30 chars
     * - `的/地/得` particles
     */
    private val bpeParityCases = listOf(
        Case("zhegeshijianyouxietaichangle", "这个时间有些太长了"),
        Case("woqugongsikanyixiakuaIjizhangben".lowercase(), "我去公司看一下会计账本"),
        Case("womenquchengdoukanxiongmao".replace("chengdou", "chengdu"), "我们去成都看熊猫"),
        Case("woxuyaoquyinhangbanliyewu", "我需要去银行办理业务"),
        Case("zhegeshiqingdemudishihenmingquede", "这个事情的目的是很明确的"),
        Case("woxuyaoliaojieyixiaqingkuang", "我需要了解一下情况"),
        Case("tajinlianggaosuwozhegerenshizongle", "他尽量告诉我这个人失踪了"),
        Case("tapaodehenkuai", "他跑得很快"),
        Case("tazhengzairenzhendegongzuo", "他正在认真地工作"),
        Case(
            input = "woxuyaojianchabeijing",
            expected = "我需要检查背景",
            contextBefore = "设计师刚刚发来了最新一版的宣传海报图片文件，让我核对一下配色方案和文字排版"
        ),
        Case(
            input = "womfquigdukjxsmk",
            expected = "我们去成都看熊猫",
            scheme = PinyinScheme.ZRM_SHUANGPIN
        ),
        Case(
            input = "vedvuiystiyjlluojmviuijiqizkgkde",
            expected = "这对使用体验来说简直是极其糟糕的",
            scheme = PinyinScheme.ZRM_SHUANGPIN
        )
    )

    private fun resolveHostLib(): String? {
        val env = System.getenv("NOVA_HOST_LIB")
        if (!env.isNullOrBlank()) return env
        return null
    }

    private fun runTyping(
        engine: NovaSentenceEngine,
        input: String,
        scheme: PinyinScheme,
        contextBefore: String,
        buggyPreeditContext: Boolean = false
    ): String {
        var chunks = emptyList<com.novaime.android.model.Chunk>()
        var raw = ""
        for (ch in input) {
            raw += ch
            val preedit = chunks.joinToString("") { it.text }
            val ctx = if (buggyPreeditContext) contextBefore + preedit else contextBefore
            val opts = EngineOptions(
                pinyinScheme = scheme,
                contextBeforeCursor = ctx
            )
            val decoded = engine.decodeSentence(raw, chunks, opts)
            val refined = engine.refineWithNeuralLm(raw, decoded.chunks, opts) ?: decoded
            chunks = refined.chunks
        }
        return chunks.joinToString("") { it.text }
    }

    private fun runWholeShot(
        engine: NovaSentenceEngine,
        case: Case
    ): String {
        val opts = EngineOptions(
            pinyinScheme = case.scheme,
            contextBeforeCursor = case.contextBefore
        )
        val decoded = engine.decodeSentence(case.input, emptyList(), opts)
        val refined = engine.refineWithNeuralLm(case.input, decoded.chunks, opts) ?: decoded
        return refined.chunks.joinToString("") { it.text }
    }

    private fun verifyScoreCandidatesNo144NodeCap(lm: HostNativeNeuralLm) {
        // 24 distinct long Chinese sentences (> 220 new tokens even with prefix sharing),
        // which would have been silently truncated at kMaxNewNodesPerFlush = 144 before this fix.
        val longCandidates = listOf(
            "人工智能技术正在深刻改变我们日常的工作方式与交流习惯",
            "清晨的阳光透过窗帘洒在书桌上让人感到格外舒适与宁静",
            "请你在周五下午三点之前把项目进度报告整理好发送到邮箱",
            "今天晚上的比赛非常精彩双方队员在最后时刻都拼尽了全力",
            "我们需要进一步优化移动端的内存占用和前缀树缓存命中率",
            "周末打算和朋友一起去郊外爬山顺便拍一些秋天的红叶照片",
            "这家老字号餐馆的招牌菜味道非常正宗每天晚上都要排长队",
            "为了保证系统稳定运行所有核心接口都需要补充自动化回归测试",
            "火车缓缓驶出站台窗外的风景逐渐从繁华都市变成宁静田野",
            "图书馆三楼的自习室非常安静很适合周末过来专心复习备考",
            "随着新能源汽车普及城市里的充电桩基础设施越来越完善了",
            "如果明天下雨的话我们就把户外野餐改到室内咖啡馆聊天吧",
            "这份设计稿的整体风格很清爽但是按钮间距还可以再微调一下",
            "医生建议每天保持适量运动并尽量在晚上十一点前准备休息",
            "经过连续三周的联合调试新版本的解码准确率终于达到了预期",
            "秋风吹过校园里的银杏大道金黄色的落叶铺满了整条人行道",
            "请在提交代码前仔细核对每一个边界条件和本地引用释放逻辑",
            "博物馆新开设的古代陶瓷展览吸引了来自全国各地的大量游客",
            "手机输入法在长句连续敲击时必须兼顾响应速度与上下文连贯性",
            "大家围坐在火炉旁一边喝着热茶一边分享这一年里的收获故事",
            "这次版本升级不仅修复了已知问题还大幅提升了后台加载的效率",
            "夜幕降临后江边的灯光秀准时点亮倒映在水面上显得格外迷人",
            "团队决定先在独立分支完成移植验证后再统一合并到主干仓库",
            "无论是全拼还是自然码双拼都应当获得与桌面端一致的整句体验"
        )
        val scores = lm.scoreCandidates("这是一段测试上下文。", longCandidates)
        assertNotNull("scoreCandidates returned null", scores)
        assertEquals(longCandidates.size, scores!!.size)
        val validCount = scores.count { it > -1e8f && it.isFinite() }
        assertEquals(
            "Expected all ${longCandidates.size} long candidates to be scored without 144-node truncation, got $validCount",
            longCandidates.size,
            validCount
        )
    }

    @Test
    fun benchmarkAgainstExpected() {
        val libPath = resolveHostLib()
        assumeTrue("NOVA_HOST_LIB is not set; skipping real-model benchmark", !libPath.isNullOrBlank())
        val assets = File("src/main/assets")
        val model = File(assets, "nova_lm/gpt2.gguf")
        assumeTrue("bundled gpt2.gguf is missing", model.isFile)

        HostNativeNeuralLm.loadLibrary(libPath!!)
        val lm = HostNativeNeuralLm()
        check(
            lm.load(
                modelFile = model,
                charmapFile = File(assets, "nova_lm/charmap.tsv"),
                rareFile = File(assets, "nova_lm/nova_rare.txt"),
                lexiconFile = File(assets, "nova_lm/nova_lexicon.txt"),
                wordReadingsFile = File(assets, "nova_lm/nova_word_readings.txt"),
                threads = 4,
                cap = NeuralModelTier.BASE_GPT2.kvCacheCap
            )
        ) { "host tree LM failed to load" }

        try {
            assertFalse("Base GPT-2 must use character-level beam, not bpe_v3", lm.isBpeV3)
            assertTrue("Base GPT-2 should handle word_reading_penalty natively", lm.handlesWordReadingPenalty)
            verifyScoreCandidatesNo144NodeCap(lm)

            for (buggy in listOf(false, true)) {
                val store = NovaLexiconStore.fromDirectory(assets, UserLearningStore.inMemory())
                val engine = NovaSentenceEngine(store, HostReranker(lm, "host-nova-1-gpt2"))
                var correct = 0
                var totalMs = 0L
                val failures = ArrayList<String>()
                for (case in cases) {
                    val t0 = System.nanoTime()
                    val actual = runTyping(engine, case.input, case.scheme, case.contextBefore, buggyPreeditContext = buggy)
                    totalMs += (System.nanoTime() - t0) / 1_000_000
                    if (actual == case.expected) correct++ else failures.add("${case.input}: expected=${case.expected} actual=$actual")
                }
                println("HOST_BENCH tier=base contextMode=${if (buggy) "buggy-preedit" else "clean"} correct=$correct/${cases.size} totalMs=$totalMs")
                failures.forEach { println("  FAIL $it") }
                if (!buggy) {
                    assertTrue("Base GPT-2 clean accuracy regressed: $correct/${cases.size}", correct >= 55)
                }
            }
        } finally {
            lm.close()
        }
    }

    private fun runBpeV3TierReplay(
        tierName: String,
        modelFile: File,
        tier: NeuralModelTier,
        minBenchmarkCorrect: Int,
        minParityCorrect: Int
    ) {
        val libPath = resolveHostLib()
        assumeTrue("NOVA_HOST_LIB is not set; skipping $tierName bpe_v3 replay", !libPath.isNullOrBlank())
        assumeTrue("$tierName model not found at ${modelFile.absolutePath}", modelFile.isFile)
        val assets = File("src/main/assets")

        HostNativeNeuralLm.loadLibrary(libPath!!)
        val lm = HostNativeNeuralLm()
        check(
            lm.load(
                modelFile = modelFile,
                charmapFile = File(assets, "nova_lm/charmap.tsv"),
                rareFile = File(assets, "nova_lm/nova_rare.txt"),
                lexiconFile = File(assets, "nova_lm/nova_lexicon.txt"),
                wordReadingsFile = File(assets, "nova_lm/nova_word_readings.txt"),
                threads = 4,
                cap = tier.kvCacheCap
            )
        ) { "$tierName GGUF failed to load" }

        try {
            assertTrue("$tierName Qwen3 must activate bpe_v3 mode", lm.isBpeV3)
            assertTrue("$tierName must handle word_reading_penalty natively", lm.handlesWordReadingPenalty)

            // 1. Verify kMaxNewNodesPerFlush=144 cap is gone
            verifyScoreCandidatesNo144NodeCap(lm)

            // 2. Verify bpe_v3 incremental cache (`bpe_saved_dp`) invariance vs cold decode
            // 12-syllable ZRM sentence: triggers lcp >= 6 -> reuse = lcp - 5 and start_replay!
            val longZrm = listOf("wo", "xd", "qu", "bz", "jy", "kj", "xd", "uj", "fg", "ye", "ba", "le")
            val emptyLocked = List(longZrm.size) { "" }
            var incResult: List<NeuralBeamHypothesis>? = null
            for (prefixLen in 3..longZrm.size) {
                incResult = lm.beamDecodeWithCandidates(
                    contextBefore = "周末天气不错",
                    zrmCodes = longZrm.subList(0, prefixLen),
                    lockedChars = emptyLocked.subList(0, prefixLen),
                    extraCandidates = emptyList(),
                    beamWidth = 12
                )
            }
            assertNotNull("Incremental bpe_v3 returned null", incResult)
            // Force context switch to wipe KV tree & bpe_saved_dp, then decode cold with original context
            lm.beamDecodeWithCandidates(
                contextBefore = "强制清空前缀缓存的另一段上下文",
                zrmCodes = listOf("ni", "hk", "ma"),
                lockedChars = listOf("", "", ""),
                extraCandidates = emptyList(),
                beamWidth = 12
            )
            val coldResult = lm.beamDecodeWithCandidates(
                contextBefore = "周末天气不错",
                zrmCodes = longZrm,
                lockedChars = emptyLocked,
                extraCandidates = emptyList(),
                beamWidth = 12
            )
            assertNotNull("Cold bpe_v3 returned null", coldResult)
            assertEquals(
                "Incremental bpe_v3 top sentence diverged from cold build",
                coldResult!!.first().sentence,
                incResult!!.first().sentence
            )
            assertTrue(
                "Incremental bpe_v3 top score diverged beyond ggml batch FP16 tolerance: cold=${coldResult.first().logProb}, inc=${incResult.first().logProb}",
                abs(coldResult.first().logProb - incResult.first().logProb) < 0.05f
            )

            // 3. Verify native polyphone & rare-reading guards directly in bpe_v3:
            //    (a) `uizs` ("失踪" vs 2-char lexicon polyphone mismatch "是从" whose valid reading is `uics`):
            //        triggers `WR_MISMATCH_PEN = 4.5f` scaled by `W_RD`, so `失踪` wins decisively.
            val uizsBeam = lm.beamDecodeWithCandidates(
                contextBefore = "那个人",
                zrmCodes = listOf("ui", "zs"),
                lockedChars = listOf("", ""),
                extraCandidates = listOf("失踪", "是从"),
                beamWidth = 12
            )!!
            val shizongScore = uizsBeam.firstOrNull { it.sentence == "失踪" }?.logProb
            val shicongScore = uizsBeam.firstOrNull { it.sentence == "是从" }?.logProb
            assertNotNull("Expected 失踪 in uizs bpe_v3 beam", shizongScore)
            if (shicongScore != null) {
                assertTrue(
                    "Expected polyphone mismatch 是从 ($shicongScore) to lose to 失踪 ($shizongScore) by > 2.0 nats",
                    shizongScore!! - shicongScore > 2.0f
                )
            }
            //    (b) `wozs` ("我总" vs single-char rare reading "我从" where `从=zs` share=0.000108 < rare_share):
            //        triggers single-char `reading_lp + (-12.0f)` scaled by `W_RD` (> 10 nats penalty).
            val wozsBeam = lm.beamDecodeWithCandidates(
                contextBefore = "",
                zrmCodes = listOf("wo", "zs"),
                lockedChars = listOf("", ""),
                extraCandidates = listOf("我总", "我从"),
                beamWidth = 12
            )!!
            val wozongScore = wozsBeam.firstOrNull { it.sentence == "我总" }?.logProb
            val wocongScore = wozsBeam.firstOrNull { it.sentence == "我从" }?.logProb
            assertNotNull("Expected 我总 in wozs bpe_v3 beam", wozongScore)
            if (wocongScore != null) {
                assertTrue(
                    "Expected single-char rare reading 我从 ($wocongScore) to lose to 我总 ($wozongScore) by > 10.0 nats",
                    wozongScore!! - wocongScore > 10.0f
                )
            }
            //    (c) `luji` with neutral context: valid reading `路基` beats wrong-reading polyphone `六级`
            val lujiBeam = lm.beamDecodeWithCandidates(
                contextBefore = "",
                zrmCodes = listOf("lu", "ji"),
                lockedChars = listOf("", ""),
                extraCandidates = listOf("路基", "六级"),
                beamWidth = 12
            )!!
            val liujiScore = lujiBeam.firstOrNull { it.sentence == "六级" }?.logProb
            val lujiScore = lujiBeam.firstOrNull { it.sentence == "路基" }?.logProb
            assertNotNull("Expected 路基 in luji bpe_v3 beam", lujiScore)
            if (liujiScore != null) {
                println(
                    "HOST_BPE_V3_POLY tier=$tierName uizs(失踪=$shizongScore,是从=$shicongScore) " +
                        "wozs(我总=$wozongScore,我从=$wocongScore) luji(路基=$lujiScore,六级=$liujiScore)"
                )
                assertTrue(
                    "Expected valid-reading 路基 ($lujiScore) to beat wrong-reading 六级 ($liujiScore) under neutral context",
                    lujiScore!! > liujiScore
                )
            }

            // 4. Compare bpe_v3 vs legacy Stage-1 Top-10 scoreCandidates fallback on whole-sentence benchmark
            val store = NovaLexiconStore.fromDirectory(assets, UserLearningStore.inMemory())
            val bpeEngine = NovaSentenceEngine(store, HostReranker(lm, "host-$tierName-bpe-v3", forceScoreFallbackOnly = false))
            val fallbackEngine = NovaSentenceEngine(store, HostReranker(lm, "host-$tierName-fallback", forceScoreFallbackOnly = true))

            var bpeCorrect = 0
            var fbCorrect = 0
            var bpeMs = 0L
            var fbMs = 0L
            val bpeFails = ArrayList<String>()
            val bpeWinsOverFb = ArrayList<String>()
            for (case in cases) {
                val t0 = System.nanoTime()
                val actualBpe = runWholeShot(bpeEngine, case)
                bpeMs += (System.nanoTime() - t0) / 1_000_000

                val t1 = System.nanoTime()
                val actualFb = runWholeShot(fallbackEngine, case)
                fbMs += (System.nanoTime() - t1) / 1_000_000

                if (actualBpe == case.expected) bpeCorrect++ else bpeFails.add("${case.input}: expected=${case.expected} actual=$actualBpe (fb=$actualFb)")
                if (actualFb == case.expected) fbCorrect++
                if (actualBpe == case.expected && actualFb != case.expected) {
                    bpeWinsOverFb.add("${case.input}: bpe=$actualBpe vs fb=$actualFb")
                }
            }

            // 5. Also run curated desktop-parity regression suite (homophones, wr_pairs, rare readings, >30-char context, ZRM)
            var parityBpeCorrect = 0
            var parityFbCorrect = 0
            val parityFails = ArrayList<String>()
            for (case in bpeParityCases) {
                val actualBpe = runWholeShot(bpeEngine, case)
                val actualFb = runWholeShot(fallbackEngine, case)
                if (actualBpe == case.expected) parityBpeCorrect++ else parityFails.add("${case.input}: expected=${case.expected} actual=$actualBpe (fb=$actualFb)")
                if (actualFb == case.expected) parityFbCorrect++
            }

            // 6. Key-by-key incremental typing replay on representative sentences (exercises incremental bpe_saved_dp)
            val incrementalSubset = listOf(
                cases[1], // 今天天气真好
                cases[2], // 我们明天去看电影
                cases[3], // 我想去北京看香山枫叶 (10 syl -> triggers lcp >= 6 reuse)
                cases[8], // 这件事情我不知道该怎么办 (12 syl -> triggers reuse + start_replay)
                cases[11], // 很难往前走
                cases[19]  // 想吃什么就去吃
            )
            var incTypingCorrect = 0
            var incTypingMs = 0L
            val incFails = ArrayList<String>()
            for (case in incrementalSubset) {
                val t0 = System.nanoTime()
                val actual = runTyping(bpeEngine, case.input, case.scheme, case.contextBefore)
                incTypingMs += (System.nanoTime() - t0) / 1_000_000
                if (actual == case.expected) incTypingCorrect++ else incFails.add("${case.input}: expected=${case.expected} actual=$actual")
            }

            // 7. End-to-end NovaImeStateMachine long-context (>30 chars, up to 180 chars) verification:
            //    Ensures the state machine actually requests & caches up to 180 committed chars for bpe_v3
            //    without duplicating composing preedit or truncating to 30 chars.
            val longCommittedCtx =
                "设计师刚刚发来了最新一版的宣传海报图片文件，要求我重点核对一下整张海报的配色方案、图层透明度、文字排版比例和底部留白细节，目前大部分元素已经确认完毕，接下来还需要继续逐项复核剩余的视觉元素。"
            assertTrue("Expected > 60 chars context, got ${longCommittedCtx.length}", longCommittedCtx.length > 60)
            var stateMachineHostReads = 0
            var stateMachineMaxCharsRequested = 0
            val smHost = object : ImeHostPort {
                private var composing = ""
                override fun setComposingChunks(chunks: List<Chunk>, enableSpans: Boolean) {
                    composing = chunks.joinToString("") { it.text }
                }
                override fun clearComposing() { composing = "" }
                override fun commitText(text: String) { composing = "" }
                override fun getTextBeforeCursor(maxChars: Int): String {
                    stateMachineHostReads++
                    stateMachineMaxCharsRequested = maxChars
                    return (longCommittedCtx + composing).takeLast(maxChars)
                }
                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = Unit
                override fun moveCursorBy(deltaChars: Int) = Unit
                override fun performEditorAction(action: ImeActionType) = Unit
                override fun requestHideKeyboard() = Unit
            }
            val smOptionsSeen = ArrayList<EngineOptions>()
            val recordingBpeEngine = object : com.novaime.android.engine.NovaEngineBridge by bpeEngine {
                override fun decodeSentence(
                    rawInput: String,
                    previousChunks: List<Chunk>,
                    options: EngineOptions
                ): com.novaime.android.engine.DecodeResult {
                    smOptionsSeen.add(options)
                    return bpeEngine.decodeSentence(rawInput, previousChunks, options)
                }
            }
            val smStateMachine = NovaImeStateMachine(
                engine = recordingBpeEngine,
                hostPort = smHost,
                settingsProvider = { NovaSettings(pinyinScheme = PinyinScheme.FULL_PINYIN) },
                enableAsyncNeuralRefine = false
            )
            for (ch in "woxuyaojianchabeijing") {
                smStateMachine.onLetterInput(ch)
            }
            assertEquals("State machine must read host context only once per composition", 1, stateMachineHostReads)
            assertTrue(
                "State machine must request >= 180 chars for bpe_v3, requested=$stateMachineMaxCharsRequested",
                stateMachineMaxCharsRequested >= 180
            )
            val smCapturedOptions = smOptionsSeen.last()
            assertEquals(
                "State machine must preserve full committed context up to 180 chars for bpe_v3",
                longCommittedCtx.takeLast(180),
                smCapturedOptions.contextBeforeCursor
            )
            assertTrue(
                "Context must remain identical across every keystroke in composition",
                smOptionsSeen.all { it.contextBeforeCursor == smCapturedOptions.contextBeforeCursor }
            )
            val smStage1 = smStateMachine.uiState.value
            val smRefined = bpeEngine.refineWithNeuralLm(
                smStage1.rawInput,
                smStage1.chunks,
                smCapturedOptions
            )
            val smFinalText = (smRefined?.chunks ?: smStage1.chunks).joinToString("") { it.text }
            assertEquals(
                "Expected long-context (>30 chars) bpe_v3 via state machine to resolve '背景', got '$smFinalText'",
                "我需要检查背景",
                smFinalText
            )

            println(
                "HOST_BPE_V3_COMPARE tier=$tierName cap=${tier.kvCacheCap} " +
                    "bench_bpe=$bpeCorrect/${cases.size} (${bpeMs}ms) bench_fallback=$fbCorrect/${cases.size} (${fbMs}ms) " +
                    "parity_bpe=$parityBpeCorrect/${bpeParityCases.size} parity_fallback=$parityFbCorrect/${bpeParityCases.size} " +
                    "inc_typing=$incTypingCorrect/${incrementalSubset.size} (${incTypingMs}ms)"
            )
            bpeWinsOverFb.forEach { println("  WIN_OVER_FALLBACK $it") }
            bpeFails.forEach { println("  BENCH_FAIL $it") }
            parityFails.forEach { println("  PARITY_FAIL $it") }
            incFails.forEach { println("  INC_FAIL $it") }

            assertTrue("$tierName bpe_v3 benchmark accuracy too low: $bpeCorrect/${cases.size}", bpeCorrect >= minBenchmarkCorrect)
            assertTrue("$tierName bpe_v3 parity accuracy too low: $parityBpeCorrect/${bpeParityCases.size}", parityBpeCorrect >= minParityCorrect)
            assertTrue(
                "$tierName bpe_v3 ($bpeCorrect + $parityBpeCorrect) should match or beat Stage-1 Top-10 fallback ($fbCorrect + $parityFbCorrect)",
                (bpeCorrect + parityBpeCorrect) >= (fbCorrect + parityFbCorrect)
            )
        } finally {
            lm.close()
        }
    }

    @Test
    fun replayBpeV3LargeAgainstFallback() {
        val path = System.getenv("NOVA_BPE_LARGE_MODEL") ?: "/tmp/nova-models/large/model.gguf"
        runBpeV3TierReplay(
            tierName = "large",
            modelFile = File(path),
            tier = NeuralModelTier.LARGE_QWEN3,
            minBenchmarkCorrect = 55,
            minParityCorrect = 10
        )
    }

    @Test
    fun replayBpeV3UltraAgainstFallback() {
        val path = System.getenv("NOVA_BPE_ULTRA_MODEL") ?: "/tmp/nova-models/ultra/model.gguf"
        runBpeV3TierReplay(
            tierName = "ultra",
            modelFile = File(path),
            tier = NeuralModelTier.ULTRA_QWEN3,
            minBenchmarkCorrect = 56,
            minParityCorrect = 10
        )
    }
}
