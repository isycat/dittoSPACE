package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.appBase
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.core.ProjectDto
import space.ditto.server.core.currentEpochMillis

/**
 * Access tokens for the data repo from the App in [store], which the owner may connect while the server runs.
 */
class StoredGitHubAppTokens(
    private val http: HttpClient,
    private val store: GitHubEventsAppStore,
    private val owner: String,
    private val repo: String,
) {
    private var current: Pair<EventsAppCredentials, GitHubAppTokenProvider>? = null

    suspend fun accessToken(): String {
        val app = store.load() ?: error("no GitHub App is connected yet; the owner connects one at /github/setup")
        val known = current?.takeIf { it.first == app }
            ?: (app to GitHubAppTokenProvider(http, app.appId, app.privateKeyPem, owner, repo)).also { current = it }
        return known.second.accessToken()
    }
}

/**
 * The people who may sign in, from `config/members.yaml`. Until the data repo is connected and has that file, it is
 * only [firstOwner], whom the deployment names. Any other failure to read the file is passed on.
 */
suspend fun loadMembers(gh: GitHubClient, store: GitHubEventsAppStore?, firstOwner: Member?): List<Member>? {
    val bootstrap = if (store != null && firstOwner != null) listOf(firstOwner) else null
    if (bootstrap != null && store?.load() == null) return bootstrap
    val file = try {
        gh.getFile(MEMBERS_YAML)
    } catch (e: GitHubAppNotInstalled) {
        return bootstrap ?: throw e
    }
    return if (file == null) bootstrap else parseMembersYaml(file.content)
}

private const val MEMBERS_YAML = "config/members.yaml"

/**
 * `GET /github/setup`: the page where the owner of a new server connects the data repo. It makes the GitHub App from a
 * manifest, sends the owner to install it, and then writes the first `config/` files. It only ever adds files that are
 * missing, so opening it again is harmless.
 */
