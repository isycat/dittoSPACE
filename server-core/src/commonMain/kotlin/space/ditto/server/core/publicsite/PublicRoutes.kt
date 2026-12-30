package space.ditto.server.core.publicsite

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.OutsideLimits
import space.ditto.server.core.OutsideRefusal
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.resolveMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.respondStored
import space.ditto.server.core.respondOutsideRefusal

/** Nothing on these pages runs or loads from anywhere else. The picture of the roadmap has its colours inside. */
const val PUBLIC_CONTENT_SECURITY_POLICY = "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; " +
    "script-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

/**
 * The public site at `/public`, for anybody and without signing in. Under `/public` no cookie is read, and an answer is the
 * same for everybody, so the web host's cache (web/deploy/hosting.mjs) and browsers can keep it. What strangers may not see
 * and what does not exist get the same "Page not found". `/public-preview/<project>` shows somebody with
 * [Permission.PROJECTS_VISIBILITY] what a project would look like before it is switched on; that is never kept.
 */
class PublicRoutes(
    private val site: PublicSite,
    private val verifier: SessionVerifier,
    private val accessControl: AccessControl,
    private val backlog: BacklogService,
    private val images: ImageStore,
    private val limits: OutsideLimits,
) {
    private class Visit(val call: ApplicationCall, val preview: Boolean) {
        val appBase = if (call.request.local.uri.startsWith("/space/")) "/space" else ""
        val base = appBase + if (preview) "/public-preview" else "/public"
    }

    fun install(routing: Routing) {
        routing.get("/public/site.css") { call.asset(PUBLIC_CSS, ContentType.Text.CSS) }
        routing.get("/public/site.js") { call.asset(PUBLIC_JS, ContentType.Text.JavaScript) }
        routing.get("/public") { Visit(call, preview = false).answer(emptyList()) }
        for (root in listOf("public", "public-preview")) {
            routing.get("/$root/{path...}") {
                Visit(call, preview = root != "public").answer(call.parameters.getAll("path").orEmpty().filter { it.isNotEmpty() })
            }
        }
        routing.get("/api/projects/{id}/public-site") {
            call.requireMember(verifier) { p ->
                val project = site.project(call.parameters["id"].orEmpty(), preview = true)
                if (project == null || !accessControl.can(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY, project = project.id)) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                    return@requireMember
                }
                val out = buildJsonObject {
                    put("on", project.publicSite)
                    put("pages", site.places(project).count { it.page != null })
                    put("roadmap", site.sections(project).orEmpty().sumOf { it.entries.size })
                    put("items", site.items(project).size)
                    put("url", "${site.origin}/public/${project.id}")
                }
                call.respondJson(HttpStatusCode.OK, out.toString())
            }
        }
    }

    private suspend fun ApplicationCall.asset(text: String, type: ContentType) {
        response.header(HttpHeaders.CacheControl, "public, max-age=86400")
        respondText(text, type.withParameter("charset", "utf-8"))
    }

    private suspend fun Visit.answer(path: List<String>) {
        call.response.header("Content-Security-Policy", PUBLIC_CONTENT_SECURITY_POLICY)
        if (preview) call.response.header("X-Robots-Tag", "noindex")
        try {
            if (!accessControl.isSavedConfigRead()) return unavailable()
            if (!preview && path.isEmpty()) return send("projects") { PublicPages(site, base, appBase, preview).projects() }
            val project = path.firstOrNull()?.let { site.project(it, preview) }
            if (project == null || preview && !mayPreview(project)) return notFound()
            project(project, path.drop(1))
        } catch (e: OutsideRefusal) {
            call.respondOutsideRefusal(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("public site: ${path.joinToString("/").take(100)} failed: ${e::class.simpleName}")
            unavailable()
        }
    }

    private suspend fun Visit.mayPreview(project: ProjectDto): Boolean {
        val p = call.resolveMember(verifier) ?: return false
        return accessControl.can(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY, project = project.id)
    }

    private suspend fun Visit.project(project: ProjectDto, rest: List<String>) {
        val pages = PublicPages(site, base, appBase, preview)
        val key = project.id + "/" + rest.joinToString("/")
        when {
            rest.isEmpty() -> send(key) { pages.project(project) }
            rest == listOf("roadmap") -> {
                if (site.sections(project) == null) return notFound()
                send(key) { pages.roadmap(project).orEmpty() }
            }
            rest == listOf("roadmap.svg") -> {
                val sections = site.sections(project) ?: return notFound()
                send(key, ContentType.Image.SVG) { RoadmapPicture.draw(project.name, sections) }
            }
            rest == listOf("icon") -> icon(project)
            rest.first() == "wiki" -> {
                val path = rest.drop(1).joinToString("/")
                val places = site.places(project)
                if (places.none { it.page != null && (path.isEmpty() || it.path == path) }) return notFound()
                send(key) { pages.wiki(project, path).orEmpty() }
            }
            rest.first() == "items" && rest.size == 2 -> {
                val (item, text) = site.item(project, rest[1]) ?: return notFound()
                send(key) { pages.item(project, item, text) }
            }
            rest.first() == "img" && rest.size == 2 -> picture(project, rest[1])
            else -> notFound()
        }
    }

    private suspend fun Visit.send(key: String, type: ContentType = ContentType.Text.Html, make: suspend () -> String) {
        val body = if (preview) PublicBody(make(), "", 0) else site.cached("$base $key", make)
        keepFor(seconds = 60, shared = 300)
        if (!preview) {
            call.response.header(HttpHeaders.ETag, body.etag)
            if (call.request.headers[HttpHeaders.IfNoneMatch]?.removePrefix("W/") == body.etag) return call.respondText("", status = HttpStatusCode.NotModified)
        }
        call.respondText(body.text, type.withParameter("charset", "utf-8"))
    }

    /** [seconds] in a browser and [shared] at the web host. What is taken off the site is gone from there after that time. */
    private fun Visit.keepFor(seconds: Int, shared: Int) {
        call.response.header(HttpHeaders.CacheControl, if (preview) "private, no-store" else "public, max-age=$seconds, s-maxage=$shared")
    }

    private suspend fun Visit.notFound() {
        keepFor(seconds = 0, shared = 60)
        val html = PublicPages(site, base, appBase, preview = false).notFound()
        call.respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"), HttpStatusCode.NotFound)
    }

    private suspend fun Visit.unavailable() {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.RetryAfter, "10")
        call.respondText("Please try again in a moment.\n", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
    }

    private suspend fun Visit.icon(project: ProjectDto) {
        val icon = (if (project.iconImage.isBlank()) null else backlog.getProjectIcon(project.id)) ?: return notFound()
        keepFor(seconds = 3600, shared = 3600)
        call.respondBytes(icon.first, ContentType.parse(icon.second))
    }

    private suspend fun Visit.picture(project: ProjectDto, name: String) {
        if (!site.showsPicture(project, name)) return notFound()
        val path = "img/$name"
        val first = images.getChunk(path, 0L) ?: return notFound()
        val type = first.contentType.substringBefore(';').trim().lowercase()
        if (!SecurityValidators.isAllowedImageMime(type)) return notFound()
        limits.download("the public site", first.total)
        keepFor(seconds = 3600, shared = 3600)
        call.respondStored(images, path, first, ContentType.parse(type))
    }
}
