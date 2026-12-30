package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.T
import kotlinx.coroutines.launch

/** One deliveries/{wake_id} row (spec §2.5). Sample values until the API serves them. */
private class Delivery(
    val id: String, val state: String, val to: String, val toKind: String, val what: String, val sub: String,
    val route: String, val time: String, val cat: String,
    val events: List<OpsEvent>? = null, val attempts: Int = 1, val pickupSecs: Int? = null,
    val canRetry: Boolean = state in RETRYABLE,
    /** What has to be repaired first ("token" or "own"), and the raw answer behind [sub]. */
    val fix: String? = null, val project: String = "", val trigger: String? = null, val raw: String? = null,
    val runId: String? = null,
)

private fun secs(a: String?, b: String?): Int? {
    if (a == null || b == null) return null
    val d = (parseTimestampMillis(b) - parseTimestampMillis(a)) / 1000.0
    return if (d.isNaN() || d < 0) null else d.toInt()
}

private fun dur(s: Int) = if (s < 90) "$s s" else "${s / 60} min"

private fun Wake.toDelivery(): Delivery {
    val read = state == "acked"
    val state = if (stopped) "stopped" else state
    val lastError = (problem ?: lastError)?.replaceFirstChar { it.uppercase() }
    val pick = if (stopped) null else secs(sentAt ?: created, ackedAt)
    val what = when {
        events.isEmpty() -> "Wake"
        events.size == 1 -> events[0].title.ifEmpty { events[0].type.replace('_', ' ') }
        else -> "${events.size} events"
    }
    val sub = when (state) {
        "acked" -> pick?.let { dur(it) } ?: "Picked up"
        "skipped" -> skipReason ?: "Skipped"
        "failed" -> lastError ?: "Failed"
        "stopped" -> (lastError ?: "Stopped by the loop limit") + if (read) ". Read later from the inbox" else ""
        "unread" -> lastError ?: "Fired, never read"
        "paused" -> lastError ?: "Robot is paused"
        "sent", "relayed" -> "Waiting for inbox read"
        else -> "Not sent yet"
    }
    val cat = when (state) { "acked" -> "wake"; "failed", "unread", "stopped" -> "failed"; "skipped" -> "skipped"; else -> "waiting" }
    return Delivery(id, state, coord, "coordinator", what, sub, routeName(route), hhmm(sentAt ?: created), cat, events, attempts, pick,
        canRetry = !read && fix == null && state in RETRYABLE, fix = fix, project = events.firstOrNull()?.project.orEmpty(), trigger = wakeTrigger, raw = this.lastError, runId = runId)
}

