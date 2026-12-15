package com.novaime.android.engine

/**
 * Host-JVM test bridge to the Android JNI implementation compiled for the host.
 *
 * The native symbols are renamed (`HostNativeNeuralLm`) by the optional host benchmark build;
 * production code uses [NativeNeuralLm]. This file is only used by the gated host benchmark test.
 */
internal class HostNativeNeuralLm {
    private var handle: Long = 0L

    val isReady: Boolean
        get() = handle != 0L

    fun load(modelFile: java.io.File, charmapFile: java.io.File, rareFile: java.io.File, threads: Int, cap: Int): Boolean {
        handle = nativeLoad(modelFile.absolutePath, charmapFile.absolutePath, rareFile.absolutePath, threads, cap)
        return handle != 0L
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

    fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeLoad(modelPath: String, charmapPath: String, rarePath: String, threads: Int, cap: Int): Long
    private external fun nativeBeamDecodeWithCandidates(
        handle: Long,
        contextBefore: String,
        zrmCodes: Array<String>,
        lockedChars: Array<String>,
        extraCandidates: Array<String>,
        beamWidth: Int
    ): Array<String>?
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
