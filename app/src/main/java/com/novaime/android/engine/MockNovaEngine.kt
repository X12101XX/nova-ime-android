package com.novaime.android.engine

import com.novaime.android.model.CandidateOption
import com.novaime.android.model.Chunk
import com.novaime.android.model.ChunkConfidence
import java.util.concurrent.atomic.AtomicLong

/**
 * 可直接运行、覆盖全交互场景的 Mock 引擎实现。
 *
 * 内置 5 组高质量中文整句测试语料（并支持增量逐字打字 + 通用全拼词典回退）：
 * 1. `woxiangqubeijingkanxiangshanfengye`：长句溢出 + 存疑词块 + 锁选「北京」联动重算右侧为「看·香山·枫叶」
 * 2. `womenmingtianqukandianyinghaishiquchihuoguo`：超长句左溢出提示 + 锁选「电影」vs「电音」分支语义重算 + 防跳动验收
 * 3. `xingyusurufa`：漏按声母 `h` 错键场景（`su` -> 改原始拼音为 `shu` 后实时重解码为「星语·输入法」）
 * 4. `fanganzhendehenhao`：分词边界歧义场景（`反|感` -> 点击「感」左并一字为「方案」，再可右拆一字）
 * 5. `novajintiankaishiceshi`：中英混输 + 多音/同音存疑纠错（「Nova·今天·开始·册室」-> 改「测试」）
 */
class MockNovaEngine : NovaEngineBridge {

    override val engineName: String = "Nova Mock Engine v1"

    private val generationCounter = AtomicLong(1L)

    /** 演示语料元数据，供测试沙盒一键注入测试。 */
    data class DemoCorpus(
        val id: String,
        val title: String,
        val pinyin: String,
        val hint: String
    )

    companion object {
        val DEMO_CORPORA: List<DemoCorpus> = listOf(
            DemoCorpus(
                id = "beijing_maple",
                title = "长句锁词联动重算",
                pinyin = "woxiangqubeijingkanxiangshanfengye",
                hint = "点「背景」改「北京」→ 右侧自动重算为「看·香山·枫叶」，同时验证左溢出提示"
            ),
            DemoCorpus(
                id = "movie_hotpot",
                title = "超长句分支重算与防跳动",
                pinyin = "womenmingtianqukandianyinghaishiquchihuoguo",
                hint = "改「典影」为「电影」或「电音」→ 右侧按上下文分支重算且左侧不跳动"
            ),
            DemoCorpus(
                id = "typo_pinyin_edit",
                title = "错键漏声母原位改拼音",
                pinyin = "xingyusurufa",
                hint = "点「速」→ 再点左侧原词胶囊进入原位拼音编辑，把 su 改为 shu 触发重解码"
            ),
            DemoCorpus(
                id = "boundary_merge_split",
                title = "分词边界左并/右拆",
                pinyin = "fanganzhendehenhao",
                hint = "点「感」→ 点击「←+」左并一字合为「方案」，再点击「-→」可右拆回双块"
            ),
            DemoCorpus(
                id = "mixed_nova",
                title = "中英混输与同音纠错",
                pinyin = "novajintiankaishiceshi",
                hint = "中英混输「Nova今天开始册室」，点选「测试」锁定后按空格一键整句上屏"
            )
        )
    }

