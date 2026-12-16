package com.novaime.android.engine

import com.novaime.android.model.Chunk
import com.novaime.android.settings.PinyinScheme

/**
 * 分词边界调整方向（对应 44dp 选词态中的「左并一字 / 右拆一字」）。
 */
enum class BoundaryDirection {
    /** 将当前词块与左侧相邻词块合并为一个词块。 */
    MERGE_LEFT,

    /** 将当前词块最右侧的一个音节/字拆出，成为新的独立词块。 */
    SPLIT_RIGHT
}

/**
 * 引擎运行选项，由 Gboard 对齐设置实时注入。
 */
data class EngineOptions(
    val pinyinScheme: PinyinScheme = PinyinScheme.FULL_PINYIN,
    /** 光标前已有上下文（供 nova-lm KV-cache 上下文窗口使用）。 */
    val contextBeforeCursor: String = ""
)

/**
 * 解码结果。
 */
data class DecodeResult(
    val rawInput: String,
    val chunks: List<Chunk>,
    /** 本次局部重解码影响到的起始词块索引；null 表示全量新解码。 */
    val redecodedFromIndex: Int? = null
)

/**
 * 分词边界微调结果。
 */
data class BoundaryAdjustResult(
    val rawInput: String,
    val chunks: List<Chunk>,
    val focusedChunkIndex: Int,
    val changed: Boolean
)

/**
 * 原位拼音编辑重解码结果。
 */
data class RawPinyinEditResult(
    val rawInput: String,
    val chunks: List<Chunk>,
    val focusedChunkIndex: Int
)

/**
 * Nova 星语语言模型与输入引擎桥接接口（接口先行设计）。
 *
 * 后续接入 native `librime` + `nova-lm` 时，仅需实现本接口即可无缝替换 `MockNovaEngine`，
 * 前端状态机、44dp 顶栏和 Inline Preedit 无需任何改动。
 */
interface NovaEngineBridge {
    val engineName: String

    /**
     * 当前活跃语言模型期望的已上屏上文字符数（普通字符模型与桌面端 `nova_lm/context: 30` 对齐，
     * 通用 BPE `bpe_v3` 与桌面端 `nova_lm.cc:prepare()` 的 180 字符窗口对齐）。
     */
    val preferredContextChars: Int
        get() = 30

    /**
     * 对当前完整原始字母流执行 Stage-1 极速整句解码（< 2ms，不阻塞按键主线程）。
     */
    fun decodeSentence(
        rawInput: String,
        previousChunks: List<Chunk> = emptyList(),
        options: EngineOptions = EngineOptions()
    ): DecodeResult

    /**
     * 可选的 Stage-2 本地神经网络异步重排（仅在后台线程调用，绝不阻塞 UI 线程）。
     * 若神经网络未就绪或维持 Stage-1 首选不变则返回 null。
     */
    fun refineWithNeuralLm(
        rawInput: String,
        currentChunks: List<Chunk>,
        options: EngineOptions = EngineOptions()
    ): DecodeResult? = null

    /**
     * 锁定 `chunkIndex` 词块为 `chosenText`，并**仅对其右侧词块重新解码**。
     */
    fun lockChunkAndRedecodeRight(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        chosenText: String,
        options: EngineOptions = EngineOptions()
    ): DecodeResult

    /**
     * 调整 `chunkIndex` 词块的分词边界（左并一字 / 右拆一字）并刷新该词块及其右侧备选。
     */
    fun adjustChunkBoundary(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        direction: BoundaryDirection,
        options: EngineOptions = EngineOptions()
    ): BoundaryAdjustResult

    /**
     * 修改指定词块的原始拼音字母串（修正漏按或误按的声母/韵母）并实时触发重解码。
     */
    fun editChunkRawPinyin(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        newRawPinyin: String,
        options: EngineOptions = EngineOptions()
    ): RawPinyinEditResult

    /**
     * 提交整句上屏时回调引擎（用于更新方案感知的用户词频、词对与上下文历史缓存）。
     */
    fun onCommitSentence(
        committedText: String,
        chunks: List<Chunk>,
        options: EngineOptions = EngineOptions()
    ) {}

    /**
     * 清空会话内部状态（切换焦点、取消输入或上屏后调用）。
     */
    fun resetSession()
}

/**
 * 预留的 JNI 原生引擎桩（对应未来 `libnova_ime_jni.so` -> `librime` + `nova-lm`）。
 * 当前版本未打包 native `.so`，保留完整签名规范供下一阶段直接对接。
 */
@Suppress("unused")
class NativeNovaEngineStub : NovaEngineBridge {
    override val engineName: String = "Nova Native (librime + nova-lm JNI stub)"

    override fun decodeSentence(
        rawInput: String,
        previousChunks: List<Chunk>,
        options: EngineOptions
    ): DecodeResult {
        error("NativeNovaEngineStub is a JNI placeholder; link libnova_ime_jni.so to enable.")
    }

    override fun lockChunkAndRedecodeRight(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        chosenText: String,
        options: EngineOptions
    ): DecodeResult {
        error("NativeNovaEngineStub is a JNI placeholder.")
    }

    override fun adjustChunkBoundary(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        direction: BoundaryDirection,
        options: EngineOptions
    ): BoundaryAdjustResult {
        error("NativeNovaEngineStub is a JNI placeholder.")
    }

    override fun editChunkRawPinyin(
        rawInput: String,
        currentChunks: List<Chunk>,
        chunkIndex: Int,
        newRawPinyin: String,
        options: EngineOptions
    ): RawPinyinEditResult {
        error("NativeNovaEngineStub is a JNI placeholder.")
    }

    override fun resetSession() {
        // Future: nativeResetSession(nativeHandle)
    }

    companion object {
        // 预留的 JNI 方法契约：
        // private external fun nativeCreate(userDataDir: String, modelPath: String): Long
        // private external fun nativeDecode(handle: Long, rawInput: String, lockedMask: IntArray): String
        // private external fun nativeLockAndRedecode(handle: Long, chunkIndex: Int, chosenText: String): String
        // private external fun nativeAdjustBoundary(handle: Long, chunkIndex: Int, dir: Int): String
        // private external fun nativeDestroy(handle: Long)
    }
}
