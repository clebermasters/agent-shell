package com.agentshell.feature.terminal

private const val ESC = "\u001b"
// Cursor, Home/End and F1–F4 keys can begin with CSI or SS3 in xterm.
private val cursorOrFunctionKey = Regex("""$ESC(?:\[|O)(?:1;([1-8]))?([ABCDHFPQRS])""")
private val tildeKey = Regex("""$ESC\[(2|3|5|6|15|17|18|19|20|21|23|24)(?:;([1-8]))?~""")

internal fun applyTerminalModifiers(
    data: String,
    shift: Boolean = false,
    alt: Boolean = false,
    ctrl: Boolean = false,
): String {
    if (!shift && !alt && !ctrl) return data

    if (data.startsWith(ESC)) {
        // xterm numbers modifier combinations starting at 1. Merge modifiers
        // already encoded by a physical keyboard with those selected on the bar.
        val bits = (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
        fun parameter(existing: String): Int = 1 + (((existing.toIntOrNull() ?: 1) - 1) or bits)
        cursorOrFunctionKey.matchEntire(data)?.let { match ->
            val (existing, key) = match.destructured
            return "$ESC[1;${parameter(existing)}$key"
        }
        tildeKey.matchEntire(data)?.let { match ->
            val (key, existing) = match.destructured
            return "$ESC[$key;${parameter(existing)}~"
        }
        return data
    }

    if (shift && data == "\t") return "$ESC[Z"
    val ch = data.singleOrNull()
    val text = when {
        ctrl && ch == ' ' -> "\u0000"
        ctrl && ch != null && (ch in 'a'..'z' || ch in 'A'..'_') ->
            (ch.code and 31).toChar().toString()
        shift && ch != null -> data.uppercase()
        else -> data
    }
    return if (alt && !text.startsWith(ESC)) ESC + text else text
}
