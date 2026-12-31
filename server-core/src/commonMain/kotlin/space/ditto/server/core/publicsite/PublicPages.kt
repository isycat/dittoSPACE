package space.ditto.server.core.publicsite

import space.ditto.core.ProjectDto

/**
 * The HTML of the public site. Everything that comes from outside this file goes through [escapeHtml] or [PublicMarkdown].
 * The look is in the website's stylesheets: its own five and `public.css`.
 */
class PublicPages(
    private val site: PublicSite,
    /** `/public`, or where a preview is. Links between the pages start with it. */
    private val base: String,
    /** Where the app's own files are: empty, or `/space`. */
    private val appBase: String,
    private val preview: Boolean,
    /** The privacy page names somebody to write to, so it is linked. */
    private val privacy: Boolean = false,
) {
    private enum class Place { ROADMAP, WIKI }

    suspend fun projects(): String {
        val cards = site.projects().joinToString("") { p ->
            """<a class="tc tc-project cA" href="$base/${p.id}">${mark(p, "", tile = true)}<h2>${name(p)}</h2>""" +
                (if (p.description.isBlank()) "" else "<p>${escapeHtml(p.description)}</p>") + "</a>"
        }
        if (cards.isEmpty()) return shell("dittoSPACE", EMPTY)
        return shell("Projects", """<h1 class="pt">Projects</h1><div class="pubgrid">$cards</div>""")
    }

    suspend fun project(p: ProjectDto): String {
        val sections = site.sections(p)
        val next = sections?.let { PublicSite.next(it).first }.orEmpty()
        val linked = next.flatMap { it.items }.mapTo(HashSet()) { it.id }
        val others = site.items(p).filter { it.id !in linked }
        val pages = site.places(p).filter { it.page != null }
        val left = buildString {
            if (sections != null) {
                append("<section><h2>Roadmap</h2><div class=\"ilist\">")
                for (e in next) append(row("$base/${p.id}/roadmap#${e.anchor}", e.state, e.title, target(e)))
                append("</div><a class=\"btn txt more\" href=\"$base/${p.id}/roadmap\">Whole roadmap</a></section>")
            }
            if (others.isNotEmpty()) append("<section><h2>Items</h2><div class=\"ilist\">${others.joinToString("") { item(p, it) }}</div></section>")
        }
        val right = if (pages.isEmpty()) "" else "<section><h2>Wiki</h2><div class=\"ilist\">" + pages.joinToString("") {
            """<a class="it" href="${pageUrl(p, it)}"><span class="st">${icon(PublicIcons.PAGE)}</span><div class="ttl">${escapeHtml(it.title)}</div></a>"""
        } + "</div></section>"
        val logo = if (p.logo.isEmpty()) "" else "$base/${p.id}/logo"
        val hero = """<div class="glow">${if (logo.isEmpty()) "" else "<img alt=\"\" src=\"$logo\">"}</div><div class="pubhero">""" +
            (if (logo.isEmpty()) "" else "<img class=\"art\" alt=\"\" src=\"$logo\">") + "<div><h1>${mark(p, "")}${name(p)}</h1>" +
            (if (p.description.isBlank()) "" else "<p>${escapeHtml(p.description)}</p>") + "</div></div>"
        val columns = when {
            left.isEmpty() && right.isEmpty() -> ""
            left.isEmpty() -> right
            right.isEmpty() -> left
            else -> "<div class=\"pubcols\"><div>$left</div><div>$right</div></div>"
        }
        return shell(p.name, hero + (if (left.isEmpty() || right.isEmpty()) "<div class=\"pubcols one\"><div>$columns</div></div>" else columns), p, about = p.description)
    }

    suspend fun roadmap(p: ProjectDto): String? {
        val sections = site.sections(p) ?: return null
        val body = sections.joinToString("") { s ->
            "<section class=\"rmsec\">" + (if (s.name.isBlank()) "" else "<header class=\"subhead\">${escapeHtml(s.name)}</header>") + s.entries.joinToString("") { e ->
                """<div class="card r20 rmentry" id="${e.anchor}"><div class="rmtop">${sign(e.state)}<span class="rmtitle">${escapeHtml(e.title)}</span>${target(e)}<span class="word">${e.state.label}</span></div>""" +
                    (if (e.items.isEmpty()) "" else "<div class=\"ilist rmitems\">${e.items.joinToString("") { item(p, it) }}</div>") + "</div>"
            } + "</section>"
        }
        return shell("Roadmap", """<h1 class="pt">Roadmap</h1><div class="rmlist">$body</div>""", p, Place.ROADMAP)
    }

    suspend fun item(p: ProjectDto, item: PublicItem, text: String): String {
        val body = PublicMarkdown.render(text, site.links(p, base)).html
        val entry = site.sections(p).orEmpty().flatMap { it.entries }.firstOrNull { e -> e.items.any { it.id == item.id } }
        val facts = """<div class="facts"><span class="mono">${escapeHtml(item.id)}</span><span>${sign(item.state)}${item.state.label}</span>""" +
            (if (entry == null) "" else "<a href=\"$base/${p.id}/roadmap#${entry.anchor}\">${icon(PublicIcons.ROADMAP)}${escapeHtml(entry.title)}</a>") + "</div>"
        return shell(item.title, """<article class="itempg"><h1>${escapeHtml(item.title)}</h1>$facts<div class="raw mdx breaks">$body</div></article>""", p)
    }

    /** The page at [path], or the first one when [path] is empty and nobody wrote a first page. */
    suspend fun wiki(p: ProjectDto, path: String): String? {
        val places = site.places(p)
        val place = places.firstOrNull { it.path == path && it.page != null }
            ?: (if (path.isEmpty()) places.firstOrNull { it.page != null } else null)
            ?: return null
        val page = place.page ?: return null
        val text = PublicMarkdown.render(page.bodyMd, site.links(p, base, place.path))
        // The text often starts with the page's title. It is not shown twice.
        val ownTitle = text.headings.firstOrNull()?.takeIf { it.level == 1 && text.html.trimStart().startsWith("<h1 ") }
        val html = if (ownTitle == null) text.html else text.html.substringAfter("</h1>")
        val toc = text.headings.filter { it !== ownTitle && it.level <= 3 }
        val tree = places.joinToString("", "<nav class=\"wside\" aria-label=\"Pages\">", "</nav>") { other ->
            val depth = if (other.path.isEmpty()) 0 else other.path.count { it == '/' }
            val inner = """${icon(PublicIcons.PAGE, "s")}<span class="ell">${escapeHtml(other.title)}</span>"""
            val here = if (other.path == place.path) " on\" aria-current=\"page" else ""
            val style = "style=\"padding-left:${12 + 16 * depth.coerceAtMost(6)}px\""
            if (other.page == null) "<span class=\"wnode folder\" $style>$inner</span>" else "<a class=\"wnode$here\" $style href=\"${pageUrl(p, other)}\">$inner</a>"
        }
        val body = """<details class="pages"><summary>${icon(PublicIcons.PAGES)}Pages${icon(PublicIcons.OPEN)}</summary>$tree</details><div class="wiki">$tree<div class="wcols">""" +
            """<article class="wpage"><h1 class="wtitle">${ownTitle?.html ?: escapeHtml(place.title)}</h1><div class="raw mdx wbody">$html</div></article>""" +
            (if (toc.size < 2) "" else """<nav class="wtoc"><div class="lab">On this page</div>${toc.joinToString("") { "<a${if (it.level == 3) " class=\"sub\"" else ""} href=\"#${escapeHtml(it.id)}\">${it.html}</a>" }}</nav>""") + "</div></div>"
        return shell(place.title, body, p, Place.WIKI, wide = true)
    }

    fun notFound(): String = page("Page not found", "", """<h1 class="pt">Page not found</h1><a class="btn tonal" href="$appBase/public">All projects</a>""", null, false, "")

    private fun pageUrl(p: ProjectDto, place: PublicPlace) = escapeHtml("$base/${p.id}/wiki/${place.path}".trimEnd('/'))

    private fun icon(path: String, size: String = "") = """<span class="ico"><svg class="i $size" viewBox="0 -960 960 960" aria-hidden="true"><path d="$path"/></svg></span>"""

    private fun sign(state: PublicState): String = "<span class=\"st" + when (state) {
        PublicState.PLANNED -> ""
        PublicState.ACTIVE -> " wip"
        PublicState.DONE -> " done"
    } + "\">${icon(PublicIcons.of(state))}</span>"

    private fun row(href: String, state: PublicState, title: String, extra: String = "") =
        """<a class="it" href="${escapeHtml(href)}">${sign(state)}<div class="ttl"><span>${escapeHtml(title)}</span></div><div class="side">$extra${state.label}</div></a>"""

    private fun item(p: ProjectDto, i: PublicItem) = row("$base/${p.id}/items/${i.id}", i.state, i.title)

    private fun target(e: PublicEntry) =
        if (e.target.isBlank() || e.state == PublicState.DONE) "" else "<span class=\"pill\">${icon(PublicIcons.ROADMAP)}${escapeHtml(e.target)}</span>"

    /** A name of two parts, as in dataHub, is shown as two. */
    private fun name(p: ProjectDto): String {
        val first = TWO_PARTS.find(p.name)?.value ?: return escapeHtml(p.name)
        return "<span class=\"pname\">${escapeHtml(first)}<b>${escapeHtml(p.name.removePrefix(first))}</b></span>"
    }

    /** With [tile] the icon stands on its own ground. Otherwise the logo without one is shown, for who has it. */
    private fun mark(p: ProjectDto, size: String, tile: Boolean = false): String {
        val sign = p.iconEmoji.ifBlank { p.icon }.trim()
        val here = "$base/${p.id}"
        return when {
            p.logo.isNotEmpty() && !tile -> """<span class="mark $size clear"><img src="$here/logo" alt=""></span>"""
            p.iconImage.isNotBlank() -> """<span class="mark $size pic"><img src="$here/icon" alt=""></span>"""
            sign.isNotEmpty() && sign.length <= 16 && sign.none { it.code < 0x80 } -> """<span class="mark $size emo" aria-hidden="true">${escapeHtml(sign)}</span>"""
            else -> """<span class="mark $size" aria-hidden="true">${escapeHtml(p.name.take(1).uppercase())}</span>"""
        }
    }

    private suspend fun shell(title: String, body: String, p: ProjectDto? = null, place: Place? = null, wide: Boolean = false, about: String = ""): String {
        if (p == null) return page(title, "<a class=\"wordmark\" href=\"$appBase/public\">ditto<b>SPACE</b></a>", body, null, wide, about)
        val here = "$base/${p.id}"
        val places = buildString {
            fun add(to: Place, path: String, icon: String, label: String) {
                append("<a href=\"$here/$path\"${if (place == to) " aria-current=\"page\"" else ""}>${icon(icon)}<span>$label</span></a>")
            }
            if (site.sections(p) != null) add(Place.ROADMAP, "roadmap", PublicIcons.ROADMAP, "Roadmap")
            if (site.places(p).any { it.page != null }) add(Place.WIKI, "wiki", PublicIcons.WIKI, "Wiki")
        }
        val bar = """<a class="proj" href="$here">${mark(p, "sm")}<span class="ell">${name(p)}</span></a>""" +
            (if (places.isEmpty()) "" else "<nav class=\"seg viewseg\">$places</nav>") +
            // Hidden until public.js sees who this browser belongs to, so that the page is the same for everybody.
            """<a class="btn submit" href="$appBase/p/${p.id}/items?new=1" aria-label="Submit item">${icon(PublicIcons.ADD)}<span class="word">Submit item</span></a>"""
        return page(title, bar, (if (places.isEmpty()) "" else "<nav class=\"seg phoneseg\">$places</nav>") + body, p, wide, about)
    }

    private fun page(title: String, bar: String, body: String, p: ProjectDto?, wide: Boolean, about: String): String = buildString {
        val full = (if (p == null || title == p.name) title else "$title · ${p.name}") + if (preview) " (preview)" else ""
        append("<!DOCTYPE html><html lang=\"en\"${if (p == null) "" else " data-project=\"${p.id}\""}><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<meta name=\"color-scheme\" content=\"dark light\"><title>${escapeHtml(full)}</title>")
        if (about.isNotBlank()) append("<meta name=\"description\" content=\"${escapeHtml(about.take(200))}\">")
        append("<link rel=\"icon\" href=\"$appBase/favicon.png\">")
        for (css in STYLES) append("<link rel=\"stylesheet\" href=\"$appBase/css/$css.css\">")
        append("<script src=\"$appBase/public/site.js?v=$VERSION\"></script></head><body class=\"pub\"><header class=\"top\">")
        append("<a class=\"mark logo\" href=\"$appBase/public\" aria-label=\"All projects\">$BRACKETS</a>$bar</header>")
        append("<main${if (wide) " class=\"wide\"" else ""}>$body</main>")
        if (privacy) append("<footer><a href=\"$appBase/privacy\">Privacy</a></footer>")
        append("</body></html>")
    }

    companion object {
        private val TWO_PARTS = Regex("^[a-z]+(?=[A-Z0-9])")
        private val STYLES = listOf("font", "tokens", "app", "web", "parts", "public")
        private const val BRACKETS_SHAPE = " fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.1\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">" +
            "<path class=\"bl\" d=\"M9 4.5H5.5v15H9\"/><path class=\"br\" d=\"M15 4.5h3.5v15H15\"/></svg>"
        private const val BRACKETS = "<svg viewBox=\"0 0 24 24\"$BRACKETS_SHAPE"

        /** The head of a project's page, for the product itself, while no project is on the site. */
        private const val EMPTY = "<div class=\"glow\"><i></i></div><div class=\"pubhero own\"><div class=\"art own\"><svg viewBox=\"4.45 2 20 20\"$BRACKETS_SHAPE</div>" +
            "<div><h1><span class=\"mark clear\">$BRACKETS</span><span class=\"pname\">ditto<b>SPACE</b></span></h1><p>Nothing is public here yet.</p></div></div>"

        /** Browsers keep the script for long, so its address changes with what is in it. */
        val VERSION: String = shortHash(PUBLIC_JS)
    }
}

/**
 * The colours that were chosen in the app, or else the system's, and the button for people who are signed in. The app leaves
 * the projects they may send items to in the browser (`ds-submit`), so nothing has to be asked of the server.
 */
const val PUBLIC_JS: String = """(function(){var d=document.documentElement,t=null,s="";
try{t=localStorage.getItem("ds-theme");s=localStorage.getItem("ds-submit")||""}catch(e){}
if(t!=="light"&&t!=="dark")t=matchMedia("(prefers-color-scheme: light)").matches?"light":"dark";
d.setAttribute("data-theme",t);
if(s.split(" ").indexOf(d.getAttribute("data-project"))>=0)d.classList.add("may-submit")})();
"""
