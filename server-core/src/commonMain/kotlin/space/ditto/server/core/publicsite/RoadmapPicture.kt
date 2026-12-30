package space.ditto.server.core.publicsite

/**
 * A project's public roadmap as a picture for a readme, one for a dark and one for a light page. GitHub shows it through its
 * own proxy, where no script, font or other file can be loaded, so everything is in the picture.
 */
object RoadmapPicture {
    private class Colours(val ground: String, val edge: String, val ink: String, val muted: String, val accent: String, val done: String)

    private val DARK = Colours("#1a1a24", "#33323f", "#e5e1e9", "#a9a5b5", "#c6bfff", "#9fd9a8")
    private val LIGHT = Colours("#f7f3fc", "#dcd6e6", "#1c1b20", "#605c6b", "#5b4ea8", "#1f6c3b")
    private const val FONTS = "system-ui, -apple-system, Segoe UI, Roboto, Helvetica, Arial, sans-serif"
    private const val TOP = 72
    private const val ROW = 36

    fun draw(project: String, sections: List<PublicSection>, dark: Boolean): String {
        val c = if (dark) DARK else LIGHT
        val (shown, more) = PublicSite.next(sections)
        val height = TOP + shown.size * ROW + (if (more > 0) ROW else 0) + 12
        return buildString {
            append("""<svg xmlns="http://www.w3.org/2000/svg" width="800" height="$height" viewBox="0 0 800 $height" role="img" aria-label="${escapeHtml("$project roadmap")}" font-family="$FONTS">""")
            append("""<rect x=".5" y=".5" width="799" height="${height - 1}" rx="16" fill="${c.ground}" stroke="${c.edge}"/>""")
            append("""<text x="24" y="44" font-size="20" font-weight="600" fill="${c.ink}">${escapeHtml(short(project, 50))}</text>""")
            append("""<text x="776" y="44" text-anchor="end" font-size="14" fill="${c.muted}">Roadmap</text>""")
            shown.forEachIndexed { i, e ->
                val y = TOP + i * ROW
                val colour = when (e.state) { PublicState.PLANNED -> c.muted; PublicState.ACTIVE -> c.accent; PublicState.DONE -> c.done }
                append("""<svg x="22" y="${y + 8}" width="20" height="20" viewBox="0 -960 960 960"><path fill="$colour" d="${PublicIcons.of(e.state)}"/></svg>""")
                append("""<text x="54" y="${y + 23}" font-size="15" fill="${c.ink}">${escapeHtml(short(e.title, 68))}</text>""")
                append("""<text x="776" y="${y + 23}" text-anchor="end" font-size="13" fill="${c.muted}">${e.state.label}</text>""")
            }
            if (more > 0) append("""<text x="54" y="${TOP + shown.size * ROW + 23}" font-size="14" fill="${c.accent}">+ $more more</text>""")
            append("</svg>")
        }
    }

    private fun short(text: String, most: Int): String = if (text.length <= most) text else text.take(most - 1).dropLastWhile { it.isHighSurrogate() || it == ' ' } + "…"
}
