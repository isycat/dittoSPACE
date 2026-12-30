package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.browser.document
import org.jetbrains.compose.web.attributes.AttrsScope
import org.jetbrains.compose.web.dom.H3
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.TagElement
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import space.ditto.web.CoordDir
import space.ditto.web.GROUP_MENTIONS
import space.ditto.web.KIND_ICON
import space.ditto.web.MarkdownExtras
import space.ditto.web.PRIO_ICON
import space.ditto.web.PRIO_NAME
import space.ditto.web.Person
import space.ditto.web.Profile
import space.ditto.web.REACTIONS
import space.ditto.web.Sanitize
import space.ditto.web.Session
import space.ditto.web.SessionState
import space.ditto.web.Ui
import space.ditto.web.stateInfo

/*
 * dittoSPACE component kit: plain DOM elements styled by css/tokens.css (Material 3 roles, own palette)
 * and css/app.css and css/parts.css (components). Class names match the static mockups in docs/mockups, so the two stay in step.
 * No third-party Material wrappers (plan.md, Web UI).
 */

val LocalPeople = compositionLocalOf<Map<String, Person>> { emptyMap() }

private fun esc(s: String) = Sanitize.escapeHtml(s)

private const val SVG_NS = "http://www.w3.org/2000/svg"

// Exact static sign-in button icons from Main.kt so trusted compile-time SVGs render while all
// untrusted HTML passed to RawHtml is strictly sanitized without allowing <svg>.
private val TRUSTED_STATIC_SVGS: Set<String> by lazy {
    buildSet {
        add(LOGO_SVG)
        addAll(BRAND_SVG.values)
        add("""<svg class="i" viewBox="0 0 24 24" aria-hidden="true"><path d="M21.6 12.2c0-.7-.1-1.3-.2-1.9H12v3.7h5.4a4.6 4.6 0 0 1-2 3v2.5h3.2c1.9-1.7 3-4.3 3-7.3z" fill="#4285F4"/><path d="M12 22c2.7 0 5-.9 6.6-2.4l-3.2-2.5a6 6 0 0 1-9-3.2H3.1v2.6A10 10 0 0 0 12 22z" fill="#34A853"/><path d="M6.4 13.9a6 6 0 0 1 0-3.8V7.5H3.1a10 10 0 0 0 0 9z" fill="#FBBC05"/><path d="M12 6a5.4 5.4 0 0 1 3.8 1.5l2.9-2.9A10 10 0 0 0 3.1 7.5l3.3 2.6A6 6 0 0 1 12 6z" fill="#EA4335"/></svg>""")
        add("""<svg class="i" viewBox="0 0 24 24" aria-hidden="true" fill="currentColor"><path d="M12 2a10 10 0 0 0-3.2 19.5c.5.1.7-.2.7-.5v-1.8c-2.8.6-3.4-1.2-3.4-1.2-.4-1.1-1.1-1.4-1.1-1.4-.9-.6.1-.6.1-.6 1 .1 1.5 1 1.5 1 .9 1.5 2.4 1.1 2.9.8.1-.6.4-1.1.6-1.3-2.2-.3-4.5-1.1-4.5-5 0-1.1.4-2 1-2.7-.1-.3-.4-1.3.1-2.7 0 0 .8-.3 2.8 1a9.5 9.5 0 0 1 5 0c1.9-1.3 2.8-1 2.8-1 .5 1.4.2 2.4.1 2.7.6.7 1 1.6 1 2.7 0 3.9-2.3 4.7-4.6 5 .4.3.7.9.7 1.8V21c0 .3.2.6.7.5A10 10 0 0 0 12 2z"/></svg>""")
    }
}

/**
 * Renders untrusted HTML safely through [Sanitize.renderSanitizedHtml] (strict allowlist DOM sanitizer),
 * while still allowing exact compile-time static brand SVGs ([LOGO_SVG], [BRAND_SVG]).
 */
@Composable
fun RawHtml(html: String, attrs: (AttrsScope<HTMLElement>.() -> Unit)? = null) {
    Span({ classes("raw"); attrs?.invoke(this) }) {
        DisposableEffect(html) {
            if (html in TRUSTED_STATIC_SVGS) {
                scopeElement.innerHTML = html
            } else {
                Sanitize.renderSanitizedHtml(scopeElement, html)
            }
            onDispose { }
        }
    }
}