    override fun decodeSentence(
        rawInput: String,
        previousChunks: List<Chunk>,
        options: EngineOptions
    ): DecodeResult {
        val clean = rawInput.lowercase().filter { it in 'a'..'z' || it == '\'' }
        if (clean.isEmpty()) {
            return DecodeResult(rawInput = "", chunks = emptyList(), redecodedFromIndex = null)
        }

        val gen = generationCounter.incrementAndGet()

        // 1. 优先匹配内置 5 组完整或前缀语料，确保逐字敲击与一键注入都能流畅呈现四态效果
        val scripted = matchScriptedScenario(clean, previousChunks, options, gen)
        if (scripted != null) {
            return DecodeResult(rawInput = clean, chunks = attachBoundaryFlags(scripted), redecodedFromIndex = null)
        }

        // 2. 通用全拼切分与词典解码回退（保留左侧已锁定词块）
        val generic = decodeGeneric(clean, previousChunks, options, gen)
        return DecodeResult(rawInput = clean, chunks = attachBoundaryFlags(generic), redecodedFromIndex = null)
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
        val gen = generationCounter.incrementAndGet()
        val target = currentChunks[chunkIndex]

        // 将当前词块标记为 LOCKED，同时把选中项置顶到备选列表便于再次审视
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
                chunks = attachBoundaryFlags(leftAndLocked),
                redecodedFromIndex = null
            )
        }

        // 检查是否存在针对「锁词后右侧语义联动重算」的规则
        val redecodedRight = redecodeRightWithContext(
            rawInput = rawInput,
            lockedPrefix = leftAndLocked,
            lockedChunk = lockedChunk,
            oldRightChunks = rightOld,
            options = options,
            gen = gen
        )

        val combined = attachBoundaryFlags(leftAndLocked + redecodedRight)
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
            return BoundaryAdjustResult(rawInput, currentChunks, chunkIndex.coerceAtLeast(0), changed = false)
        }
        val gen = generationCounter.incrementAndGet()

        return when (direction) {
            BoundaryDirection.MERGE_LEFT -> {
                if (chunkIndex <= 0) {
                    return BoundaryAdjustResult(rawInput, currentChunks, chunkIndex, changed = false)
                }
                val left = currentChunks[chunkIndex - 1]
                val curr = currentChunks[chunkIndex]
                val mergedPinyin = left.rawPinyin + curr.rawPinyin
                val mergedRange = left.rawRange.first..curr.rawRange.last
                val mergedChunk = buildChunkForPinyin(
                    pinyin = mergedPinyin,
                    rawRange = mergedRange,
                    options = options,
                    gen = gen,
                    preferModelRewritten = true
                )

                val newList = buildList {
                    addAll(currentChunks.take(chunkIndex - 1))
                    add(mergedChunk)
                    addAll(currentChunks.drop(chunkIndex + 1))
                }
                BoundaryAdjustResult(
                    rawInput = rawInput,
                    chunks = attachBoundaryFlags(newList),
                    focusedChunkIndex = chunkIndex - 1,
                    changed = true
                )
            }

            BoundaryDirection.SPLIT_RIGHT -> {
                val curr = currentChunks[chunkIndex]
                val syllables = splitIntoSyllables(curr.rawPinyin)
                if (syllables.size < 2) {
                    return BoundaryAdjustResult(rawInput, currentChunks, chunkIndex, changed = false)
                }
                // 拆出最右侧一个音节（右拆一字）
                val leftPinyin = syllables.dropLast(1).joinToString("")
                val rightPinyin = syllables.last()
                val splitAt = curr.rawRange.first + leftPinyin.length

                val leftChunk = buildChunkForPinyin(
                    pinyin = leftPinyin,
                    rawRange = curr.rawRange.first until splitAt,
                    options = options,
                    gen = gen,
                    preferModelRewritten = false
                )
                val rightChunk = buildChunkForPinyin(
                    pinyin = rightPinyin,
                    rawRange = splitAt..curr.rawRange.last,
                    options = options,
                    gen = gen,
                    preferModelRewritten = false
                )

                val newList = buildList {
                    addAll(currentChunks.take(chunkIndex))
                    add(leftChunk)
                    add(rightChunk)
                    addAll(currentChunks.drop(chunkIndex + 1))
                }
                BoundaryAdjustResult(
                    rawInput = rawInput,
                    chunks = attachBoundaryFlags(newList),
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
        val cleanPiece = newRawPinyin.lowercase().filter { it in 'a'..'z' }
        val gen = generationCounter.incrementAndGet()

        val prefixChunks = currentChunks.take(chunkIndex)
        val suffixChunks = currentChunks.drop(chunkIndex + 1)

        val rebuiltRaw = buildString {
            prefixChunks.forEach { append(it.rawPinyin) }
            append(cleanPiece)
            suffixChunks.forEach { append(it.rawPinyin) }
        }

        // 特殊联动：如果修正后的完整 rawInput 恰好命中「星语输入法」纠错闭环（xingyusurufa -> xingyushurufa）
        if (rebuiltRaw == "xingyushurufa" || rebuiltRaw.startsWith("xingyushurufa")) {
            val decoded = decodeSentence(rebuiltRaw, prefixChunks, options)
            val nextFocus = chunkIndex.coerceIn(0, (decoded.chunks.lastIndex).coerceAtLeast(0))
            return RawPinyinEditResult(
                rawInput = decoded.rawInput,
                chunks = decoded.chunks,
                focusedChunkIndex = nextFocus
            )
        }

        // 如果删空了当前词块拼音，则移除该词块并重排索引范围
        if (cleanPiece.isEmpty()) {
            val remaining = recomputeRawRanges(prefixChunks + suffixChunks)
            val nextFocus = (chunkIndex - 1).coerceIn(0, (remaining.lastIndex).coerceAtLeast(0))
            return RawPinyinEditResult(
                rawInput = rebuiltRaw,
                chunks = attachBoundaryFlags(remaining),
                focusedChunkIndex = nextFocus
            )
        }

        // 局部重解码当前词块 + 右侧未锁定词块
        val prefixLen = prefixChunks.sumOf { it.rawPinyin.length }
        val editedChunk = buildChunkForPinyin(
            pinyin = cleanPiece,
            rawRange = prefixLen until (prefixLen + cleanPiece.length),
            options = options,
            gen = gen,
            preferModelRewritten = true
        )

        val rightRaw = suffixChunks.joinToString("") { it.rawPinyin }
        val rightStart = prefixLen + cleanPiece.length
        val redecodedSuffix = if (rightRaw.isEmpty()) {
            emptyList()
        } else {
            decodeSegmentGeneric(rightRaw, rightStart, options, gen)
        }

        val combined = attachBoundaryFlags(prefixChunks + editedChunk + redecodedSuffix)
        return RawPinyinEditResult(
            rawInput = rebuiltRaw,
            chunks = combined,
            focusedChunkIndex = chunkIndex.coerceIn(0, combined.lastIndex)
        )
    }

    override fun resetSession() {
        // 无状态 mock，重置代次留作平滑演进
    }

    // -------------------------------------------------------------------------
    // 内置 5 组场景解码逻辑
    // -------------------------------------------------------------------------

    private fun matchScriptedScenario(
        clean: String,
        previousChunks: List<Chunk>,
        options: EngineOptions,
        gen: Long
    ): List<Chunk>? {
        val lockedByPinyin = previousChunks.filter { it.isLocked }.associate { it.rawRange to it }

        // 场景 1：我去北京看香山枫叶（长句 + 锁词重算 + 左侧溢出存疑）
        val s1 = "woxiangqubeijingkanxiangshanfengye"
        if (s1.startsWith(clean) && clean.length >= 2) {
            val template = listOf(
                ScriptChunk("wo", "我", ChunkConfidence.HIGH_CONFIDENCE, listOf("我", "握", "窝")),
                ScriptChunk("xiangqu", "想去", ChunkConfidence.HIGH_CONFIDENCE, listOf("想去", "乡区", "相去")),
                ScriptChunk("beijing", "背景", ChunkConfidence.LOW_CONFIDENCE, listOf("北京", "背景", "北境", "倍增")),
                ScriptChunk("kan", "看", ChunkConfidence.HIGH_CONFIDENCE, listOf("看", "刊", "砍")),
                ScriptChunk("xiangshan", "向善", ChunkConfidence.MODEL_REWRITTEN, listOf("香山", "向善", "象山", "相商")),
                ScriptChunk("fengye", "风云", ChunkConfidence.LOW_CONFIDENCE, listOf("枫叶", "风云", "风叶", "丰业"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        // 场景 2：我们明天去看电影还是去吃火锅（超长句 + 分支语义重算）
        val s2 = "womenmingtianqukandianyinghaishiquchihuoguo"
        if (s2.startsWith(clean) && clean.length >= 2) {
            val template = listOf(
                ScriptChunk("women", "我们", ChunkConfidence.HIGH_CONFIDENCE, listOf("我们", "握门")),
                ScriptChunk("mingtian", "明天", ChunkConfidence.HIGH_CONFIDENCE, listOf("明天", "名田")),
                ScriptChunk("qukan", "去看", ChunkConfidence.HIGH_CONFIDENCE, listOf("去看", "期刊", "驱赶")),
                ScriptChunk("dianying", "典影", ChunkConfidence.LOW_CONFIDENCE, listOf("电影", "电音", "点映", "典影")),
                ScriptChunk("haishi", "还是", ChunkConfidence.HIGH_CONFIDENCE, listOf("还是", "海事", "孩儿")),
                ScriptChunk("quchi", "去吃", ChunkConfidence.MODEL_REWRITTEN, listOf("去吃", "去听", "驱驰")),
                ScriptChunk("huoguo", "火锅", ChunkConfidence.HIGH_CONFIDENCE, listOf("火锅", "祸国", "货果"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        // 场景 3A：星语输入法错键（漏按 h：xingyusurufa）
        val s3Typo = "xingyusurufa"
        if (s3Typo.startsWith(clean) && clean.length >= 4) {
            val template = listOf(
                ScriptChunk("xingyu", "星语", ChunkConfidence.MODEL_REWRITTEN, listOf("星语", "星宇", "幸运", "兴业")),
                ScriptChunk("su", "速", ChunkConfidence.LOW_CONFIDENCE, listOf("速", "苏", "素", "输")),
                ScriptChunk("rufa", "入法", ChunkConfidence.LOW_CONFIDENCE, listOf("入法", "如法", "儒法"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        // 场景 3B：修正声母后的星语输入法（xingyushurufa / xingyushurufahenhaoyong）
        val s3Fixed = "xingyushurufahenhaoyong"
        if (s3Fixed.startsWith(clean) && clean.length >= 6) {
            val template = listOf(
                ScriptChunk("xingyu", "星语", ChunkConfidence.HIGH_CONFIDENCE, listOf("星语", "星宇", "星雨")),
                ScriptChunk("shurufa", "输入法", ChunkConfidence.MODEL_REWRITTEN, listOf("输入法", "输入", "树如发")),
                ScriptChunk("henhaoyong", "很好用", ChunkConfidence.HIGH_CONFIDENCE, listOf("很好用", "很好", "很号用"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        // 场景 4：分词边界歧义（fanganzhendehenhao -> 默认故意拆为 fan|gan 供测试「左并一字」）
        val s4 = "fanganzhendehenhao"
        if (s4.startsWith(clean) && clean.length >= 3) {
            val template = listOf(
                ScriptChunk("fan", "反", ChunkConfidence.LOW_CONFIDENCE, listOf("反", "翻", "饭", "烦")),
                ScriptChunk("gan", "感", ChunkConfidence.LOW_CONFIDENCE, listOf("感", "干", "敢", "赶")),
                ScriptChunk("zhende", "真的", ChunkConfidence.HIGH_CONFIDENCE, listOf("真的", "震得", "针的")),
                ScriptChunk("henhao", "很好", ChunkConfidence.HIGH_CONFIDENCE, listOf("很好", "狠好", "痕号"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        // 场景 5：中英混输 + 同音纠错（novajintiankaishiceshi）
        val s5 = "novajintiankaishiceshi"
        if (s5.startsWith(clean) && clean.length >= 4) {
            val template = listOf(
                ScriptChunk("nova", "Nova", ChunkConfidence.MODEL_REWRITTEN, listOf("Nova", "nova", "诺瓦")),
                ScriptChunk("jintian", "今天", ChunkConfidence.HIGH_CONFIDENCE, listOf("今天", "金田", "津贴")),
                ScriptChunk("kaishi", "开始", ChunkConfidence.HIGH_CONFIDENCE, listOf("开始", "开市", "楷式")),
                ScriptChunk("ceshi", "册室", ChunkConfidence.LOW_CONFIDENCE, listOf("测试", "册室", "侧室", "策士"))
            )
            return materializeScriptedPrefix(clean, template, lockedByPinyin, options, gen)
        }

        return null
    }

    private data class ScriptChunk(
        val pinyin: String,
        val text: String,
        val confidence: ChunkConfidence,
        val candidates: List<String>
    )

    private fun materializeScriptedPrefix(
        clean: String,
        template: List<ScriptChunk>,
        lockedByRange: Map<IntRange, Chunk>,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        val result = mutableListOf<Chunk>()
        var offset = 0
        for (item in template) {
            if (offset >= clean.length) break
            val remaining = clean.substring(offset)
            if (remaining.startsWith(item.pinyin)) {
                val range = offset until (offset + item.pinyin.length)
                val existingLocked = lockedByRange[range]
                if (existingLocked != null) {
                    result.add(existingLocked)
                } else {
                    result.add(
                        Chunk(
                            id = "sc_${range.first}_${item.pinyin}",
                            text = item.text,
                            rawPinyin = item.pinyin,
                            rawRange = range,
                            confidence = item.confidence,
                            isLocked = false,
                            candidates = item.candidates.mapIndexed { idx, w ->
                                CandidateOption(
                                    text = w,
                                    share = (82 - idx * 18).coerceAtLeast(8),
                                    isModelRecommended = idx == 0
                                )
                            },
                            decodeGeneration = gen
                        )
                    )
                }
                offset += item.pinyin.length
            } else {
                // 尚未打完当前模板词块的最后几个字母：作为局部未完成音节展示
                val partialRange = offset until clean.length
                result.add(
                    buildChunkForPinyin(
                        pinyin = remaining,
                        rawRange = partialRange,
                        options = options,
                        gen = gen,
                        preferModelRewritten = false
                    )
                )
                offset = clean.length
                break
            }
        }
        return result
    }

    /**
     * 核心模拟：锁定句中某词块后，**仅对其右侧词块结合新语义上下文重新解码**。
     */
    private fun redecodeRightWithContext(
        rawInput: String,
        lockedPrefix: List<Chunk>,
        lockedChunk: Chunk,
        oldRightChunks: List<Chunk>,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        // 规则 1：场景 1 中将「背景」锁选为「北京」-> 右侧「向善/风云」重算为「香山/枫叶」
        if (lockedChunk.rawPinyin == "beijing") {
            return when (lockedChunk.text) {
                "北京" -> oldRightChunks.map { c ->
                    when (c.rawPinyin) {
                        "kan" -> c.copy(
                            text = "看",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            decodeGeneration = gen
                        )
                        "xiangshan" -> c.copy(
                            text = "香山",
                            confidence = ChunkConfidence.MODEL_REWRITTEN,
                            candidates = listOf(
                                CandidateOption("香山", 94, true),
                                CandidateOption("向善", 20),
                                CandidateOption("象山", 12),
                                CandidateOption("相商", 8)
                            ),
                            decodeGeneration = gen
                        )
                        "fengye" -> c.copy(
                            text = "枫叶",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            candidates = listOf(
                                CandidateOption("枫叶", 96, true),
                                CandidateOption("风云", 15),
                                CandidateOption("风叶", 9)
                            ),
                            decodeGeneration = gen
                        )
                        else -> c.copy(decodeGeneration = gen)
                    }
                }
                "北境" -> oldRightChunks.map { c ->
                    when (c.rawPinyin) {
                        "xiangshan" -> c.copy(
                            text = "雪山",
                            confidence = ChunkConfidence.MODEL_REWRITTEN,
                            candidates = listOf(
                                CandidateOption("雪山", 75, true),
                                CandidateOption("香山", 45),
                                CandidateOption("向善", 15)
                            ),
                            decodeGeneration = gen
                        )
                        "fengye" -> c.copy(
                            text = "风雪",
                            confidence = ChunkConfidence.MODEL_REWRITTEN,
                            candidates = listOf(
                                CandidateOption("风雪", 72, true),
                                CandidateOption("枫叶", 40),
                                CandidateOption("风云", 25)
                            ),
                            decodeGeneration = gen
                        )
                        else -> c.copy(decodeGeneration = gen)
                    }
                }
                else -> oldRightChunks.map { it.copy(decodeGeneration = gen) }
            }
        }

        // 规则 2：场景 2 中将「典影」锁选为「电影」或「电音」-> 右侧按分支重算
        if (lockedChunk.rawPinyin == "dianying") {
            return when (lockedChunk.text) {
                "电影" -> oldRightChunks.map { c ->
                    when (c.rawPinyin) {
                        "haishi" -> c.copy(
                            text = "还是",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            decodeGeneration = gen
                        )
                        "quchi" -> c.copy(
                            text = "去吃",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            candidates = listOf(
                                CandidateOption("去吃", 95, true),
                                CandidateOption("驱驰", 10)
                            ),
                            decodeGeneration = gen
                        )
                        "huoguo" -> c.copy(
                            text = "火锅",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            decodeGeneration = gen
                        )
                        else -> c.copy(decodeGeneration = gen)
                    }
                }
                "电音" -> oldRightChunks.map { c ->
                    when (c.rawPinyin) {
                        "haishi" -> c.copy(
                            text = "还是",
                            confidence = ChunkConfidence.HIGH_CONFIDENCE,
                            decodeGeneration = gen
                        )
                        "quchi" -> c.copy(
                            text = "去听",
                            confidence = ChunkConfidence.MODEL_REWRITTEN,
                            candidates = listOf(
                                CandidateOption("去听", 88, true),
                                CandidateOption("去吃", 42),
                                CandidateOption("驱驰", 8)
                            ),
                            decodeGeneration = gen
                        )
                        "huoguo" -> c.copy(
                            text = "现场",
                            confidence = ChunkConfidence.MODEL_REWRITTEN,
                            candidates = listOf(
                                CandidateOption("现场", 84, true),
                                CandidateOption("火锅", 38)
                            ),
                            decodeGeneration = gen
                        )
                        else -> c.copy(decodeGeneration = gen)
                    }
                }
                else -> oldRightChunks.map { it.copy(decodeGeneration = gen) }
            }
        }

        // 通用规则：将右侧未锁定词块递增 decodeGeneration（触发视觉轻量淡入），若原本是低把握且与新上下文契合则刷新置信度
        return oldRightChunks.map { chunk ->
            if (chunk.isLocked) {
                chunk
            } else {
                val refreshed = buildChunkForPinyin(
                    pinyin = chunk.rawPinyin,
                    rawRange = chunk.rawRange,
                    options = options,
                    gen = gen,
                    preferModelRewritten = false
                )
                refreshed.copy(decodeGeneration = gen)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 通用拼音切分与词典解码回退（保证输入任意拼音都能丝滑出词）
    // -------------------------------------------------------------------------

    private fun decodeGeneric(
        clean: String,
        previousChunks: List<Chunk>,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        // 尝试保留前缀连续已锁定词块
        val keptLocked = mutableListOf<Chunk>()
        var prefixLen = 0
        for (chunk in previousChunks) {
            if (!chunk.isLocked) break
            if (clean.length >= prefixLen + chunk.rawPinyin.length &&
                clean.substring(prefixLen, prefixLen + chunk.rawPinyin.length) == chunk.rawPinyin
            ) {
                keptLocked.add(chunk)
                prefixLen += chunk.rawPinyin.length
            } else {
                break
            }
        }

        val remainder = clean.substring(prefixLen)
        val tail = if (remainder.isEmpty()) {
            emptyList()
        } else {
            decodeSegmentGeneric(remainder, prefixLen, options, gen)
        }
        return keptLocked + tail
    }

    private fun decodeSegmentGeneric(
        segment: String,
        startOffset: Int,
        options: EngineOptions,
        gen: Long
    ): List<Chunk> {
        val out = mutableListOf<Chunk>()
        var idx = 0
        while (idx < segment.length) {
            if (segment[idx] == '\'') {
                idx++
                continue
            }
            // 优先做最长多音节词表匹配
            var matchedKey: String? = null
            val maxLen = minOf(14, segment.length - idx)
            for (len in maxLen downTo 2) {
                val sub = segment.substring(idx, idx + len)
                if (lookupCandidates(sub, options.fuzzyPinyin).isNotEmpty()) {
                    matchedKey = sub
                    break
                }
            }

            if (matchedKey != null) {
                val range = (startOffset + idx) until (startOffset + idx + matchedKey.length)
                out.add(buildChunkForPinyin(matchedKey, range, options, gen, preferModelRewritten = false))
                idx += matchedKey.length
            } else {
                // 单音节切分
                val syl = nextSyllable(segment, idx)
                val range = (startOffset + idx) until (startOffset + idx + syl.length)
                out.add(buildChunkForPinyin(syl, range, options, gen, preferModelRewritten = false))
                idx += syl.length
            }
        }
        return out
    }

    private fun buildChunkForPinyin(
        pinyin: String,
        rawRange: IntRange,
        options: EngineOptions,
        gen: Long,
        preferModelRewritten: Boolean
    ): Chunk {
        val cands = lookupCandidates(pinyin, options.fuzzyPinyin)
        if (cands.isNotEmpty()) {
            val confidence = when {
                preferModelRewritten -> ChunkConfidence.MODEL_REWRITTEN
                cands.size >= 4 && pinyin.length <= 3 -> ChunkConfidence.HIGH_CONFIDENCE
                else -> ChunkConfidence.HIGH_CONFIDENCE
            }
            return Chunk(
                id = "ck_${rawRange.first}_${pinyin}_$gen",
                text = cands.first(),
                rawPinyin = pinyin,
                rawRange = rawRange,
                confidence = confidence,
                isLocked = false,
                candidates = cands.mapIndexed { i, w ->
                    CandidateOption(w, share = (90 - i * 16).coerceAtLeast(6), isModelRecommended = i == 0)
                },
                decodeGeneration = gen
            )
        }

        // 未命中词典：视为不完整拼音或疑似错键，标 LOW_CONFIDENCE 并保留原字母串供原位编辑
        return Chunk(
            id = "ck_raw_${rawRange.first}_${pinyin}_$gen",
            text = pinyin,
            rawPinyin = pinyin,
            rawRange = rawRange,
            confidence = ChunkConfidence.LOW_CONFIDENCE,
            isLocked = false,
            candidates = listOf(CandidateOption(pinyin, share = 100)),
            decodeGeneration = gen
        )
    }

    private fun lookupCandidates(pinyin: String, fuzzy: Boolean): List<String> {
        val direct = PHRASE_DICT[pinyin] ?: SYLLABLE_DICT[pinyin]
        if (!fuzzy) return direct ?: emptyList()

        val result = LinkedHashSet<String>()
        direct?.let { result.addAll(it) }
        for (variant in fuzzyVariants(pinyin)) {
            PHRASE_DICT[variant]?.let { result.addAll(it) }
            SYLLABLE_DICT[variant]?.let { result.addAll(it) }
        }
        return result.toList().take(8)
    }

    private fun fuzzyVariants(py: String): List<String> {
        val out = mutableListOf<String>()
        val pairs = listOf(
            "zh" to "z", "ch" to "c", "sh" to "s",
            "ang" to "an", "eng" to "en", "ing" to "in"
        )
        for ((a, b) in pairs) {
            if (py.startsWith(a)) out.add(b + py.removePrefix(a))
            if (py.startsWith(b) && !py.startsWith(a)) out.add(a + py.removePrefix(b))
            if (py.endsWith(a)) out.add(py.removeSuffix(a) + b)
            if (py.endsWith(b) && !py.endsWith(a)) out.add(py.removeSuffix(b) + a)
        }
        if (py.startsWith("n")) out.add("l" + py.substring(1))
        if (py.startsWith("l")) out.add("n" + py.substring(1))
        return out
    }

    private fun splitIntoSyllables(pinyin: String): List<String> {
        val syllables = mutableListOf<String>()
        var i = 0
        while (i < pinyin.length) {
            val s = nextSyllable(pinyin, i)
            syllables.add(s)
            i += s.length
        }
        return syllables
    }

    private fun nextSyllable(input: String, start: Int): String {
        val maxLen = minOf(6, input.length - start)
        for (len in maxLen downTo 1) {
            val sub = input.substring(start, start + len)
            if (SYLLABLE_DICT.containsKey(sub)) return sub
        }
        return input.substring(start, start + 1)
    }

    private fun recomputeRawRanges(chunks: List<Chunk>): List<Chunk> {
        var offset = 0
        return chunks.map { c ->
            val range = offset until (offset + c.rawPinyin.length)
            offset += c.rawPinyin.length
            c.copy(rawRange = range)
        }
    }

    private fun attachBoundaryFlags(chunks: List<Chunk>): List<Chunk> {
        return chunks.mapIndexed { index, chunk ->
            val canMergeLeft = index > 0 && !chunks[index - 1].isLocked
            val canSplitRight = splitIntoSyllables(chunk.rawPinyin).size >= 2
            chunk.copy(canMergeLeft = canMergeLeft, canSplitRight = canSplitRight)
        }
    }

    private val PHRASE_DICT: Map<String, List<String>> = mapOf(
        "nihao" to listOf("你好", "拟好", "泥嚎"),
        "shijie" to listOf("世界", "视界", "时节"),
        "jintian" to listOf("今天", "金田", "津贴"),
        "mingtian" to listOf("明天", "名田"),
        "zuotian" to listOf("昨天", "作天"),
        "tianqi" to listOf("天气", "天齐", "田七"),
        "zhenhao" to listOf("真好", "珍好"),
        "henhao" to listOf("很好", "狠好"),
        "zhende" to listOf("真的", "震得"),
        "xiexie" to listOf("谢谢", "歇歇", "写写"),
        "woaini" to listOf("我爱你"),
        "women" to listOf("我们", "握门"),
        "nimen" to listOf("你们"),
        "tamen" to listOf("他们", "她们", "它们"),
        "beijing" to listOf("北京", "背景", "北境"),
        "shanghai" to listOf("上海", "伤害", "商海"),
        "shenzhen" to listOf("深圳", "深镇"),
        "hangzhou" to listOf("杭州"),
        "guangzhou" to listOf("广州"),
        "xiangqu" to listOf("想去", "乡区"),
        "xiangshan" to listOf("香山", "向善", "象山"),
        "fengye" to listOf("枫叶", "风云", "风叶"),
        "dianying" to listOf("电影", "电音", "点映", "典影"),
        "huoguo" to listOf("火锅", "祸国"),
        "haishi" to listOf("还是", "海事"),
        "qukan" to listOf("去看", "期刊"),
        "quchi" to listOf("去吃", "去听"),
        "fangan" to listOf("方案", "反感", "翻案", "烦干"),
        "xingyu" to listOf("星语", "星宇", "幸运", "兴业"),
        "shurufa" to listOf("输入法", "输入"),
        "shuru" to listOf("输入", "熟肉"),
        "rufa" to listOf("入法", "如法"),
        "nova" to listOf("Nova", "nova", "诺瓦"),
        "kaishi" to listOf("开始", "开市"),
        "ceshi" to listOf("测试", "册室", "侧室", "策士"),
        "shouji" to listOf("手机", "收集", "收据"),
        "jianpan" to listOf("键盘", "简盘"),
        "anzhuo" to listOf("安卓", "安桌"),
        "xitong" to listOf("系统", "细统"),
        "moxing" to listOf("模型", "魔星"),
        "tiyan" to listOf("体验", "提验"),
        "jiemian" to listOf("界面", "节面"),
        "xiaoguo" to listOf("效果", "小果"),
        "wenti" to listOf("问题", "文体"),
        "fangfa" to listOf("方法", "放法"),
        "xihuan" to listOf("喜欢", "细欢"),
        "pengyou" to listOf("朋友", "碰友"),
        "gongzuo" to listOf("工作", "公作"),
        "xuexi" to listOf("学习", "学系"),
        "shijian" to listOf("时间", "事件", "实践"),
        "difang" to listOf("地方", "堤防"),
        "dongxi" to listOf("东西"),
        "keyi" to listOf("可以", "刻意", "可疑"),
        "shenme" to listOf("什么"),
        "zenme" to listOf("怎么"),
        "meiyou" to listOf("没有"),
        "zhidao" to listOf("知道", "指导", "直道"),
        "juede" to listOf("觉得"),
        "yinggai" to listOf("应该"),
        "yijing" to listOf("已经"),
        "zhengzai" to listOf("正在"),
        "yiding" to listOf("一定"),
        "keneng" to listOf("可能"),
        "xuyao" to listOf("需要"),
        "xiwang" to listOf("希望"),
        "daima" to listOf("代码", "代吗"),
        "xiangmu" to listOf("项目", "橡木"),
        "chenggong" to listOf("成功", "城工"),
        "wancheng" to listOf("完成", "晚成"),
        "pingguo" to listOf("苹果", "评果"),
        "kafei" to listOf("咖啡"),
        "yinyue" to listOf("音乐", "隐约"),
        "henhaoyong" to listOf("很好用", "很好"),
        "haoyong" to listOf("好用", "耗用"),
        "gboard" to listOf("Gboard", "gboard")
    )

    private val SYLLABLE_DICT: Map<String, List<String>> = mapOf(
        "a" to listOf("啊", "阿", "吖"),
        "ai" to listOf("爱", "哎", "矮", "哀"),
        "an" to listOf("安", "按", "暗", "案"),
        "ang" to listOf("昂", "盎"),
        "ao" to listOf("奥", "傲", "熬"),
        "ba" to listOf("吧", "把", "八", "爸"),
        "bai" to listOf("白", "百", "摆", "败"),
        "ban" to listOf("办", "班", "半", "板"),
        "bang" to listOf("帮", "棒", "榜", "绑"),
        "bao" to listOf("包", "报", "保", "宝"),
        "bei" to listOf("被", "北", "备", "背"),
        "ben" to listOf("本", "奔", "笨"),
        "beng" to listOf("崩", "蹦"),
        "bi" to listOf("比", "笔", "必", "闭"),
        "bian" to listOf("边", "变", "便", "编"),
        "biao" to listOf("表", "标", "飙"),
        "bie" to listOf("别", "憋"),
        "bin" to listOf("宾", "滨"),
        "bing" to listOf("并", "病", "冰", "兵"),
        "bo" to listOf("波", "播", "博", "伯"),
        "bu" to listOf("不", "部", "步", "补"),
        "ca" to listOf("擦"),
        "cai" to listOf("才", "菜", "猜", "彩"),
        "can" to listOf("参", "餐", "残"),
        "cang" to listOf("藏", "仓", "苍"),
        "cao" to listOf("草", "操", "槽"),
        "ce" to listOf("测", "策", "侧", "册"),
        "cen" to listOf("岑"),
        "ceng" to listOf("曾", "层"),
        "cha" to listOf("查", "差", "茶", "插"),
        "chai" to listOf("拆", "柴"),
        "chan" to listOf("产", "禅", "缠"),
        "chang" to listOf("长", "常", "场", "唱"),
        "chao" to listOf("超", "朝", "炒", "潮"),
        "che" to listOf("车", "撤", "彻"),
        "chen" to listOf("陈", "沉", "晨", "称"),
        "cheng" to listOf("成", "城", "程", "称"),
        "chi" to listOf("吃", "持", "迟", "尺"),
        "chong" to listOf("重", "充", "冲", "虫"),
        "chou" to listOf("抽", "愁", "臭"),
        "chu" to listOf("出", "处", "初", "除"),
        "chuai" to listOf("揣"),
        "chuan" to listOf("传", "穿", "船", "川"),
        "chuang" to listOf("创", "窗", "床"),
        "chui" to listOf("吹", "垂", "锤"),
        "chun" to listOf("春", "纯", "唇"),
        "chuo" to listOf("戳", "绰"),
        "ci" to listOf("次", "词", "此", "磁"),
        "cong" to listOf("从", "聪", "葱"),
        "cou" to listOf("凑"),
        "cu" to listOf("粗", "促", "醋"),
        "cuan" to listOf("窜", "攒"),
        "cui" to listOf("催", "脆", "翠"),
        "cun" to listOf("存", "村", "寸"),
        "cuo" to listOf("错", "措", "搓"),
        "da" to listOf("大", "打", "达", "答"),
        "dai" to listOf("带", "代", "待", "戴"),
        "dan" to listOf("但", "单", "蛋", "担"),
        "dang" to listOf("当", "党", "档", "挡"),
        "dao" to listOf("到", "道", "导", "倒"),
        "de" to listOf("的", "得", "德"),
        "dei" to listOf("得"),
        "deng" to listOf("等", "灯", "登"),
        "di" to listOf("地", "第", "低", "底"),
        "dian" to listOf("点", "电", "店", "典"),
        "diao" to listOf("掉", "调", "吊"),
        "die" to listOf("跌", "叠", "蝶"),
        "ding" to listOf("定", "顶", "订", "丁"),
        "diu" to listOf("丢"),
        "dong" to listOf("动", "东", "懂", "冬"),
        "dou" to listOf("都", "斗", "豆"),
        "du" to listOf("度", "读", "独", "都"),
        "duan" to listOf("段", "短", "断", "端"),
        "dui" to listOf("对", "队", "堆"),
        "dun" to listOf("顿", "盾", "蹲"),
        "duo" to listOf("多", "朵", "躲", "夺"),
        "e" to listOf("饿", "额", "恶", "鹅"),
        "en" to listOf("嗯", "恩"),
        "er" to listOf("而", "二", "儿", "耳"),
        "fa" to listOf("发", "法", "罚", "乏"),
        "fan" to listOf("反", "翻", "饭", "烦", "范"),
        "fang" to listOf("放", "方", "房", "防"),
        "fei" to listOf("飞", "非", "费", "肥"),
        "fen" to listOf("分", "份", "粉", "奋"),
        "feng" to listOf("风", "封", "丰", "峰"),
        "fo" to listOf("佛"),
        "fou" to listOf("否"),
        "fu" to listOf("服", "复", "付", "副", "福"),
        "ga" to listOf("尬", "嘎"),
        "gai" to listOf("改", "该", "概", "盖"),
        "gan" to listOf("感", "干", "敢", "赶", "甘"),
        "gang" to listOf("刚", "港", "钢", "岗"),
        "gao" to listOf("高", "告", "搞", "稿"),
        "ge" to listOf("个", "哥", "歌", "格"),
        "gei" to listOf("给"),
        "gen" to listOf("跟", "根"),
        "geng" to listOf("更", "耕", "梗"),
        "gong" to listOf("工", "公", "共", "功"),
        "gou" to listOf("够", "购", "狗", "构"),
        "gu" to listOf("古", "故", "固", "股", "谷"),
        "gua" to listOf("挂", "瓜", "刮"),
        "guai" to listOf("怪", "乖", "拐"),
        "guan" to listOf("关", "管", "观", "馆"),
        "guang" to listOf("光", "广", "逛"),
        "gui" to listOf("贵", "归", "规", "轨"),
        "gun" to listOf("滚", "棍"),
        "guo" to listOf("国", "过", "果", "锅"),
        "ha" to listOf("哈", "蛤"),
        "hai" to listOf("还", "海", "害", "孩"),
        "han" to listOf("汉", "含", "寒", "喊"),
        "hang" to listOf("行", "航", "杭"),
        "hao" to listOf("好", "号", "豪", "耗"),
        "he" to listOf("和", "合", "河", "喝", "核"),
        "hei" to listOf("黑", "嘿"),
        "hen" to listOf("很", "狠", "恨", "痕"),
        "heng" to listOf("横", "衡", "恒"),
        "hong" to listOf("红", "宏", "洪", "轰"),
        "hou" to listOf("后", "候", "厚", "猴"),
        "hu" to listOf("互", "护", "湖", "呼", "户"),
        "hua" to listOf("话", "花", "画", "化", "滑"),
        "huai" to listOf("坏", "怀", "淮"),
        "huan" to listOf("换", "还", "环", "欢"),
        "huang" to listOf("黄", "荒", "慌", "皇"),
        "hui" to listOf("会", "回", "灰", "汇"),
        "hun" to listOf("混", "婚", "魂"),
        "huo" to listOf("火", "或", "活", "货"),
        "ji" to listOf("机", "及", "极", "级", "记", "基"),
        "jia" to listOf("家", "加", "价", "假", "架"),
        "jian" to listOf("见", "建", "间", "件", "简", "键"),
        "jiang" to listOf("将", "讲", "江", "降"),
        "jiao" to listOf("叫", "教", "交", "角", "较"),
        "jie" to listOf("接", "节", "解", "界", "结"),
        "jin" to listOf("进", "今", "近", "金", "紧"),
        "jing" to listOf("经", "京", "精", "静", "景"),
        "jiong" to listOf("窘", "炯"),
        "jiu" to listOf("就", "九", "久", "旧", "酒"),
        "ju" to listOf("具", "局", "句", "举", "据"),
        "juan" to listOf("卷", "捐", "圈"),
        "jue" to listOf("觉", "决", "绝", "角"),
        "jun" to listOf("军", "均", "君"),
        "ka" to listOf("卡", "咖"),
        "kai" to listOf("开", "凯", "楷"),
        "kan" to listOf("看", "刊", "砍", "勘"),
        "kang" to listOf("抗", "康", "扛"),
        "kao" to listOf("考", "靠", "烤"),
        "ke" to listOf("可", "科", "客", "课", "刻"),
        "ken" to listOf("肯", "啃", "恳"),
        "keng" to listOf("坑", "吭"),
        "kong" to listOf("空", "控", "恐"),
        "kou" to listOf("口", "扣", "叩"),
        "ku" to listOf("苦", "库", "酷", "哭"),
        "kua" to listOf("跨", "夸", "垮"),
        "kuai" to listOf("快", "块", "会"),
        "kuan" to listOf("款", "宽"),
        "kuang" to listOf("框", "况", "狂", "矿"),
        "kui" to listOf("亏", "愧", "馈"),
        "kun" to listOf("困", "昆", "捆"),
        "kuo" to listOf("扩", "阔", "括"),
        "la" to listOf("拉", "啦", "辣", "落"),
        "lai" to listOf("来", "赖", "莱"),
        "lan" to listOf("蓝", "栏", "懒", "览"),
        "lang" to listOf("浪", "朗", "狼", "廊"),
        "lao" to listOf("老", "劳", "牢", "捞"),
        "le" to listOf("了", "乐", "勒"),
        "lei" to listOf("类", "累", "雷", "泪"),
        "leng" to listOf("冷", "愣"),
        "li" to listOf("里", "力", "理", "立", "离"),
        "lia" to listOf("俩"),
        "lian" to listOf("连", "联", "练", "脸"),
        "liang" to listOf("两", "亮", "量", "良"),
        "liao" to listOf("聊", "料", "了", "疗"),
        "lie" to listOf("列", "裂", "烈", "猎"),
        "lin" to listOf("林", "临", "邻", "淋"),
        "ling" to listOf("零", "领", "另", "灵"),
        "liu" to listOf("流", "留", "六", "刘"),
        "long" to listOf("龙", "笼", "隆"),
        "lou" to listOf("楼", "漏", "露"),
        "lu" to listOf("路", "录", "陆", "露"),
        "lv" to listOf("绿", "率", "旅", "律"),
        "luan" to listOf("乱", "卵"),
        "lue" to listOf("略", "掠"),
        "lun" to listOf("论", "轮", "伦"),
        "luo" to listOf("落", "罗", "逻", "络"),
        "ma" to listOf("吗", "妈", "马", "码", "嘛"),
        "mai" to listOf("买", "卖", "迈", "脉"),
        "man" to listOf("满", "慢", "漫", "蛮"),
        "mang" to listOf("忙", "盲", "茫"),
        "mao" to listOf("毛", "猫", "帽", "贸"),
        "me" to listOf("么"),
        "mei" to listOf("没", "美", "每", "妹"),
        "men" to listOf("们", "门", "闷"),
        "meng" to listOf("梦", "猛", "盟", "萌"),
        "mi" to listOf("密", "米", "迷", "秘"),
        "mian" to listOf("面", "免", "棉", "眠"),
        "miao" to listOf("秒", "妙", "描", "庙"),
        "mie" to listOf("灭", "蔑"),
        "min" to listOf("民", "敏", "闽"),
        "ming" to listOf("明", "名", "命", "鸣"),
        "miu" to listOf("谬"),
        "mo" to listOf("模", "默", "末", "魔"),
        "mou" to listOf("某", "谋"),
        "mu" to listOf("目", "木", "母", "幕"),
        "na" to listOf("那", "拿", "哪", "纳"),
        "nai" to listOf("耐", "奶", "奈"),
        "nan" to listOf("难", "南", "男"),
        "nang" to listOf("囊"),
        "nao" to listOf("脑", "闹", "恼"),
        "ne" to listOf("呢"),
        "nei" to listOf("内", "哪"),
        "nen" to listOf("嫩"),
        "neng" to listOf("能"),
        "ni" to listOf("你", "拟", "泥", "逆"),
        "nian" to listOf("年", "念", "粘"),
        "niang" to listOf("娘", "酿"),
        "niao" to listOf("鸟", "尿"),
        "nie" to listOf("捏", "聂"),
        "nin" to listOf("您"),
        "ning" to listOf("宁", "凝", "拧"),
        "niu" to listOf("牛", "扭", "纽"),
        "nong" to listOf("弄", "农", "浓"),
        "nu" to listOf("努", "怒", "奴"),
        "nv" to listOf("女"),
        "nuan" to listOf("暖"),
        "nue" to listOf("虐"),
        "nuo" to listOf("诺", "挪"),
        "o" to listOf("哦", "噢"),
        "ou" to listOf("欧", "偶", "呕"),
        "pa" to listOf("怕", "爬", "拍"),
        "pai" to listOf("拍", "排", "派", "牌"),
        "pan" to listOf("盘", "判", "盼", "攀"),
        "pang" to listOf("旁", "胖", "庞"),
        "pao" to listOf("跑", "泡", "抛", "炮"),
        "pei" to listOf("配", "陪", "培", "赔"),
        "pen" to listOf("喷", "盆"),
        "peng" to listOf("朋", "碰", "捧", "棚"),
        "pi" to listOf("批", "皮", "匹", "疲"),
        "pian" to listOf("片", "偏", "篇", "骗"),
        "piao" to listOf("票", "飘", "漂"),
        "pie" to listOf("撇"),
        "pin" to listOf("品", "拼", "频", "贫"),
        "ping" to listOf("平", "评", "屏", "苹"),
        "po" to listOf("破", "迫", "坡", "泼"),
        "pou" to listOf("剖"),
        "pu" to listOf("普", "铺", "扑", "谱"),
        "qi" to listOf("起", "期", "其", "气", "奇", "器"),
        "qia" to listOf("卡", "恰", "掐"),
        "qian" to listOf("前", "千", "钱", "签", "浅"),
        "qiang" to listOf("强", "抢", "墙", "枪"),
        "qiao" to listOf("巧", "敲", "桥", "悄"),
        "qie" to listOf("切", "且", "窃"),
        "qin" to listOf("亲", "琴", "勤", "侵"),
        "qing" to listOf("请", "情", "清", "轻", "青"),
        "qiong" to listOf("穷", "琼"),
        "qiu" to listOf("求", "球", "秋", "丘"),
        "qu" to listOf("去", "区", "取", "趣", "曲"),
        "quan" to listOf("全", "权", "圈", "劝"),
        "que" to listOf("确", "却", "缺", "雀"),
        "qun" to listOf("群", "裙"),
        "ran" to listOf("然", "染", "燃"),
        "rang" to listOf("让", "嚷"),
        "rao" to listOf("绕", "扰"),
        "re" to listOf("热", "惹"),
        "ren" to listOf("人", "认", "任", "忍"),
        "reng" to listOf("仍", "扔"),
        "ri" to listOf("日"),
        "rong" to listOf("容", "融", "荣", "绒"),
        "rou" to listOf("肉", "柔", "揉"),
        "ru" to listOf("如", "入", "乳", "儒"),
        "ruan" to listOf("软", "阮"),
        "rui" to listOf("锐", "瑞"),
        "run" to listOf("润", "闰"),
        "ruo" to listOf("若", "弱"),
        "sa" to listOf("撒", "洒", "萨"),
        "sai" to listOf("赛", "塞"),
        "san" to listOf("三", "散", "伞"),
        "sang" to listOf("桑", "丧", "嗓"),
        "sao" to listOf("扫", "骚", "嫂"),
        "se" to listOf("色", "涩", "塞"),
        "sen" to listOf("森"),
        "seng" to listOf("僧"),
        "sha" to listOf("杀", "沙", "傻", "纱"),
        "shai" to listOf("晒", "筛"),
        "shan" to listOf("山", "善", "删", "闪"),
        "shang" to listOf("上", "商", "伤", "尚"),
        "shao" to listOf("少", "烧", "稍", "哨"),
        "she" to listOf("设", "社", "涉", "射", "舍"),
        "shei" to listOf("谁"),
        "shen" to listOf("深", "身", "神", "什", "审"),
        "sheng" to listOf("生", "声", "省", "升", "胜"),
        "shi" to listOf("是", "时", "事", "实", "使", "市", "试"),
        "shou" to listOf("手", "收", "受", "首", "守"),
        "shu" to listOf("输", "数", "书", "树", "属", "熟"),
        "shua" to listOf("刷", "耍"),
        "shuai" to listOf("帅", "摔", "甩"),
        "shuan" to listOf("拴", "栓"),
        "shuang" to listOf("双", "爽", "霜"),
        "shui" to listOf("水", "谁", "睡", "税"),
        "shun" to listOf("顺", "瞬"),
        "shuo" to listOf("说", "硕"),
        "si" to listOf("思", "四", "司", "死", "似"),
        "song" to listOf("送", "松", "宋", "耸"),
        "sou" to listOf("搜", "艘"),
        "su" to listOf("速", "苏", "素", "诉", "宿"),
        "suan" to listOf("算", "酸", "蒜"),
        "sui" to listOf("随", "岁", "虽", "碎"),
        "sun" to listOf("损", "孙", "笋"),
        "suo" to listOf("所", "缩", "锁", "索"),
        "ta" to listOf("他", "她", "它", "踏", "塔"),
        "tai" to listOf("太", "台", "态", "抬"),
        "tan" to listOf("谈", "探", "弹", "叹"),
        "tang" to listOf("糖", "汤", "躺", "堂"),
        "tao" to listOf("套", "讨", "逃", "淘"),
        "te" to listOf("特"),
        "teng" to listOf("疼", "腾"),
        "ti" to listOf("提", "体", "题", "替", "梯"),
        "tian" to listOf("天", "田", "填", "甜"),
        "tiao" to listOf("条", "跳", "调", "挑"),
        "tie" to listOf("贴", "铁"),
        "ting" to listOf("听", "停", "挺", "厅"),
        "tong" to listOf("同", "通", "统", "痛"),
        "tou" to listOf("头", "投", "透", "偷"),
        "tu" to listOf("图", "突", "土", "途", "涂"),
        "tuan" to listOf("团", "湍"),
        "tui" to listOf("推", "退", "腿"),
        "tun" to listOf("吞", "囤"),
        "tuo" to listOf("脱", "托", "拖", "妥"),
        "wa" to listOf("挖", "瓦", "哇", "娃"),
        "wai" to listOf("外", "歪"),
        "wan" to listOf("完", "万", "晚", "玩", "弯"),
        "wang" to listOf("网", "王", "望", "往", "忘"),
        "wei" to listOf("为", "位", "未", "微", "维", "喂"),
        "wen" to listOf("问", "文", "稳", "闻", "温"),
        "weng" to listOf("翁"),
        "wo" to listOf("我", "握", "窝", "卧"),
        "wu" to listOf("无", "五", "物", "务", "误"),
        "xi" to listOf("系", "西", "细", "喜", "息", "习"),
        "xia" to listOf("下", "夏", "吓", "峡"),
        "xian" to listOf("先", "现", "线", "显", "限"),
        "xiang" to listOf("想", "向", "相", "象", "项", "香"),
        "xiao" to listOf("小", "效", "笑", "消", "校"),
        "xie" to listOf("写", "些", "谢", "协", "鞋"),
        "xin" to listOf("新", "心", "信", "欣", "薪"),
        "xing" to listOf("星", "行", "型", "性", "兴"),
        "xiong" to listOf("兄", "胸", "熊", "雄"),
        "xiu" to listOf("修", "休", "秀", "袖"),
        "xu" to listOf("需", "许", "续", "序", "虚"),
        "xuan" to listOf("选", "宣", "旋", "悬"),
        "xue" to listOf("学", "雪", "血", "削"),
        "xun" to listOf("寻", "训", "讯", "巡"),
        "ya" to listOf("压", "呀", "亚", "牙"),
        "yan" to listOf("验", "言", "眼", "研", "演", "严"),
        "yang" to listOf("样", "阳", "养", "扬", "央"),
        "yao" to listOf("要", "药", "摇", "遥", "邀"),
        "ye" to listOf("也", "业", "页", "夜", "叶"),
        "yi" to listOf("一", "以", "已", "意", "易", "移"),
        "yin" to listOf("因", "音", "引", "银", "印"),
        "ying" to listOf("应", "影", "英", "迎", "硬"),
        "yo" to listOf("哟"),
        "yong" to listOf("用", "永", "拥", "勇"),
        "you" to listOf("有", "又", "由", "友", "游", "右"),
        "yu" to listOf("语", "与", "于", "预", "余", "雨"),
        "yuan" to listOf("原", "元", "远", "圆", "员", "院"),
        "yue" to listOf("月", "越", "约", "阅", "乐"),
        "yun" to listOf("云", "运", "允", "韵"),
        "za" to listOf("杂", "砸", "咱"),
        "zai" to listOf("在", "再", "载", "灾"),
        "zan" to listOf("赞", "暂", "咱"),
        "zang" to listOf("脏", "藏", "葬"),
        "zao" to listOf("早", "造", "遭", "噪"),
        "ze" to listOf("则", "责", "择", "泽"),
        "zei" to listOf("贼"),
        "zen" to listOf("怎"),
        "zeng" to listOf("增", "曾", "赠"),
        "zha" to listOf("扎", "炸", "渣", "闸"),
        "zhai" to listOf("摘", "窄", "债"),
        "zhan" to listOf("展", "站", "战", "占"),
        "zhang" to listOf("长", "张", "章", "账", "涨"),
        "zhao" to listOf("找", "照", "招", "着"),
        "zhe" to listOf("这", "着", "者", "折"),
        "zhen" to listOf("真", "针", "震", "阵"),
        "zheng" to listOf("正", "整", "证", "政", "争"),
        "zhi" to listOf("之", "只", "知", "直", "指", "制", "支"),
        "zhong" to listOf("中", "重", "种", "终", "众"),
        "zhou" to listOf("周", "州", "洲", "轴"),
        "zhu" to listOf("主", "住", "注", "助", "逐"),
        "zhua" to listOf("抓"),
        "zhuai" to listOf("拽"),
        "zhuan" to listOf("转", "专", "赚", "砖"),
        "zhuang" to listOf("装", "状", "撞", "庄"),
        "zhui" to listOf("追", "坠"),
        "zhun" to listOf("准"),
        "zhuo" to listOf("桌", "卓", "捉", "琢"),
        "zi" to listOf("字", "自", "子", "资", "紫"),
        "zong" to listOf("总", "宗", "纵", "踪"),
        "zou" to listOf("走", "奏"),
        "zu" to listOf("组", "足", "族", "租", "阻"),
        "zuan" to listOf("钻", "攥"),
        "zui" to listOf("最", "嘴", "罪", "醉"),
        "zun" to listOf("尊", "遵"),
        "zuo" to listOf("做", "作", "左", "坐", "座")
    )
}
