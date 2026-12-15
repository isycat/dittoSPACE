package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import org.jetbrains.compose.web.attributes.AttrsScope
import org.jetbrains.compose.web.dom.H3
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.TagElement
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.HTMLElement
import space.ditto.web.KIND_ICON
import space.ditto.web.PRIO_ICON
import space.ditto.web.PRIO_NAME
import space.ditto.web.Person
import space.ditto.web.REACTIONS
import space.ditto.web.stateInfo

/*
 * dittoSPACE component kit: plain DOM elements styled by css/tokens.css (Material 3 roles on the ditto palette)
 * and css/app.css (components). Class names match the static mockups in docs/mockups, so the two stay in step.
 * No third-party Material wrappers (plan.md, Web UI).
 */

val LocalPeople = compositionLocalOf<Map<String, Person>> { emptyMap() }

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Server-rendered HTML (already sanitized by the backend, spec §11) or static SVG markup. */
@Composable
fun RawHtml(html: String, attrs: (AttrsScope<HTMLElement>.() -> Unit)? = null) {
    Span({ classes("raw"); attrs?.invoke(this) }) {
        DisposableEffect(html) {
            scopeElement.innerHTML = html
            onDispose { }
        }
    }
}

@Composable
fun Icon(name: String, cls: String = "", fill: Boolean = false) {
    val d = ICON_PATHS[if (fill) "$name.fill" else name] ?: ICON_PATHS[name] ?: ""
    Span({ classes("ico"); attr("aria-hidden", "true") }) {
        DisposableEffect(d, cls) {
            scopeElement.innerHTML = """<svg class="i $cls" viewBox="0 -960 960 960"><path d="$d"/></svg>"""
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
        attr("title", "$label  ["); attr("aria-label", label); attr("aria-expanded", expanded.toString())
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

/** Coordinators: their runtime's brand mark with our 🤖 badge on top (owner 15:55); people: their initial. */
@Composable
fun Avatar(id: String, size: String = "") {
    val p = LocalPeople.current[id]
    val agent = isCoordinator(id, LocalPeople.current)
    val name = p?.name ?: id
    val logo = if (agent) space.ditto.web.CoordDir.kinds[id]?.let { BRAND_SVG[it] } else null
    Span({
        classes("av"); if (size.isNotEmpty()) classes(size); if (agent) classes("bot"); if (logo != null) classes("brand")
        attr("title", if (agent) "$name (coordinator)" else name); attr("data-pid", id)
    }) {
        when {
            logo != null -> { RawHtml(logo); Span({ classes("botbadge"); attr("aria-hidden", "true") }) { Text("🤖") } }
            agent -> Text("🤖")
            else -> space.ditto.web.MemberAvatars.urls[id]?.let { AvImg(it) } ?: Text(space.ditto.web.initialOf(name))
        }
    }
}

/** A member's chosen picture inside an .av circle. */
@Composable
fun AvImg(url: String) {
    org.jetbrains.compose.web.dom.Img(url, "") { classes("avimg"); attr("referrerpolicy", "no-referrer"); attr("loading", "lazy") }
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
        Icon(s.icon, fill = s.filled); Span { Text(s.label) }
        Span({ classes("count") }) { Text(count.toString()) }
    }
}

@Composable
fun StatePill(state: String, big: Boolean = false) {
    val s = stateInfo(state)
    Span({ classes("pill"); if (s.tone.isNotEmpty()) classes(s.tone); if (big) classes("big") }) {
        Icon(s.icon, fill = s.filled); Text(s.label)
    }
}

@Composable
fun StateIcon(state: String) {
    val s = stateInfo(state)
    val col = mapOf("pri" to "var(--pri)", "ter" to "var(--ter)", "warn" to "var(--warn)", "err" to "var(--err)", "ok" to "var(--ok)")[s.tone] ?: "var(--mut)"
    Span({ attr("title", s.label); style { property("color", col); property("display", "inline-grid") } }) { Icon(s.icon, fill = state == "done") }
}

@Composable
fun Prio(p: Int, label: Boolean = true) {
    Span({ classes("prio", "p$p"); attr("title", "P$p ${PRIO_NAME[p]}") }) {
        Icon(PRIO_ICON[p]); if (label) Text("P$p")
    }
}

@Composable
fun KindBadge(kind: String) {
    Span({ classes("kind", kind); attr("title", kind) }) { Icon(KIND_ICON[kind] ?: "assignment", fill = kind == "bug" || kind == "feature") }
}

/** Row kind mark (owner 13:53): only bug, feature and spec get one; a plain task gets an empty slot. */
@Composable
fun RowKind(kind: String) {
    if (kind == "task") Span({ classes("kind", "none"); attr("aria-hidden", "true") }) else KindBadge(kind)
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
fun Reactions(counts: Map<String, List<String>>, me: String?, compact: Boolean = false, onToggle: (String) -> Unit = {}) {
    Span({ classes("rx") }) {
        val (on, off) = REACTIONS.partition { (code, _) -> (counts[code]?.size ?: 0) > 0 }
        on.forEach { (code, emoji) ->
            val who = counts[code].orEmpty()
            Button({
                classes(if (me != null && me in who) "me" else "n")
                onClick { onToggle(code) }
                attr("title", "$emoji ${who.joinToString(", ")}"); attr("aria-label", "$emoji ${who.size}: ${who.joinToString(", ")}")
            }) { Span({ classes("e") }) { Text(emoji) }; Text(who.size.toString()) }
        }
        Button({ classes("z", "addrx"); attr("title", "Add reaction"); attr("aria-label", "Add reaction"); onClick { e -> openRxPicker(e.nativeEvent) { code -> onToggle(code) } } }) { Icon("add_reaction", "s") }
        if (compact) return@Span
        if (off.isNotEmpty()) Span({ classes("sepv") })
        off.forEach { (code, emoji) -> Button({ classes("z"); attr("title", emoji); onClick { onToggle(code) } }) { Span({ classes("e") }) { Text(emoji) } } }
    }
}

internal fun escapeHtml(s: String) = esc(s)

/** Enum tag chip (spec §2.12): the value only, coloured and iconed by key. Priority has its own [Prio] chip. */
@Composable
fun EnumTag(key: String, value: String) {
    Span({ classes("etag", "e-$key"); attr("title", "$key: $value") }) {
        when (key) {
            "model" -> Icon("smart_toy", "s")
            "risk" -> Icon("warning", "s")
            "waiting" -> Icon("schedule", "s")
        }
        Text(if (key == "cheap") (if (value == "yes") "cheap" else "not cheap") else value)
    }
}

/** Order the enum chips are shown in, then the free tags. `cheap: no` is the default and not shown. */
val ENUM_ORDER = listOf("model", "difficulty", "cheap", "risk", "waiting", "delivery")

@Composable
fun Tags(enumTags: Map<String, List<String>>, tags: List<String>) {
    val keys = ENUM_ORDER.filter { it in enumTags } + enumTags.keys.filter { it !in ENUM_ORDER }
    keys.forEach { k -> enumTags[k].orEmpty().forEach { v -> if (!(k == "cheap" && v == "no")) EnumTag(k, v) } }
    tags.forEach { t -> Span({ classes("ftag") }) { Text(t) } }
}
