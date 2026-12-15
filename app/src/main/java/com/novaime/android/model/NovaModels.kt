package com.novaime.android.model

/**
 * 词块置信度与状态语义（与桌面端 Nova 四色语义保持一致，但在移动端通过 M3 克制色阶呈现）。
 */
enum class ChunkConfidence {
    /** 高把握（原蓝色）：纯文本无边框无背景，最大限度降噪。 */
    HIGH_CONFIDENCE,

    /** 模型改写（原紫色）：极浅 tertiaryContainer 胶囊底色，轻度提示复核。 */
    MODEL_REWRITTEN,

    /** 低把握/疑似错键（原橙色）：暖色 errorContainer + 底部细虚线，高优先级吸引扫视。 */
    LOW_CONFIDENCE,

    /** 用户手动确认锁定（原绿色语义）：词块左侧 2dp 细竖条/小圆点，后续重解码不修改该词。 */
    LOCKED
}

/**
 * 选词态中的单个备选词条。
 */
data class CandidateOption(
    val text: String,
    /** 词频/置信度参考（0..100，仅作内部或轻量显示参考，null 表示未知）。 */
    val share: Int? = null,
    val isModelRecommended: Boolean = false
)

/**
 * 整句待输出区中的单个词块（Chunk）。
 *
 * `rawRange` 记录该词块在完整原始按键字母流中的字符区间 [start, endExclusive)，
 * 以便未来无缝对接 `librime + nova-lm` 的 `NovaUIBlock(from, to)`。
 */
data class Chunk(
    val id: String,
    val text: String,
    val rawPinyin: String,
    val rawRange: IntRange,
    val confidence: ChunkConfidence,
    val isLocked: Boolean = confidence == ChunkConfidence.LOCKED,
    val candidates: List<CandidateOption> = emptyList(),
    /** 引擎标识该词块是否支持向左合并一字 / 向右拆分一字。 */
    val canMergeLeft: Boolean = false,
    val canSplitRight: Boolean = false,
    /** 重解码代次，用于仅对右侧刷新的词块触发轻量淡入动画。 */
    val decodeGeneration: Long = 0L,
    /** 是否已经过 Stage-2 神经网络精排（用于续写前缀稳定器，防止新打字时回退至粗糙的 Stage-1 句意）。 */
    val isNeuralRefined: Boolean = false,
    /**
     * 当前词块解码时实际采用的规范全拼音节（空格分隔，如 `xi an`）。
     * 全拼存在 `xian = xian / xi an`、`fangan = fang an / fan gan` 等切分歧义；
     * 后续 Stage-2 字符级 Beam 必须沿用解码器选定的切分，不能重新做贪心最长匹配。
     */
    val canonicalPinyin: String? = null
)

/**
 * 44dp 固定高度单行顶栏的显示状态机。
 * 严禁双行堆叠或高浮层，所有交互在 44dp 单行内原地变形切换。
 */
sealed interface TopBarMode {
    /** 空缓冲区时的极简工具栏（Gboard 风格快捷入口）。 */
    data object Idle : TopBarMode

    /** 状态 A：待输出区（Staging Bar），横向平铺整句词块。 */
    data object Staging : TopBarMode

    /** 状态 B：原地变形备选条，针对指定索引词块展示备选 Chip 与分词微调。 */
    data class CandidateSelect(
        val chunkIndex: Int,
        /** 进入选词态前记录的 StagingBar 滚动快照，返回时防止手指下方位移。 */
        val savedScrollIndex: Int = 0,
        val savedScrollOffset: Int = 0
    ) : TopBarMode

    /** 状态 B 子态：原地原始拼音字母编辑态（修正漏按/误按的声母或韵母）。 */
    data class PinyinEdit(
        val chunkIndex: Int,
        val editingPinyin: String,
        val cursorPosition: Int,
        val savedScrollIndex: Int = 0,
        val savedScrollOffset: Int = 0
    ) : TopBarMode
}

/**
 * 待输出区（StagingBar）水平滚动指令，用于严格区分「自动滚至末尾」与「锁死锚点防跳动」。
 */
sealed interface ScrollDirective {
    val revision: Long

    /** 连续输入新字母时：默认右对齐自动平滑滚至末尾。 */
    data class AutoScrollToEnd(override val revision: Long = 0L) : ScrollDirective

