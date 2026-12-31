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
import space.ditto.server.core.images.ImagesRoutes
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
    /** Whether the privacy page names somebody to write to. */
    private val privacy: Boolean = false,
) {
    private class Visit(val call: ApplicationCall, val preview: Boolean) {
        val appBase = if (call.request.local.uri.startsWith("/space/")) "/space" else ""
        val base = appBase + if (preview) "/public-preview" else "/public"
    }

    fun install(routing: Routing) {
        routing.get("/public/site.js") {
            call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
            call.respondText(PUBLIC_JS, ContentType.Text.JavaScript.withParameter("charset", "utf-8"))
        }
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

    private suspend fun Visit.answer(path: List<String>) {
        val picture = path.size == 2 && path[1] in MARKS
        call.response.header("Content-Security-Policy", if (picture) MARK_CONTENT_SECURITY_POLICY else PUBLIC_CONTENT_SECURITY_POLICY)
        if (preview) call.response.header("X-Robots-Tag", "noindex")
        try {
            if (!accessControl.isSavedConfigRead()) return unavailable()
            if (!preview && path.isEmpty()) return send("projects") { PublicPages(site, base, appBase, preview, privacy).projects() }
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
        val pages = PublicPages(site, base, appBase, preview, privacy)
        val key = project.id + "/" + rest.joinToString("/")
        when {
            rest.isEmpty() -> send(key) { pages.project(project) }
            rest == listOf("roadmap") -> {
                if (site.sections(project) == null) return notFound()
                send(key) { pages.roadmap(project).orEmpty() }
            }
            rest == listOf("roadmap-dark.svg") || rest == listOf("roadmap-light.svg") -> {
                val sections = site.sections(project) ?: return notFound()
                send(key, ContentType.Image.SVG) { RoadmapPicture.draw(project.name, sections, dark = "dark" in rest[0]) }
            }
            rest == listOf("icon") -> mark(if (project.iconImage.isBlank()) null else backlog.getProjectIcon(project.id))
            rest == listOf("logo") -> mark(if (project.logo.isEmpty()) null else backlog.getProjectLogo(project.id))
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
        keep()
        if (!preview) {
            call.response.header(HttpHeaders.ETag, body.etag)
            if (call.request.headers[HttpHeaders.IfNoneMatch]?.removePrefix("W/") == body.etag) return call.respondText("", status = HttpStatusCode.NotModified)
        }
        call.respondText(body.text, type.withParameter("charset", "utf-8"))
    }

    /**
     * A minute in a browser and five at the web host. The website says so when something is taken off the site
     * (PublicSiteAdmin.kt), so it is the same for pages and pictures.
     */
    private fun Visit.keep() {
        call.response.header(HttpHeaders.CacheControl, if (preview) "private, no-store" else "public, max-age=60, s-maxage=300")
    }

    private suspend fun Visit.notFound() {
        call.response.header(HttpHeaders.CacheControl, if (preview) "private, no-store" else "public, max-age=0, s-maxage=60")
        val html = PublicPages(site, "$appBase/public", appBase, preview = false, privacy).notFound()
        call.respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"), HttpStatusCode.NotFound)
    }

    private suspend fun Visit.unavailable() {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.RetryAfter, "10")
        call.respondText("Please try again in a moment.\n", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
    }

    /** A project's icon or logo. */
    private suspend fun Visit.mark(picture: Pair<ByteArray, String>?) {
        if (picture == null) return notFound()
        keep()
        call.respondBytes(picture.first, ContentType.parse(picture.second))
    }

    private suspend fun Visit.picture(project: ProjectDto, name: String) {
        if (!site.showsPicture(project, name)) return notFound()
        val path = "img/$name"
        val first = images.getChunk(path, 0L) ?: return notFound()
        // A picture that came with feedback may have been sent without its type.
        val type = first.contentType.substringBefore(';').trim().lowercase().takeIf(SecurityValidators::isAllowedImageMime)
            ?: ImagesRoutes.sniffImage(first.bytes)?.second ?: return notFound()
        limits.download("the public site", first.total)
        keep()
        call.respondStored(images, path, first, ContentType.parse(type))
    }

    private companion object {
        val MARKS = setOf("icon", "logo")

        /** An svg that somebody opens by itself is a page of its own. */
        const val MARK_CONTENT_SECURITY_POLICY = "sandbox; default-src 'none'; style-src 'unsafe-inline'"
    }
}
