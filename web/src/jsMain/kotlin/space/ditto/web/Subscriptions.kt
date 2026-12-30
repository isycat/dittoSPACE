package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Pre
import space.ditto.core.SubscriptionCommand
import space.ditto.core.SubscriptionCommands
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.T
import kotlin.js.json

private fun str(v: dynamic): String = if (v == null || v == undefined) "" else v.toString()

/** Something outside dittoSPACE that sends events, such as a package repository. */
data class EventSource(
    val name: String, val description: String, val lastEventAt: String, val channels: Int,
    val packages: List<SubscriptionCommands.Package>,
    /** Set in the server's configuration, so it can't be changed here. */
    val configured: Boolean,
)

data class Subscription(val source: String, val packageId: String, val snapshots: Boolean, /** `owners`, `all`, a member id, or empty. */ val mention: String)

/** What a message says about a subscription; the message's text says the same in plain words. */
data class SubscriptionPost(
    val event: String, val source: String, val packageId: String, val version: String, val previous: String, val link: String,
    val snapshots: Boolean, val mention: String, val by: String,
)

fun parseSubscriptionPost(p: dynamic): SubscriptionPost? = if (p == null || p == undefined) null else SubscriptionPost(
    event = str(p.event), source = str(p.source), packageId = str(p["package"]), version = str(p.version), previous = str(p.previous),
    link = str(p.link), snapshots = p.snapshots == true, mention = str(p.mention), by = str(p.by),
)

/** Sources and the open channel's subscriptions, read when a screen or the command needs them. */
object Subscriptions {
    var sources: List<EventSource>? by mutableStateOf(null)
        private set
    /** Why [sources] is missing. */
    var problem: String? by mutableStateOf(null)
        private set
    private var channel: String? by mutableStateOf(null)
    private var list: List<Subscription>? by mutableStateOf(null)

    /** A new secret to show, once. */
    class NewSecret(val name: String, val address: String, val secret: String, val again: Boolean)
    var newSecret: NewSecret? by mutableStateOf(null)

    private val offline get() = Config.demo && !Config.demoApi

    fun of(channel: String): List<Subscription>? = list?.takeIf { this.channel == channel }

    suspend fun loadSources() {
        if (offline) { sources = emptyList(); return }
        try {
            sources = (api("GET", "/api/sources").sources as Array<dynamic>).map { s ->
                EventSource(
                    str(s.name), str(s.description), str(s.last_event_at), (s.channels as Number).toInt(),
                    (s.packages as Array<dynamic>).map { SubscriptionCommands.Package(str(it.id), str(it.latest)) },
                    s.configured == true,
                )
            }
            problem = null
        } catch (e: Throwable) { problem = e.message ?: "Could not load" }
    }

    suspend fun load(channel: String) {
        if (offline) { this.channel = channel; list = emptyList(); return }
        try {
            val got = (api("GET", path(channel)).subscriptions as Array<dynamic>).map {
                Subscription(str(it.source), str(it["package"]), it.snapshots == true, str(it.mention))
            }
            this.channel = channel; list = got
        } catch (e: Throwable) { console.warn("subscriptions", channel, e) }
    }

    private fun path(channel: String) = "/api/chat/channels/" + enc(channel) + "/subscriptions"
    private fun enc(v: String): String = js("encodeURIComponent")(v) as String

    suspend fun subscribe(channel: String, s: SubscriptionCommand.Subscribe, replaces: Subscription? = null) {
        val body = json("source" to s.source, "package" to s.packageId, "snapshots" to s.snapshots, "mention" to s.mention)
        replaces?.let { body["replaces"] = json("source" to it.source, "package" to it.packageId) }
        api("PUT", path(channel), body)
        load(channel)
    }

    suspend fun unsubscribe(channel: String, source: String, packageId: String) {
        api("DELETE", path(channel) + "?source=" + enc(source) + "&package=" + enc(packageId))
        load(channel)
    }

    suspend fun addSource(name: String, description: String) {
        show(api("POST", "/api/sources", json("name" to name, "description" to description)), again = false)
    }

    suspend fun renewSecret(name: String) = show(api("POST", "/api/sources/" + enc(name) + "/secret"), again = true)

    suspend fun removeSource(name: String) { api("DELETE", "/api/sources/" + enc(name)); loadSources() }

