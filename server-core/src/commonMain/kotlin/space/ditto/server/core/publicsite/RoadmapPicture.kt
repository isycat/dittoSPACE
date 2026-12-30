package space.ditto.server.core.publicsite

/**
 * A project's public roadmap as a picture for a readme. GitHub shows it through its own proxy, where no script, font or
 * other file can be loaded, so everything is in the picture.
 */
object RoadmapPicture {
    private const val WIDTH = 800
    private const val ROW = 40
    private const val TOP = 72
    private const val MOST = 8

    fun draw(project: String, sections: List<PublicSection>): String {
        val all = sections.flatMap { it.entries }
        val open = all.filter { it.state != PublicState.DONE }.sortedBy { if (it.state == PublicState.ACTIVE) 0 else 1 }
        val entries = open + all.filter { it.state == PublicState.DONE }.sortedByDescending { it.doneAt }
        val shown = entries.take(MOST)
        val more = entries.size - shown.size
        val height = TOP + shown.size * ROW + (if (more > 0) ROW else 0) + 12
        return buildString {
            append("""<svg xmlns="http://www.w3.org/2000/svg" width="$WIDTH" height="$height" viewBox="0 0 $WIDTH $height" role="img" aria-label="${escapeHtml("Roadmap of $project")}">""")
            append(STYLE)
            append("""<rect class="bg" x=".5" y=".5" width="${WIDTH - 1}" height="${height - 1}" rx="22"/>""")
            append("""<text class="t" x="28" y="44">${escapeHtml(short(project, 50))}</text><text class="s" x="${WIDTH - 28}" y="44" text-anchor="end">Roadmap</text>""")
            shown.forEachIndexed { i, e ->
                val y = TOP + i * ROW + 20
                append(mark(e.state, y))
                append("""<text class="e" x="64" y="${y + 5}">${escapeHtml(short(e.title, 66))}</text>""")
                append("""<text class="s" x="${WIDTH - 28}" y="${y + 5}" text-anchor="end">${e.state.label}</text>""")
            }
            if (more > 0) append("""<text class="s" x="64" y="${TOP + shown.size * ROW + 25}">+ $more more</text>""")
            append("</svg>")
        }
    }

    private fun mark(state: PublicState, y: Int): String = when (state) {
        PublicState.PLANNED -> """<circle class="o" cx="40" cy="$y" r="8"/>"""
        PublicState.ACTIVE -> """<circle class="o" cx="40" cy="$y" r="8"/><path class="f" d="M40 ${y - 8}a8 8 0 0 1 0 16z"/>"""
        PublicState.DONE -> """<circle class="f" cx="40" cy="$y" r="9"/><path class="c" d="M36 ${y}l3 3 5-6"/>"""
    }

    private fun short(text: String, most: Int): String = if (text.length <= most) text else text.take(most - 1).dropLastWhile { it.isHighSurrogate() || it == ' ' } + "…"

    private const val STYLE = "<style>text{font-family:-apple-system,'Segoe UI',Roboto,Ubuntu,sans-serif}.bg{fill:#fcf8ff;stroke:#cac4d0}.t{font-size:20px;font-weight:600;fill:#1c1b22}" +
        ".e{font-size:15px;fill:#1c1b22}.s{font-size:13px;fill:#48454f}.o{fill:none;stroke:#5d50a8;stroke-width:2}.f{fill:#5d50a8}.c{fill:none;stroke:#fcf8ff;stroke-width:2}" +
        "@media(prefers-color-scheme:dark){.bg{fill:#111118;stroke:#363545}.t,.e{fill:#ecebf5}.s{fill:#a9a7c1}.o{stroke:#bcb1f1}.f{fill:#bcb1f1}.c{stroke:#111118}}</style>"
}
