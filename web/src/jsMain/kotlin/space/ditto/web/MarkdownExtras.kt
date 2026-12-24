package space.ditto.web

import kotlinx.browser.document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLImageElement
import kotlin.js.Promise
import kotlin.js.json

/**
 * The parts of rendered markdown that need the live page: people's names, code colours, emoji codes, math and
 * diagrams. The big libraries are separate files that only load when a text on screen uses them.
 */
object MarkdownExtras {
    const val PERSON = "mdat"
    const val EMOJI = "mdemoji"

    private class Library(private val load: () -> Promise<dynamic>) {
        var ready: dynamic = null
            private set
        private var loading: Promise<dynamic>? = null

        /** Runs [use] at once when the library is there, else after it loaded. If it can't load, the text stays as written. */
        fun with(use: (dynamic) -> Unit) {
            if (ready != null) { use(ready); return }
            val p = loading ?: load().also { loading = it }
            p.then<Unit>({ lib -> ready = lib; use(lib) }, { e -> loading = null; console.warn("markdown extra not loaded", e) })
        }
    }

    private val highlighter = Library { js("import('highlight.js/lib/common')").unsafeCast<Promise<dynamic>>() }
    private val emoji = Library { js("import('gemoji')").unsafeCast<Promise<dynamic>>() }
    private val math = Library { js("import('temml')").unsafeCast<Promise<dynamic>>() }
    private val diagrams = Library { js("import('mermaid/dist/mermaid.min.js')").unsafeCast<Promise<dynamic>>() }

    private fun Element.all(selector: String): List<HTMLElement> {
        val found = querySelectorAll(selector)
        return (0 until found.length).map { found.item(it) as HTMLElement }
    }

    fun needsPeople(html: String) = PERSON in html
    fun needsTheme(html: String) = "mdmermaid" in html

    /** [person] gives the id's kind: null when nobody has that id. */
    fun enhance(root: HTMLElement, me: String?, person: (String) -> Person?) {
        root.all(".$PERSON").forEach { showPerson(it, me, person) }
        root.all(".mdcolor").forEach(::showColor)
        root.all(".$EMOJI").takeIf { it.isNotEmpty() }?.let { found -> emoji.with { lib -> found.forEach { showEmoji(it, lib) } } }
        root.all("pre > code[class]").takeIf { it.isNotEmpty() }?.let { found -> highlighter.with { lib -> found.forEach { colorCode(it, lib.default) } } }
        root.all(".mdmath").takeIf { it.isNotEmpty() }?.let { found -> math.with { lib -> found.forEach { showMath(it, lib.default) } } }
        root.all(".mdmermaid").takeIf { it.isNotEmpty() }?.let { found -> diagrams.with { found.forEach(::showDiagram) } }
    }

    private fun asText(el: HTMLElement, text: String) {
        val parent = el.parentNode ?: return
        parent.replaceChild(document.createTextNode(text), el)
        parent.normalize()
    }

    private fun showPerson(el: HTMLElement, me: String?, person: (String) -> Person?) {
        val id = el.textContent.orEmpty().removePrefix("@")
        val who = person(id)
        if (who == null) { asText(el, "@$id"); return }
        el.className = if (id == me) "at me" else "at"
        el.setAttribute("data-pid", id)
        if (who.agent) el.textContent = "@🤖 $id"
    }

    private fun showEmoji(el: HTMLElement, lib: dynamic) {
        val code = el.textContent.orEmpty()
        val names = lib.nameToEmoji
        val name = code.trim(':')
        val known = js("Object").prototype.hasOwnProperty.call(names, name) as Boolean
        asText(el, if (known) names[name] as String else code)
    }

    private fun showColor(el: HTMLElement) {
        val chip = document.createElement("span") as HTMLElement
        chip.className = "mdchip"
        chip.style.backgroundColor = el.textContent.orEmpty()
        el.appendChild(chip)
    }

    private fun colorCode(code: HTMLElement, hljs: dynamic) {
        val lang = code.className.removePrefix("language-")
        if (hljs.getLanguage(lang) == null) return
        val out = hljs.highlight(code.textContent.orEmpty(), json("language" to lang, "ignoreIllegals" to true)).value as String
        Sanitize.renderSanitizedHtml(code, out)
    }

    private fun showMath(el: HTMLElement, temml: dynamic) {
        val tex = el.textContent.orEmpty()
        try {
            temml.render(tex, el, json("displayMode" to el.classList.contains("block"), "throwOnError" to true, "trust" to false))
        } catch (e: Throwable) {
            el.textContent = tex
            el.className = "mdmath bad"
            el.title = e.message ?: "This formula has a mistake"
        }
    }

    private var diagramCount = 0

    /** The diagram is shown as a picture, so nothing inside it can run or reach the page. */
    private fun showDiagram(el: HTMLElement) {
        val source = el.textContent.orEmpty()
        val mermaid = js("globalThis").mermaid
        val fonts = "\"Segoe UI\", system-ui, sans-serif"
        mermaid.initialize(json(
            "startOnLoad" to false, "securityLevel" to "strict", "htmlLabels" to false, "fontFamily" to fonts,
            "suppressErrorRendering" to true, "theme" to if (Ui.theme == "light") "default" else "dark",
            "flowchart" to json("htmlLabels" to false),
        ))
        val drawn = mermaid.render("mddiagram${diagramCount++}", source).unsafeCast<Promise<dynamic>>()
        drawn.then<Unit>({ result ->
            val svg = result.svg as String
            val img = document.createElement("img") as HTMLImageElement
            Regex("viewBox=\"[-\\d.]+ [-\\d.]+ ([\\d.]+) ([\\d.]+)\"").find(svg)?.let { size ->
                img.width = size.groupValues[1].toDouble().toInt()
                img.height = size.groupValues[2].toDouble().toInt()
            }
            img.alt = "Diagram: $source"
            img.src = "data:image/svg+xml;charset=utf-8," + js("encodeURIComponent")(svg)
            el.textContent = ""
            el.classList.add("drawn")
            el.appendChild(img)
        }, { e ->
            el.classList.add("bad")
            el.title = (e.asDynamic().message as? String) ?: "This diagram has a mistake"
        })
    }
}