private fun routeName(r: String) = when (r) {
    "wake_task", "claude_wake_task" -> "Wake task"; "app_server", "codex_app_server" -> "App server"
    "tray", "agentapi", "antigravity_tray" -> "Tray"
    "codex-cloud", "antigravity-cloud" -> "Cloud thread"; "" -> "—"; else -> r.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** Above SAMPLE, whose deliveries read it. */
private val RETRYABLE = setOf("sent", "failed", "unread", "skipped", "stopped")

private val SAMPLE = listOf(
    Delivery("w_8f31", "sent", "cmp-coord", "coordinator", "2 events", "No inbox read after 10 min", "Wake task", "10:47", "waiting"),
    Delivery("w_8f2c", "acked", "cad-coord", "coordinator", "Approval on CAD-142", "25 s", "Wake task", "10:57", "wake"),
    Delivery("w_8f2b", "skipped", "cad-coord", "coordinator", "Mention", "Own event", "—", "10:56", "skipped"),
    Delivery("a_0412", "acked", "6 recipients", "announcement", "Alert from Corin", "4 of 6 acknowledged", "Announcement", "10:51", "announcement"),
    Delivery("c_0412", "acked", "DESKTOP-ALEX", "device", "Quiet on", "0.4 s", "Control", "10:31", "control"),
    Delivery("w_8f20", "acked", "code-coord", "coordinator", "Assigned DSP-31", "6 s", "App server", "10:39", "wake"),
    Delivery("w_8f1a", "skipped", "d3d-coord", "coordinator", "State change D3D-77", "Agent paused", "Tray", "10:38", "skipped"),
    Delivery("w_8f02", "skipped", "host-coord", "coordinator", "Comment by code-coord", "Pair cap, 3 this hour", "—", "10:30", "skipped"),
    Delivery("w_8e99", "failed", "dsp-coord", "coordinator", "Issue dittoSPACE#9", "429 · retry after 120 s", "Wake task", "10:22", "failed"),
    Delivery("w_8e71", "relayed", "dsp-coord", "coordinator", "Mention", "Waiting for inbox read", "Wake task", "09:40", "waiting"),
)

private fun statePill(s: String): Triple<String, String, String> = when (s) { // tone, icon, label
    "sent" -> Triple("warn", "schedule", "Sent")
    "acked" -> Triple("ok", "check_circle", "Picked up")
    "skipped" -> Triple("", "block", "Skipped")
    "failed" -> Triple("err", "error", "Failed")
    "stopped" -> Triple("err", "error", "Stopped")
    "unread" -> Triple("err", "error", "Never read")
    "relayed" -> Triple("pri", "send", "Relayed")
    "paused" -> Triple("", "pause", "Robot paused")
    else -> Triple("line", "schedule", "Pending")
}

/** Deliveries (mockup "deliveries"): every wake, announcement and control command, with its pickup trail. */
@Composable
fun DeliveriesScreen() {
    var filter by remember { mutableStateOf("all") }
    var sel by remember { mutableStateOf<String?>(null) }
    val load = useApi("/api/deliveries?limit=200", DeliveryRetry.reload) { (it.deliveries as Array<dynamic>).map { w -> parseWake(w).toDelivery() } }
    val live = load is Load.Ready
    val DELIVERIES = if (load is Load.Ready) load.value else if (Config.demo && !Config.demoApi) SAMPLE else emptyList()
    PageHead("Deliveries", sample = Config.demo && !live)
    if (load is Load.Loading) { E("div", "card empty") { E("span", "mut") { T("Loading deliveries…") } }; return }
    if (load is Load.Failed && load.message != "demo") E("div", "banner warn", "margin-bottom:16px") { Icon("cloud_off"); E("div", "grow") { T("Could not load deliveries (${load.message}).") } }
    E("div", "grid statgrid", "grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px;margin-bottom:16px") {
        if (live) {
            val picks = DELIVERIES.mapNotNull { it.pickupSecs }.sorted()
            Stat(DELIVERIES.count { it.cat == "waiting" }.toString(), "Waiting", "var(--warn)", active = filter == "waiting") {
                filter = if (filter == "waiting") "all" else "waiting"
            }
            Stat(DELIVERIES.count { it.cat == "skipped" }.toString(), "Skipped", active = filter == "skipped") {
                filter = if (filter == "skipped") "all" else "skipped"
            }
            Stat(DELIVERIES.count { it.cat == "failed" }.toString(), "Failed", "var(--err)", active = filter == "failed") {
                filter = if (filter == "failed") "all" else "failed"
            }
            Stat(DELIVERIES.size.toString(), "Recent wakes", active = false) { filter = "all" }
            Stat(if (picks.isEmpty()) "—" else dur(picks[picks.size / 2]), "Median pickup")
        } else {
            Stat("0", "Waiting", "var(--warn)", active = filter == "waiting") { filter = if (filter == "waiting") "all" else "waiting" }
            Stat("3", "Skipped", active = filter == "skipped") { filter = if (filter == "skipped") "all" else "skipped" }
            Stat("1", "Failed", "var(--err)", active = filter == "failed") { filter = if (filter == "failed") "all" else "failed" }
            Stat("47", "Recent wakes") { filter = "all" }
            Stat("21 s", "Median pickup")
        }
    }
    val rows = DELIVERIES.filter { filter == "all" || it.cat == filter }
    if (DELIVERIES.isEmpty()) { E("section", "card empty") { E("p", "mut") { T("No wakes yet.") } }; return }
    if (rows.isEmpty()) { E("section", "card empty") { E("p", "mut") { T("No $filter wakes.") } }; return }
    val d = rows.firstOrNull { it.id == sel }
    DisposableEffect(sel) {
        if (sel == null) {
            onDispose { }
        } else {
            val onDown: (org.w3c.dom.events.Event) -> Unit = { ev ->
                val el = ev.target as? org.w3c.dom.Element
                if (el != null &&
                    el.closest(".detail.dl aside, .detail.dl .dg > .r, .pop, .itemmodal, .itemscrim, .menuscrim") == null
                ) {
                    sel = null
                }
            }
            val onKey: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if ((ev as? org.w3c.dom.events.KeyboardEvent)?.key == "Escape" &&
                    Ui.popMenu == null && Dlg.cur == null && !Ui.palette
                ) {
                    sel = null
                }
            }
            kotlinx.browser.document.addEventListener("pointerdown", onDown, true)
            kotlinx.browser.window.addEventListener("keydown", onKey)
            onDispose {
                kotlinx.browser.document.removeEventListener("pointerdown", onDown, true)
                kotlinx.browser.window.removeEventListener("keydown", onKey)
            }
        }
    }
    val canRetryPerm = Permissions.can("ROBOTS_MANAGE")
    E("div", "detail dl" + if (d == null) " no-aside" else "", "--side:320px") {
        E("section", "card tight") {
            E("div", "dg dlg", "grid-template-columns:112px minmax(150px,1.2fr) minmax(160px,1.5fr) minmax(96px,.7fr) minmax(96px,.65fr) minmax(72px,.5fr) minmax(max-content,auto) !important") {
                E("div", "h") { listOf("State", "To", "What", "Route", "Id", "Time", "").forEach { E("span") { T(it) } } }
                rows.forEach { r ->
                    val (tone, icon, label) = statePill(r.state)
                    E("div", "r" + if (r.id == d?.id) " sel" else "", "cursor:pointer", onClick = { sel = r.id }) {
                        E("span", "pill $tone") { Icon(icon); T(label) }
                        E("div") { Recipient(r) }
                        E("div") { E("div", style = "font-weight:500") { T(r.what) }; E("div", "sub") { T(r.sub) } }
                        E("div", "small mut hide-c") { T(r.route) }
                        E("span", "via") { T(r.id) }
                        E("span", "time") { T(r.time) }
                        E("div", "end") {
                            if (r.canRetry && canRetryPerm) E("button", "btn sm tonal", onClick = { retryDelivery(r.id) }) { Icon("refresh"); T("Retry") }
                        }
                    }
                }
            }
        }
        d?.let { DeliveryAside(it, canRetryPerm) }
    }
    WakeSetupDialog { DeliveryRetry.reload++ }
}