/**
 * Rendered markdown ([space.ditto.web.Markdown]): sanitized like [RawHtml], then people, code colours, math and diagrams are filled in.
 * With [onTick] its task boxes can be ticked: it gets the box's line in the text. [ticks] are the boxes that differ from the text.
 */
@Composable
fun Md(html: String, cls: String = "", ticks: Map<Int, Boolean> = emptyMap(), onTick: ((Int, Boolean) -> Unit)? = null) {
    val people = LocalPeople.current
    val me = (Session.state as? SessionState.Member)?.mid ?: Profile.me?.id
    val names = if (MarkdownExtras.needsPeople(html)) people to CoordDir.kinds else null
    val theme = if (MarkdownExtras.needsTheme(html)) Ui.theme else null
    Span({ classes("raw", "mdx"); if (cls.isNotEmpty()) classes(cls) }) {
        DisposableEffect(html, names, me, theme) {
            Sanitize.renderSanitizedHtml(scopeElement, html)
            MarkdownExtras.enhance(scopeElement, me) { id ->
                val agent = isCoordinator(id, people)
                people[id] ?: if (agent || id == me || id in GROUP_MENTIONS) Person(id, id, agent, "") else null
            }
            onDispose { }
        }
        val tick by rememberUpdatedState(onTick)
        DisposableEffect(html, names, me, theme, ticks, onTick != null) {
            val found = scopeElement.querySelectorAll("input[${space.ditto.web.Markdown.TASK_LINE}]")
            for (i in 0 until found.length) {
                val box = found.item(i) as HTMLInputElement
                val line = box.getAttribute(space.ditto.web.Markdown.TASK_LINE)?.toIntOrNull() ?: continue
                box.disabled = tick == null
                box.checked = ticks[line] ?: box.defaultChecked
                box.setAttribute("aria-label", box.parentElement?.textContent.orEmpty().trim().ifEmpty { "Task" })
                box.onchange = { tick?.invoke(line, box.checked) }
            }
            onDispose { }
        }
    }
}

fun iconPath(name: String): String = ICON_PATHS[name] ?: ""

@Composable
fun Icon(name: String, cls: String = "") {
    val d = ICON_PATHS[name] ?: ""
    Span({ classes("ico"); attr("aria-hidden", "true") }) {
        DisposableEffect(d, cls) {
            while (scopeElement.firstChild != null) scopeElement.removeChild(scopeElement.firstChild!!)
            val svg = document.createElementNS(SVG_NS, "svg")
            svg.setAttribute("class", if (cls.isEmpty()) "i" else "i $cls")
            svg.setAttribute("viewBox", "0 -960 960 960")
            val path = document.createElementNS(SVG_NS, "path")
            path.setAttribute("d", d)
            svg.appendChild(path)
            scopeElement.appendChild(svg)
            onDispose { }
        }
    }
}

const val LOGO_SVG = """<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path class="bl" d="M9 4.5H5.5v15H9"/><path class="br" d="M15 4.5h3.5v15H15"/></svg>"""

/** The `[ ]` mark. As a button it toggles the sidebar; the bracket gap follows the sidebar state (CSS). */
@Composable
fun LogoButton(label: String, expanded: Boolean, extra: String = "", onClick: () -> Unit) {
    Button({
        classes("mark", "logo"); if (extra.isNotEmpty()) classes(extra)
        tip(label, "["); attr("aria-label", label); attr("aria-expanded", expanded.toString())
        onClick { onClick() }
    }) { RawHtml(LOGO_SVG) }
}

@Composable
fun Wordmark(size: String? = null) {
    Span({ classes("wordmark"); size?.let { style { property("font-size", it) } } }) {
        Text("ditto"); TagElement<HTMLElement>("b", null) { Text("SPACE") }
    }
}

@Composable
fun Kbd(vararg keys: String) {
    keys.forEach { k -> TagElement<HTMLElement>("kbd", null) { Text(k) } }
}

fun isCoordinator(id: String, people: Map<String, space.ditto.web.Person>): Boolean =
    people[id]?.agent == true || id in space.ditto.web.CoordDir.kinds || (people[id] == null && space.ditto.web.CoordDir.looksLikeCoordinator(id))

/** The background of a robot's avatar: always the same one for the same id. */
private fun robotTone(id: String): String = "t" + (id.fold(7) { h, c -> (h * 31 + c.code) and 0xffff } % 5)

