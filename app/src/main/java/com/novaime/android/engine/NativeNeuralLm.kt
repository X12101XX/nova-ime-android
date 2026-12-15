package com.novaime.android.engine

import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 神经网络字符级 Beam Search 单条完整候选结果。
 */
data class NeuralBeamHypothesis(
    val sentence: String,
    val logProb: Float
)

/**
 * 抽象的神经语言模型推理接口，同时支持：
 * 1. **电脑端同源字符级前缀树 Beam Search（`beamDecode`）**：直接使用 `gpt2.gguf` + `charmap.tsv`
 *    绕过分词错误，增量复用 KV-Cache，长句准确率与电脑端 Nova 一致。
 * 2. **整句候选打分（`scoreCandidates`）**：用于混合/通用 BPE 模型（Qwen/Llama 等）重排。
 */
interface NeuralSentenceReranker {
    val isReady: Boolean
    val activeModelName: String

    fun beamDecode(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        beamWidth: Int = 8
    ): List<NeuralBeamHypothesis>? = null

    fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray?
}

class NativeNeuralLm : NeuralSentenceReranker {

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    override var activeModelName: String = "基础神经网络 (未加载)"
        private set

    override val isReady: Boolean
        get() = nativeHandle != 0L

    private val lock = Any()

    fun loadModel(
        modelFile: File,
        charmapFile: File?,
        displayName: String,
        threads: Int = defaultMobileThreads()
    ): Boolean {
        if (!libraryLoaded.get()) {
            Log.w(TAG, "libnova_lm_jni.so unavailable on this ABI/runtime; falling back to Stage-1.")
            return false
        }
        if (!modelFile.isFile || modelFile.length() < 1024L) {
            Log.w(TAG, "Model file missing or invalid: ${modelFile.absolutePath}")
            return false
        }
        synchronized(lock) {
            unloadLocked()
            val charmapPath = charmapFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
            val handle = runCatching {
                nativeLoad(modelFile.absolutePath, charmapPath, threads, 1024)
            }.onFailure {
                Log.e(TAG, "nativeLoad threw for ${modelFile.name}", it)
            }.getOrDefault(0L)

            if (handle != 0L) {
                nativeHandle = handle
                activeModelName = displayName
                Log.i(TAG, "Nova TreeLM ready: $displayName (${modelFile.length() / (1024 * 1024)} MB, $threads threads)")
                return true
            }
            return false
        }
    }

    override fun beamDecode(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        beamWidth: Int
    ): List<NeuralBeamHypothesis>? {
        val handle = nativeHandle
        if (handle == 0L || zrmCodes.isEmpty()) return null
        val raw = runCatching {
            nativeBeamDecode(
                handle,
                contextBefore,
                zrmCodes.toTypedArray(),
                lockedChars.toTypedArray(),
                beamWidth
            )
        }.onFailure {
            Log.e(TAG, "nativeBeamDecode failed", it)
        }.getOrNull() ?: return null

        val out = ArrayList<NeuralBeamHypothesis>(raw.size)
        for (item in raw) {
            val tab = item.lastIndexOf('\t')
            if (tab <= 0) continue
            val text = item.substring(0, tab)
            val score = item.substring(tab + 1).toFloatOrNull() ?: continue
            out.add(NeuralBeamHypothesis(text, score))
        }
        return out.ifEmpty { null }
    }

    override fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? {
        val handle = nativeHandle
        if (handle == 0L || candidates.isEmpty()) return null
        return runCatching {
            nativeScoreCandidates(handle, contextBefore, candidates.toTypedArray())
        }.onFailure {
            Log.e(TAG, "nativeScoreCandidates failed", it)
        }.getOrNull()
    }

    fun close() {
        synchronized(lock) { unloadLocked() }
    }

    private fun unloadLocked() {
        val h = nativeHandle
        if (h != 0L) {
            nativeHandle = 0L
            runCatching { nativeDestroy(h) }
        }
    }

    private external fun nativeLoad(modelPath: String, charmapPath: String, threads: Int, cap: Int): Long
    private external fun nativeBeamDecode(
        handle: Long,
        contextBefore: String,
        zrmCodes: Array<String>,
        lockedChars: Array<String>,
        beamWidth: Int
    ): Array<String>?
    private external fun nativeScoreCandidates(handle: Long, contextBefore: String, candidates: Array<String>): FloatArray?
    private external fun nativeDestroy(handle: Long)

    companion object {
        private const val TAG = "NativeNeuralLm"
        private val libraryLoaded = AtomicBoolean(false)

        init {
            val ok = runCatching {
                System.loadLibrary("nova_lm_jni")
                true
            }.getOrDefault(false)
            libraryLoaded.set(ok)
        }

        fun isNativeLibraryAvailable(): Boolean = libraryLoaded.get()

        private fun defaultMobileThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            return when {
                cores >= 8 -> 4
                cores >= 4 -> 3
                else -> 2
            }
        }
    }
}
