package com.novaime.android

import com.novaime.android.engine.BoundaryDirection
import com.novaime.android.engine.EngineOptions
import com.novaime.android.engine.MockNovaEngine
import com.novaime.android.model.ChunkConfidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MockNovaEngineTest {

    private val engine = MockNovaEngine()

    @Test
    fun `locking beijing triggers right-only context redecode to xiangshan fengye`() {
        val initial = engine.decodeSentence("woxiangqubeijingkanxiangshanfengye")
        assertEquals("我想去背景看向善风云", initial.chunks.joinToString("") { it.text })
        assertEquals(ChunkConfidence.LOW_CONFIDENCE, initial.chunks[2].confidence)

        val afterLock = engine.lockChunkAndRedecodeRight(
            rawInput = initial.rawInput,
            currentChunks = initial.chunks,
            chunkIndex = 2,
            chosenText = "北京"
        )
        assertEquals(3, afterLock.redecodedFromIndex)
        assertEquals("我想去北京看香山枫叶", afterLock.chunks.joinToString("") { it.text })
        assertTrue(afterLock.chunks[2].isLocked)
        assertEquals(ChunkConfidence.LOCKED, afterLock.chunks[2].confidence)
        assertEquals(ChunkConfidence.MODEL_REWRITTEN, afterLock.chunks[4].confidence)
        assertEquals("香山", afterLock.chunks[4].text)
        assertEquals("枫叶", afterLock.chunks[5].text)
    }

    @Test
    fun `locking dianying branches right side differently for movie vs edm`() {
        val initial = engine.decodeSentence("womenmingtianqukandianyinghaishiquchihuoguo")
        assertEquals("我们明天去看典影还是去吃火锅", initial.chunks.joinToString("") { it.text })

        val edmBranch = engine.lockChunkAndRedecodeRight(
            rawInput = initial.rawInput,
            currentChunks = initial.chunks,
            chunkIndex = 3,
            chosenText = "电音"
        )
        assertEquals("我们明天去看电音还是去听现场", edmBranch.chunks.joinToString("") { it.text })
    }

    @Test
    fun `boundary merge left and split right work symmetrically`() {
        val initial = engine.decodeSentence("fanganzhendehenhao")
        assertEquals(listOf("反", "感", "真的", "很好"), initial.chunks.map { it.text })

        val merged = engine.adjustChunkBoundary(
            rawInput = initial.rawInput,
            currentChunks = initial.chunks,
            chunkIndex = 1,
            direction = BoundaryDirection.MERGE_LEFT
        )
        assertTrue(merged.changed)
        assertEquals(0, merged.focusedChunkIndex)
        assertEquals("方案", merged.chunks[0].text)
        assertTrue(merged.chunks[0].canSplitRight)

        val splitBack = engine.adjustChunkBoundary(
            rawInput = merged.rawInput,
            currentChunks = merged.chunks,
            chunkIndex = 0,
            direction = BoundaryDirection.SPLIT_RIGHT
        )
        assertTrue(splitBack.changed)
        assertEquals(listOf("fang", "an", "zhende", "henhao"), splitBack.chunks.map { it.rawPinyin })
    }

    @Test
    fun `editing raw pinyin fixes missing initial h in xingyusurufa`() {
        val typo = engine.decodeSentence("xingyusurufa")
        assertEquals(listOf("星语", "速", "入法"), typo.chunks.map { it.text })

        val fixed = engine.editChunkRawPinyin(
            rawInput = typo.rawInput,
            currentChunks = typo.chunks,
            chunkIndex = 1,
            newRawPinyin = "shu"
        )
        assertEquals("xingyushurufa", fixed.rawInput)
        assertEquals("星语输入法", fixed.chunks.joinToString("") { it.text })
    }

    @Test
    fun `fuzzy pinyin expands candidates when enabled`() {
        val strict = engine.decodeSentence("su", options = EngineOptions(fuzzyPinyin = false))
        val fuzzy = engine.decodeSentence("su", options = EngineOptions(fuzzyPinyin = true))
        assertTrue(fuzzy.chunks.first().candidates.size >= strict.chunks.first().candidates.size)
        assertTrue(fuzzy.chunks.first().candidates.any { it.text == "书" || it.text == "输" })
    }
}