@Composable
private fun Stat(n: String, label: String, color: String? = null, active: Boolean = false, onClick: (() -> Unit)? = null) {
    if (onClick != null) {
        E("button", "card r20 stat tog", attrs = mapOf("aria-pressed" to active.toString()), onClick = onClick) {
            E("b", "num", color?.let { "color:$it" }) { T(n) }; E("span") { T(label) }
        }
    } else {
        E("div", "card r20 stat") { E("b", "num", color?.let { "color:$it" }) { T(n) }; E("span") { T(label) } }
    }
}

@Composable
private fun Recipient(r: Delivery) {
    when (r.toKind) {
        "coordinator" -> E("span", "who bot", "max-width:100%", title = r.to) { Avatar(r.to, "s"); E("span", "ell") { T(r.to) } }
        "announcement" -> E("span", "who", "max-width:100%", title = r.to) { E("span", "av sys s") { Icon("campaign", "s") }; E("span", "ell") { T(r.to) } }
        else -> E("span", "who", "max-width:100%", title = r.to) { E("span", "av sys s") { Icon("computer", "s") }; E("span", "ell") { T(r.to) } }
    }
}

@Composable
private fun DeliveryAside(d: Delivery, canRetryPerm: Boolean) {
    val (tone, icon, label) = statePill(d.state)
    E("aside", "card col", "gap:10px") {
        E("div", "row") { E("span", "pill $tone") { Icon(icon); T(label) }; E("span", "end key") { T(d.id) } }
        E("h3") { T(d.what) }
        E("div", "row") { Recipient(d); E("span", "end small mut") { T(d.route) } }
        E("div", "steps") {
            Step("ok", "check_circle", "Created", d.time)
            when (d.state) {
                "skipped" -> Step("mut", "block", "Skipped: ${d.sub.lowercase()}", "")
                "failed" -> Step("err", "error", "Failed · ${d.sub}", "")
                "stopped" -> Step("err", "error", "Not sent · ${d.sub}", "")
                "paused" -> Step("mut", "pause", d.sub, "")
                "unread" -> {
                    Step("ok", "check_circle", "Wake task fired · 200", d.time)
                    Step("err", "error", "Never read · ${d.sub}", "")
                }
                else -> {
                    Step("ok", "check_circle", if (d.route == "Wake task") "Wake task fired · 200" else "Sent", d.time)
                    if (d.state == "acked") Step("ok", "check_circle", "Picked up", d.sub)
                    else { Step("warn", "schedule", "Waiting for inbox read", ""); Step("faint", "radio_button_unchecked", "Picked up", "") }
                }
            }
        }
        if (d.fix != null) WakeSteps(d.to, d.project, d.trigger, d.fix)
        RawAnswer(d.raw, d.sub)
        if (d.runId != null) E("div", "row small") {
            E("span", "mut") { T("Run on claude.ai") }
            E("a", "end ell", "min-width:0", href = "https://claude.ai/code/${d.runId}", title = d.runId, attrs = mapOf("target" to "_blank", "rel" to "noopener")) { Icon("open_in_new", "s"); T("Open the run") }
        }
        val evs = d.events
        if (!evs.isNullOrEmpty()) E("div") {
            E("div", "lab", "margin-bottom:6px") { T("Events in this wake") }
            E("div", "rows", "margin:0 -12px") {
                evs.forEach { ev ->
                    E("a", href = ev.item?.let { Route.Item(it).path } ?: ev.link?.let { Sanitize.safeUrl(it) } ?: Route.Later("chat").path) {
                        E("span", "kind spec") { Icon(if (ev.type.contains("mention")) "alternate_email" else "bolt") }
                        E("div", "grow") { E("div", "t") { T(ev.title.ifEmpty { ev.type.replace('_', ' ') }) }; E("div", "sub") { T(listOfNotNull(ev.item, "by ${ev.actor}".takeIf { ev.actor.isNotEmpty() }).joinToString(" · ")) } }
                        E("span", "time") { T(hhmm(ev.at)) }
                    }
                }
            }
        }
        if (d.events == null && d.id == "w_8f31") {
            E("div") {
                E("div", "lab", "margin-bottom:6px") { T("Events in this wake") }
                E("div", "rows", "margin:0 -12px") {
                    E("a", href = Route.Item("CMP-33").path) { KindBadge("bug"); E("div", "grow") { E("div", "t") { T("Item created") }; E("div", "sub key") { T("CMP-33") } }; E("span", "time") { T("10:20") } }
                    E("a", href = Route.Later("chat").path) { E("span", "kind spec") { Icon("alternate_email") }; E("div", "grow") { E("div", "t") { T("Mention in #Example UI") }; E("div", "sub") { T("by alex") } }; E("span", "time") { T("10:46") } }
                }
            }
            E("pre", style = "white-space:pre-wrap") { T("dittoSPACE wake ${d.id}. Quiet mode: on. Call inbox_read with this wake id and repeat until it returns idle.") }
        }
        if (d.canRetry && canRetryPerm) E("div", "row", "gap:12px") {
            E("span", "small mut grow") { T("Tries ${d.attempts}. Retry sends it now. The robot limits don't apply to it.") }
            E("button", "btn sm", onClick = { retryDelivery(d.id) }) { Icon("refresh"); T("Retry") }
        }
    }
}