/** Robots: a robot in a coloured circle, or their runtime's brand mark with a small robot on it. People: their initial. */
@Composable
fun Avatar(id: String, size: String = "") {
    val p = LocalPeople.current[id]
    val agent = isCoordinator(id, LocalPeople.current)
    val name = p?.name ?: id
    val logo = if (agent) space.ditto.web.CoordDir.kinds[id]?.let { BRAND_SVG[it] } else null
    Span({
        classes("av"); if (size.isNotEmpty()) classes(size); if (agent) classes("bot", robotTone(id)); if (logo != null) classes("brand")
        attr("title", if (agent) "$name (coordinator)" else name); attr("data-pid", id)
    }) {
        when {
            logo != null -> { RawHtml(logo); Span({ classes("botbadge"); attr("aria-hidden", "true") }) { Icon("smart_toy") } }
            agent -> Icon("smart_toy")
            else -> space.ditto.web.MemberAvatars.urls[id]?.let { AvImg(it) } ?: Text(space.ditto.web.initialOf(name))
        }
    }
}

/** A member's chosen picture inside an .av circle. */
@Composable
fun AvImg(url: String) {
    val safe = Sanitize.safeImageUrl(url) ?: return
    org.jetbrains.compose.web.dom.Img(space.ditto.web.withBasePath(safe), "") { classes("avimg"); attr("referrerpolicy", "no-referrer"); attr("loading", "lazy") }
}

/** The signed-in member's own avatar (top bar, menu): same source as everywhere else. */
@Composable
fun MeAvatar(id: String?, name: String, size: String = "") {
    val url = space.ditto.web.Profile.me?.pictureUrl ?: id?.let { space.ditto.web.MemberAvatars.urls[it] }
    Span({ classes("av"); if (size.isNotEmpty()) classes(size); attr("title", name) }) { if (url != null) AvImg(url) else Text(space.ditto.web.initialOf(name)) }
}

@Composable
fun Who(id: String, avatar: Boolean = true) {
    val p = LocalPeople.current[id]
    val agent = isCoordinator(id, LocalPeople.current)
    Span({ classes("who"); if (agent) classes("bot"); attr("data-pid", id) }) {
        if (avatar) Avatar(id, "s")
        Text(p?.name ?: id)
    }
}

@Composable
fun Avatars(ids: List<String>) {
    if (ids.isEmpty()) return
    Span({ classes("avs") }) { ids.forEach { Avatar(it, "s") } }
}

/** M3 list subheader for a state group: small state icon + name in the state colour, then the count. No pill. */
@Composable
fun StateSubhead(state: String, count: Int) {
    val s = stateInfo(state)
    H3({ classes("subhead"); if (s.tone.isNotEmpty()) classes(s.tone) }) {
        Icon(s.icon); Span { Text(s.label) }
        Span({ classes("count") }) { Text(count.toString()) }
    }
}

@Composable
fun StatePill(state: String, big: Boolean = false) {
    val s = stateInfo(state)
    Span({ classes("pill"); if (s.tone.isNotEmpty()) classes(s.tone); if (big) classes("big") }) {
        Icon(s.icon); Text(s.label)
    }
}

@Composable
fun StateIcon(state: String) {
    val s = stateInfo(state)
    val col = mapOf("pri" to "var(--pri)", "ter" to "var(--ter)", "warn" to "var(--warn)", "err" to "var(--err)", "ok" to "var(--ok)")[s.tone] ?: "var(--mut)"
    Span({ attr("title", s.label); style { property("color", col); property("display", "inline-grid") } }) { Icon(s.icon) }
}

@Composable
fun Prio(p: Int, label: Boolean = true) {
    Span({ classes("prio", "p$p"); attr("title", "P$p ${PRIO_NAME[p]}") }) {
        Icon(PRIO_ICON[p]); if (label) Text("P$p")
    }
}

@Composable
fun KindBadge(kind: String) {
    Span({ classes("kind"); if (kind in KIND_ICON) classes(kind); attr("title", kind) }) { Icon(KIND_ICON[kind] ?: "assignment") }
}

/** Row kind mark: consistent 24px leading icon on every row; plain tasks use a subtle neutral tone so bugs/features still stand out. */
@Composable
fun RowKind(kind: String) {
    if (kind == "task") {
        Span({ classes("kind", "task", "subtle"); attr("title", "task") }) { Icon(KIND_ICON["task"] ?: "assignment") }
    } else {
        KindBadge(kind)
    }
}

@Composable
fun Lbl(text: String) {
    if (text.isNotEmpty()) Span({ classes("lbl") }) { Text(text) }
}

