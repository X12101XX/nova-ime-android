package com.novaime.android.engine

import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 神经网络字符级 Beam Search 单条完整候选结果。
 */
data class NeuralBeamHypothesis(
    val sentence: String,
    val logProb: Float
)

/**
 * 抽象的神经语言模型推理接口，同时支持：
 * 1. **电脑端同源束搜索（`beamDecode` / `beamDecodeWithCandidates`）**：
 *    - 字符词表模型（Nova-1 Base / Lite GPT-2）走逐音节字符级增量前缀树 Beam Search；
 *    - 通用 BPE 模型（Nova-1 Large / Ultra Qwen3）走桌面端同源 `bpe_v3` 音节同步多 token 束搜索 + 词库跳转。
 * 2. **整句候选打分（`scoreCandidates`）**：用于混合架构或未启用 `bpe_v3` 时的回退重排。
 */
interface NeuralSentenceReranker {
    val isReady: Boolean
    val activeModelName: String
    val isBpeV3: Boolean
        get() = false
    val handlesWordReadingPenalty: Boolean
        get() = false

    fun beamDecode(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        beamWidth: Int = 20
    ): List<NeuralBeamHypothesis>? = null

    fun beamDecodeWithCandidates(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        extraCandidates: List<String> = emptyList(),
        beamWidth: Int = 20
    ): List<NeuralBeamHypothesis>? = beamDecode(contextBefore, zrmCodes, lockedChars, beamWidth)

    fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray?
}

class NativeNeuralLm : NeuralSentenceReranker {

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    override var activeModelName: String = "基础神经网络 (未加载)"
        private set

    @Volatile
    override var isBpeV3: Boolean = false
        private set

    @Volatile
    override var handlesWordReadingPenalty: Boolean = false
        private set

    override val isReady: Boolean
        get() = nativeHandle != 0L

    /**
     * 读写锁彻底防止模型热切换 / 卸载与后台 JNI 推理之间的 Use-After-Free：
     * - `beamDecode` / `scoreCandidates` 持有读锁（在释放前保证 `nativeHandle` 绝对不被销毁）；
     * - `loadModel` / `close` 持有排他写锁（严格等待所有在途 JNI 调用彻底结束后才调用 `nativeDestroy`）。
     */
    private val rwLock = ReentrantReadWriteLock()

    fun loadModel(
        modelFile: File,
        charmapFile: File?,
        displayName: String,
        threads: Int = defaultMobileThreads(),
        rareFile: File? = null,
        lexiconFile: File? = null,
        wordReadingsFile: File? = null,
        cap: Int = 2048
    ): Boolean {
        if (!libraryLoaded.get()) {
            Log.w(TAG, "libnova_lm_jni unavailable on this ABI/runtime; falling back to Stage-1.")
            return false
        }
        if (!modelFile.isFile || modelFile.length() < 1024L) {
            Log.w(TAG, "Model file missing or invalid: ${modelFile.absolutePath}")
            return false
        }
        return rwLock.write {
            unloadLocked()
            val charmapPath = charmapFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
            val rarePath = rareFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
            val lexiconPath = lexiconFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
            val wordReadingsPath = wordReadingsFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
            val handle = runCatching {
                nativeLoad(
                    modelFile.absolutePath,
                    charmapPath,
                    rarePath,
                    lexiconPath,
                    wordReadingsPath,
                    threads,
                    cap
                )
            }.onFailure {
                Log.e(TAG, "nativeLoad threw for ${modelFile.name}", it)
            }.getOrDefault(0L)

            if (handle != 0L) {
                nativeHandle = handle
                activeModelName = displayName
                isBpeV3 = runCatching { nativeIsBpeV3(handle) }.getOrDefault(false)
                handlesWordReadingPenalty = lexiconPath.isNotEmpty() && wordReadingsPath.isNotEmpty()
                Log.i(
                    TAG,
                    "Nova TreeLM ready ($activeNativeVariant): $displayName " +
                        "(${modelFile.length() / (1024 * 1024)} MB, $threads threads, cap=$cap, bpe_v3=$isBpeV3)"
                )
                true
            } else {
                false
            }
        }
    }

    override fun beamDecode(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        beamWidth: Int
    ): List<NeuralBeamHypothesis>? {
        return beamDecodeWithCandidates(
            contextBefore = contextBefore,
            zrmCodes = zrmCodes,
            lockedChars = lockedChars,
            extraCandidates = emptyList(),
            beamWidth = beamWidth
        )
    }