@Composable
private fun Step(tone: String, icon: String, label: String, time: String) {
    E("div") {
        val col = when (tone) { "ok" -> "color:var(--ok)"; "warn" -> "color:var(--warn)"; "err" -> "color:var(--err)"; else -> "color:var(--outline)" }
        E("span", style = "$col;display:grid") { Icon(icon) }
        E("span", if (tone == "faint") "mut" else "") { T(label) }
        E("span", "time") { T(time) }
    }
}

private object DeliveryRetry { var reload by mutableStateOf(0) }

/** POST /api/deliveries/{id}/retry: sends the wake again now; errors say why in plain words. */
private fun retryDelivery(id: String) {
    if (Config.demo && !Config.demoApi) { notYet("Retry $id"); return }
    kotlinx.coroutines.MainScope().launch {
        try {
            val d = api("POST", "/api/deliveries/$id/retry")?.delivery
            val st = d?.delivery_state as String?
            val err = d?.error as String?
            Ui.toast(if (err != null) "Sent $id again, but it failed: $err" else "Sent $id again" + (st?.let { " ($it)" } ?: "") + ".")
            DeliveryRetry.reload++
        } catch (e: Throwable) {
            val ae = e as? ApiError
            Ui.toast(when {
                ae?.status == 403 -> "You don't have permission to retry a wake."
                ae?.status == 404 -> "That wake no longer exists."
                ae?.status == 409 -> "Not sent: ${e.message}"
                else -> "Could not retry $id: ${e.message}"
            })
        }
    }
}
