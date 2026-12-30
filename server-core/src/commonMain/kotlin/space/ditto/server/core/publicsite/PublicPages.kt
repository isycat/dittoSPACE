package space.ditto.server.core.publicsite

import space.ditto.core.ProjectDto

/** The HTML of the public site. Everything that comes from outside this file goes through [escapeHtml] or [PublicMarkdown]. */
class PublicPages(
    private val site: PublicSite,
    /** `/public`, or where a preview is. Links between the pages start with it. */
    private val base: String,
    /** Where the app's own files are: empty, or `/space`. */
    private val appBase: String,
    private val preview: Boolean,
) {
    suspend fun projects(): String {
        val list = site.projects().joinToString("") { p ->
            """<li><a class="card" href="$base/${p.id}">${icon(p)}<span><b>${escapeHtml(p.name)}</b>""" +
                (if (p.description.isBlank()) "" else "<small>${escapeHtml(p.description)}</small>") + "</span></a></li>"
        }
        return shell("Projects", null, """<main class="narrow"><h1>Projects</h1>${if (list.isEmpty()) "<p>Nothing is public here yet.</p>" else "<ul class=\"projects\">$list</ul>"}</main>""")
    }

    suspend fun project(p: ProjectDto): String {
        val sections = site.sections(p)
        val pages = site.places(p).filter { it.page != null }
        val linked = sections.orEmpty().flatMap { s -> s.entries.flatMap { it.items } }.mapTo(HashSet()) { it.id }
        val others = site.items(p).filter { it.id !in linked }
        val body = buildString {
            append("""<main class="narrow"><header class="about">${icon(p)}<div><h1>${escapeHtml(p.name)}</h1>""")
            if (p.description.isNotBlank()) append("<p>${escapeHtml(p.description)}</p>")
            append("</div></header>")
            if (sections != null) append("<section><h2>Roadmap</h2>${roadmapList(p, sections)}</section>")
            if (pages.isNotEmpty()) append("<section><h2>Wiki</h2>${tree(p, null)}</section>")
            if (others.isNotEmpty()) append("<section><h2>Items</h2><ul class=\"items\">${others.joinToString("") { item(p, it) }}</ul></section>")
            append("</main>")
        }
        return shell(p.name, p, body, p.description)
    }

    suspend fun roadmap(p: ProjectDto): String? {
        val sections = site.sections(p) ?: return null
        return shell("Roadmap", p, """<main class="narrow"><h1>Roadmap</h1>${roadmapList(p, sections)}</main>""")
    }

    private fun roadmapList(p: ProjectDto, sections: List<PublicSection>): String = sections.joinToString("") { s ->
        """<section class="rm"><h3>${escapeHtml(s.name)}</h3><ul>""" + s.entries.joinToString("") { e ->
            val date = if (e.state == PublicState.DONE) e.doneAt else e.target
            """<li class="${e.state.name.lowercase()}"><div class="entry"><b>${escapeHtml(e.title)}</b>""" +
                (if (date.isBlank()) "" else "<small>${escapeHtml(date)}</small>") + mark(e.state) + "</div>" +
                (if (e.items.isEmpty()) "" else "<ul class=\"items\">${e.items.joinToString("") { item(p, it) }}</ul>") + "</li>"
        } + "</ul></section>"
    }

    private fun item(p: ProjectDto, i: PublicItem): String =
        """<li><a href="$base/${p.id}/items/${escapeHtml(i.id)}"><span class="id">${escapeHtml(i.id)}</span> ${escapeHtml(i.title)}</a>${mark(i.state)}</li>"""

    private fun mark(state: PublicState) = """<span class="state ${state.name.lowercase()}">${state.label}</span>"""

    suspend fun item(p: ProjectDto, item: PublicItem, text: String): String {
        val body = PublicMarkdown.render(text, site.links(p, base)).html
        return shell(
            item.title, p,
            """<main class="narrow"><header class="item"><span class="id">${escapeHtml(item.id)}</span>${mark(item.state)}<h1>${escapeHtml(item.title)}</h1></header>""" +
                """<article class="md breaks">$body</article></main>""",
        )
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
        val toc = text.headings.filter { it !== ownTitle && it.level <= 3 }
        val body = """<div class="wiki"><nav class="tree" aria-label="Pages">${tree(p, place.path)}</nav><main><article class="md">""" +
            (if (ownTitle == null) "<h1>${escapeHtml(place.title)}</h1>" else "") + text.html + "</article></main>" +
            (if (toc.size < 2) "" else """<nav class="toc" aria-label="On this page">${toc.joinToString("") { "<a class=\"l${it.level}\" href=\"#${escapeHtml(it.id)}\">${it.html}</a>" }}</nav>""") + "</div>"
        return shell(place.title, p, body)
    }

    private suspend fun tree(p: ProjectDto, current: String?): String = site.places(p).joinToString("", "<ul class=\"pages\">", "</ul>") { place ->
        val depth = if (place.path.isEmpty()) 0 else place.path.count { it == '/' }
        val title = escapeHtml(place.title)
        val here = if (place.path == current) " aria-current=\"page\"" else ""
        val link = if (place.page == null) "<span>$title</span>" else "<a href=\"${escapeHtml("$base/${p.id}/wiki/${place.path}".trimEnd('/'))}\"$here>$title</a>"
        "<li class=\"d${depth.coerceAtMost(5)}\">$link</li>"
    }

    fun notFound(): String = shell("Page not found", "", null, """<main class="narrow"><h1>Page not found</h1></main>""", "")

    private fun icon(p: ProjectDto): String {
        val sign = p.iconEmoji.ifBlank { p.icon }.trim()
        return when {
            p.iconImage.isNotBlank() -> """<img class="icon" src="$base/${p.id}/icon" alt="">"""
            sign.isNotEmpty() && sign.length <= 16 && sign.none { it.code < 0x80 } -> """<span class="icon" aria-hidden="true">${escapeHtml(sign)}</span>"""
            else -> """<span class="icon" aria-hidden="true">${escapeHtml(p.name.take(1).uppercase())}</span>"""
        }
    }

    private suspend fun menu(p: ProjectDto): String = buildString {
        append("<nav class=\"menu\">")
        if (site.places(p).any { it.page != null }) append("<a href=\"$base/${p.id}/wiki\">Wiki</a>")
        if (site.sections(p) != null) append("<a href=\"$base/${p.id}/roadmap\">Roadmap</a>")
        // Hidden until site.js sees that this browser is signed in, so that the page is the same for everybody.
        append("<a class=\"submit\" href=\"$appBase/p/${p.id}/items?new=1\">Submit item</a></nav>")
    }

    private fun shell(title: String, menu: String, project: ProjectDto?, body: String, about: String): String = buildString {
        val full = if (project == null || title == project.name) title else "$title · ${project.name}"
        append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<meta name=\"color-scheme\" content=\"dark light\"><title>${escapeHtml(full)}</title>")
        if (about.isNotBlank()) append("<meta name=\"description\" content=\"${escapeHtml(about.take(200))}\">")
        append("<link rel=\"icon\" href=\"$appBase/favicon.png\">")
        for (css in listOf("font", "tokens")) append("<link rel=\"stylesheet\" href=\"$appBase/css/$css.css\">")
        append("<link rel=\"stylesheet\" href=\"$appBase/public/site.css?v=$VERSION\"><script src=\"$appBase/public/site.js?v=$VERSION\"></script></head><body>")
        if (preview) append("<p class=\"preview\" role=\"status\">Preview. Only people who may switch the public site on can open this.</p>")
        append("<header class=\"bar\">")
        if (project == null) append("<a class=\"home\" href=\"$appBase/public\">Projects</a>") else append("<a class=\"home\" href=\"$base/${project.id}\">${escapeHtml(project.name)}</a>")
        append(menu).append("</header>").append(body).append("</body></html>")
    }

    private suspend fun shell(title: String, project: ProjectDto?, body: String, about: String = ""): String =
        shell(title, if (project == null) "" else menu(project), project, body, about)

    companion object {
        /** Browsers keep the two files below for long, so their address changes with what is in them. */
        val VERSION: String = shortHash(PUBLIC_CSS + PUBLIC_JS)
    }
}