    private suspend fun show(d: dynamic, again: Boolean) {
        val address = str(d.address).let { if (it.startsWith("/")) Config.backendOrigin.trimEnd('/') + it else it }
        newSecret = NewSecret(str(d.source.name), address, str(d.secret), again)
        loadSources()
    }
}

/** "org.example:toolkit" as the rest of the app shows package names. */
@Composable
fun PackageName(id: String) = E("b", "mono relpkg") { T(id) }

private fun mentionWords(mention: String) = if (mention.isEmpty()) "Mentions nobody" else "Mentions @$mention"

// ---------------------------------------------------------------- Settings › Apps › Sources

@Composable
fun SourcesSettings() {
    LaunchedEffect(Unit) { Subscriptions.loadSources() }
    val canWriteSources = Permissions.can("SOURCES_WRITE")
    E("div", "sechead") {
        E("div", "lab") { T("Sources") }
        if (canWriteSources) E("button", "btn sm tonal", onClick = { addSource() }) { Icon("add"); T("Add source") }
    }
    E("p", "mut small secnote") {
        T("A source sends events here, such as a new release of a package. In any channel, type "); E("code", "cmd") { T(SubscriptionCommands.SUBSCRIBE) }; T(" to follow one.")
    }
    val list = Subscriptions.sources
    if (list == null) E("div", "set-empty") { T(Subscriptions.problem?.let { "Couldn't load the sources: $it" } ?: "Loading sources…") }
    else if (list.isEmpty()) E("div", "set-empty") { T("No sources yet.") }
    else E("div", "set-list") {
        list.forEach { s ->
            val seen = s.lastEventAt.isNotEmpty()
            E("div", "set-piece", attrs = if (canWriteSources && !s.configured) mapOf("tabindex" to "0") else emptyMap(), menu = if (canWriteSources && !s.configured) ({ sourceMenu(s) }) else null) {
                E("div", "set-app-head") {
                    E("span", "av sys") { Icon("apps"); E("i", "st " + if (seen) "ok" else "warn") }
                    E("div", "set-app-info") {
                        E("div", "set-app-title mono") { T(s.name) }
                        val used = when (s.channels) { 0 -> "No channels yet"; 1 -> "1 channel subscribed"; else -> "${s.channels} channels subscribed" }
                        E("div", "set-app-sub") { T(listOf(s.description, used).filter { it.isNotEmpty() }.joinToString(" · ")) }
                    }
                    E("div", "set-app-end") {
                        E("span", if (seen) "pill" else "pill warn") { T(if (seen) "Last event ${ago(s.lastEventAt)}" else "Waiting for the first event") }
                    }
                }
            }
        }
    }
}

private fun addSource() = Dlg.form(
    "Add source",
    listOf(
        Dlg.Field("name", "Name", placeholder = "e.g. repo.example", hint = "People type this after ${SubscriptionCommands.SUBSCRIBE}. No spaces.", mono = true),
        Dlg.Field("description", "Description (optional)", placeholder = "What it sends", required = false),
    ),
    "Add",
) { v -> Subscriptions.addSource(v["name"]!!, v["description"].orEmpty()) }

private fun sourceMenu(s: EventSource) = listOf(
    MenuItem("key", "Make a new secret…") {
        Dlg.form("Make a new secret for ${s.name}?", emptyList(), "Make a new secret", body = "The old one stops working at once.") { Subscriptions.renewSecret(s.name) }
    },
    MenuItem("delete", "Remove source…", danger = true) {
        Dlg.confirm("Remove ${s.name}?", "Its subscriptions are removed too. Earlier posts stay.", "Remove") { Subscriptions.removeSource(s.name) }
    },
)

