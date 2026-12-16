package com.novaime.android.engine

import java.io.File

/**
 * Host-JVM test bridge to the Android JNI implementation compiled for the host.
 *
 * The native symbols are renamed (`HostNativeNeuralLm`) by the optional host benchmark build;
 * production code uses [NativeNeuralLm]. This file is only used by host replay/benchmark tests.
 */
internal class HostNativeNeuralLm {
    private var handle: Long = 0L

    val isReady: Boolean
        get() = handle != 0L

    var isBpeV3: Boolean = false
        private set

    var handlesWordReadingPenalty: Boolean = false
        private set

    fun load(
        modelFile: File,
        charmapFile: File,
        rareFile: File,
        lexiconFile: File? = null,
        wordReadingsFile: File? = null,
        threads: Int = 4,
        cap: Int = 2048
    ): Boolean {
        close()
        val lexPath = lexiconFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
        val wrPath = wordReadingsFile?.takeIf { it.isFile }?.absolutePath.orEmpty()
        handle = nativeLoad(
            modelFile.absolutePath,
            charmapFile.absolutePath,
            rareFile.absolutePath,
            lexPath,
            wrPath,
            threads,
            cap
        )
        if (handle != 0L) {
            isBpeV3 = nativeIsBpeV3(handle)
            handlesWordReadingPenalty = lexPath.isNotEmpty() && wrPath.isNotEmpty()
            return true
        }
        return false
    }

    fun beamDecodeWithCandidates(
        contextBefore: String,
        zrmCodes: List<String>,
        lockedChars: List<String>,
        extraCandidates: List<String>,
        beamWidth: Int
    ): List<NeuralBeamHypothesis>? {
        val raw = nativeBeamDecodeWithCandidates(
            handle,
            contextBefore,
            zrmCodes.toTypedArray(),
            lockedChars.toTypedArray(),
            extraCandidates.toTypedArray(),
            beamWidth
        ) ?: return null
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

    fun scoreCandidates(contextBefore: String, candidates: List<String>): FloatArray? {
        if (handle == 0L || candidates.isEmpty()) return null
        return nativeScoreCandidates(handle, contextBefore, candidates.toTypedArray())
    }

    fun close() {
        isBpeV3 = false
        handlesWordReadingPenalty = false
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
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
    private external fun nativeBeamDecodeWithCandidates(
        handle: Long,
        contextBefore: String,
        zrmCodes: Array<String>,
        lockedChars: Array<String>,
        extraCandidates: Array<String>,
        beamWidth: Int
    ): Array<String>?
    private external fun nativeScoreCandidates(
        handle: Long,
        contextBefore: String,
        candidates: Array<String>
    ): FloatArray?
    private external fun nativeDestroy(handle: Long)

    companion object {
        @Volatile
        private var loaded = false

        fun loadLibrary(path: String) {
            if (loaded) return
            System.load(path)
            loaded = true
        }
    }
}
