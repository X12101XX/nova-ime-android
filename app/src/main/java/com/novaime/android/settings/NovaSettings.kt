package com.novaime.android.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 主题外观模式（向 Gboard 主题设置看齐）。
 */
enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色")
}

/**
 * 单手模式（向 Gboard 单手键盘看齐）。
 */
enum class OneHandedMode(val label: String) {
    OFF("关闭"),
    LEFT("左手模式"),
    RIGHT("右手模式")
}

/**
 * 拼音输入方案（与桌面端 Nova 官方 schemes 完全一致）。
 */
enum class PinyinScheme(val label: String, val shortLabel: String, val assetFile: String?) {
    FULL_PINYIN("星语全拼", "星语全拼", null),
    ZRM_SHUANGPIN("自然码双拼", "自然码", "schemes/zrm.tsv"),
    XIAOHE_SHUANGPIN("小鹤双拼", "小鹤双拼", "schemes/flypy.tsv"),
    MSPY_SHUANGPIN("微软双拼", "微软双拼", "schemes/mspy.tsv"),
    SOGOU_SHUANGPIN("搜狗双拼", "搜狗双拼", "schemes/sogou.tsv");

    val isShuangpin: Boolean
        get() = assetFile != null

    /** 微软双拼与搜狗双拼使用 `;` 作为 `ing` 韵母键。 */
    val usesSemicolonKey: Boolean
        get() = this == MSPY_SHUANGPIN || this == SOGOU_SHUANGPIN
}

/**
 * 顶部 44dp 工具栏可供用户自由勾选/排序的小工具（不再固定死，也不浪费空间显示当前中文方案文字）。
 */
enum class ToolbarAction(val label: String) {
    CLIPBOARD("剪贴板"),
    TEXT_EDIT("文本选择"),
    FLOATING("悬浮键盘"),
    NUMPAD("数字键盘"),
    RESIZE("调整大小"),
    ONE_HANDED("单手模式"),
    SYMBOLS("常用符号"),
    LANGUAGE("中英切换"),
    CLEAR_BUFFER("清空输入")
}

/**
 * Nova 星语输入法全部可调配置项（向 Gboard 两级设置体系与自定义尺寸体验看齐）。
 */
data class NovaSettings(
    // 语言与输入方案
    val pinyinScheme: PinyinScheme = PinyinScheme.FULL_PINYIN,
    val showShuangpinHints: Boolean = false,
    val fuzzyPinyin: Boolean = false,
    val autoSpaceAfterEnglish: Boolean = true,
    val doubleSpacePeriod: Boolean = false,
    val autoCapitalizeEnglish: Boolean = true,

    // 主题与外观
    val dynamicColor: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val showKeyBorders: Boolean = true,
    /** 键帽字体缩放倍率（0.85f .. 1.25f），基准字号已调大至 23sp 以匹配 Gboard 比例。 */
    val keyFontScale: Float = 1.0f,

    // 布局与完全自定义高度（支持图四同款交互拖拽调整大小）
    /** 键盘总高度（含 44dp 顶栏），支持 192dp..360dp 任意连续自定义，默认 256dp 贴合 Gboard 紧凑比例。 */
    val keyboardHeightDp: Float = DEFAULT_KEYBOARD_HEIGHT_DP,
    /** 键盘底部抬高偏移量（0dp..72dp），支持在图四拖拽调整大小界面中上下移动键盘位置。 */
    val keyboardBottomOffsetDp: Float = 0f,
    val oneHandedMode: OneHandedMode = OneHandedMode.OFF,
    /** Gboard 同款悬浮窗口模式（横竖屏皆可自由拖拽缩放，彻底规避横屏挖孔屏偏移）。 */
    val floatingMode: Boolean = false,
    val floatingWidthDp: Float = DEFAULT_FLOATING_WIDTH_DP,
    val floatingHeightDp: Float = DEFAULT_FLOATING_HEIGHT_DP,
    /** 悬浮键盘在安全区内的水平归一化位置（0f=靠左, 0.5f=居中, 1f=靠右）。 */
    val floatingOffsetXFraction: Float = 0.5f,
    /** 悬浮键盘距底部安全区的抬升高度（dp）。 */
    val floatingOffsetYDp: Float = 24f,
    val showNumberRow: Boolean = false,
    val showLongPressHints: Boolean = true,
    val showLanguageSwitchKey: Boolean = true,

    // 按键反馈
    val keyPreviewPopup: Boolean = true,
    /** 按键气泡抬手后的停留时长（30..300 ms，用户可在偏好设置或键盘快捷设置中自由微调）。 */
    val keyPreviewDurationMs: Int = 100,
    val soundOnKeypress: Boolean = false,
    val soundVolumePercent: Int = 40,
    val hapticFeedback: Boolean = true,
    val hapticDurationMs: Int = 16,
    val longPressDelayMs: Int = 300,

    // 滑行控制
    val spacebarCursorControl: Boolean = true,
    val deleteSwipeChunk: Boolean = true,

    // 星语 44dp 顶栏与正文内联增强
    val inlinePreeditEnabled: Boolean = true,
    val inlineConfidenceSpans: Boolean = true,
    val leftOverflowWarning: Boolean = true,
    val showRewrittenHighlight: Boolean = true,

    // 用户自由定制的顶部 44dp 快捷功能栏（最多显示 5 个自选控件 + 右侧固定小设置入口）
    val toolbarActions: List<ToolbarAction> = DEFAULT_TOOLBAR_ACTIONS,
    val clipboardHistoryEnabled: Boolean = true
) {
    companion object {
        const val DEFAULT_KEYBOARD_HEIGHT_DP = 256f
        const val MIN_KEYBOARD_HEIGHT_DP = 192f
        const val MAX_KEYBOARD_HEIGHT_DP = 360f
        const val MAX_BOTTOM_OFFSET_DP = 72f
        const val DEFAULT_FLOATING_WIDTH_DP = 324f
        const val MIN_FLOATING_WIDTH_DP = 264f
        const val MAX_FLOATING_WIDTH_DP = 460f
        const val DEFAULT_FLOATING_HEIGHT_DP = 236f
        const val MIN_FLOATING_HEIGHT_DP = 184f
        const val MAX_FLOATING_HEIGHT_DP = 320f
        const val MAX_FLOATING_OFFSET_Y_DP = 360f
        val DEFAULT_TOOLBAR_ACTIONS = listOf(
            ToolbarAction.CLIPBOARD,
            ToolbarAction.TEXT_EDIT,
            ToolbarAction.FLOATING,
            ToolbarAction.NUMPAD,
            ToolbarAction.RESIZE
        )
    }
}

class NovaSettingsRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<NovaSettings> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = readFromPrefs()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun update(transform: (NovaSettings) -> NovaSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        writeToPrefs(next)
    }

    fun resetToDefaults() {
        val defaults = NovaSettings()
        _settings.value = defaults
        writeToPrefs(defaults)
    }

    private fun readFromPrefs(): NovaSettings {
        return NovaSettings(
            pinyinScheme = prefs.getString("pinyin_scheme", PinyinScheme.FULL_PINYIN.name)
                ?.let { runCatching { PinyinScheme.valueOf(it) }.getOrNull() }
                ?: PinyinScheme.FULL_PINYIN,
            showShuangpinHints = prefs.getBoolean("show_shuangpin_hints", false),
            fuzzyPinyin = prefs.getBoolean("fuzzy_pinyin", false),
            autoSpaceAfterEnglish = prefs.getBoolean("auto_space_after_english", true),
            doubleSpacePeriod = prefs.getBoolean("double_space_period", false),
            autoCapitalizeEnglish = prefs.getBoolean("auto_capitalize_english", true),
            dynamicColor = prefs.getBoolean("dynamic_color", true),
            themeMode = prefs.getString("theme_mode", ThemeMode.SYSTEM.name)
                ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            showKeyBorders = prefs.getBoolean("show_key_borders", true),
            keyFontScale = prefs.getFloat("key_font_scale", 1.0f).coerceIn(0.85f, 1.25f),
            keyboardHeightDp = prefs.getFloat("keyboard_height_dp", NovaSettings.DEFAULT_KEYBOARD_HEIGHT_DP)
                .coerceIn(NovaSettings.MIN_KEYBOARD_HEIGHT_DP, NovaSettings.MAX_KEYBOARD_HEIGHT_DP),
            keyboardBottomOffsetDp = prefs.getFloat("keyboard_bottom_offset_dp", 0f)
                .coerceIn(0f, NovaSettings.MAX_BOTTOM_OFFSET_DP),
            oneHandedMode = prefs.getString("one_handed_mode", OneHandedMode.OFF.name)
                ?.let { runCatching { OneHandedMode.valueOf(it) }.getOrNull() }
                ?: OneHandedMode.OFF,
            floatingMode = prefs.getBoolean("floating_mode", false),
            floatingWidthDp = prefs.getFloat("floating_width_dp", NovaSettings.DEFAULT_FLOATING_WIDTH_DP)
                .coerceIn(NovaSettings.MIN_FLOATING_WIDTH_DP, NovaSettings.MAX_FLOATING_WIDTH_DP),
            floatingHeightDp = prefs.getFloat("floating_height_dp", NovaSettings.DEFAULT_FLOATING_HEIGHT_DP)
                .coerceIn(NovaSettings.MIN_FLOATING_HEIGHT_DP, NovaSettings.MAX_FLOATING_HEIGHT_DP),
            floatingOffsetXFraction = prefs.getFloat("floating_offset_x_fraction", 0.5f)
                .coerceIn(0f, 1f),
            floatingOffsetYDp = prefs.getFloat("floating_offset_y_dp", 24f)
                .coerceIn(0f, NovaSettings.MAX_FLOATING_OFFSET_Y_DP),
            showNumberRow = prefs.getBoolean("show_number_row", false),
            showLongPressHints = prefs.getBoolean("show_long_press_hints", true),
            showLanguageSwitchKey = prefs.getBoolean("show_language_switch_key", true),
            keyPreviewPopup = prefs.getBoolean("key_preview_popup", true),
            keyPreviewDurationMs = prefs.getInt("key_preview_duration_ms", 100).coerceIn(30, 300),
            soundOnKeypress = prefs.getBoolean("sound_on_keypress", false),
            soundVolumePercent = prefs.getInt("sound_volume_percent", 40).coerceIn(0, 100),
            hapticFeedback = prefs.getBoolean("haptic_feedback", true),
            hapticDurationMs = prefs.getInt("haptic_duration_ms", 16).coerceIn(5, 60),
            longPressDelayMs = prefs.getInt("long_press_delay_ms", 300).coerceIn(150, 700),
            spacebarCursorControl = prefs.getBoolean("spacebar_cursor_control", true),
            deleteSwipeChunk = prefs.getBoolean("delete_swipe_chunk", true),
            inlinePreeditEnabled = prefs.getBoolean("inline_preedit_enabled", true),
            inlineConfidenceSpans = prefs.getBoolean("inline_confidence_spans", true),
            leftOverflowWarning = prefs.getBoolean("left_overflow_warning", true),
            showRewrittenHighlight = prefs.getBoolean("show_rewritten_highlight", true),
            toolbarActions = prefs.getString("toolbar_actions", null)
                ?.split(',')
                ?.mapNotNull { runCatching { ToolbarAction.valueOf(it) }.getOrNull() }
                ?.distinct()
                ?.ifEmpty { NovaSettings.DEFAULT_TOOLBAR_ACTIONS }
                ?: NovaSettings.DEFAULT_TOOLBAR_ACTIONS,
            clipboardHistoryEnabled = prefs.getBoolean("clipboard_history_enabled", true)
        )
    }

    private fun writeToPrefs(s: NovaSettings) {
        prefs.edit()
            .putString("pinyin_scheme", s.pinyinScheme.name)
            .putBoolean("show_shuangpin_hints", s.showShuangpinHints)
            .putBoolean("fuzzy_pinyin", s.fuzzyPinyin)
            .putBoolean("auto_space_after_english", s.autoSpaceAfterEnglish)
            .putBoolean("double_space_period", s.doubleSpacePeriod)
            .putBoolean("auto_capitalize_english", s.autoCapitalizeEnglish)
            .putBoolean("dynamic_color", s.dynamicColor)
            .putString("theme_mode", s.themeMode.name)
            .putBoolean("show_key_borders", s.showKeyBorders)
            .putFloat("key_font_scale", s.keyFontScale)
            .putFloat("keyboard_height_dp", s.keyboardHeightDp)
            .putFloat("keyboard_bottom_offset_dp", s.keyboardBottomOffsetDp)
            .putString("one_handed_mode", s.oneHandedMode.name)
            .putBoolean("floating_mode", s.floatingMode)
            .putFloat("floating_width_dp", s.floatingWidthDp)
            .putFloat("floating_height_dp", s.floatingHeightDp)
            .putFloat("floating_offset_x_fraction", s.floatingOffsetXFraction)
            .putFloat("floating_offset_y_dp", s.floatingOffsetYDp)
            .putBoolean("show_number_row", s.showNumberRow)
            .putBoolean("show_long_press_hints", s.showLongPressHints)
            .putBoolean("show_language_switch_key", s.showLanguageSwitchKey)
            .putBoolean("key_preview_popup", s.keyPreviewPopup)
            .putInt("key_preview_duration_ms", s.keyPreviewDurationMs)
            .putBoolean("sound_on_keypress", s.soundOnKeypress)
            .putInt("sound_volume_percent", s.soundVolumePercent)
            .putBoolean("haptic_feedback", s.hapticFeedback)
            .putInt("haptic_duration_ms", s.hapticDurationMs)
            .putInt("long_press_delay_ms", s.longPressDelayMs)
            .putBoolean("spacebar_cursor_control", s.spacebarCursorControl)
            .putBoolean("delete_swipe_chunk", s.deleteSwipeChunk)
            .putBoolean("inline_preedit_enabled", s.inlinePreeditEnabled)
            .putBoolean("inline_confidence_spans", s.inlineConfidenceSpans)
            .putBoolean("left_overflow_warning", s.leftOverflowWarning)
            .putBoolean("show_rewritten_highlight", s.showRewrittenHighlight)
            .putString("toolbar_actions", s.toolbarActions.joinToString(",") { it.name })
            .putBoolean("clipboard_history_enabled", s.clipboardHistoryEnabled)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "nova_ime_settings"

        @Volatile
        private var instance: NovaSettingsRepository? = null

        fun getInstance(context: Context): NovaSettingsRepository {
            return instance ?: synchronized(this) {
                instance ?: NovaSettingsRepository(context).also { instance = it }
            }
        }
    }
}
