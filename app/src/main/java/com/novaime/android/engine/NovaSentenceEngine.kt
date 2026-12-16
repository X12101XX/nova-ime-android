package com.novaime.android.engine

import com.novaime.android.model.CandidateOption
import com.novaime.android.model.Chunk
import com.novaime.android.model.ChunkConfidence
import com.novaime.android.settings.PinyinScheme
import java.util.concurrent.atomic.AtomicLong

/**
 * 两阶段高精度本地整句解码引擎（与电脑端 Nova 星语架构对齐）：
 *
 * - **Stage-1（`< 2 ms`）**：142k 万象+Nova 词库 + 35k Bigram + 持久化用户词库自学习 + DAG 音节格 / 4 套官方双拼，
 *   通过校准后的 Beam Viterbi 生成 Top-K 多样化整句候选路径。
 * - **Stage-2（内置 `ggml` + `gpt2.gguf` `TreeLM` 神经网络重排）**：
 *   当本地神经网络就绪时，对 Stage-1 的 Top-K 完整候选句通过前缀树共享 KV 一次批处理打分，
 *   真实计算 `log P(sentence | context)` 选出最优整句，并精准标记 `MODEL_REWRITTEN` 与 `LOW_CONFIDENCE`。
 * - **持久化自学习**：锁定备选或提交整句时，自动沉淀词频、词对 Bigram 与组合新词组到本地文件。
 */
