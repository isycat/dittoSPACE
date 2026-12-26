package space.ditto.web.ui

import androidx.compose.runtime.Composable
import org.jetbrains.compose.web.dom.TagElement
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.HTMLElement

/**
 * Small element helper for screens that follow the mockup markup closely: `E("div", "row sp", "gap:6px") { … }`.
 * Class names and inline styles are the mockup's own, so a screen can be checked against docs/mockups by eye.
 */
@Composable
fun E(
    tag: String,
    cls: String = "",
    style: String? = null,
    title: String? = null,
    href: String? = null,
    attrs: Map<String, String> = emptyMap(),
    onClick: (() -> Unit)? = null,
    /** The menu a right click on it opens. Something in it must take the focus, for the keyboard. */
    menu: (() -> List<MenuItem>)? = null,
    content: @Composable () -> Unit = {},
) {
    TagElement<HTMLElement>(tag, {
        menu?.let { rowMenu(it) }
        cls.split(' ').filter { it.isNotEmpty() }.let { if (it.isNotEmpty()) classes(*it.toTypedArray()) }
        style?.let { attr("style", it) }
        title?.let { attr("title", it) }
        href?.let { rawHref ->
            val safe = space.ditto.web.Sanitize.safeUrl(rawHref, allowRelative = true, allowFragment = true)
            if (safe != null) {
                attr("href", if (safe.startsWith("/")) space.ditto.web.withBasePath(safe) else safe)
            }
        }
        attrs.forEach { (k, v) ->
            val lower = k.lowercase()
            if (lower.startsWith("on") || lower == "srcdoc") return@forEach
            if (lower == "href") {
                val safe = space.ditto.web.Sanitize.safeUrl(v, allowRelative = true, allowFragment = true) ?: return@forEach
                attr(k, if (safe.startsWith("/")) space.ditto.web.withBasePath(safe) else safe)
            } else if (lower == "src") {
                val safe = space.ditto.web.Sanitize.safeImageUrl(v, allowBlob = true) ?: return@forEach
                attr(k, if (safe.startsWith("/")) space.ditto.web.withBasePath(safe) else safe)
            } else {
                attr(k, v)
            }
        }
        onClick?.let { f -> onClick { f() } }
    }) { content() }
}

/** Text node shorthand. */
@Composable
fun T(s: String) = Text(s)

/** Bold inline text. */
@Composable
fun Bold(s: String, style: String? = null) = E("b", style = style) { Text(s) }