    override fun beamDecodeWithCandidates(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        extraCandidates: List<String>,
        beamWidth: Int
    ): List<NeuralBeamHypothesis>? {
        if (zrmCodes.isEmpty()) return null
        val raw = rwLock.read {
            val handle = nativeHandle
            if (handle == 0L) return null
            runCatching {
                if (extraCandidates.isEmpty()) {
                    nativeBeamDecode(
                        handle,
                        contextBefore,
                        zrmCodes.toTypedArray(),
                        lockedChars.toTypedArray(),
                        beamWidth
                    )
                } else {
                    nativeBeamDecodeWithCandidates(
                        handle,
                        contextBefore,
                        zrmCodes.toTypedArray(),
                        lockedChars.toTypedArray(),
                        extraCandidates.toTypedArray(),
                        beamWidth
                    )
                }
            }.onFailure {
                Log.e(TAG, "nativeBeamDecodeWithCandidates failed", it)
            }.getOrNull()
        } ?: return null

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
        if (candidates.isEmpty()) return null
        return rwLock.read {
            val handle = nativeHandle
            if (handle == 0L) return null
            runCatching {
                nativeScoreCandidates(handle, contextBefore, candidates.toTypedArray())
            }.onFailure {
                Log.e(TAG, "nativeScoreCandidates failed", it)
            }.getOrNull()
        }
    }

    fun close() {
        rwLock.write { unloadLocked() }
    }

    private fun unloadLocked() {
        val h = nativeHandle
        isBpeV3 = false
        handlesWordReadingPenalty = false
        if (h != 0L) {
            nativeHandle = 0L
            runCatching { nativeDestroy(h) }
        }
    }

    private external fun nativeLoad(
        modelPath: String,
        charmapPath: String,
        rarePath: String,
        lexiconPath: String,
        wordReadingsPath: String,
        threads: Int,
        cap: Int
    ): Long
    private external fun nativeIsBpeV3(handle: Long): Boolean
    private external fun nativeBeamDecode(
        handle: Long,
        contextBefore: String,
        zrmCodes: Array<String>,
        lockedChars: Array<String>,
        beamWidth: Int
    ): Array<String>?
    private external fun nativeBeamDecodeWithCandidates(
        handle: Long,
        contextBefore: String,
        zrmCodes: Array<String>,
        lockedChars: Array<String>,
        extraCandidates: Array<String>,
        beamWidth: Int
    ): Array<String>?
    private external fun nativeScoreCandidates(handle: Long, contextBefore: String, candidates: Array<String>): FloatArray?
    private external fun nativeDestroy(handle: Long)

    companion object {
        private const val TAG = "NativeNeuralLm"
        private val libraryLoaded = AtomicBoolean(false)

        @Volatile
        var activeNativeVariant: String = "unavailable"
            private set

        init {
            val preferDotprod = cpuSupportsArmDotprodAndFp16()
            val ok = if (preferDotprod) {
                runCatching {
                    System.loadLibrary("nova_lm_jni_dotprod")
                    activeNativeVariant = "ARMv8.2+ dotprod/fp16"
                    true
                }.getOrElse {
                    loadBaselineLibrary()
                }
            } else {
                loadBaselineLibrary()
            }
            libraryLoaded.set(ok)
        }

        private fun loadBaselineLibrary(): Boolean {
            return runCatching {
                System.loadLibrary("nova_lm_jni")
                activeNativeVariant = "ARMv8.0 baseline"
                true
            }.getOrDefault(false)
        }

        /**
         * 运行时探测 CPU 是否同时支持 ARMv8.2 `asimddp` (dotprod) 与 `asimdhp`/`fphp` (fp16)：
         * 老款 ARMv8.0 / 8.1 设备（如 Cortex-A53）自动回退基线 `libnova_lm_jni.so`，杜绝 SIGILL 崩溃！
         */
        internal fun parseArmDotprodFp16Support(cpuInfoText: String): Boolean {
            val featureLine = cpuInfoText.lineSequence()
                .firstOrNull { it.startsWith("Features", ignoreCase = true) }
                ?: return false
            val tokens = featureLine.substringAfter(':').lowercase()
                .split(' ', '\t')
                .filter { it.isNotEmpty() }
                .toSet()
            val hasDotprod = "asimddp" in tokens
            val hasFp16 = "asimdhp" in tokens || "fphp" in tokens
            return hasDotprod && hasFp16
        }

        private fun cpuSupportsArmDotprodAndFp16(): Boolean {
            return runCatching {
                val file = File("/proc/cpuinfo")
                if (!file.canRead()) return@runCatching false
                parseArmDotprodFp16Support(file.readText())
            }.getOrDefault(false)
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
