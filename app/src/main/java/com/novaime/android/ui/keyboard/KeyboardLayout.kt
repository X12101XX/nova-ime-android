package com.novaime.android.ui.keyboard

import com.novaime.android.model.InputMode
import com.novaime.android.model.KeyboardPage

/**
 * 单个键帽定义（支持长按二级符号，对齐 Gboard 布局习惯）。
 */
data class KeySpec(
    val label: String,
    val output: String = label,
    val longPressSymbol: String? = null,
    val weight: Float = 1f,
    val role: KeyRole = KeyRole.LETTER
)

enum class KeyRole {
    LETTER,
    NUMBER,
    FUNCTION,
    SPACE,
    PRIMARY_ACTION
}

object KeyboardLayouts {

    val numberRow: List<KeySpec> = listOf(
        KeySpec("1", "1", role = KeyRole.NUMBER),
        KeySpec("2", "2", role = KeyRole.NUMBER),
        KeySpec("3", "3", role = KeyRole.NUMBER),
        KeySpec("4", "4", role = KeyRole.NUMBER),
        KeySpec("5", "5", role = KeyRole.NUMBER),
        KeySpec("6", "6", role = KeyRole.NUMBER),
        KeySpec("7", "7", role = KeyRole.NUMBER),
        KeySpec("8", "8", role = KeyRole.NUMBER),
        KeySpec("9", "9", role = KeyRole.NUMBER),
        KeySpec("0", "0", role = KeyRole.NUMBER)
    )

    val qwertyRow1: List<KeySpec> = listOf(
        KeySpec("q", "q", "1"),
        KeySpec("w", "w", "2"),
        KeySpec("e", "e", "3"),
        KeySpec("r", "r", "4"),
        KeySpec("t", "t", "5"),
        KeySpec("y", "y", "6"),
        KeySpec("u", "u", "7"),
        KeySpec("i", "i", "8"),
        KeySpec("o", "o", "9"),
        KeySpec("p", "p", "0")
    )

    val qwertyRow2: List<KeySpec> = listOf(
        KeySpec("a", "a", "@"),
        KeySpec("s", "s", "#"),
        KeySpec("d", "d", "$"),
        KeySpec("f", "f", "_"),
        KeySpec("g", "g", "&"),
        KeySpec("h", "h", "-"),
        KeySpec("j", "j", "+"),
        KeySpec("k", "k", "("),
        KeySpec("l", "l", ")")
    )

    val qwertyRow3: List<KeySpec> = listOf(
        KeySpec("z", "z", "*"),
        KeySpec("x", "x", "\""),
        KeySpec("c", "c", "'"),
        KeySpec("v", "v", ":"),
        KeySpec("b", "b", ";"),
        KeySpec("n", "n", "!"),
        KeySpec("m", "m", "?")
    )

    /**
     * 对标 Gboard 中/英文符号 1 页与 2 页布局（覆盖所有高频中文全角标点、括号、书名号及英文编程符号）。
     */
    fun symbolRows(page: KeyboardPage, inputMode: InputMode): Triple<List<KeySpec>, List<KeySpec>, List<KeySpec>> {
        val zh = inputMode == InputMode.CHINESE
        return if (page == KeyboardPage.SYMBOLS_PRIMARY) {
            Triple(
                numberRow,
                if (zh) {
                    listOf(
                        KeySpec("@", "@"),
                        KeySpec("#", "#"),
                        KeySpec("¥", "¥", "$"),
                        KeySpec("_", "_"),
                        KeySpec("&", "&"),
                        KeySpec("-", "-", "——"),
                        KeySpec("+", "+"),
                        KeySpec("（", "（", "("),
                        KeySpec("）", "）", ")"),
                        KeySpec("/", "/")
                    )
                } else {
                    listOf(
                        KeySpec("@", "@"),
                        KeySpec("#", "#"),
                        KeySpec("$", "$", "¥"),
                        KeySpec("_", "_"),
                        KeySpec("&", "&"),
                        KeySpec("-", "-"),
                        KeySpec("+", "+"),
                        KeySpec("(", "("),
                        KeySpec(")", ")"),
                        KeySpec("/", "/")
                    )
                },
                if (zh) {
                    listOf(
                        KeySpec("*", "*"),
                        KeySpec("“", "“", "\""),
                        KeySpec("”", "”", "'"),
                        KeySpec("：", "：", ":"),
                        KeySpec("；", "；", ";"),
                        KeySpec("！", "！", "!"),
                        KeySpec("？", "？", "?")
                    )
                } else {
                    listOf(
                        KeySpec("*", "*"),
                        KeySpec("\"", "\""),
                        KeySpec("'", "'"),
                        KeySpec(":", ":"),
                        KeySpec(";", ";"),
                        KeySpec("!", "!"),
                        KeySpec("?", "?")
                    )
                }
            )
        } else {
            Triple(
                listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "△").map { KeySpec(it, it) },
                if (zh) {
                    listOf("、", "……", "——", "·", "「", "」", "【", "】", "《", "》").map { KeySpec(it, it) }
                } else {
                    listOf("£", "¥", "€", "¢", "^", "°", "=", "{", "}", "\\").map { KeySpec(it, it) }
                },
                listOf("%", "©", "®", "™", "✓", "[", "]").map { KeySpec(it, it) }
            )
        }
    }
}