class DataRepoSetupRoutes(
    private val verifier: SessionVerifier,
    private val accessControl: AccessControl,
    private val http: HttpClient,
    private val store: GitHubEventsAppStore,
    private val gh: GitHubClient,
    private val dataRepo: String,
    /** Where GitHub sends its events. */
    private val publicOrigin: String,
    /** The address people use, where they come back to from GitHub. */
    private val webOrigin: String = publicOrigin,
    private val firstOwner: Member?,
    @Suppress("UNUSED_PARAMETER") firstProject: ProjectDto? = null,
    private val githubApiBase: String = "https://api.github.com",
    nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val manifest = GitHubAppManifest(http, githubApiBase, nowMillis)

    fun install(routing: Routing) {
        routing.get("/github/setup") { if (isOwner(call)) showStep(call) }
        routing.get("/github/setup/callback") { if (isOwner(call)) handleCallback(call) }
    }

    private suspend fun isOwner(call: ApplicationCall): Boolean {
        val cookie = call.request.cookies["__session"]
        val principal = if (!cookie.isNullOrBlank()) verifier.verify(cookie) else null
        if (principal == null) {
            val back = "${call.appBase}/?next=" + "/github/setup".encodeURLQueryComponent()
            call.respondGitHubPage(
                HttpStatusCode.Unauthorized,
                "Sign in first",
                """<p class="mut">Sign in with the owner's account to connect GitHub.</p>${button(back, "Sign in")}""",
            )
            return false
        }
        if (!accessControl.can(principal.member.id, principal.member.role, Permission.GITHUB_ADMIN)) {
            call.respondGitHubPage(HttpStatusCode.Forbidden, "Owner only", """<p class="err">Only an owner can connect GitHub.</p>""")
            return false
        }
        return true
    }

    private suspend fun showStep(call: ApplicationCall) {
        val app = try {
            store.load()
        } catch (_: Exception) {
            return call.respondFailure("Google Secret Manager did not answer, so it isn't clear whether GitHub is connected.")
        }
        if (app == null || call.request.queryParameters["new"] == "1") return showCreate(call)
        val added = try {
            addMissingFiles()
        } catch (_: GitHubAppNotInstalled) {
            return showInstall(call, app)
        } catch (_: Exception) {
            return call.respondFailure("GitHub did not accept a request for ${repoLink()}. Check that the repository's default branch is <code>main</code>.")
        }
        call.respondGitHubPage(
            HttpStatusCode.OK,
            "GitHub is connected",
            """<p class="mut">Your team's tasks and wiki are saved in ${repoLink()}.${if (added) " You are its first member." else ""}</p>
            <p class="mut">To let others in, add them in Settings, under People.</p>${button("${call.appBase}/", "Open dittoSPACE")}""",
        )
    }

    private suspend fun showCreate(call: ApplicationCall) {
        val origin = publicOrigin.trimEnd('/')
        val account = dataRepo.substringBefore('/')
        val state = manifest.newState()
        val body = buildJsonObject {
            put("name", GitHubAppManifest.appName("dittospace-data", dataRepo))
            put("url", webOrigin)
            put("hook_attributes", buildJsonObject {
                put("url", "$origin/github/webhook")
                put("active", true)
            })
            put("redirect_url", "${webOrigin.trimEnd('/')}/github/setup/callback")
            put("setup_url", "${webOrigin.trimEnd('/')}/github/setup")
            put("public", false)
            put("default_permissions", buildJsonObject {
                put("contents", "write")
                put("metadata", "read")
            })
            put("default_events", buildJsonArray { add(JsonPrimitive("push")) })
        }
        val action = if (isOrganization(account)) {
            "https://github.com/organizations/${account.encodeURLPathPart()}/settings/apps/new"
        } else {
            "https://github.com/settings/apps/new"
        }
        val newRepo = "https://github.com/new?owner=${account.encodeURLQueryComponent()}" +
            "&name=${dataRepo.substringAfter('/').encodeURLQueryComponent()}&visibility=private"
        call.respondGitHubPage(
            HttpStatusCode.OK,
            "Connect GitHub",
            """<p class="mut">Your team's tasks and wiki are saved in a private GitHub repository, <b>${escapeHtml(dataRepo)}</b>.
            If it doesn't exist yet, <a href="${escapeHtml(newRepo)}" target="_blank" rel="noopener">create it</a> first.</p>
            <p class="mut">Then create a GitHub App of your own. It is how this server reads and writes that repository.</p>
            <form method="POST" action="${escapeHtml(GitHubAppManifest.formAction(action, state))}">
              <input type="hidden" name="manifest" value="${escapeHtml(CoreJson.encodeToString(body))}">
              <div class="actions"><button class="btn pri" type="submit">Create the GitHub App</button></div>
            </form>""",
        )
    }

    private suspend fun showInstall(call: ApplicationCall, app: EventsAppCredentials) {
        val install = GitHubAppManifest.installUrl(app.slug) ?: "https://github.com/settings/apps"
        call.respondGitHubPage(
            HttpStatusCode.OK,
            "Install the GitHub App",
            """<p class="mut">The App exists, but it can't open ${repoLink()} yet. Install it, and choose <b>only that repository</b>.</p>
            <div class="actions"><a class="btn pri" href="${escapeHtml(install)}">Install it on GitHub</a>
            <a class="btn txt" href="${call.appBase}/github/setup">Check again</a><a class="btn txt" href="${call.appBase}/github/setup?new=1">Start over</a></div>""",
        )
    }

    private suspend fun handleCallback(call: ApplicationCall) {
        val code = call.request.queryParameters["code"].orEmpty().trim()
        val state = call.request.queryParameters["state"].orEmpty().trim()
        if (code.isBlank() || !manifest.takeState(state)) {
            return call.respondFailure("This link is no longer valid.", HttpStatusCode.BadRequest)
        }
        val app = manifest.exchange(code)
        if (app == null || !app.isValid || app.webhookSecret.isBlank()) {
            return call.respondFailure("GitHub did not hand over the App's key.")
        }
        try {
            store.save(app)
        } catch (_: Exception) {
            return call.respondFailure("The App's key could not be saved in Google Secret Manager.", HttpStatusCode.InternalServerError)
        }
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect(GitHubAppManifest.installUrl(app.slug) ?: "${call.appBase}/github/setup")
    }

    /** True when it wrote `config/members.yaml`. Setup creates no projects; the owner names the first project on first run. */
    private suspend fun addMissingFiles(): Boolean {
        if (gh.getFile(MEMBERS_YAML) != null) return false
        val owner = firstOwner ?: return false
        val quoted = { raw: String -> GitHubBacklogStore.yamlQuoteIfNeeded(raw) }
        val yaml = buildString {
            appendLine("# Workspace owner bootstrap only. Additional members and personal sign-in data live in runtime storage, not in this repo.")
            appendLine("members:")
            appendLine("  - id: ${owner.id}")
            appendLine("    name: ${quoted(owner.name)}")
            appendLine("    role: owner")
            appendLine("    google: ${quoted(owner.google)}")
        }
        gh.putFile(MEMBERS_YAML, yaml, "Add the first member")
        return true
    }

    /** An App for an organization's repo has to be made in that organization. Unknown counts as a person. */
    private suspend fun isOrganization(account: String): Boolean = runCatching {
        val resp = http.get("${githubApiBase.trimEnd('/')}/users/${account.encodeURLPathPart()}") {
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
        }
        resp.status == HttpStatusCode.OK &&
            CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["type"]?.jsonPrimitive?.contentOrNull == "Organization"
    }.getOrDefault(false)

    private suspend fun ApplicationCall.respondFailure(html: String, status: HttpStatusCode = HttpStatusCode.BadGateway) =
        respondGitHubPage(status, "That didn't work", """<p class="err">$html</p>${button("$appBase/github/setup", "Try again")}""")

    private fun repoLink(): String =
        """<a href="https://github.com/${escapeHtml(dataRepo)}" target="_blank" rel="noopener">${escapeHtml(dataRepo)}</a>"""

    private fun button(href: String, label: String): String =
        """<div class="actions"><a class="btn pri" href="${escapeHtml(href)}">${escapeHtml(label)}</a></div>"""
}