/**
 * Reaction row (spec §2.7): counted reactions first, then the quiet default row. Read-only in the spike:
 * writes go through the web API, which is not part of proof 7.
 */
@Composable
fun Reactions(counts: Map<String, List<String>>, me: String?, compact: Boolean = false, canReact: Boolean = true, onToggle: (String) -> Unit = {}) {
    Span({ classes("rx") }) {
        val (on, off) = REACTIONS.partition { (code, _) -> (counts[code]?.size ?: 0) > 0 }
        on.forEach { (code, emoji) ->
            val who = counts[code].orEmpty()
            Button({
                classes(if (me != null && me in who) "me" else "n")
                if (canReact) onClick { onToggle(code) } else { classes("fixed"); attr("aria-disabled", "true") }
                attr("title", "$emoji ${who.joinToString(", ")}"); attr("aria-label", "$emoji ${who.size}: ${who.joinToString(", ")}")
            }) { Span({ classes("e") }) { Text(emoji) }; Text(who.size.toString()) }
        }
        if (canReact) Button({ classes("z", "addrx"); attr("title", "Add reaction"); attr("aria-label", "Add reaction"); attr("aria-haspopup", "menu"); onClick { e -> openRxPicker(e.nativeEvent) { code -> onToggle(code) } } }) { Icon("add_reaction", "s") }
    }
}

internal fun escapeHtml(s: String) = esc(s)

private val RISK_TONES = setOf("low", "med", "medium", "high")

/** Enum tag chip (spec §2.12): the value only, coloured and iconed by key. Priority has its own [Prio] chip. */
@Composable
fun EnumTag(key: String, value: String) {
    // Values come from files people edit, so only the ones with a color of their own become a class.
    Span({
        classes("etag")
        when {
            key == "cheap" || key == "waiting" -> classes("e-$key")
            key == "risk" && value in RISK_TONES -> classes(value)
        }
        attr("title", "$key: $value")
    }) {
        Text(if (key == "cheap") (if (value == "yes") "cheap" else "not cheap") else value)
    }
}

/** Deterministic hue in `0..359` for a tag name so the same tag always gets the same subtle pastel colour. */
fun tagHue(tag: String): Int {
    val norm = tag.trim().lowercase()
    var h = 0x811c9dc5L.toInt()
    for (ch in norm) {
        h = h xor ch.code
        h *= 0x01000193
    }
    h = h xor (h ushr 16)
    h *= 0x85ebca6bL.toInt()
    h = h xor (h ushr 13)
    h *= 0xc2b2ae35L.toInt()
    h = h xor (h ushr 16)
    return (h and 0x7fffffff) % 360
}

/** Subtle pastel hash-tinted free-form tag chip (`--tag-h` drives the gradient hue in CSS). */
@Composable
fun FreeTag(tag: String, title: String? = null) {
    Span({
        classes("ftag")
        style { property("--tag-h", tagHue(tag).toString()) }
        if (!title.isNullOrBlank()) attr("title", title)
    }) { Text(tag) }
}

/** Coloured pill chip for project tags, using the same deterministic hue as [FreeTag]. */
@Composable
fun ProjectTagChip(tag: String, noun: String = "tag", onRemove: (() -> Unit)? = null) {
    Span({
        classes("ptag")
        if (noun == "tag") style { property("--tag-h", tagHue(tag).toString()) } else classes("plain")
    }) {
        Text(tag)
        if (onRemove != null) {
            Button({
                classes("ptag-x")
                attr("type", "button")
                attr("title", "Remove $noun $tag")
                attr("aria-label", "Remove $noun $tag")
                onClick { e ->
                    e.stopPropagation()
                    onRemove()
                }
            }) { Icon("close", "s") }
        }
    }
}

/** Order the enum chips are shown in, then the free tags. Legacy `cheap` is hidden, and `model` without robots. */
val ENUM_ORDER = listOf("model", "difficulty", "risk", "waiting", "delivery")

@Composable
fun Tags(enumTags: Map<String, List<String>>, tags: List<String>) {
    val keys = (ENUM_ORDER.filter { it in enumTags } + enumTags.keys.filter { it !in ENUM_ORDER }).filter { it != "cheap" && (it != "model" || space.ditto.web.Features.ai) }
    keys.forEach { k -> enumTags[k].orEmpty().forEach { v -> EnumTag(k, v) } }
    tags.forEach { t -> FreeTag(t) }
}