class NovaSentenceEngine(
    private val store: NovaLexiconStore,
    private val neuralReranker: NeuralSentenceReranker? = null
) : NovaEngineBridge {

    private companion object {
        /** 连续输入时保留不变的旧音节数，与电脑端 `nova_lm/display_memory` 默认值一致。 */
        const val NEURAL_MEMORY_SYLLABLES = 2
        /** 普通字符/回退模型上文窗口，与桌面端 `nova_lm/context: 30` 一致。 */
        const val DEFAULT_CONTEXT_CHARS = 30
        /** 通用 BPE (`bpe_v3`) 上文窗口，与桌面端 `nova_lm.cc:prepare()` 一致。 */
        const val BPE_V3_CONTEXT_CHARS = 180
    }

    override val engineName: String
        get() = when {
            neuralReranker?.isReady == true -> "${neuralReranker.activeModelName} + ${store.entryCount / 1000}k 词库"
            store.isLoaded -> "Nova Viterbi (${store.entryCount / 1000}k 词库 · 神经网络预热中)"
            else -> "Nova 引擎初始化中…"
        }

    override val preferredContextChars: Int
        get() = if (neuralReranker?.isReady == true && neuralReranker.isBpeV3) {
            BPE_V3_CONTEXT_CHARS
        } else {
            DEFAULT_CONTEXT_CHARS
        }

    private val genCounter = AtomicLong(1L)

    @Volatile
    private var lastObservedLexiconVersion: Long = -1L

    /** 神经重排结果 LRU 缓存，避免退格或重复前缀反复触发推理。 */
    private val neuralScoreCache = object : LinkedHashMap<String, FloatArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 128
    }

    private fun invalidateCacheIfLexiconChanged() {
        val currentVersion = store.lexiconVersion.value
        if (currentVersion != lastObservedLexiconVersion) {
            lastObservedLexiconVersion = currentVersion
            synchronized(neuralScoreCache) { neuralScoreCache.clear() }
        }
    }

    private data class SyllableNode(
        val rawText: String,
        val rawRange: IntRange,
        val canonicalSyllables: List<String>,
        val isIncomplete: Boolean = false
    )

    private data class LatticeEdge(
        val startNode: Int,
        val endNode: Int,
        val word: String,
        val score: Int,
        val baseUnigramScore: Int,
        val candidates: List<LexiconEntry>,
        val rawRange: IntRange,
        val rawPinyin: String,
        val canonicalKey: String,
        val isUnknown: Boolean = false
    )

    private data class BeamState(
        val score: Int,
        val lastWord: String?,
        val prevState: BeamState?,
        val edge: LatticeEdge?,
        val bigramApplied: Int = 0
    )

    private fun sanitizeRawInput(raw: String, scheme: PinyinScheme): String {
        val allowSemi = scheme.usesSemicolonKey
        return raw.lowercase().filter { ch ->
            ch in 'a'..'z' || ch == '\'' || (allowSemi && ch == ';')
        }
    }

    private data class AnchoredChunk(
        val prevIndex: Int,
        val start: Int,
        val end: Int,
        val chunk: Chunk
    )

    /**
     * 扫描 `previousChunks` 中所有仍然与 `clean` 原始编码完全对齐的手动锁定词块（支持任意位置，不再只限句首！）。
     */
    private fun collectValidLockedAnchors(clean: String, previousChunks: List<Chunk>): List<AnchoredChunk> {
        val anchors = mutableListOf<AnchoredChunk>()
        var offset = 0
        for ((idx, chunk) in previousChunks.withIndex()) {
            val len = chunk.rawPinyin.length
            val end = offset + len
            if (len > 0 && end <= clean.length && clean.substring(offset, end) == chunk.rawPinyin) {
                if (chunk.isLocked) {
                    anchors.add(AnchoredChunk(idx, offset, end, chunk.copy(rawRange = offset until end)))
                }
            } else {
                // 原始码在此处已经分叉（如用户退格删改了此位置之前），后续旧词块偏移失效
                break
            }
            offset = end
        }
        return anchors
    }

    override fun decodeSentence(
        rawInput: String,
        previousChunks: List<Chunk>,
        options: EngineOptions
    ): DecodeResult {
        val clean = sanitizeRawInput(rawInput, options.pinyinScheme)
        if (clean.isEmpty()) {
            return DecodeResult("", emptyList(), null)
        }
        store.ensureLoaded()
        invalidateCacheIfLexiconChanged()
        val gen = genCounter.incrementAndGet()

        val plainCode = clean.filter { it != '\'' }
        if (!previousChunks.any { it.isLocked } && plainCode.isNotEmpty() && plainCode.all { it in 'a'..'z' }) {
            val customPhrases = store.lookupCustomPhrases(plainCode)
            if (customPhrases.isNotEmpty()) {
                val normalChunks = decodeSegment(
                    segment = clean,
                    baseOffset = 0,
                    leftContextWord = extractLastWordFromContext(options.contextBeforeCursor),
                    fullContextBefore = options.contextBeforeCursor.takeLast(24),
                    options = options,
                    gen = gen,
                    allowNeuralRerank = false
                )
                val seen = LinkedHashSet<String>()
                val mergedCands = ArrayList<CandidateOption>(28)
                customPhrases.forEachIndexed { idx, phrase ->
                    if (seen.add(phrase)) {
                        mergedCands.add(CandidateOption(phrase, share = 99, isModelRecommended = idx == 0))
                    }
                }
                val normalSentence = normalChunks.joinToString("") { it.text }
                if (normalSentence.isNotEmpty() && seen.add(normalSentence)) {
                    mergedCands.add(CandidateOption(normalSentence, share = 80))
                }
                if (normalChunks.size == 1) {
                    for (opt in normalChunks.first().candidates) {
                        if (mergedCands.size >= 28) break
                        if (seen.add(opt.text)) {
                            mergedCands.add(opt.copy(isModelRecommended = false))
                        }
                    }
                } else {
                    normalChunks.firstOrNull()?.candidates?.take(8)?.forEach { opt ->
                        if (mergedCands.size < 28 && seen.add(opt.text)) {
                            mergedCands.add(opt.copy(isModelRecommended = false))
                        }
                    }
                }
                val phraseChunk = Chunk(
                    id = "cp_${plainCode}_$gen",
                    text = customPhrases.first(),
                    rawPinyin = clean,
                    rawRange = 0 until clean.length,
                    confidence = ChunkConfidence.HIGH_CONFIDENCE,
                    isLocked = false,
                    candidates = mergedCands,
                    decodeGeneration = gen,
                    isNeuralRefined = false
                )
                return DecodeResult(rawInput = clean, chunks = listOf(phraseChunk), redecodedFromIndex = null)
            }
        }

        val lockedAnchors = collectValidLockedAnchors(clean, previousChunks)
        val combined = mutableListOf<Chunk>()
        var cursor = 0
        var prevStartIdx = 0

        fun decodeUnlockedGap(gapStart: Int, gapEnd: Int, gapPrevChunks: List<Chunk>, isTrailingGap: Boolean) {
            if (gapStart >= gapEnd) return
            var pos = gapStart

            // 对齐电脑端 display_memory（默认 2 个音节）：连续输入时只固定「距句尾至少 2 个音节」
            // 的已精排词块，最后 2 个音节始终交给 Stage-1 重新切分。
            // 旧版把除最后一个词块以外的所有精排词块都冻结，像「我的地」这样的错误切分一旦出现，
            // 后文即使能组成「我的电脑」也永远无法纠正；同时还会挡住模型对边界歧义的修复。
            val prevRawLen = gapPrevChunks.sumOf { it.rawPinyin.length }
            val appendingAtTail = isTrailingGap && gapEnd - gapStart >= prevRawLen
            val totalPrevSyllables = gapPrevChunks.sumOf { chunkSyllableCount(it, options.pinyinScheme) }
            val freezeBudget = when {
                !isTrailingGap -> totalPrevSyllables
                appendingAtTail -> (totalPrevSyllables - NEURAL_MEMORY_SYLLABLES).coerceAtLeast(0)
                else -> 0
            }
            var frozenSyllables = 0
            if (freezeBudget > 0) {
                for (prevChunk in gapPrevChunks) {
                    if (!prevChunk.isNeuralRefined) break
                    val count = chunkSyllableCount(prevChunk, options.pinyinScheme)
                    if (frozenSyllables + count > freezeBudget) break
                    val len = prevChunk.rawPinyin.length
                    val chunkEnd = pos + len
                    if (len <= 0 || chunkEnd > gapEnd) break
                    if (clean.substring(pos, chunkEnd) != prevChunk.rawPinyin) break
                    combined.add(prevChunk.copy(rawRange = pos until chunkEnd))
                    pos = chunkEnd
                    frozenSyllables += count
                }
            }

            if (pos < gapEnd) {
                val tailSeg = clean.substring(pos, gapEnd)
                val prefixText = combined.joinToString("") { it.text }
                val fullCtx = (options.contextBeforeCursor + prefixText).takeLast(30)
                val leftWord = combined.lastOrNull()?.text ?: extractLastWordFromContext(options.contextBeforeCursor)
                combined.addAll(
                    decodeSegment(
                        segment = tailSeg,
                        baseOffset = pos,
                        leftContextWord = leftWord,
                        fullContextBefore = fullCtx,
                        options = options,
                        gen = gen,
                        allowNeuralRerank = false
                    )
                )
            }
        }

        for (anchor in lockedAnchors) {
            val gapPrev = if (prevStartIdx < anchor.prevIndex) {
                previousChunks.subList(prevStartIdx, anchor.prevIndex)
            } else emptyList()
            decodeUnlockedGap(cursor, anchor.start, gapPrev, isTrailingGap = false)
            // 绝对保留用户手动锁定的词块，永不被后续输入撤销！
            combined.add(anchor.chunk)
            cursor = anchor.end
            prevStartIdx = anchor.prevIndex + 1
        }

        val tailPrev = if (prevStartIdx < previousChunks.size) {
            previousChunks.subList(prevStartIdx, previousChunks.size)
        } else emptyList()
        decodeUnlockedGap(cursor, clean.length, tailPrev, isTrailingGap = true)

        val finalized = attachBoundaryFlags(combined, options.pinyinScheme)
        return DecodeResult(rawInput = clean, chunks = finalized, redecodedFromIndex = null)
    }

    /**
     * Stage-2 后台异步神经网络精排（与电脑端 Nova 一致）：
     * 优先调用 `beamDecode()` 直接在 `gpt2.gguf` + `charmap.tsv` 上执行字符级增量前缀树 Beam Search
     * （绕过 Stage-1 分词错误，长句准确率与电脑端完全看齐，且复用 KV-Cache 单音节仅 ~4ms）；
     * 若当前模型为混合/通用 BPE 模型则自动回退到 `scoreCandidates()` 整句重排（同样严格保护任意位置的手动锁定词块）。
     */
    override fun refineWithNeuralLm(
        rawInput: String,
        currentChunks: List<Chunk>,
        options: EngineOptions
    ): DecodeResult? {
        val reranker = neuralReranker ?: return null
        if (!reranker.isReady) return null
        val clean = sanitizeRawInput(rawInput, options.pinyinScheme)
        if (clean.length < 2 || currentChunks.isEmpty()) return null
        store.ensureLoaded()
        invalidateCacheIfLexiconChanged()
        if (!currentChunks.any { it.isLocked } && store.lookupCustomPhrases(clean.filter { it != '\'' }).isNotEmpty()) {
            return null
        }

        // 1. 优先尝试电脑端同源束搜索（Base/Lite 走字符级前缀树 Beam，Large/Ultra 走通用 BPE bpe_v3 束搜索）
        val beamDecoded = tryCharacterLevelNeuralBeam(clean, currentChunks, options, reranker)
        if (beamDecoded != null) {
            return beamDecoded
        }

        // 2. 回退：仅用于混合架构或未启用 bpe_v3 的模型对各未锁定区间执行整句重排，
        // 严格保护任意位置的手动锁定词块，且仅当神经网络确实打分成功时才更新！
        val lockedAnchors = collectValidLockedAnchors(clean, currentChunks)
        val rebuilt = mutableListOf<Chunk>()
        val gen = genCounter.incrementAndGet()
        var cursor = 0
        var prevStartIdx = 0
        var anyScoredByNeural = false

        fun refineGap(gapStart: Int, gapEnd: Int, fallbackPrevChunks: List<Chunk>) {
            if (gapStart >= gapEnd) return
            val seg = clean.substring(gapStart, gapEnd)
            val prefixText = rebuilt.joinToString("") { it.text }
            val fullCtx = (options.contextBeforeCursor + prefixText).takeLast(30)
            val leftWord = rebuilt.lastOrNull()?.text ?: extractLastWordFromContext(options.contextBeforeCursor)
            val (refinedGap, scored) = decodeSegmentWithNeuralFlag(
                segment = seg,
                baseOffset = gapStart,
                leftContextWord = leftWord,
                fullContextBefore = fullCtx,
                options = options,
                gen = gen,
                allowNeuralRerank = true
            )
            if (scored) {
                anyScoredByNeural = true
                rebuilt.addAll(refinedGap.map { it.copy(isNeuralRefined = true) })
            } else {
                // 该区间未获得神经打分：保留原词块不拿粗糙 Stage-1 覆盖
                rebuilt.addAll(fallbackPrevChunks)
            }
        }

        for (anchor in lockedAnchors) {
            val gapPrev = if (prevStartIdx < anchor.prevIndex) {
                currentChunks.subList(prevStartIdx, anchor.prevIndex)
            } else emptyList()
            refineGap(cursor, anchor.start, gapPrev)
            rebuilt.add(anchor.chunk)
            cursor = anchor.end
            prevStartIdx = anchor.prevIndex + 1
        }
        val tailPrev = if (prevStartIdx < currentChunks.size) {
            currentChunks.subList(prevStartIdx, currentChunks.size)
        } else emptyList()
        refineGap(cursor, clean.length, tailPrev)

        if (!anyScoredByNeural) {
            return null
        }

        val combined = attachBoundaryFlags(rebuilt, options.pinyinScheme)
        val oldSentence = currentChunks.joinToString("") { it.text }
        val newSentence = combined.joinToString("") { it.text }
        val anyUnmarked = currentChunks.any { !it.isLocked && !it.isNeuralRefined }
        if (newSentence == oldSentence && !anyUnmarked) {
            return null
        }
        val firstDiffIdx = if (newSentence == oldSentence) {
            null
        } else {
            combined.indices.firstOrNull { idx ->
                val old = currentChunks.getOrNull(idx)
                old == null || old.text != combined[idx].text
            } ?: 0
        }
        return DecodeResult(
            rawInput = clean,
            chunks = combined,
            redecodedFromIndex = firstDiffIdx
        )
    }

    private data class AlignedSyllable(
        val zrmCode: String,
        val fullPinyin: String,
        val rawText: String,
        val rawRange: IntRange,
        val lockedChar: String,
        val isUserLocked: Boolean = false,
        val protectedSpanLen: Int = 0
    )

    private fun tryCharacterLevelNeuralBeam(
        cleanRaw: String,
        currentChunks: List<Chunk>,
        options: EngineOptions,
        reranker: NeuralSentenceReranker
    ): DecodeResult? {
        val aligned = alignChunksToZrmSyllables(currentChunks, options.pinyinScheme) ?: return null
        val hasContext = options.contextBeforeCursor.isNotBlank()
        val minSyllables = if (hasContext) 2 else 3
        if (aligned.size < minSyllables) return null

        val zrmCodes = aligned.map { it.zrmCode }
        val lockedChars = aligned.map { it.lockedChar }
        val isBpeV3 = reranker.isBpeV3
        val contextBefore = options.contextBeforeCursor.takeLast(
            if (isBpeV3) BPE_V3_CONTEXT_CHARS else DEFAULT_CONTEXT_CHARS
        )
        val stage1Text = currentChunks.joinToString("") { it.text }
        val extraCandidates = collectStage1ExtraCandidates(
            cleanRaw = cleanRaw,
            currentChunks = currentChunks,
            aligned = aligned,
            stage1Text = stage1Text,
            options = options,
            includeBlockAlts = isBpeV3
        )

        val rawBeams = reranker.beamDecodeWithCandidates(
            contextBefore = contextBefore,
            zrmCodes = zrmCodes,
            lockedChars = lockedChars,
            extraCandidates = extraCandidates,
            beamWidth = if (isBpeV3) 12 else 20
        ) ?: return null

        val beams = rawBeams
            .filter { it.sentence.length == aligned.size }
            .map { hyp ->
                if (reranker.handlesWordReadingPenalty) {
                    hyp
                } else {
                    val wordPenalty = store.wordReadingPenalty(hyp.sentence, zrmCodes, lockedChars)
                    if (wordPenalty == 0f) hyp else hyp.copy(logProb = hyp.logProb + wordPenalty)
                }
            }
            .sortedByDescending { it.logProb }
        if (beams.isEmpty()) return null

        // 计算合并候选的 Softmax 概率权重
        val maxLp = beams.maxOf { it.logProb }
        val weights = beams.map { kotlin.math.exp((it.logProb - maxLp).toDouble()) }
        val weightSum = weights.sum().coerceAtLeast(1e-9)
        val beamProbs = weights.map { it / weightSum }

        var chosenSentence = beams.first().sentence

        // 对齐电脑端抗抖动记忆：若已存在整句级兼容候选与前序已精排前缀一致且概率差距微弱（< 0.18），保持整句连贯稳定
        val prevNeuralChars = extractPreviousNeuralCharMap(currentChunks, aligned.size)
        val settledEnd = findSettledNeuralPrefixEnd(prevNeuralChars, aligned, aligned.size)
        if (settledEnd >= 2) {
            val settledPrefix = buildString(settledEnd) {
                for (k in 0 until settledEnd) append(prevNeuralChars[k]!!)
            }
            if (!chosenSentence.startsWith(settledPrefix)) {
                val topProb = beamProbs.first()
                val memIdx = beams.indexOfFirst { it.sentence.startsWith(settledPrefix) }
                if (memIdx > 0 && (topProb - beamProbs[memIdx]) < 0.18) {
                    chosenSentence = beams[memIdx].sentence
                }
            }
        }

        // 对齐电脑端「的/地/得」规则：
        // - bpe_v3 仅在句末 de 暂保「的」（与 nova_lm.cc:4091-4096 / 4884 一致，不施加 GPT-2 2.0 nats 偏置）；
        // - 字符级 GPT-2 在最后 3 字内非句末 de 按不对称阈值裁决。
        chosenSentence = applyDeParticleRules(
            chosenSentence = chosenSentence,
            stage1Text = stage1Text,
            zrmCodes = zrmCodes,
            lockedChars = lockedChars,
            beams = beams,
            onlyTailDeRule = isBpeV3
        )

        // 对齐电脑端 tail_real_word_guard / mid_scatter_guard：
        // 仅字符级束搜索需要防止散字改写词库真词；bpe_v3 自带词级跳转与词库打分，桌面端明确信任 bpe_v3 胜出句（nova_lm.cc:4983-4995）。
        if (!isBpeV3) {
            chosenSentence = applyRealWordScatterGuard(
                chosenSentence = chosenSentence,
                currentChunks = currentChunks,
                stage1Text = stage1Text,
                aligned = aligned,
                beams = beams,
                beamProbs = beamProbs
            )
        }

        val gen = genCounter.incrementAndGet()
        val resegmented = resegmentBeamIntoChunks(
            topSentence = chosenSentence,
            beams = beams,
            beamProbs = beamProbs,
            aligned = aligned,
            stage1Text = stage1Text,
            options = options,
            gen = gen
        )

        val withFlags = attachBoundaryFlags(resegmented, options.pinyinScheme)
        val firstDiffIdx = withFlags.indices.firstOrNull { idx ->
            val old = currentChunks.getOrNull(idx)
            old == null || old.text != withFlags[idx].text || old.confidence != withFlags[idx].confidence
        }
        val lengthChanged = withFlags.size != currentChunks.size
        val anyUnmarked = currentChunks.any { !it.isLocked && !it.isNeuralRefined }
        if (firstDiffIdx == null && !lengthChanged && !anyUnmarked) {
            return null
        }

        return DecodeResult(
            rawInput = cleanRaw,
            chunks = withFlags,
            redecodedFromIndex = if (firstDiffIdx != null || lengthChanged) (firstDiffIdx ?: 0) else null
        )
    }

    private fun findSettledNeuralPrefixEnd(
        prevNeuralChars: Array<Char?>,
        aligned: List<AlignedSyllable>,
        totalSyllables: Int
    ): Int {
        val maxSettled = totalSyllables - 2
        if (maxSettled < 2) return 0
        var end = 0
        while (end < maxSettled && prevNeuralChars[end] != null) {
            end++
        }
        // 只保留到最后非锁定位置即可
        while (end > 0 && aligned[end - 1].isUserLocked) {
            end--
        }
        return end
    }

    private fun collectStage1ExtraCandidates(
        cleanRaw: String,
        currentChunks: List<Chunk>,
        aligned: List<AlignedSyllable>,
        stage1Text: String,
        options: EngineOptions,
        includeBlockAlts: Boolean = false
    ): List<String> {
        val n = aligned.size
        val out = LinkedHashSet<String>(if (includeBlockAlts) 24 else 10)
        if (stage1Text.length == n) {
            out.add(stage1Text)
        }

        // 若无手动锁词，从 Stage-1 束搜索收集 Top-5 多样化整句与神经模型同台竞争
        if (!currentChunks.any { it.isLocked }) {
            val endBeams = if (options.pinyinScheme.isShuangpin) {
                val table = store.shuangpinTable(options.pinyinScheme)
                if (table != null) {
                    val tokens = table.decodeStream(cleanRaw)
                    val nodes = tokens.map { tok ->
                        SyllableNode(
                            rawText = tok.code,
                            rawRange = tok.rawRange,
                            canonicalSyllables = tok.syllables,
                            isIncomplete = !tok.isComplete
                        )
                    }
                    solveViterbiBeamsOverNodes(nodes, extractLastWordFromContext(options.contextBeforeCursor), options)
                } else emptyList()
            } else {
                solveQuanpinBeams(cleanRaw, 0, extractLastWordFromContext(options.contextBeforeCursor), options)
            }

            endBeams.sortedByDescending { it.score }
                .asSequence()
                .map { beamToSentence(it) }
                .filter { it.length == n }
                .take(5)
                .forEach { out.add(it) }
        }

        // 末尾 3 字内的「de」补充 的/地/得 三形态供精确裁决
        val baseSentences = out.toList().take(2)
        val deStart = maxOf(0, n - 3)
        for (base in baseSentences) {
            for (k in deStart until n) {
                if (aligned[k].zrmCode == "de" && aligned[k].lockedChar.isEmpty()) {
                    for (particle in charArrayOf('的', '地', '得')) {
                        if (k == n - 1 && particle != '的') continue
                        if (base[k] != particle) {
                            val variant = base.substring(0, k) + particle + base.substring(k + 1)
                            out.add(variant)
                        }
                    }
                }
            }
        }

        // 对齐桌面端 nova_lm.cc:3951-3965：bpe_v3 额外合入每个未锁词块的 Top-2 同长度备选替换
        if (includeBlockAlts && stage1Text.length == n) {
            var offset = 0
            for (chunk in currentChunks) {
                val blen = chunk.text.length
                val end = offset + blen
                if (!chunk.isLocked && blen > 0 && end <= n &&
                    (offset until end).none { aligned[it].lockedChar.isNotEmpty() }
                ) {
                    val curSlice = stage1Text.substring(offset, end)
                    var addedForBlock = 0
                    for (cand in chunk.candidates) {
                        if (addedForBlock >= 2) break
                        if (cand.text.length == blen && cand.text != curSlice) {
                            val replaced = stage1Text.substring(0, offset) + cand.text + stage1Text.substring(end)
                            if (out.add(replaced)) {
                                addedForBlock++
                            }
                        }
                    }
                }
                offset = end
            }
        }

        return out.take(if (includeBlockAlts) 24 else 10)
    }

    private fun applyDeParticleRules(
        chosenSentence: String,
        stage1Text: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        beams: List<NeuralBeamHypothesis>,
        onlyTailDeRule: Boolean = false
    ): String {
        val n = chosenSentence.length
        if (n == 0 || zrmCodes.size != n) return chosenSentence
        val chars = chosenSentence.toCharArray()
        if (onlyTailDeRule) {
            val k = n - 1
            if (zrmCodes[k] == "de" && (k >= lockedChars.size || lockedChars[k].isEmpty())) {
                val s1Char = if (stage1Text.length == n) stage1Text[k] else chars[k]
                if (s1Char == '的' && (chars[k] == '地' || chars[k] == '得')) {
                    chars[k] = '的'
                }
            }
            return String(chars)
        }
        val scoreMap = HashMap<String, Float>(beams.size * 2)
        for (b in beams) {
            val old = scoreMap[b.sentence]
            if (old == null || b.logProb > old) {
                scoreMap[b.sentence] = b.logProb
            }
        }
        val deStart = maxOf(0, n - 3)
        for (k in deStart until n) {
            if (zrmCodes[k] != "de" || (k < lockedChars.size && lockedChars[k].isNotEmpty())) continue
            val s1Char = if (stage1Text.length == n) stage1Text[k] else chars[k]
            if (k == n - 1) {
                if (s1Char == '的' && (chars[k] == '地' || chars[k] == '得')) {
                    chars[k] = '的'
                }
                continue
            }
            if (s1Char !in charArrayOf('的', '地', '得')) continue
            val baseStr = String(chars).let { it.substring(0, k) + s1Char + it.substring(k + 1) }
            val mineScore = scoreMap[baseStr] ?: continue
            var bestChar = s1Char
            var bestMargin = 0f
            for (cand in charArrayOf('的', '地', '得')) {
                if (cand == s1Char) continue
                val altStr = baseStr.substring(0, k) + cand + baseStr.substring(k + 1)
                val altScore = scoreMap[altStr] ?: continue
                val requiredLead = if (cand == '的') 2.0f else 0.0f
                val lead = altScore - mineScore
                if (lead > requiredLead && lead > bestMargin) {
                    bestMargin = lead
                    bestChar = cand
                }
            }
            chars[k] = bestChar
        }
        return String(chars)
    }

    private fun applyRealWordScatterGuard(
        chosenSentence: String,
        currentChunks: List<Chunk>,
        stage1Text: String,
        aligned: List<AlignedSyllable>,
        beams: List<NeuralBeamHypothesis>,
        beamProbs: List<Double>
    ): String {
        val n = chosenSentence.length
        if (stage1Text.length != n || currentChunks.isEmpty()) return chosenSentence
        val out = chosenSentence.toCharArray()
        var offset = 0
        for ((idx, chunk) in currentChunks.withIndex()) {
            val len = chunk.text.length
            val end = offset + len
            if (len >= 2 && end <= n && !chunk.isLocked &&
                (offset until end).none { aligned[it].lockedChar.isNotEmpty() }
            ) {
                val curSlice = chunk.text
                val targetSlice = String(out, offset, len)
                if (curSlice != targetSlice &&
                    store.isKnownLexiconWord(curSlice) &&
                    !store.isKnownLexiconWord(targetSlice)
                ) {
                    val normCur = normalizeHomophoneClass(curSlice)
                    val normTarget = normalizeHomophoneClass(targetSlice)
                    var curConf = 0.0
                    var altConf = 0.0
                    for (b in beams.indices) {
                        val segNorm = normalizeHomophoneClass(beams[b].sentence.substring(offset, end))
                        if (segNorm == normCur) curConf += beamProbs[b]
                        if (segNorm == normTarget) altConf += beamProbs[b]
                    }
                    val isTail = idx == currentChunks.lastIndex && end == n
                    val allowOverwrite = if (isTail) {
                        curConf < 0.02 && altConf > 0.85
                    } else {
                        curConf < 0.05 && altConf > 0.70
                    }
                    if (!allowOverwrite) {
                        for (k in 0 until len) {
                            out[offset + k] = curSlice[k]
                        }
                    }
                }
            }
            offset = end
        }
        return String(out)
    }

    private fun normalizeHomophoneClass(text: String): String {
        var changed = false
        for (ch in text) {
            if (ch == '她' || ch == '它' || ch == '地' || ch == '得') {
                changed = true
                break
            }
        }
        if (!changed) return text
        return buildString(text.length) {
            for (ch in text) {
                append(
                    when (ch) {
                        '她', '它' -> '他'
                        '地', '得' -> '的'
                        else -> ch
                    }
                )
            }
        }
    }

    /**
     * 提取上一帧已经过 Stage-2 神经精排的逐字字符数组（未精排位置为 null），供抗抖动滞回判断使用。
     */
    private fun extractPreviousNeuralCharMap(chunks: List<Chunk>, totalSyllables: Int): Array<Char?> {
        val arr = arrayOfNulls<Char>(totalSyllables)
        var cursor = 0
        for (c in chunks) {
            val len = c.text.length
            if (c.isNeuralRefined || c.isLocked) {
                for (k in 0 until len) {
                    if (cursor + k < totalSyllables) {
                        arr[cursor + k] = c.text[k]
                    }
                }
            }
            cursor += len
        }
        return arr
    }

    /**
     * 将当前全拼或双拼词块对齐为逐音节的 2 位 ZRM 编码流（供 `charmap.tsv` 驱动的 GPT-2 Beam Search 使用）。
     */
    private fun alignChunksToZrmSyllables(
        chunks: List<Chunk>,
        scheme: PinyinScheme
    ): List<AlignedSyllable>? {
        val out = ArrayList<AlignedSyllable>(chunks.size * 2)
        val spTable = if (scheme.isShuangpin) store.shuangpinTable(scheme) else null

        for (chunk in chunks) {
            val raw = chunk.rawPinyin
            if (raw.isEmpty()) continue
            val isHan = chunk.text.isNotEmpty() && chunk.text.all { it.code in 0x4E00..0x9FFF }

            if (scheme.isShuangpin && spTable != null) {
                val tokens = spTable.decodeStream(raw)
                // 存在末位不完整声母或非法码时暂不触发整句字符级 Beam，等待敲完该音节
                if (tokens.isEmpty() || tokens.any { !it.isComplete || it.syllables.isEmpty() }) {
                    return null
                }
                val canonicalChunkPy = tokens.joinToString(" ") { it.syllables.first() }
                val isProtectedCustom = !chunk.isLocked && store.isProtectedCustomEntry(canonicalChunkPy, chunk.text)
                val shouldPinChars = (chunk.isLocked || isProtectedCustom) && isHan && tokens.size == chunk.text.length
                if (isProtectedCustom && !shouldPinChars) {
                    return null
                }
                for ((ti, tok) in tokens.withIndex()) {
                    val fullPy = tok.syllables.first()
                    val zrm = if (scheme == PinyinScheme.ZRM_SHUANGPIN) {
                        tok.code
                    } else {
                        store.syllableToZrmCode(fullPy) ?: return null
                    }
                    val pin = if (shouldPinChars) chunk.text[ti].toString() else ""
                    out.add(
                        AlignedSyllable(
                            zrmCode = zrm,
                            fullPinyin = fullPy,
                            rawText = tok.code,
                            rawRange = (chunk.rawRange.first + tok.rawRange.first)..(chunk.rawRange.first + tok.rawRange.last),
                            lockedChar = pin,
                            isUserLocked = chunk.isLocked,
                            protectedSpanLen = if (isProtectedCustom && ti == 0) tokens.size else 0
                        )
                    )
                }
            } else {
                val hinted = splitQuanpinByCanonical(raw, chunk.canonicalPinyin)
                val syls: List<String>
                val canonicalSyls: List<String>
                if (hinted != null && hinted.second.all { store.isValidSyllable(it) }) {
                    syls = hinted.first
                    canonicalSyls = hinted.second
                } else {
                    val greedy = splitQuanpinRaw(raw)
                    if (greedy.isEmpty() || greedy.any { !store.isValidSyllable(it) }) return null
                    syls = greedy
                    canonicalSyls = greedy.map { store.canonicalizeSyllable(it) }
                }
                val canonicalChunkPy = canonicalSyls.joinToString(" ")
                val isProtectedCustom = !chunk.isLocked && store.isProtectedCustomEntry(canonicalChunkPy, chunk.text)
                val shouldPinChars = (chunk.isLocked || isProtectedCustom) && isHan && syls.size == chunk.text.length
                if (isProtectedCustom && !shouldPinChars) {
                    return null
                }
                var cursor = chunk.rawRange.first
                for ((si, syl) in syls.withIndex()) {
                    val canonical = canonicalSyls[si]
                    val zrm = store.syllableToZrmCode(canonical) ?: return null
                    val pin = if (shouldPinChars) chunk.text[si].toString() else ""
                    out.add(
                        AlignedSyllable(
                            zrmCode = zrm,
                            fullPinyin = canonical,
                            rawText = syl,
                            rawRange = cursor until (cursor + syl.length),
                            lockedChar = pin,
                            isUserLocked = chunk.isLocked,
                            protectedSpanLen = if (isProtectedCustom && si == 0) syls.size else 0
                        )
                    )
                    cursor += syl.length
                }
            }
        }
        return out
    }

    /**
     * 对 GPT-2 字符级最优输出做词库自然切分，并聚合：
     * - Top-8 GPT-2 Beam 备选（按神经概率排序）
     * - 191k 词库全量同音词（最多 26 词）
     * - 首音节单字拆解（确保二级选词栏永远有足够候选）
     */
    private fun resegmentBeamIntoChunks(
        topSentence: String,
        beams: List<NeuralBeamHypothesis>,
        beamProbs: List<Double>,
        aligned: List<AlignedSyllable>,
        stage1Text: String,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        val n = aligned.size
        val result = ArrayList<Chunk>()
        var i = 0
        while (i < n) {
            // 若当前位置为已锁定字符或受保护的导入/自添加词条，保持其词块边界
            val isUserLocked = aligned[i].isUserLocked && aligned[i].lockedChar.isNotEmpty()
            val protectedLen = aligned[i].protectedSpanLen
            val isProtected = aligned[i].lockedChar.isNotEmpty()
            var spanLen = 1

            if (protectedLen >= 2 && i + protectedLen <= n) {
                spanLen = protectedLen
            } else if (isUserLocked) {
                while (i + spanLen < n && spanLen < 4 && aligned[i + spanLen].isUserLocked && aligned[i + spanLen].lockedChar.isNotEmpty()) {
                    val candidateWord = topSentence.substring(i, i + spanLen + 1)
                    val pyKey = (i until i + spanLen + 1).joinToString(" ") { aligned[it].fullPinyin }
                    if (store.lookupExact(pyKey).any { it.word == candidateWord }) {
                        spanLen++
                    } else break
                }
            } else if (!isProtected) {
                // 最长合法词库词匹配（2..maxWordLen 字），保证自然可读词块与导入长词不被拆散
                val maxTry = minOf(maxOf(4, store.maxCustomSyllables), n - i)
                for (len in maxTry downTo 2) {
                    if ((i until i + len).any { aligned[it].lockedChar.isNotEmpty() }) continue
                    val word = topSentence.substring(i, i + len)
                    val pyKey = (i until i + len).joinToString(" ") { aligned[it].fullPinyin }
                    if (store.lookupExact(pyKey).any { it.word == word }) {
                        spanLen = len
                        break
                    }
                }
            }

            val end = i + spanLen
            val word = topSentence.substring(i, end)
            val rawPiece = (i until end).joinToString("") { aligned[it].rawText }
            val rawRange = aligned[i].rawRange.first..aligned[end - 1].rawRange.last
            val canonicalKey = (i until end).joinToString(" ") { aligned[it].fullPinyin }

            // 计算合并路径对该词块的一致性概率 share（的/地/得与他/她/它按同源等效类合并，对齐电脑端 norm()）
            val normWord = normalizeHomophoneClass(word)
            var agreeShare = 0.0
            val beamAlts = LinkedHashMap<String, Double>()
            for (b in beams.indices) {
                val seg = beams[b].sentence.substring(i, end)
                val p = beamProbs[b]
                if (normalizeHomophoneClass(seg) == normWord) agreeShare += p
                beamAlts[seg] = (beamAlts[seg] ?: 0.0) + p
            }

            val stage1Slice = if (stage1Text.length == n) stage1Text.substring(i, end) else null
            val rewrittenByNeural = stage1Slice != null && stage1Slice != word
            val confidence = when {
                isUserLocked -> ChunkConfidence.LOCKED
                protectedLen >= 1 || isProtected -> ChunkConfidence.HIGH_CONFIDENCE
                agreeShare < 0.38 -> ChunkConfidence.LOW_CONFIDENCE
                rewrittenByNeural -> ChunkConfidence.MODEL_REWRITTEN
                else -> ChunkConfidence.HIGH_CONFIDENCE
            }

            // 合并丰富候选：GPT-2 Beam 备选 -> 191k 词库全量同音词 -> 单字拆解兜底（最多 28 项）
            val seen = LinkedHashSet<String>()
            val cands = ArrayList<CandidateOption>(28)
            fun pushCand(text: String, share: Int, recommended: Boolean = false) {
                if (text.isNotEmpty() && seen.add(text) && cands.size < 28) {
                    cands.add(CandidateOption(text, share, recommended))
                }
            }

            pushCand(word, (agreeShare * 100).toInt().coerceIn(50, 99), recommended = true)
            beamAlts.entries
                .sortedByDescending { it.value }
                .forEach { (altWord, prob) ->
                    pushCand(altWord, (prob * 100).toInt().coerceIn(5, 95))
                }
            store.lookupExact(canonicalKey).forEach { entry ->
                pushCand(entry.word, (75 - cands.size * 3).coerceAtLeast(8))
            }
            // 追加首音节高频单字（支持从词块直接改首字）
            if (spanLen >= 2) {
                store.lookupExact(aligned[i].fullPinyin).take(8).forEach { single ->
                    pushCand(single.word, 10)
                }
            }

            result.add(
                Chunk(
                    id = "nb_${rawRange.first}_${rawPiece}_${i}_$gen",
                    text = word,
                    rawPinyin = rawPiece,
                    rawRange = rawRange,
                    confidence = confidence,
                    isLocked = isUserLocked,
                    candidates = cands,
                    decodeGeneration = gen,
                    isNeuralRefined = true,
                    canonicalPinyin = canonicalKey
                )
            )
            i = end
        }
        return result
    }

    override fun lockChunkAndRedecodeRight(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        chosenText: String,
        options: EngineOptions
    ): DecodeResult {
        if (chunkIndex !in currentChunks.indices) {
            return DecodeResult(rawInput, currentChunks, null)
        }
        store.ensureLoaded()
        val target = currentChunks[chunkIndex]

        // 词库自学习：强记录用户主动点选的词及其前驱搭配
        store.recordUserWordSelection(chosenText, weight = 3)
        currentChunks.getOrNull(chunkIndex - 1)?.let { prev ->
            store.recordUserBigram(prev.text, chosenText, weight = 2)
        }
        toSpaceSeparatedPinyin(target.rawPinyin, options.pinyinScheme)?.let { pyKey ->
            if (chosenText.length in 2..6) {
                store.recordUserPhrase(pyKey, chosenText, weight = 2)
            }
        }

        val gen = genCounter.incrementAndGet()
        val updatedCandidates = buildList {
            add(CandidateOption(chosenText, share = 100, isModelRecommended = false))
            target.candidates.filter { it.text != chosenText }.forEach { add(it) }
        }
        val lockedChunk = target.copy(
            text = chosenText,
            confidence = ChunkConfidence.LOCKED,
            isLocked = true,
            candidates = updatedCandidates
        )

        val leftAndLocked = currentChunks.take(chunkIndex) + lockedChunk
        val rightOld = currentChunks.drop(chunkIndex + 1)
        if (rightOld.isEmpty()) {
            return DecodeResult(
                rawInput = rawInput,
                chunks = attachBoundaryFlags(leftAndLocked, options.pinyinScheme),
                redecodedFromIndex = null
            )
        }

        val rightStart = rightOld.first().rawRange.first
        val rightRaw = rightOld.joinToString("") { it.rawPinyin }
        val lockedSentencePrefix = leftAndLocked.joinToString("") { it.text }
        val fullContext = (options.contextBeforeCursor + lockedSentencePrefix).takeLast(24)

        val redecodedRight = decodeSegment(
            segment = rightRaw,
            baseOffset = rightStart,
            leftContextWord = chosenText,
            fullContextBefore = fullContext,
            options = options,
            gen = gen,
            allowNeuralRerank = false
        )

        val combined = attachBoundaryFlags(leftAndLocked + redecodedRight, options.pinyinScheme)
        return DecodeResult(
            rawInput = rawInput,
            chunks = combined,
            redecodedFromIndex = chunkIndex + 1
        )
    }

    override fun adjustChunkBoundary(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        direction: BoundaryDirection,
        options: EngineOptions
    ): BoundaryAdjustResult {
        if (chunkIndex !in currentChunks.indices) {
            return BoundaryAdjustResult(rawInput, currentChunks, 0, changed = false)
        }
        store.ensureLoaded()
        val gen = genCounter.incrementAndGet()

        return when (direction) {
            BoundaryDirection.MERGE_LEFT -> {
                if (chunkIndex <= 0) {
                    return BoundaryAdjustResult(rawInput, currentChunks, chunkIndex, changed = false)
                }
                val left = currentChunks[chunkIndex - 1]
                val curr = currentChunks[chunkIndex]
                val mergedRaw = left.rawPinyin + curr.rawPinyin
                val mergedRange = left.rawRange.first..curr.rawRange.last
                val prevWord = currentChunks.getOrNull(chunkIndex - 2)?.text

                val mergedChunk = decodeSingleForcedChunk(
                    rawPinyin = mergedRaw,
                    rawRange = mergedRange,
                    leftContextWord = prevWord,
                    options = options,
                    gen = gen
                )
                val newList = buildList {
                    addAll(currentChunks.take(chunkIndex - 1))
                    add(mergedChunk)
                    addAll(currentChunks.drop(chunkIndex + 1))
                }
                BoundaryAdjustResult(
                    rawInput = rawInput,
                    chunks = attachBoundaryFlags(newList, options.pinyinScheme),
                    focusedChunkIndex = chunkIndex - 1,
                    changed = true
                )
            }

            BoundaryDirection.SPLIT_RIGHT -> {
                val curr = currentChunks[chunkIndex]
                val splitPair = splitRawAtLastSyllable(curr.rawPinyin, options.pinyinScheme)
                    ?: return BoundaryAdjustResult(rawInput, currentChunks, chunkIndex, changed = false)

                val (leftRaw, rightRaw) = splitPair
                val splitAt = curr.rawRange.first + leftRaw.length
                val prevWord = currentChunks.getOrNull(chunkIndex - 1)?.text

                val leftChunk = decodeSingleForcedChunk(
                    rawPinyin = leftRaw,
                    rawRange = curr.rawRange.first until splitAt,
                    leftContextWord = prevWord,
                    options = options,
                    gen = gen
                )
                val rightChunk = decodeSingleForcedChunk(
                    rawPinyin = rightRaw,
                    rawRange = splitAt..curr.rawRange.last,
                    leftContextWord = leftChunk.text,
                    options = options,
                    gen = gen
                )

                val newList = buildList {
                    addAll(currentChunks.take(chunkIndex))
                    add(leftChunk)
                    add(rightChunk)
                    addAll(currentChunks.drop(chunkIndex + 1))
                }
                BoundaryAdjustResult(
                    rawInput = rawInput,
                    chunks = attachBoundaryFlags(newList, options.pinyinScheme),
                    focusedChunkIndex = chunkIndex,
                    changed = true
                )
            }
        }
    }

    override fun editChunkRawPinyin(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        newRawPinyin: String,
        options: EngineOptions
    ): RawPinyinEditResult {
        if (chunkIndex !in currentChunks.indices) {
            return RawPinyinEditResult(rawInput, currentChunks, 0)
        }
        store.ensureLoaded()
        val cleanPiece = sanitizeRawInput(newRawPinyin, options.pinyinScheme).filter { it != '\'' }
        val gen = genCounter.incrementAndGet()

        val prefixChunks = currentChunks.take(chunkIndex)
        val suffixChunks = currentChunks.drop(chunkIndex + 1)

        val rebuiltRaw = buildString {
            prefixChunks.forEach { append(it.rawPinyin) }
            append(cleanPiece)
            suffixChunks.forEach { append(it.rawPinyin) }
        }

        if (cleanPiece.isEmpty()) {
            val remaining = recomputeRanges(prefixChunks + suffixChunks)
            return RawPinyinEditResult(
                rawInput = rebuiltRaw,
                chunks = attachBoundaryFlags(remaining, options.pinyinScheme),
                focusedChunkIndex = (chunkIndex - 1).coerceIn(0, (remaining.lastIndex).coerceAtLeast(0))
            )
        }

        val prefixLen = prefixChunks.sumOf { it.rawPinyin.length }
        val leftContext = prefixChunks.lastOrNull()?.text
        val fullCtx = (options.contextBeforeCursor + prefixChunks.joinToString("") { it.text }).takeLast(24)
        val tailSegment = cleanPiece + suffixChunks.joinToString("") { it.rawPinyin }
        val redecodedTail = decodeSegment(
            segment = tailSegment,
            baseOffset = prefixLen,
            leftContextWord = leftContext,
            fullContextBefore = fullCtx,
            options = options,
            gen = gen,
            allowNeuralRerank = false
        )

        val combined = attachBoundaryFlags(prefixChunks + redecodedTail, options.pinyinScheme)
        return RawPinyinEditResult(
            rawInput = rebuiltRaw,
            chunks = combined,
            focusedChunkIndex = chunkIndex.coerceIn(0, (combined.lastIndex).coerceAtLeast(0))
        )
    }

    /**
     * 持久化词库自学习：整句上屏时，学习每个词块频率、相邻词对 Bigram，以及 2–4 字高频组合新词！
     * 使用方案感知的 `toSpaceSeparatedPinyin`，确保全拼及自然码/小鹤/微软/搜狗四套双拼均可准确学习自造词组。
     */
    override fun onCommitSentence(
        committedText: String,
        chunks: List<Chunk>,
        options: EngineOptions
    ) {
        if (chunks.isEmpty()) return
        if (chunks.size == 1 && store.hasCustomPhraseCode(chunks[0].rawPinyin.filter { it != '\'' })) {
            return
        }
        for (i in chunks.indices) {
            val c = chunks[i]
            if (c.text.length in 1..4) {
                store.recordUserWordSelection(c.text, weight = if (c.isLocked) 3 else 1)
            }
            if (i > 0) {
                val prev = chunks[i - 1]
                store.recordUserBigram(prev.text, c.text, weight = 1)
                // 当用户组合出 2~4 字新短语且含手动锁定词时，按当前全拼/双拼方案准确学入个人词库
                val combinedWord = prev.text + c.text
                if ((prev.isLocked || c.isLocked) && combinedWord.length in 2..4) {
                    val py1 = toSpaceSeparatedPinyin(prev.rawPinyin, options.pinyinScheme)
                    val py2 = toSpaceSeparatedPinyin(c.rawPinyin, options.pinyinScheme)
                    if (py1 != null && py2 != null) {
                        store.recordUserPhrase("$py1 $py2", combinedWord, weight = 1)
                    }
                }
            }
        }
    }

    override fun resetSession() = Unit

    // -------------------------------------------------------------------------
    // Stage-1 (Viterbi Beam) + Stage-2 (ggml TreeLM 神经网络重排)
    // -------------------------------------------------------------------------

    private fun decodeSegment(
        segment: String,
        baseOffset: Int,
        leftContextWord: String?,
        fullContextBefore: String,
        options: EngineOptions,
        gen: Long,
        allowNeuralRerank: Boolean
    ): List<Chunk> = decodeSegmentWithNeuralFlag(
        segment = segment,
        baseOffset = baseOffset,
        leftContextWord = leftContextWord,
        fullContextBefore = fullContextBefore,
        options = options,
        gen = gen,
        allowNeuralRerank = allowNeuralRerank
    ).first

    private fun decodeSegmentWithNeuralFlag(
        segment: String,
        baseOffset: Int,
        leftContextWord: String?,
        fullContextBefore: String,
        options: EngineOptions,
        gen: Long,
        allowNeuralRerank: Boolean
    ): Pair<List<Chunk>, Boolean> {
        if (segment.isEmpty()) return emptyList<Chunk>() to false

        val endBeams: List<BeamState> = if (options.pinyinScheme.isShuangpin) {
            val table = store.shuangpinTable(options.pinyinScheme)
            if (table != null) {
                val tokens = table.decodeStream(segment)
                val nodes = tokens.map { tok ->
                    SyllableNode(
                        rawText = tok.code,
                        rawRange = (baseOffset + tok.rawRange.first)..(baseOffset + tok.rawRange.last),
                        canonicalSyllables = tok.syllables,
                        isIncomplete = !tok.isComplete
                    )
                }
                solveViterbiBeamsOverNodes(nodes, leftContextWord, options)
            } else {
                solveQuanpinBeams(segment, baseOffset, leftContextWord, options)
            }
        } else {
            solveQuanpinBeams(segment, baseOffset, leftContextWord, options)
        }

        if (endBeams.isEmpty()) return emptyList<Chunk>() to false
        val sortedBeams = endBeams.sortedByDescending { it.score }

        val reranker = neuralReranker
        var scoredByNeural = false
        val (winningBeam, neuralRewritten, neuralMargin) = if (allowNeuralRerank &&
            reranker != null &&
            reranker.isReady &&
            sortedBeams.size >= 2
        ) {
            // 送入 Top-10 差异化完整候选句供 Qwen3 Large/Ultra 整句重排
            val res = rerankWithNeuralLm(sortedBeams.take(10), fullContextBefore, reranker)
            if (res != null) {
                scoredByNeural = true
                res
            } else {
                Triple(sortedBeams.first(), false, 10f)
            }
        } else {
            Triple(sortedBeams.first(), false, 10f)
        }

        val chunks = materializeChunksFromBeam(
            bestEnd = winningBeam,
            stage1TopEnd = sortedBeams.first(),
            neuralRewritten = neuralRewritten,
            neuralMargin = neuralMargin,
            options = options,
            gen = gen
        )
        return chunks to scoredByNeural
    }

    private fun rerankWithNeuralLm(
        beams: List<BeamState>,
        contextBefore: String,
        reranker: NeuralSentenceReranker
    ): Triple<BeamState, Boolean, Float>? {
        val sentences = beams.map { beamToSentence(it) }
        val distinctIndices = ArrayList<Int>(beams.size)
        val distinctSentences = ArrayList<String>(beams.size)
        val seen = HashSet<String>()
        for (i in sentences.indices) {
            if (sentences[i].isNotEmpty() && seen.add(sentences[i])) {
                distinctIndices.add(i)
                distinctSentences.add(sentences[i])
            }
        }
        if (distinctSentences.size < 2) {
            return null
        }

        // 缓存键包含当前活跃模型标识，切换 Qwen3 Large / Ultra 等模型后严格隔离缓存不复用旧分数
        val cacheKey = "${reranker.activeModelName}\u0000$contextBefore\u0000${distinctSentences.joinToString("\u0001")}"
        val lmScores = synchronized(neuralScoreCache) { neuralScoreCache[cacheKey] }
            ?: reranker.scoreCandidates(contextBefore, distinctSentences)?.also { fresh ->
                synchronized(neuralScoreCache) { neuralScoreCache[cacheKey] = fresh }
            }
            ?: return null

        // 融合神经语言模型对数似然与轻微的词典/用户先验（防止生僻字或乱拆）
        val stage1TopScore = beams[distinctIndices[0]].score
        var bestIdx = 0
        var bestCombined = Float.NEGATIVE_INFINITY
        var secondCombined = Float.NEGATIVE_INFINITY

        for (k in distinctIndices.indices) {
            val beam = beams[distinctIndices[k]]
            val lm = lmScores[k]
            if (lm < -1e8f) continue
            val priorDelta = (beam.score - stage1TopScore) * 0.008f
            val customBonus = beamProtectedCustomBonus(beam)
            val combined = lm + priorDelta + customBonus
            if (combined > bestCombined) {
                secondCombined = bestCombined
                bestCombined = combined
                bestIdx = k
            } else if (combined > secondCombined) {
                secondCombined = combined
            }
        }

        val winner = beams[distinctIndices[bestIdx]]
        val rewritten = bestIdx != 0
        val margin = if (secondCombined > -1e8f) (bestCombined - secondCombined) else 10f
        return Triple(winner, rewritten, margin)
    }

    private fun beamProtectedCustomBonus(end: BeamState): Float {
        var bonus = 0f
        var cur: BeamState? = end
        while (cur?.edge != null) {
            val e = cur.edge!!
            if (store.isProtectedCustomEntry(e.canonicalKey, e.word)) {
                bonus += 4.0f
            }
            cur = cur.prevState
        }
        return bonus
    }

    private fun beamToSentence(end: BeamState): String {
        val parts = ArrayList<String>()
        var cur: BeamState? = end
        while (cur?.edge != null) {
            parts.add(cur.edge!!.word)
            cur = cur.prevState
        }
        parts.reverse()
        return parts.joinToString("")
    }

    /**
     * 校准后的全拼 DAG Lattice Beam Search（保留 Top-12 多样化候选路径送入 Stage-2 GPT-2）。
     */
    private fun solveQuanpinBeams(
        segment: String,
        baseOffset: Int,
        leftContextWord: String?,
        options: EngineOptions
    ): List<BeamState> {
        val clean = segment.filter { it != '\'' }
        if (clean.isEmpty()) return emptyList()
        val n = segment.length

        val syllableSpans = Array(n) { ArrayList<Pair<Int, String>>(4) }
        for (i in 0 until n) {
            if (segment[i] == '\'') continue
            val maxSylLen = minOf(6, n - i)
            for (len in maxSylLen downTo 1) {
                val sub = segment.substring(i, i + len)
                if (sub.contains('\'')) continue
                val canonical = store.canonicalizeSyllable(sub)
                if (store.isValidSyllable(canonical)) {
                    syllableSpans[i].add((i + len) to canonical)
                }
            }
        }

        val beams = Array<MutableList<BeamState>>(n + 1) { ArrayList() }
        beams[0].add(BeamState(score = 0, lastWord = leftContextWord, prevState = null, edge = null))

        val maxBeamWidth = 14
        // 校准后的边界惩罚与多字奖励：避免冷门 3 字词（如「实用性」）粗暴压死高频「是用+星」
        val wordBoundaryPenalty = -42

        for (i in 0 until n) {
            if (beams[i].isEmpty()) continue

            if (segment[i] == '\'') {
                for (st in beams[i]) {
                    addToBeam(beams[i + 1], st, maxBeamWidth)
                }
                continue
            }

            val outgoingEdges = ArrayList<LatticeEdge>(28)

            // 英文词直出
            for (engLen in minOf(10, n - i) downTo 2) {
                val engSub = segment.substring(i, i + engLen)
                if (engSub.contains('\'')) continue
                val exactEng = store.lookupExact(engSub)
                if (exactEng.isNotEmpty() && exactEng.first().word.all { it.isLetter() && it.code < 128 }) {
                    outgoingEdges.add(
                        LatticeEdge(
                            startNode = i,
                            endNode = i + engLen,
                            word = exactEng.first().word,
                            score = exactEng.first().logScore + 35,
                            baseUnigramScore = exactEng.first().logScore,
                            candidates = exactEng,
                            rawRange = (baseOffset + i) until (baseOffset + i + engLen),
                            rawPinyin = engSub,
                            canonicalKey = engSub
                        )
                    )
                }
            }

            val maxWordDepth = maxOf(4, store.maxCustomSyllables)
            val pathSyllables = ArrayList<String>(maxWordDepth)
            fun dfs(pos: Int, depth: Int) {
                if (depth > 0) {
                    val pyKey = pathSyllables.joinToString(" ")
                    val entries = store.lookupExact(pyKey)
                    if (entries.isNotEmpty()) {
                        val rawPiece = segment.substring(i, pos)
                        val expandLimit = if (depth == 1) 4 else 3
                        // 克制的多字奖励，只给高频词适度加成，不再强行压制自然短词组合
                        val multiCharBonus = when (depth) {
                            1 -> 0
                            2 -> 16
                            3 -> 24
                            else -> 32 + (depth - 4) * 6
                        }
                        for (k in 0 until minOf(expandLimit, entries.size)) {
                            val e = entries[k]
                            outgoingEdges.add(
                                LatticeEdge(
                                    startNode = i,
                                    endNode = pos,
                                    word = e.word,
                                    score = e.logScore + multiCharBonus,
                                    baseUnigramScore = e.logScore,
                                    candidates = entries,
                                    rawRange = (baseOffset + i) until (baseOffset + pos),
                                    rawPinyin = rawPiece,
                                    canonicalKey = pyKey
                                )
                            )
                        }
                    }
                }
                if (depth >= maxWordDepth || pos >= n) return
                var nextPos = pos
                while (nextPos < n && segment[nextPos] == '\'') nextPos++
                if (nextPos >= n) return

                val spans = syllableSpans[nextPos]
                val branchCap = when {
                    depth < 2 -> 3
                    else -> 2
                }
                for (b in 0 until minOf(branchCap, spans.size)) {
                    val (endIdx, syl) = spans[b]
                    pathSyllables.add(syl)
                    dfs(endIdx, depth + 1)
                    pathSyllables.removeAt(pathSyllables.lastIndex)
                }
            }
            dfs(i, 0)

            // 简拼兜底
            if (outgoingEdges.isEmpty() || (i == 0 && n in 2..4)) {
                for (abbrLen in minOf(4, n - i) downTo 2) {
                    val sub = segment.substring(i, i + abbrLen)
                    if (sub.contains('\'')) continue
                    val abbrHits = store.lookupAbbreviation(sub)
                    if (abbrHits.isNotEmpty()) {
                        val top = abbrHits.first()
                        outgoingEdges.add(
                            LatticeEdge(
                                startNode = i,
                                endNode = i + abbrLen,
                                word = top.word,
                                score = top.logScore - 160,
                                baseUnigramScore = top.logScore,
                                candidates = abbrHits,
                                rawRange = (baseOffset + i) until (baseOffset + i + abbrLen),
                                rawPinyin = sub,
                                canonicalKey = sub
                            )
                        )
                    }
                }
            }

            if (outgoingEdges.isEmpty()) {
                val chStr = segment.substring(i, i + 1)
                val prefixHint = lookupPrefixSyllableHint(segment, i)
                val fallbackWord = prefixHint?.firstOrNull()?.word ?: chStr
                val fallbackCands = if (!prefixHint.isNullOrEmpty()) {
                    prefixHint + LexiconEntry(chStr, -900)
                } else {
                    listOf(LexiconEntry(chStr, -900))
                }
                outgoingEdges.add(
                    LatticeEdge(
                        startNode = i,
                        endNode = i + 1,
                        word = fallbackWord,
                        score = -680,
                        baseUnigramScore = -680,
                        candidates = fallbackCands,
                        rawRange = (baseOffset + i) until (baseOffset + i + 1),
                        rawPinyin = chStr,
                        canonicalKey = chStr,
                        isUnknown = true
                    )
                )
            }

            for (state in beams[i]) {
                for (edge in outgoingEdges) {
                    val bigram = store.bigramBoost(state.lastWord, edge.word)
                    val nextScore = state.score + edge.score + wordBoundaryPenalty + bigram
                    val nextState = BeamState(
                        score = nextScore,
                        lastWord = edge.word,
                        prevState = state,
                        edge = edge,
                        bigramApplied = bigram
                    )
                    addToBeam(beams[edge.endNode], nextState, maxBeamWidth)
                }
            }
        }

        return beams[n]
    }

    /**
     * 校准后的双拼 Viterbi Beam Search（输出 Top-14 候选路径供 Stage-2 神经网络重排）。
     */
    private fun solveViterbiBeamsOverNodes(
        nodes: List<SyllableNode>,
        leftContextWord: String?,
        options: EngineOptions
    ): List<BeamState> {
        val m = nodes.size
        if (m == 0) return emptyList()

        val beams = Array<MutableList<BeamState>>(m + 1) { ArrayList() }
        beams[0].add(BeamState(score = 0, lastWord = leftContextWord, prevState = null, edge = null))
        val maxBeamWidth = 14
        val wordBoundaryPenalty = -42

        for (i in 0 until m) {
            if (beams[i].isEmpty()) continue
            val outgoingEdges = ArrayList<LatticeEdge>(24)

            val maxSpan = minOf(maxOf(4, store.maxCustomSyllables), m - i)
            for (span in 1..maxSpan) {
                val subNodes = nodes.subList(i, i + span)
                val rawRange = subNodes.first().rawRange.first..subNodes.last().rawRange.last
                val rawPiece = subNodes.joinToString("") { it.rawText }

                if (subNodes.any { it.isIncomplete || it.canonicalSyllables.isEmpty() }) {
                    if (span == 1) {
                        val node = subNodes.first()
                        val previewCands = node.canonicalSyllables
                            .flatMap { store.lookupExact(it).take(2) }
                            .sortedByDescending { it.logScore }
                            .take(6)
                        val word = previewCands.firstOrNull()?.word ?: node.rawText
                        val cands = if (previewCands.isNotEmpty()) {
                            previewCands + LexiconEntry(node.rawText, -900)
                        } else {
                            listOf(LexiconEntry(node.rawText, -900))
                        }
                        outgoingEdges.add(
                            LatticeEdge(
                                startNode = i,
                                endNode = i + 1,
                                word = word,
                                score = -620,
                                baseUnigramScore = -620,
                                candidates = cands,
                                rawRange = rawRange,
                                rawPinyin = rawPiece,
                                canonicalKey = node.canonicalSyllables.firstOrNull() ?: rawPiece,
                                isUnknown = true
                            )
                        )
                    }
                    break
                }

                val syllableKeys = buildSyllableKeyCombinations(subNodes)
                val mergedEntries = LinkedHashMap<String, LexiconEntry>()
                for (pyKey in syllableKeys) {
                    val found = store.lookupExact(pyKey)
                    for (e in found) {
                        val existing = mergedEntries[e.word]
                        if (existing == null || e.logScore > existing.logScore) {
                            mergedEntries[e.word] = e
                        }
                    }
                }
                val sorted = mergedEntries.values.sortedByDescending { it.logScore }
                val primaryKey = syllableKeys.firstOrNull() ?: rawPiece

                if (sorted.isNotEmpty()) {
                    val expandLimit = if (span == 1) 4 else 3
                    val multiCharBonus = when (span) {
                        1 -> 0
                        2 -> 16
                        3 -> 24
                        else -> 32
                    }
                    for (k in 0 until minOf(expandLimit, sorted.size)) {
                        val e = sorted[k]
                        outgoingEdges.add(
                            LatticeEdge(
                                startNode = i,
                                endNode = i + span,
                                word = e.word,
                                score = e.logScore + multiCharBonus,
                                baseUnigramScore = e.logScore,
                                candidates = sorted,
                                rawRange = rawRange,
                                rawPinyin = rawPiece,
                                canonicalKey = primaryKey
                            )
                        )
                    }
                } else if (span == 1) {
                    outgoingEdges.add(
                        LatticeEdge(
                            startNode = i,
                            endNode = i + 1,
                            word = rawPiece,
                            score = -680,
                            baseUnigramScore = -680,
                            candidates = listOf(LexiconEntry(rawPiece, -900)),
                            rawRange = rawRange,
                            rawPinyin = rawPiece,
                            canonicalKey = primaryKey,
                            isUnknown = true
                        )
                    )
                }
            }

            for (state in beams[i]) {
                for (edge in outgoingEdges) {
                    val bigram = store.bigramBoost(state.lastWord, edge.word)
                    val nextScore = state.score + edge.score + wordBoundaryPenalty + bigram
                    val nextState = BeamState(
                        score = nextScore,
                        lastWord = edge.word,
                        prevState = state,
                        edge = edge,
                        bigramApplied = bigram
                    )
                    addToBeam(beams[edge.endNode], nextState, maxBeamWidth)
                }
            }
        }

        return beams[m]
    }

    private fun materializeChunksFromBeam(
        bestEnd: BeamState,
        stage1TopEnd: BeamState,
        neuralRewritten: Boolean,
        neuralMargin: Float,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        val steps = extractSteps(bestEnd)
        val stage1WordsByRange = extractSteps(stage1TopEnd)
            .associate { it.edge!!.rawRange to it.edge!!.word }

        return steps.mapIndexed { idx, step ->
            val edge = step.edge!!
            val sortedCands = edge.candidates
            val topUnigram = sortedCands.firstOrNull()
            val secondUnigram = sortedCands.getOrNull(1)
            val margin = if (topUnigram != null && secondUnigram != null) {
                topUnigram.logScore - secondUnigram.logScore
            } else {
                200
            }

            val flippedByNeural = neuralRewritten && stage1WordsByRange[edge.rawRange] != edge.word
            val confidence = when {
                edge.isUnknown -> ChunkConfidence.LOW_CONFIDENCE
                flippedByNeural -> ChunkConfidence.MODEL_REWRITTEN
                topUnigram != null && edge.word != topUnigram.word && step.bigramApplied > 0 ->
                    ChunkConfidence.MODEL_REWRITTEN
                neuralMargin < 0.85f && edge.word.length == 1 && sortedCands.size > 1 ->
                    ChunkConfidence.LOW_CONFIDENCE
                margin < 22 && step.bigramApplied < 60 && edge.word.length == 1 ->
                    ChunkConfidence.LOW_CONFIDENCE
                else -> ChunkConfidence.HIGH_CONFIDENCE
            }

            // 丰富的备选词列表：保留全部多字同音词 + 补充单字/首音节拆解候选项，杜绝只剩 1 个生僻词（如「洞箫」）的窘境
            val candidateOptions = buildRichCandidateList(edge, options)

            Chunk(
                id = "nv_${edge.rawRange.first}_${edge.rawPinyin}_${idx}_$gen",
                text = edge.word,
                rawPinyin = edge.rawPinyin,
                rawRange = edge.rawRange,
                confidence = confidence,
                isLocked = false,
                candidates = candidateOptions,
                decodeGeneration = gen,
                canonicalPinyin = edge.canonicalKey
            )
        }
    }

    private fun buildRichCandidateList(edge: LatticeEdge, options: EngineOptions): List<CandidateOption> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<CandidateOption>(28)

        fun addOpt(word: String, share: Int, recommended: Boolean = false) {
            if (word.isNotEmpty() && seen.add(word) && result.size < 28) {
                result.add(CandidateOption(text = word, share = share, isModelRecommended = recommended))
            }
        }

        addOpt(edge.word, 95, recommended = true)
        for (entry in edge.candidates) {
            addOpt(entry.word, (82 - result.size * 3).coerceAtLeast(10))
        }

        // 若多字词候选仍较少，补充首尾单字组合与单字高频备选，保证二级选词绝不匮乏
        if (result.size < 12 && edge.canonicalKey.contains(' ')) {
            val syls = edge.canonicalKey.split(' ')
            if (syls.size == 2) {
                val c1 = store.lookupExact(syls[0]).take(5)
                val c2 = store.lookupExact(syls[1]).take(5)
                for (a in c1) {
                    for (b in c2.take(3)) {
                        addOpt(a.word + b.word, 25)
                        if (result.size >= 18) break
                    }
                    if (result.size >= 18) break
                }
            }
            for (single in store.lookupExact(syls.first()).take(8)) {
                addOpt(single.word, 12)
            }
        }
        return result
    }

    private fun extractSteps(end: BeamState): List<BeamState> {
        val steps = ArrayList<BeamState>()
        var cur: BeamState? = end
        while (cur?.edge != null) {
            steps.add(cur)
            cur = cur.prevState
        }
        steps.reverse()
        return steps
    }

    private fun decodeSingleForcedChunk(
        rawPinyin: String,
        rawRange: IntRange,
        leftContextWord: String?,
        options: EngineOptions,
        gen: Long
    ): Chunk {
        val spaceKey = toSpaceSeparatedPinyin(rawPinyin, options.pinyinScheme)
        val exact = if (spaceKey != null) store.lookupExact(spaceKey) else emptyList()
        if (exact.isNotEmpty()) {
            val best = exact.maxByOrNull { it.logScore + store.bigramBoost(leftContextWord, it.word) } ?: exact.first()
            val edge = LatticeEdge(
                startNode = 0,
                endNode = 1,
                word = best.word,
                score = best.logScore,
                baseUnigramScore = best.logScore,
                candidates = exact,
                rawRange = rawRange,
                rawPinyin = rawPinyin,
                canonicalKey = spaceKey ?: rawPinyin
            )
            return Chunk(
                id = "nv_f_${rawRange.first}_${rawPinyin}_$gen",
                text = best.word,
                rawPinyin = rawPinyin,
                rawRange = rawRange,
                confidence = ChunkConfidence.MODEL_REWRITTEN,
                isLocked = false,
                candidates = buildRichCandidateList(edge, options),
                decodeGeneration = gen,
                canonicalPinyin = spaceKey
            )
        }

        val subChunks = decodeSegment(
            rawPinyin,
            rawRange.first,
            leftContextWord,
            leftContextWord.orEmpty(),
            options,
            gen,
            allowNeuralRerank = false
        )
        val mergedText = subChunks.joinToString("") { it.text }.ifEmpty { rawPinyin }
        val mergedCands = buildList {
            add(CandidateOption(mergedText, 90, true))
            subChunks.firstOrNull()?.candidates?.take(8)?.forEach {
                if (it.text != mergedText) add(it)
            }
        }
        val mergedCanonical = subChunks
            .takeIf { list -> list.isNotEmpty() && list.all { !it.canonicalPinyin.isNullOrBlank() } }
            ?.joinToString(" ") { it.canonicalPinyin!! }
        return Chunk(
            id = "nv_fm_${rawRange.first}_${rawPinyin}_$gen",
            text = mergedText,
            rawPinyin = rawPinyin,
            rawRange = rawRange,
            confidence = ChunkConfidence.MODEL_REWRITTEN,
            isLocked = false,
            candidates = mergedCands,
            decodeGeneration = gen,
            canonicalPinyin = mergedCanonical
        )
    }

    // -------------------------------------------------------------------------
    // 辅助函数
    // -------------------------------------------------------------------------

    private fun lookupPrefixSyllableHint(segment: String, pos: Int): List<LexiconEntry>? {
        val ch = segment[pos]
        if (ch !in 'a'..'z') return null
        val common = when (ch) {
            'w' -> "wo"; 'n' -> "ni"; 't' -> "ta"; 'd' -> "de"; 's' -> "shi"
            'z' -> "zhe"; 'b' -> "bu"; 'y' -> "yi"; 'l' -> "le"; 'j' -> "jiu"
            'h' -> "he"; 'g' -> "ge"; 'k' -> "ke"; 'm' -> "mei"; 'q' -> "qu"
            'x' -> "xiang"; 'r' -> "ren"; 'c' -> "cong"; 'f' -> "fa"; 'p' -> "ping"
            else -> ch.toString()
        }
        return store.lookupExact(common).take(4).ifEmpty { null }
    }

    private fun buildSyllableKeyCombinations(nodes: List<SyllableNode>): List<String> {
        var acc = listOf("")
        for (node in nodes) {
            val next = ArrayList<String>(acc.size * node.canonicalSyllables.size)
            for (prefix in acc) {
                for (syl in node.canonicalSyllables.take(2)) {
                    next.add(if (prefix.isEmpty()) syl else "$prefix $syl")
                }
            }
            acc = next
            if (acc.size > 6) acc = acc.take(6)
        }
        return acc
    }

    private fun addToBeam(beam: MutableList<BeamState>, candidate: BeamState, maxWidth: Int) {
        // 保留不同前驱句子多样性，仅当末词与整句都相同时去重
        val existingIdx = beam.indexOfFirst { it.lastWord == candidate.lastWord && it.prevState?.lastWord == candidate.prevState?.lastWord }
        if (existingIdx >= 0) {
            if (candidate.score > beam[existingIdx].score) {
                beam[existingIdx] = candidate
            }
            return
        }
        if (beam.size < maxWidth) {
            beam.add(candidate)
        } else {
            var minIdx = 0
            for (k in 1 until beam.size) {
                if (beam[k].score < beam[minIdx].score) minIdx = k
            }
            if (candidate.score > beam[minIdx].score) {
                beam[minIdx] = candidate
            }
        }
    }

    private fun inferCanonicalPinyin(raw: String): String? {
        val syls = splitQuanpinRaw(raw)
        return if (syls.isNotEmpty() && syls.all { store.isValidSyllable(it) }) syls.joinToString(" ") else null
    }

    private fun toSpaceSeparatedPinyin(raw: String, scheme: PinyinScheme): String? {
        if (scheme.isShuangpin) {
            val table = store.shuangpinTable(scheme) ?: return null
            val tokens = table.decodeStream(raw)
            if (tokens.isEmpty() || tokens.any { !it.isComplete || it.syllables.isEmpty() }) return null
            return tokens.joinToString(" ") { it.syllables.first() }
        }
        val syls = splitQuanpinRaw(raw)
        return if (syls.isEmpty()) null else syls.joinToString(" ")
    }

    private fun splitRawAtLastSyllable(raw: String, scheme: PinyinScheme): Pair<String, String>? {
        if (scheme.isShuangpin) {
            if (raw.length < 4) return null
            val cut = if (raw.length % 2 == 0) raw.length - 2 else raw.length - 1
            if (cut <= 0 || cut >= raw.length) return null
            return raw.substring(0, cut) to raw.substring(cut)
        }
        val syls = splitQuanpinRaw(raw)
        if (syls.size < 2) return null
        val left = syls.dropLast(1).joinToString("")
        val right = syls.last()
        return left to right
    }

    private fun splitQuanpinRaw(raw: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < raw.length) {
            var matched: String? = null
            for (len in minOf(6, raw.length - i) downTo 1) {
                val sub = raw.substring(i, i + len)
                if (store.isValidSyllable(sub)) {
                    matched = sub
                    break
                }
            }
            if (matched != null) {
                out.add(matched)
                i += matched.length
            } else {
                out.add(raw.substring(i, i + 1))
                i += 1
            }
        }
        return out
    }

    /**
     * 按解码器记录下来的规范切分把原始字母流还原成逐音节片段。
     * 只接受与记录完全一致的切分，避免用贪心最长匹配重新解释 `xian`、`fangan` 这类歧义串。
     *
     * @return 返回 `(原始音节片段, 规范音节)`；记录缺失或与原始字母不匹配时返回 null。
     */
    private fun splitQuanpinByCanonical(
        raw: String,
        canonicalPinyin: String?
    ): Pair<List<String>, List<String>>? {
        val canonical = canonicalPinyin?.trim()?.split(' ')?.filter { it.isNotEmpty() } ?: return null
        if (canonical.isEmpty() || canonical.sumOf { it.length } != raw.length) return null
        val rawSyllables = ArrayList<String>(canonical.size)
        var cursor = 0
        for (syllable in canonical) {
            val piece = raw.substring(cursor, cursor + syllable.length)
            if (store.canonicalizeSyllable(piece) != syllable) return null
            rawSyllables.add(piece)
            cursor += syllable.length
        }
        return rawSyllables to canonical
    }

    private fun attachBoundaryFlags(chunks: List<Chunk>, scheme: PinyinScheme): List<Chunk> {
        return chunks.mapIndexed { idx, chunk ->
            val canMergeLeft = idx > 0 && !chunks[idx - 1].isLocked
            val canSplitRight = splitRawAtLastSyllable(chunk.rawPinyin, scheme) != null
            chunk.copy(canMergeLeft = canMergeLeft, canSplitRight = canSplitRight)
        }
    }

    private fun recomputeRanges(chunks: List<Chunk>): List<Chunk> {
        var offset = 0
        return chunks.map { c ->
            val r = offset until (offset + c.rawPinyin.length)
            offset += c.rawPinyin.length
            c.copy(rawRange = r)
        }
    }

    private fun chunkSyllableCount(chunk: Chunk, scheme: PinyinScheme): Int {
        chunk.canonicalPinyin?.takeIf { it.isNotBlank() }?.let { return it.count { ch -> ch == ' ' } + 1 }
        if (chunk.text.isNotEmpty() && chunk.text.all { it.code in 0x4E00..0x9FFF }) {
            return chunk.text.length
        }
        return if (scheme.isShuangpin) {
            ((chunk.rawPinyin.length + 1) / 2).coerceAtLeast(1)
        } else {
            splitQuanpinRaw(chunk.rawPinyin).size.coerceAtLeast(1)
        }
    }

    private fun extractLastWordFromContext(contextBefore: String): String? {
        val trimmed = contextBefore.trimEnd()
        if (trimmed.isEmpty()) return null
        return trimmed.takeLast(minOf(2, trimmed.length))
    }
}