/** Shows a new secret once; closing it drops the secret. */
@Composable
fun NewSecretDialog() {
    val s = Subscriptions.newSecret ?: return
    val title = s.name + if (s.again) " has a new secret" else " is ready"
    E("div", "itemscrim")
    E("div", "itemmodal dsdlg", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to title)) {
        E("div", "imbar") { E("h3") { T(title) } }
        E("div", "imbody col") {
            E("p", "mut") { T("Give these to whatever sends the events: a package repository, a build or a script.") }
            CopyBox("Address", s.address)
            CopyBox("Secret", s.secret)
            E("div", "banner warn") { Icon("warning"); E("div", "grow") { T("Copy the secret now. It won't be shown again.") } }
            E("details", "howto") {
                E("summary") { T("What to send") }
                Pre({ classes("ex") }) {
                    T("POST ${s.address}\nAuthorization: Bearer <secret>\n\n{\n  \"package\": \"org.example:toolkit\",\n  \"version\": \"2.4.0\",\n  \"link\": \"https://repo.example/toolkit/2.4.0\"\n}")
                }
            }
        }
        E("div", "dlgfoot") {
            E("button", "btn", onClick = { Subscriptions.newSecret = null }) { T("Done") }
        }
    }
}

@Composable
private fun CopyBox(label: String, text: String) = E("div", "dlgrow") {
    E("span", "lab") { T(label) }
    E("span", "copybox") {
        E("code") { T(text) }
        E("button", "ib", title = "Copy ${label.lowercase()}", onClick = {
            window.navigator.asDynamic().clipboard?.writeText(text)
            Ui.toast("Copied")
        }) { Icon("content_copy") }
    }
}

// ---------------------------------------------------------------- channel details

@Composable
fun ChannelSubscriptions(ch: ChatChannel) {
    // A change by someone else arrives as a message, which moves the channel's seq.
    LaunchedEffect(ch.id, ch.seq) { Subscriptions.load(ch.id) }
    LaunchedEffect(Unit) { Subscriptions.loadSources() }
    val people = LocalPeople.current
    val list = Subscriptions.of(ch.id)
    val canEditSubs = Permissions.can("SUBSCRIPTIONS_MANAGE") && !ch.archived
    E("div", "lab") { T("Subscriptions") }
    if (list == null) E("p", "mut") { T("Loading…") }
    else if (list.isEmpty()) E("p", "mut") { T("This channel follows nothing yet.") }
    else E("div", "subrows") {
        list.forEach { s ->
            E("div", "subrow") {
                Icon("apps")
                E("div", "grow") {
                    E("div", "subpkg ell", title = s.packageId) { T(s.packageId) }
                    E("div", "note ell") { T("${s.source} · ${if (s.snapshots) "Snapshots too" else "No snapshots"} · ${mentionWords(s.mention)}") }
                }
                if (canEditSubs) {
                    E("button", "ib s", title = "Edit", attrs = mapOf("aria-label" to "Edit ${s.packageId}"), onClick = { subscriptionForm(ch, people, s) }) { Icon("edit") }
                    E("button", "ib s", title = "Remove", attrs = mapOf("aria-label" to "Remove ${s.packageId}"), onClick = {
                        Dlg.confirm("Remove subscription?", "New versions of ${s.packageId} won't be posted in #${ch.name} any more. Earlier posts stay.", "Remove") {
                            Subscriptions.unsubscribe(ch.id, s.source, s.packageId)
                        }
                    }) { Icon("close") }
                }
            }
        }
    }
    if (canEditSubs) E("div", "row") {
        E("button", "btn txt", onClick = { subscriptionForm(ch, people, null) }) { Icon("add", "s"); T("Add subscription") }
    }
}

private fun subscriptionForm(ch: ChatChannel, people: Map<String, Person>, old: Subscription?) {
    val sources = Subscriptions.sources.orEmpty()
    if (sources.isEmpty()) {
        Ui.toast(Subscriptions.problem?.let { "Couldn't load the sources: $it" } ?: "There is no source yet. An owner adds one in Settings › Apps.")
        return
    }
    val members = people.filter { (k, p) -> k == p.id }.values.sortedWith(compareBy({ it.agent }, { it.name.lowercase() }))
        .map { it.id to if (it.agent) "🤖 ${it.name}" else it.name }
    Dlg.form(
        if (old == null) "Add subscription" else "Edit subscription",
        listOf(
            Dlg.Field("source", "Source", value = old?.source ?: sources.first().name, options = sources.map { it.name to it.name }),
            Dlg.Field("package", "Package", value = old?.packageId.orEmpty(), placeholder = "group:package", mono = true,
                suggest = sources.flatMap { s -> s.packages.map { it.id } }.distinct()),
            Dlg.Field("snapshots", "Post", value = (old?.snapshots ?: false).toString(), chips = true,
                options = listOf("false" to "Releases only", "true" to "Snapshots too")),
            Dlg.Field("mention", "Mention", value = old?.mention.orEmpty(), chips = true, required = false,
                options = listOf("" to "Nobody", "owners" to "@owners", "all" to "@all") + members,
                hint = "Anyone mentioned gets a notification for each post."),
        ),
        if (old == null) "Subscribe" else "Save",
    ) { v ->
        if (!SubscriptionCommands.isPackageId(v["package"]!!)) throw IllegalArgumentException("Write the package as group:package")
        Subscriptions.subscribe(ch.id, SubscriptionCommand.Subscribe(v["source"]!!, v["package"]!!, v["snapshots"] == "true", v["mention"].orEmpty()), replaces = old)
    }
}

