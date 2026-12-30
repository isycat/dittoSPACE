package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import kotlinx.browser.window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.T
import space.ditto.web.ui.tip
import kotlin.js.json

/** The five minutes are how long the web host keeps a page or picture (PublicRoutes.kt). */
private const val TAKEN_OFF = "Taken off the public site. It can still show for up to 5 minutes."

/** What "Make private" adds to its question for a project that is on the public site. */
const val LEAVES_PUBLIC_SITE = "It also leaves the public site, where it can still show for up to 5 minutes."

/** The project's rows about the public site, for Settings. */
@Composable
fun PublicSiteRows(p: ProjectInfo, name: String, private: Boolean, roadmap: Boolean, onReload: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(p.id) { mutableStateOf(false) }
    val on = p.publicSite && !private
    suspend fun save(next: Boolean) {
        api("PATCH", "/api/projects/${p.id}", json("public_site" to next))
        Projects.reload()
        onReload()
    }
    fun flip() {
        if (busy || private) return
        busy = true
        scope.launch {
            try {
                if (on) {
                    save(false)
                    Ui.toast(TAKEN_OFF)
                } else {
                    val shown = api("GET", "/api/projects/${p.id}/public-site")
                    Dlg.confirm(
                        "Put $name on the public site?", whatShows(shown.pages as Int, shown.roadmap as Int, shown.items as Int), "Put on the site", danger = false,
                        look = withBasePath("/public-preview/${p.id}"),
                    ) {
                        save(true)
                        Ui.toast("$name is on the public site")
                    }
                }
            } catch (e: Throwable) {
                Ui.toast("Could not change the public site: ${e.message}")
            } finally {
                busy = false
            }
        }
    }
    E("div", "set-prow set-site") {
        E("span", "set-plab") { T("Public site") }
        E("div", "set-pval") {
            if (on) A(withBasePath("/public/${p.id}"), {
                classes("ib", "s")
                attr("target", "_blank"); attr("rel", "noopener"); attr("aria-label", "Open its public page")
                tip("Open its public page")
            }) { Icon("open_in_new", "s") }
            if (Permissions.can("PROJECTS_VISIBILITY", p.id)) Button({
                classes("set-switch-only")
                attr("type", "button"); attr("role", "switch"); attr("aria-checked", on.toString()); attr("aria-label", "Public site for $name")
                if (private) { attr("aria-disabled", "true"); tip("Private projects can't be on the public site") }
                onClick { flip() }
            }) { E("span", "switch") }
            else E("span", "set-ptext") { T(if (on) "On" else "Off") }
        }
    }
    if (on && roadmap) E("div", "set-prow") {
        E("span", "set-plab") { T("Roadmap picture") }
        E("div", "set-pval") {
            E("button", "btn sm tonal", attrs = mapOf("type" to "button"), onClick = { copyPicture(scope, p.id, name) }) { Icon("content_copy", "s"); T("Copy for a readme") }
        }
    }
}

private fun whatShows(pages: Int, roadmap: Int, items: Int): String {
    fun n(count: Int, one: String, more: String) = "$count ${if (count == 1) one else more}"
    val parts = listOfNotNull(
        if (pages > 0) "its ${n(pages, "public wiki page", "public wiki pages")}" else null,
        if (roadmap > 0) "its roadmap with ${n(roadmap, "entry", "entries")}" else null,
        if (items > 0) "its ${n(items, "public item", "public items")}" else null,
    )
    if (parts.isEmpty()) return "Everyone on the web can then read its name and description. Public wiki pages, a roadmap and public items that you add later show there too."
    val list = if (parts.size == 1) parts[0] else parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    return "Everyone on the web can then read $list. What you add to them later shows there too."
}

private fun copyPicture(scope: CoroutineScope, project: String, name: String) {
    val url = window.location.origin + withBasePath("/public/$project")
    val alt = Sanitize.escapeHtml("$name roadmap")
    val text = """
        <a href="$url/roadmap">
          <picture>
            <source media="(prefers-color-scheme: dark)" srcset="$url/roadmap-dark.svg">
            <img alt="$alt" src="$url/roadmap-light.svg">
          </picture>
        </a>
    """.trimIndent()
    scope.launch {
        try {
            window.navigator.clipboard.writeText(text).await()
            Ui.toast("Copied")
        } catch (_: Throwable) {
            Ui.toast("Could not copy: this browser doesn't allow it")
        }
    }
}

/** Whether an item is on the public site now. Dropped ones never are. */
fun onPublicSite(project: String, isPublic: Boolean, state: String): Boolean =
    isPublic && !isDropped(state) && Projects.byId(project)?.publicSite == true

private fun isDropped(state: String) = state == "dropped" || state == "wontfix"

/** Only for who may, and only while the project is on the public site. */
fun publicSiteMenuItem(project: String, id: String, isPublic: Boolean, approved: Boolean, state: String, data: DataSource, scope: CoroutineScope): MenuItem? {
    if (Projects.byId(project)?.publicSite != true || !approved || isDropped(state) || !Permissions.can("ITEMS_PUBLISH", project)) return null
    if (!isPublic) return MenuItem("open_in_new", "Show on the public site") {
        Dlg.confirm("Show $id on the public site?", "Everyone on the web can then read its title, state and description.", "Show on the site", danger = false) {
            data.setPublic(project, id, true)
            Ui.toast("$id is on the public site")
        }
    }
    return MenuItem("open_in_new", "Take off the public site") {
        scope.launch {
            try {
                data.setPublic(project, id, false)
                Ui.toast(TAKEN_OFF)
            } catch (e: Throwable) {
                Ui.toast("Could not take it off: ${e.message}")
            }
        }
    }
}

/**
 * Leaves the projects on the public site that this person may send items to in the browser. The public pages are the same
 * for everybody and show "Submit item" by it (PublicPages.kt).
 */
@Composable
fun NoteSubmitProjects() {
    if (!Projects.loaded || Config.demo && !Config.demoApi) return
    val projects = Projects.list.filter { it.publicSite && Permissions.can("ITEMS_CREATE", it.id) }.joinToString(" ") { it.id }
    LaunchedEffect(projects) { runCatching { localStorage.setItem(SUBMIT_KEY, projects) } }
}

fun forgetSubmitProjects() {
    runCatching { localStorage.removeItem(SUBMIT_KEY) }
}

private const val SUBMIT_KEY = "ds-submit"
