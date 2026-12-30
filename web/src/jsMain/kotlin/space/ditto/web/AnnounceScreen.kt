package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.ButtonType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.attributes.type
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T
import kotlin.js.json

private data class AnnItem(
    val id: String, val author: String, val kind: String, val text: String, val item: String,
    val ackRequired: Boolean, val recipients: List<String>, val groups: List<String>,
    val sent: Int, val read: Int, val acked: Int, val skipped: Int, val at: String,
)

private data class AnnReceipt(
    val user: String, val kind: String, val state: String, val wakeId: String,
    val skipReason: String, val lastError: String, val readAt: String?, val ackedAt: String?,
)

private data class AnnPreview(
    val recipients: List<String>, val people: Int, val coordinators: Int,
    val paused: List<String>, val tooMany: Boolean,
)

private fun parseAnn(a: dynamic): AnnItem {
    val c = a?.counts
    val rawAt = (a?.at as? String) ?: (a?.created_at as? String) ?: ""
    val ms = parseTimestampMillis(rawAt)
    val isoAt = if (!ms.isNaN()) kotlin.js.Date(ms).toISOString() else ""
    return AnnItem(
        id = (a?.id as? String) ?: "",
        author = (a?.author as? String) ?: "",
        kind = (a?.kind as? String) ?: "message",
        text = (a?.text as? String) ?: "",
        item = (a?.item as? String) ?: "",
        ackRequired = a?.ack_required == true,
        recipients = (a?.recipients as? Array<dynamic>)?.map { it.toString() }.orEmpty(),
        groups = (a?.groups as? Array<dynamic>)?.map { it.toString() }.orEmpty(),
        sent = (c?.sent as? Number)?.toInt() ?: 0,
        read = (c?.read as? Number)?.toInt() ?: 0,
        acked = (c?.acked as? Number)?.toInt() ?: 0,
        skipped = (c?.skipped as? Number)?.toInt() ?: 0,
        at = isoAt,
    )
}

private fun parseReceipt(r: dynamic) = AnnReceipt(
    user = (r.user as? String) ?: "",
    kind = (r.kind as? String) ?: "",
    state = (r.state as? String) ?: "",
    wakeId = (r.wake_id as? String) ?: "",
    skipReason = (r.skip_reason as? String) ?: "",
    lastError = (r.last_error as? String) ?: "",
    readAt = r.read_at as? String,
    ackedAt = r.acked_at as? String,
)

private fun parsePreview(p: dynamic) = AnnPreview(
    recipients = (p.recipients as? Array<dynamic>)?.map { it.toString() }.orEmpty(),
    people = (p.people as? Number)?.toInt() ?: 0,
    coordinators = (p.coordinators as? Number)?.toInt() ?: 0,
    paused = (p.paused_agents as? Array<dynamic>)?.map { it.toString() }.orEmpty(),
    tooMany = p.too_many == true,
)

private fun groupLabel(g: String): String = when {
    g == "all-agents" -> "All coordinators"
    g == "all-people" -> "All people"
    g == "everyone" -> "Everyone"
    g.startsWith("participants:") -> "${projectName(g.removePrefix("participants:"))} participants"
    g.startsWith("runtime:") -> "On ${g.removePrefix("runtime:")}"
    else -> g
}

/**
 * Announcements composer, sent history, and per-recipient delivery receipts (spec §2.9, mockup announce.html).
 * Shown inside /chat/announcements (and /announce).
 */