// ---------------------------------------------------------------- messages

/** The body of a message about a subscription. [pinged]: it mentions me. */
@Composable
fun SubscriptionPostBody(p: SubscriptionPost, pinged: Boolean) {
    when (p.event) {
        "release" -> {
            if (p.mention.isNotEmpty()) { E("span", if (pinged) "at me" else "at") { T("@${p.mention}") }; T(" ") }
            PackageName(p.packageId); T(" "); E("b") { T(p.version) }; T(" is out")
            if (p.previous.isNotEmpty()) E("span", "mut") { T(" (before: ${p.previous})") }
            Sanitize.safeUrl(p.link, allowRelative = false, allowFragment = false)?.let { url ->
                E("div", "rellink") {
                    E("a", href = url, attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer")) { Icon("open_in_new", "s"); T("Open ${p.version} in ${p.source}") }
                }
            }
        }
        "subscribed" -> {
            E("b") { T(p.by) }; T(" subscribed this channel to "); PackageName(p.packageId); T(" from "); E("span", "mono relpkg") { T(p.source) }
            T(". ${if (p.snapshots) "Snapshots too" else "Releases only"}, ${if (p.mention.isEmpty()) "nobody is mentioned" else "mentions @${p.mention}"}.")
        }
        else -> { E("b") { T(p.by) }; T(" unsubscribed this channel from "); PackageName(p.packageId); T(".") }
    }
}

/** Whether a release post with this [mention] is meant for [me]. */
fun SubscriptionPost.mentions(me: String, owners: List<String>): Boolean =
    mention.isNotEmpty() && (mention == me || mention == "all" || mention == "owners" && me in owners)

// ---------------------------------------------------------------- the command

/** Runs [text] if it is a subscription command; false means it is an ordinary message. Throws with the reason it failed. */
suspend fun runSubscriptionCommand(channel: String, text: String): Boolean {
    when (val c = SubscriptionCommands.parse(text)) {
        null -> return false
        is SubscriptionCommand.Invalid -> throw IllegalArgumentException(c.reason)
        is SubscriptionCommand.Subscribe -> Subscriptions.subscribe(channel, c)
        is SubscriptionCommand.Unsubscribe -> Subscriptions.unsubscribe(channel, c.source, c.packageId)
        SubscriptionCommand.Show -> ChatUi.side = "details"
    }
    return true
}

/** Suggestions for the command typed so far in [channel], or null. */
@Composable
fun subscriptionSuggestions(channel: String, typing: Boolean): ((String) -> SubscriptionCommands.Suggestions?)? {
    val wanted = typing && Permissions.can("SUBSCRIPTIONS_MANAGE")
    LaunchedEffect(wanted, channel) { if (wanted) { Subscriptions.loadSources(); Subscriptions.load(channel) } }
    if (!wanted) return null
    val people = LocalPeople.current
    return { text ->
        if (!text.startsWith('/')) null else SubscriptionCommands.suggest(
            text,
            sources = Subscriptions.sources.orEmpty().map { SubscriptionCommands.Source(it.name, it.description, it.packages) },
            followed = Subscriptions.of(channel).orEmpty().map { SubscriptionCommands.Followed(it.source, it.packageId) },
            people = people.filter { (k, p) -> k == p.id }.values.sortedWith(compareBy({ it.agent }, { it.name.lowercase() }))
                .map { SubscriptionCommands.Person(it.id, if (it.agent) "🤖 ${it.name}" else it.name) },
        )?.takeIf { it.list.isNotEmpty() }
    }
}