    /** 选词锁定后局部重解码：锁死锚点及其左侧偏移，只淡入刷新右侧变化词块。 */
    data class KeepAnchor(
        val anchorChunkIndex: Int,
        val savedScrollIndex: Int,
        val savedScrollOffset: Int,
        override val revision: Long
    ) : ScrollDirective

    /** 点击左侧「溢出存疑提示」或正文光标反推：平滑滚动到目标词块。 */
    data class ScrollToChunk(
        val chunkIndex: Int,
        override val revision: Long
    ) : ScrollDirective
}

enum class InputMode {
    CHINESE,
    ENGLISH
}

enum class ShiftState {
    OFF,
    ONCE,
    CAPS_LOCK
}

enum class KeyboardPage {
    ALPHA,
    SYMBOLS_PRIMARY,
    SYMBOLS_SECONDARY,
    NUMPAD,
    /** Gboard 同款文本编辑与方向键选择面板 */
    TEXT_EDIT,
    /** Gboard 同款剪贴板历史与置顶面板 */
    CLIPBOARD,
    /** 键盘内嵌小设置与顶栏功能自由定制面板 */
    QUICK_SETTINGS
}

enum class CursorDirection {
    LEFT,
    RIGHT,
    UP,
    DOWN,
    LINE_START,
    LINE_END
}

enum class TextContextAction {
    SELECT_ALL,
    CUT,
    COPY,
    PASTE
}

enum class ImeActionType {
    ENTER,
    SEND,
    SEARCH,
    DONE,
    NEXT,
    GO
}

/**
 * 整句输入法前端的不可变 UI 状态（单向数据流核心模型）。
 */
data class ImeUiState(
    /** 完整原始输入字母流（如 "woxiangqubeijingkanxiangshanfengye"）。 */
    val rawInput: String = "",
    /** 引擎解码输出的词块序列。 */
    val chunks: List<Chunk> = emptyList(),
    /** 44dp 单行顶栏当前模式。 */
    val topBarMode: TopBarMode = TopBarMode.Idle,
    /** 待输出区水平滚动策略。 */
    val scrollDirective: ScrollDirective = ScrollDirective.AutoScrollToEnd(0L),
    /** 最近一次局部重解码影响到的右侧起始索引（>= 此索引的词块做轻量淡入刷新）。 */
    val refreshedFromIndex: Int? = null,
    val refreshToken: Long = 0L,
    /** 中英文输入模式。 */
    val inputMode: InputMode = InputMode.CHINESE,
    /** Shift 大小写状态（英文模式生效，中文模式短按可切换中英）。 */
    val shiftState: ShiftState = ShiftState.OFF,
    /** 键盘页面（26键 / 符号页1 / 符号页2）。 */
    val keyboardPage: KeyboardPage = KeyboardPage.ALPHA,
    /** 当前宿主输入框请求的回车键动作类型。 */
    val imeAction: ImeActionType = ImeActionType.ENTER,
    /** 宿主环境是否已触发 Inline Preedit 降级（如剥离 Span 或点击正文强行上屏）。 */
    val inlineDegraded: Boolean = false,
    /** 降级原因简要说明（用于测试沙盒诊断展示，不在生产键盘中喧宾夺主）。 */
    val degradedReason: String? = null,
    /** 引擎名称/诊断标签（如 MockNovaEngine / NativeLibrime）。 */
    val engineLabel: String = "Nova Mock v1"
) {
    val hasComposingContent: Boolean
        get() = rawInput.isNotEmpty() || chunks.isNotEmpty()

    val composedSentence: String
        get() = chunks.joinToString(separator = "") { it.text }

    /**
     * 计算某词块在 `composedSentence` 中的字符起止范围 [start, endExclusive)。
     */
    fun chunkTextRanges(): List<IntRange> {
        var cursor = 0
        return chunks.map { chunk ->
            val start = cursor
            val end = cursor + chunk.text.length
            cursor = end
            start until end
        }
    }

    /**
     * 根据正文未上屏区内的相对字符偏移反推命中的词块索引。
     */
    fun findChunkIndexAtTextOffset(relativeOffset: Int): Int? {
        if (chunks.isEmpty() || relativeOffset < 0) return null
        val ranges = chunkTextRanges()
        for ((idx, range) in ranges.withIndex()) {
            if (relativeOffset in range) return idx
        }
        // 点在句尾紧贴最后一个字右侧时，命中最后一个词块
        val totalLen = composedSentence.length
        if (relativeOffset == totalLen && chunks.isNotEmpty()) {
            return chunks.lastIndex
        }
        return null
    }
}