@Composable
fun AnnounceView(s: SessionState.Member) {
    val scope = rememberCoroutineScope()
    val me = me(s) ?: s.user.uid
    val people = LocalPeople.current.filter { (k, p) -> k == p.id && k != me && p.reachableIn("") }.values
        .sortedWith(compareBy({ !it.agent }, { it.name.lowercase() }))
    val coordsLoad = if (Features.ai) useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) } else null
    val runtimesLoad = if (Features.ai) useApi("/api/runtimes") { (it.runtimes as Array<dynamic>).map(::parseRuntime) } else null
    val coords = (coordsLoad as? Load.Ready)?.value.orEmpty()
    val runtimes = (runtimesLoad as? Load.Ready)?.value.orEmpty()

    var reload by remember { mutableStateOf(0) }
    val annLoad = useApi("/api/announcements?limit=30", reload) { r ->
        val items = (r.announcements as? Array<dynamic>).orEmpty().map(::parseAnn)
        val groups = (r.groups as? Array<dynamic>).orEmpty().map { it.toString() }
        items to groups
    }

    // Composer state.
    var selUsers by remember { mutableStateOf(emptySet<String>()) }
    var selGroups by remember { mutableStateOf(setOf(if (Features.ai) "all-agents" else "all-people")) }
    var pickerOpen by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf("message") }
    var text by remember { mutableStateOf("") }
    var itemId by remember { mutableStateOf("") }
    var ackReq by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<AnnPreview?>(null) }

    val canAnnounce = Permissions.can("ANNOUNCEMENTS_SEND")
    val canManageRobots = Permissions.can("ROBOTS_MANAGE")

    // Live dry-run recipient count + paused warning.
    LaunchedEffect(selUsers, selGroups, canAnnounce) {
        if (!canAnnounce || (selUsers.isEmpty() && selGroups.isEmpty())) { preview = null; return@LaunchedEffect }
        if (Config.demo && !Config.demoApi) { preview = null; return@LaunchedEffect }
        delay(150)
        preview = try {
            parsePreview(api("POST", "/api/announcements", json(
                "dry_run" to true,
                "recipients" to selUsers.sorted().toTypedArray(),
                "groups" to selGroups.sorted().toTypedArray(),
            )))
        } catch (_: Throwable) { null }
    }

    // Expanded receipt state per announcement id.
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var receiptsByAnn by remember { mutableStateOf<Map<String, List<AnnReceipt>>>(emptyMap()) }
    var loadingRcpt by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun loadReceipts(id: String) {
        if (Config.demo && !Config.demoApi) return
        loadingRcpt = loadingRcpt + id
        scope.launch {
            try {
                val res = api("GET", "/api/announcements/$id")
                val list = (res.receipts as? Array<dynamic>).orEmpty().map(::parseReceipt)
                receiptsByAnn = receiptsByAnn + (id to list)
            } catch (e: Throwable) {
                Ui.toast("Could not load receipts: ${e.message}")
            } finally {
                loadingRcpt = loadingRcpt - id
            }
        }
    }

    fun toggleExpand(id: String) {
        if (id in expanded) {
            expanded = expanded - id
        } else {
            expanded = expanded + id
            loadReceipts(id)
        }
    }

    val customGroups = (annLoad as? Load.Ready)?.value?.second.orEmpty()
    val allGroupChoices = buildList {
        if (Features.ai) add("all-agents")
        add("all-people")
        add("everyone")
        Projects.list.filter { !it.hidden }.forEach { add("participants:${it.id}") }
        runtimes.forEach { add("runtime:${it.id}") }
        customGroups.forEach { if (it !in this) add(it) }
    }

    E("section", "thread", "overflow:auto") {
        E("header") {
            E("button", "ib wnarrow-chat", "margin-left:-8px", title = "Channels and messages", onClick = { ChatUi.rooms = true }) { Icon("arrow_back") }
            E("span", "hide-c", "display:inline-grid") { Icon("campaign") }
            E("div", "grow", "min-width:0") { E("h3") { T("Announcements") } }
        }

        // --- Composer ---
        if (canAnnounce) E("div", "col", "padding:0 20px;gap:8px;max-width:900px;box-sizing:border-box") {
            E("div", "lab") { T("To") }
            E("div", "row wrap", "gap:6px") {
                selGroups.sorted().forEach { g ->
                    E("button", "chip", title = "Remove ${groupLabel(g)}", onClick = { selGroups = selGroups - g }) {
                        if (g == "all-agents") Icon("smart_toy", "s") else Icon("group", "s")
                        T(groupLabel(g))
                        Icon("close", "s")
                    }
                }
                selUsers.sorted().forEach { u ->
                    val p = LocalPeople.current[u]
                    E("button", "chip", title = "Remove $u", onClick = { selUsers = selUsers - u }) {
                        Avatar(u, "xs")
                        E("span", if (p?.agent == true) "who bot" else "") { T(p?.name ?: u) }
                        Icon("close", "s")
                    }
                }
                E("div", "anchor") {
                    E("button", "btn tonal", attrs = mapOf("aria-haspopup" to "dialog", "aria-expanded" to pickerOpen.toString()), onClick = { pickerOpen = !pickerOpen }) {
                        Icon("add"); T("Add")
                    }
                    if (pickerOpen) {
                        space.ditto.web.ui.MenuScrim { pickerOpen = false }
                        E("div", "pop sheet", "left:0;top:40px;width:340px;max-width:calc(100vw - 24px);max-height:420px;overflow:auto") {
                            E("div", "row wrap", "gap:6px;padding:6px 6px 10px;border-bottom:1px solid var(--line)") {
                                allGroupChoices.forEach { g ->
                                    val on = g in selGroups
                                    E("button", "chip" + if (on) " in" else "", attrs = mapOf("aria-pressed" to on.toString()), onClick = {
                                        selGroups = if (on) selGroups - g else selGroups + g
                                    }) {
                                        if (g == "all-agents") Icon("smart_toy", "s")
                                        T(groupLabel(g))
                                    }
                                }
                            }
                            if (people.isEmpty()) {
                                E("div", "small mut", "padding:10px 8px") { T("No other recipients in directory.") }
                            } else people.forEach { p ->
                                val on = p.id in selUsers
                                val coord = coords.firstOrNull { it.id == p.id }
                                val sub = when {
                                    coord?.status == "paused" -> "Paused"
                                    coord != null -> coord.project
                                    p.agent -> p.project.ifBlank { p.role }
                                    else -> p.role.replaceFirstChar { it.uppercase() }
                                }
                                E("div", "mi" + if (on) " on" else "", attrs = mapOf("role" to "menuitemcheckbox", "aria-checked" to on.toString()), onClick = { selUsers = if (on) selUsers - p.id else selUsers + p.id }) {
                                    Avatar(p.id, "s")
                                    E("span", "grow" + if (p.agent) " who bot" else "", "font-weight:500") { T(p.name) }
                                    if (on) E("span", "mchk") { Icon("check") }
                                    if (sub.isNotBlank()) E("span", "end small mut hide-c") { T(sub) }
                                }
                            }
                        }
                    }
                }
            }

            E("div", "lab") { T("Type") }
            E("div", "seg", "align-self:flex-start", attrs = mapOf("role" to "group", "aria-label" to "Announcement type")) {
                E("button", attrs = mapOf("aria-pressed" to (kind == "message").toString()), onClick = { kind = "message" }) {
                    Icon("forum", "s"); T("Message")
                }
                E("button", attrs = mapOf("aria-pressed" to (kind == "alert").toString()), onClick = { kind = "alert" }) {
                    Icon("warning", "s"); T("Alert")
                }
            }

            TextArea(text) {
                classes("inp")
                placeholder("Write an announcement for ${Features.people()}…")
                attr("rows", "4")
                style {
                    property("width", "100%")
                    property("min-height", "84px")
                    property("resize", "none")
                }
                onInput { text = it.value }
            }

            E("div", "row wrap", "gap:8px;align-items:center") {
                if (itemId.isEmpty()) {
                    E("button", "chip", onClick = {
                        Dlg.form("Link an item", listOf(Dlg.Field("item", "Item id", placeholder = "e.g. DS-5", mono = true)), "Link", okIcon = "link") { v ->
                            itemId = v["item"].orEmpty().trim()
                        }
                    }) { Icon("link"); T("Link item") }
                } else {
                    E("button", "chip", title = "Remove linked item", onClick = { itemId = "" }) {
                        Icon("link", "s"); E("span", "mono") { T(itemId) }; Icon("close", "s")
                    }
                }
                Button({
                    type(ButtonType.Button)
                    classes("chip")
                    attr("aria-pressed", ackReq.toString())
                    onClick { ackReq = !ackReq }
                }) {
                    Icon(if (ackReq) "check" else "notifications", "s")
                    T("Ask for acknowledgement")
                }
                E("span", "grow")
                preview?.let { p ->
                    val parts = buildList {
                        add("${p.recipients.size} recipient${if (p.recipients.size == 1) "" else "s"}")
                        if (kind == "alert" && p.coordinators > 0) add("wakes ${p.coordinators} coordinator${if (p.coordinators == 1) "" else "s"}")
                        if (kind == "alert" && p.paused.isNotEmpty()) add("${p.paused.size} paused (skipped)")
                    }
                    E("span", if (p.tooMany) "small errt" else "small mut", style = if (p.tooMany) "color:var(--err)" else null) { T(parts.joinToString(" · ")) }
                }
                val canSend = !sending && text.isNotBlank() && (selUsers.isNotEmpty() || selGroups.isNotEmpty()) && (preview?.tooMany != true)
                E("button", if (kind == "alert") "btn danger" else "btn",
                    attrs = if (!canSend) mapOf("disabled" to "true") else emptyMap(),
                    onClick = {
                        if (!canSend) return@E
                        if (Config.demo && !Config.demoApi) { notYet("Send announcement"); return@E }
                        sending = true
                        scope.launch {
                            try {
                                val res = api("POST", "/api/announcements", json(
                                    "kind" to kind,
                                    "wake" to (kind == "alert"),
                                    "text" to text.trim(),
                                    "item" to itemId.trim(),
                                    "ack_required" to ackReq,
                                    "recipients" to selUsers.sorted().toTypedArray(),
                                    "groups" to selGroups.sorted().toTypedArray(),
                                ))
                                val created = parseAnn(res.announcement ?: res)
                                val rcpts = (res.receipts as? Array<dynamic>).orEmpty().map(::parseReceipt)
                                receiptsByAnn = receiptsByAnn + (created.id to rcpts)
                                expanded = expanded + created.id
                                text = ""; itemId = ""
                                reload++
                                val wakes = rcpts.count { it.kind == "coordinator" && it.state != "skipped" }
                                Ui.toast("${if (created.kind == "alert") "Alert" else "Announcement"} sent to ${rcpts.size} recipient${if (rcpts.size == 1) "" else "s"}${if (Features.ai) " ($wakes woken)" else ""}.")
                            } catch (e: Throwable) {
                                Ui.toast("Could not send: ${e.message}")
                            } finally {
                                sending = false
                            }
                        }
                    },
                ) {
                    Icon("send")
                    T(if (sending) "Sending…" else if (kind == "alert") "Send alert" else "Send announcement")
                }
            }
        }

        // --- Sent history & delivery receipts ---
        E("div", "col", "padding:18px 20px 24px;gap:10px;max-width:900px;box-sizing:border-box") {
            E("div", "lab") { T("Sent") }
            when (annLoad) {
                is Load.Loading -> E("p", "small mut") { T("Loading announcements…") }
                is Load.Failed -> E("div", "banner warn") { Icon("cloud_off"); E("div", "grow") { T("Could not load announcements (${annLoad.message}).") } }
                is Load.Ready -> {
                    val list = annLoad.value.first
                    if (list.isEmpty()) {
                        E("div", "card flat r20 empty") { E("p", "mut small", "margin:0") { T("No announcements sent yet.") } }
                    } else list.forEach { a ->
                        val isOpen = a.id in expanded
                        val total = a.recipients.size.coerceAtLeast(1)
                        val progressNum = if (a.ackRequired) a.acked else a.read
                        val pct = (progressNum * 100 / total).coerceIn(0, 100)
                        val summary = buildList {
                            if (a.ackRequired) add("${a.acked} of ${a.recipients.size} acknowledged")
                            else add("${a.read} of ${a.recipients.size} read")
                            if (a.skipped > 0) add("${a.skipped} skipped")
                        }.joinToString(" · ")
                        val myRcpt = receiptsByAnn[a.id]?.firstOrNull { it.user == me }
                        val canAck = me in a.recipients && myRcpt?.ackedAt == null

                        E("div", "card r16 col anncard") {
                            Div({ classes("row", "wrap", "annhead-row") }) {
                                Button({
                                    classes("row", "wrap", "annhead", "grow")
                                    attr("type", "button")
                                    attr("aria-expanded", isOpen.toString())
                                    onClick { toggleExpand(a.id) }
                                }) {
                                    if (a.kind == "alert") E("span", "pill warn") { Icon("warning", "s"); T("Alert") }
                                    else E("span", "pill") { Icon("campaign", "s"); T("Message") }
                                    E("span", "small") { E("b") { T(a.author) } }
                                    ago(a.at).takeIf { it.isNotEmpty() }?.let { E("span", "time") { T(it) } }
                                    E("span", "end small mut") { T(summary) }
                                    Icon(if (isOpen) "keyboard_arrow_up" else "keyboard_arrow_down", "s")
                                }
                                if (a.item.isNotEmpty()) Button({
                                    classes("key")
                                    attr("type", "button")
                                    onClick { Ui.openItem(a.item) }
                                }) { T(a.item) }
                            }
                            E("p", style = "font-size:15px;line-height:22px;margin:0;white-space:pre-wrap") { T(a.text) }
                            E("div", "bar") { if (pct > 0) E("i", style = "width:$pct%"); if (pct < 100) E("i", "rest") }
                            if (canAck) E("div", "row", "justify-content:flex-end") {
                                E("button", "btn", onClick = {
                                    scope.launch {
                                        try {
                                            api("POST", "/api/announcements/${a.id}/ack", json())
                                            Ui.toast("Acknowledged")
                                            reload++
                                            if (isOpen) loadReceipts(a.id)
                                        } catch (e: Throwable) { Ui.toast("Ack failed: ${e.message}") }
                                    }
                                }) { Icon("done_all", "s"); T("Acknowledge") }
                            }
                            if (isOpen) {
                                val rcpts = receiptsByAnn[a.id]
                                if (a.id in loadingRcpt && rcpts == null) {
                                    E("div", "small mut", "padding:4px 0") { T("Loading delivery receipts…") }
                                } else if (rcpts != null) {
                                    E("div", "annrcpts") {
                                        rcpts.forEach { r ->
                                            val canon = CoordDir.canon(r.user)
                                            val (pillCls, pillIcon, pillText) = when (r.state) {
                                                "acked" -> Triple("ok", "done_all", "Acknowledged")
                                                "read" -> Triple("ter", "visibility", "Read")
                                                "delivered" -> Triple("", "check", "Delivered")
                                                "queued" -> Triple("warn", "schedule", "Queued")
                                                "skipped" -> Triple("err", "block", "Skipped" + if (r.skipReason.isNotEmpty()) " · ${r.skipReason}" else "")
                                                else -> Triple("", "info", r.state)
                                            }
                                            E("div") {
                                                Avatar(canon, "s")
                                                E("span", "grow" + if (Features.ai && r.kind == "coordinator") " who bot" else "", "font-weight:500") { T(canon) }
                                                if (Features.ai && r.wakeId.isNotEmpty()) E("a", "via hide-c", href = Route.Later("deliveries").path, title = "Open Deliveries") { T(r.wakeId) }
                                                E("span", "pill $pillCls", title = r.lastError.ifEmpty { null }) { Icon(pillIcon, "s"); T(pillText) }
                                                if (canManageRobots && Features.ai && r.kind == "coordinator" && (r.state == "skipped" || r.state == "queued")) {
                                                    E("button", "btn sm tonal", onClick = {
                                                        scope.launch {
                                                            try {
                                                                api("POST", "/api/announcements/${a.id}/resend", json("agent" to r.user))
                                                                Ui.toast("Re-sent to $canon")
                                                                reload++
                                                                loadReceipts(a.id)
                                                            } catch (e: Throwable) { Ui.toast("Resend failed: ${e.message}") }
                                                        }
                                                    }) { Icon("refresh", "s"); T("Resend") }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
