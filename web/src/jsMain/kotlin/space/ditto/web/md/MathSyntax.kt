package space.ditto.web.md

/**
 * Math in running text, as on GitHub: `$x$`, `` $`x`$ `` and `$$x$$`. A single `$` only opens before a
 * non-space and only closes after a non-space with no letter or digit behind it, so "$5 and $10" stays text.
 */
internal object MathSyntax {
    const val TOKEN = "mdMath"
    private const val DOLLAR = 36
    private const val BACKTICK = 96
    private const val BACKSLASH = 92

    private fun isLineEnd(c: Int) = c < -2
    private fun isSpace(c: Int) = c < 0 || c == 32
    private fun isWord(c: Int) = c in 48..57 || c in 65..90 || c in 97..122

    fun syntax(): dynamic {
        val construct: dynamic = js("({})")
        construct.name = TOKEN
        construct.tokenize = { effects: dynamic, ok: dynamic, nok: dynamic -> tokenize(effects, ok, nok) }
        construct.previous = { code: Int? -> code == null || (!isWord(code) && code != DOLLAR && code != BACKSLASH) }
        val text: dynamic = js("({})")
        text[DOLLAR] = construct
        val out: dynamic = js("({})")
        out.text = text
        return out
    }

    private fun tokenize(effects: dynamic, ok: dynamic, nok: dynamic): (Int?) -> dynamic {
        var size = 0
        var ticked = false
        var length = 0
        var last = 0
        lateinit var data: (Int?) -> dynamic

        fun eat(code: Int?) {
            effects.consume(code)
            last = code ?: 0
            length++
        }
        val escaped: (Int?) -> dynamic = { code ->
            if (code == null || isLineEnd(code)) data(code) else { eat(code); data }
        }
        val closed: (Int?) -> dynamic = { code ->
            when {
                size == 2 && code == DOLLAR -> { effects.consume(code); effects.exit(TOKEN); ok }
                size == 1 && (code == null || !isWord(code)) -> { effects.exit(TOKEN); ok(code) }
                else -> data(code)
            }
        }
        data = { code ->
            when {
                code == null -> nok(code)
                isLineEnd(code) -> {
                    effects.enter("lineEnding"); eat(code); effects.exit("lineEnding"); data
                }
                code == BACKSLASH && !ticked -> { eat(code); escaped }
                code == DOLLAR && length > 0 && (size == 2 || (if (ticked) last == BACKTICK && length > 1 else !isSpace(last))) -> {
                    eat(code); closed
                }
                else -> { eat(code); data }
            }
        }
        lateinit var open: (Int?) -> dynamic
        open = { code ->
            when {
                code == DOLLAR && size < 2 -> { effects.consume(code); size++; open }
                size == 1 && code == BACKTICK -> { ticked = true; effects.consume(code); data }
                size == 1 && (code == null || isSpace(code)) -> nok(code)
                else -> data(code)
            }
        }
        return { code -> effects.enter(TOKEN); open(code) }
    }

    /** The formula without its delimiters, and whether it stands on its own line. */
    fun content(source: String): Pair<String, Boolean> = when {
        source.startsWith("$$") -> source.removeSurrounding("$$").trim() to true
        source.startsWith("\$`") -> source.removePrefix("\$`").removeSuffix("`\$") to false
        else -> source.removeSurrounding("$") to false
    }

    private val BLOCK_LINE = Regex("^( {0,3}(?:> ?)*)\\$\\$[ \\t]*$")
    private val FENCE_LINE = Regex("^ {0,3}(?:> ?)*[ \\t]*(`{3,}|~{3,})")

    /** A `$$` line up to the next `$$` line is a formula block; it reads the same as a ```math block. */
    fun blocksToFences(md: String): String {
        if ("$$" !in md) return md
        val lines = md.split('\n').toMutableList()
        var fence: String? = null
        var i = 0
        while (i < lines.size) {
            val mark = FENCE_LINE.find(lines[i])?.groupValues?.get(1)
            val openFence = fence
            if (openFence != null) {
                if (mark != null && mark[0] == openFence[0] && mark.length >= openFence.length) fence = null
            } else if (mark != null) {
                fence = mark
            } else {
                val prefix = BLOCK_LINE.find(lines[i])?.groupValues?.get(1)
                val end = if (prefix == null) -1 else (i + 1 until lines.size).firstOrNull { BLOCK_LINE.find(lines[it])?.groupValues?.get(1) == prefix } ?: -1
                if (end > i + 1 && (i + 1 until end).none { "```" in lines[it] }) {
                    lines[i] = "$prefix```math"
                    lines[end] = "$prefix```"
                    i = end
                }
            }
            i++
        }
        return lines.joinToString("\n")
    }
}