/** Plain on purpose until the drawings of the public pages are there. */
const val PUBLIC_CSS: String = """
body{margin:0;background:var(--md-sys-color-surface);color:var(--md-sys-color-on-surface);font:16px/1.6 var(--md-sys-typescale-font)}
a{color:var(--md-sys-color-accent-text)}
small,.id{color:var(--md-sys-color-on-surface-variant)}
.bar{display:flex;gap:16px;align-items:center;padding:12px 24px}
.menu{display:flex;gap:16px;margin-left:auto}
.submit{display:none}
.signed-in .submit{display:inline}
.narrow{max-width:760px;margin:0 auto;padding:24px}
.wiki{display:grid;grid-template-columns:240px minmax(0,760px) 200px;gap:32px;padding:24px;justify-content:center}
ul.pages,ul.items,ul.projects,.rm ul{list-style:none;padding:0}
.pages .d1{padding-left:16px}.pages .d2{padding-left:32px}.pages .d3,.pages .d4,.pages .d5{padding-left:48px}
.icon{width:40px;height:40px;object-fit:contain;display:inline-grid;place-items:center;font-size:24px}
.card,.about,.entry{display:flex;gap:16px;align-items:center}
.card small{display:block}
.state{margin-left:auto;font-size:13px}
.items li{display:flex;gap:12px}
.md img{max-width:100%;height:auto}
.md pre{overflow:auto;padding:12px;background:var(--md-sys-color-surface-container);border-radius:var(--md-sys-shape-sm)}
.md table{display:block;overflow:auto;border-collapse:collapse}
.md th,.md td{border:1px solid var(--md-sys-color-outline-variant);padding:6px 12px}
.md .center{text-align:center}.md .right{text-align:right}
.breaks p,.breaks li{white-space:pre-line}
.toc a{display:block}.toc .l3{padding-left:16px}
.preview{margin:0;padding:8px 24px;background:var(--md-sys-color-warn-container);color:var(--md-sys-color-on-warn-container)}
@media(max-width:1000px){.wiki{grid-template-columns:minmax(0,1fr)}.toc{display:none}.wiki .tree{order:2}}
"""

/**
 * The colours that were chosen in the app, or else the system's, and the button for people who are signed in. The app leaves
 * the note `ds-signed-in` in the browser, so nothing has to be asked of the server.
 */
const val PUBLIC_JS: String = """(function(){var d=document.documentElement,t=null,s=null;
try{t=localStorage.getItem("ds-theme");s=localStorage.getItem("ds-signed-in")}catch(e){}
if(t!=="light"&&t!=="dark")t=matchMedia("(prefers-color-scheme: light)").matches?"light":"dark";
if(t==="light")d.setAttribute("data-theme","light");
if(s)d.classList.add("signed-in")})();
"""
