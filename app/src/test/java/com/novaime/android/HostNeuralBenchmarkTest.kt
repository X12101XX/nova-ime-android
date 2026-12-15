package com.novaime.android

import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.HostNativeNeuralLm
import com.novaime.android.engine.NeuralBeamHypothesis
import com.novaime.android.engine.NeuralSentenceReranker
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.engine.NovaSentenceEngine
import com.novaime.android.engine.UserLearningStore
import com.novaime.android.settings.PinyinScheme
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Real-GGUF replay of the Android decoding stack on the host JVM.
 *
 * Enabled only when NOVA_HOST_LIB points at the host-built libnova_host_jni.so. This lets us
 * compare the Android Kotlin engine + the exact Android native TreeLM implementation against
 * desktop Nova without needing an Android device.
 *
 * Run `scripts/build_host_benchmark.sh` to build that host library (it compiles
 * `app/src/main/cpp/nova_lm_jni.cpp` against ggml with the host CPU backend and renames its JNI
 * entry points from `NativeNeuralLm` to `HostNativeNeuralLm`).
 */
class HostNeuralBenchmarkTest {

    private class HostReranker(private val lm: HostNativeNeuralLm) : NeuralSentenceReranker {
        override val isReady: Boolean = true
        override val activeModelName: String = "host-nova-1-gpt2"

        override fun beamDecode(
            contextBefore: String,
            zrmCodes: List<String>,
            lockedChars: List<String>,
            beamWidth: Int
        ): List<NeuralBeamHypothesis>? =
            lm.beamDecodeWithCandidates(contextBefore, zrmCodes, lockedChars, emptyList(), beamWidth)

        override fun beamDecodeWithCandidates(
            contextBefore: String,
            zrmCodes: List<String>,
            lockedChars: List<String>,
            extraCandidates: List<String>,
            beamWidth: Int
        ): List<NeuralBeamHypothesis>? =
            lm.beamDecodeWithCandidates(contextBefore, zrmCodes, lockedChars, extraCandidates, beamWidth)

        override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? = null
    }

    private data class Case(val pinyin: String, val expected: String)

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

    private fun runTyping(
        engine: NovaSentenceEngine,
        pinyin: String,
        contextBefore: String,
        buggyPreeditContext: Boolean
    ): String {
        var chunks = emptyList<com.novaime.android.model.Chunk>()
        var raw = ""
        for (ch in pinyin) {
            raw += ch
            val preedit = chunks.joinToString("") { it.text }
            val ctx = if (buggyPreeditContext) contextBefore + preedit else contextBefore
            val opts = EngineOptions(
                pinyinScheme = PinyinScheme.FULL_PINYIN,
                contextBeforeCursor = ctx
            )
            val decoded = engine.decodeSentence(raw, chunks, opts)
            val refined = engine.refineWithNeuralLm(raw, decoded.chunks, opts) ?: decoded
            chunks = refined.chunks
        }
        return chunks.joinToString("") { it.text }
    }

    @Test
    fun benchmarkAgainstExpected() {
        val libPath = System.getenv("NOVA_HOST_LIB")
        assumeTrue("NOVA_HOST_LIB is not set; skipping real-model benchmark", !libPath.isNullOrBlank())
        val assets = File("src/main/assets")
        val model = File(assets, "nova_lm/gpt2.gguf")
        assumeTrue("bundled gpt2.gguf is missing", model.isFile)

        HostNativeNeuralLm.loadLibrary(libPath!!)
        val lm = HostNativeNeuralLm()
        check(lm.load(
            modelFile = model,
            charmapFile = File(assets, "nova_lm/charmap.tsv"),
            rareFile = File(assets, "nova_lm/nova_rare.txt"),
            threads = 4,
            cap = 2048
        )) { "host tree LM failed to load" }

        try {
            for (buggy in listOf(false, true)) {
                val store = NovaLexiconStore.fromDirectory(assets, UserLearningStore.inMemory())
                val engine = NovaSentenceEngine(store, HostReranker(lm))
                var correct = 0
                var totalMs = 0L
                val failures = ArrayList<String>()
                for (case in cases) {
                    val t0 = System.nanoTime()
                    val actual = runTyping(engine, case.pinyin, contextBefore = "", buggyPreeditContext = buggy)
                    totalMs += (System.nanoTime() - t0) / 1_000_000
                    if (actual == case.expected) correct++ else failures.add("${case.pinyin}: expected=${case.expected} actual=$actual")
                }
                println("HOST_BENCH contextMode=${if (buggy) "buggy-preedit" else "clean"} correct=$correct/${cases.size} totalMs=$totalMs")
                failures.forEach { println("  FAIL $it") }
            }
        } finally {
            lm.close()
        }
    }
}
