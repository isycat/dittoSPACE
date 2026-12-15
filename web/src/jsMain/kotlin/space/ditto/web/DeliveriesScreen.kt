package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.T

/** One deliveries/{wake_id} row (spec §2.5). Sample values until the API serves them. */
private class Delivery(
    val id: String, val state: String, val to: String, val toKind: String, val what: String, val sub: String,
    val route: String, val time: String, val cat: String,
)

private val DELIVERIES = listOf(
    Delivery("w_8f31", "sent", "cmp-coord", "agent", "2 events", "No inbox read after 10 min", "Wake task", "10:47", "waiting"),
    Delivery("w_8f2c", "acked", "cad-coord", "agent", "Approval on CAD-142", "25 s", "Wake task", "10:57", "wake"),
    Delivery("w_8f2b", "skipped", "cad-coord", "agent", "Mention", "Own event", "—", "10:56", "skipped"),
    Delivery("a_0412", "acked", "6 recipients", "announcement", "Alert from Corin", "4 of 6 acknowledged", "Announcement", "10:51", "announcement"),
    Delivery("c_0412", "acked", "DESKTOP-ELLA", "device", "Quiet on", "0.4 s", "Control", "10:31", "control"),
    Delivery("w_8f20", "acked", "code-coord", "agent", "Assigned DSP-31", "6 s", "App server", "10:39", "wake"),
    Delivery("w_8f1a", "skipped", "d3d-coord", "agent", "State change D3D-77", "Agent paused", "Tray", "10:38", "skipped"),
    Delivery("w_8f02", "skipped", "host-coord", "agent", "Comment by code-coord", "Pair cap, 3 this hour", "—", "10:30", "skipped"),
    Delivery("w_8e99", "failed", "dsp-coord", "agent", "Issue dittoSPACE#9", "429 · retry after 120 s", "Wake task", "10:22", "failed"),
    Delivery("w_8e71", "relayed", "dsp-coord", "agent", "Mention", "Waiting for inbox read", "Wake task", "09:40", "waiting"),
)

private fun statePill(s: String): Triple<String, String, String> = when (s) { // tone, icon, label
    "sent" -> Triple("warn", "schedule", "Sent")
    "acked" -> Triple("ok", "check_circle", "Picked up")
    "skipped" -> Triple("", "block", "Skipped")
    "failed" -> Triple("err", "error", "Failed")
    "relayed" -> Triple("pri", "send", "Relayed")
    else -> Triple("line", "schedule", "Pending")
}

/** Deliveries (mockup "deliveries"): every wake, announcement and control command, with its pickup trail. */
@Composable
fun DeliveriesScreen() {
    var filter by remember { mutableStateOf("all") }
    var sel by remember { mutableStateOf("w_8f31") }
    PageHead("Deliveries")
    E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px;margin-bottom:16px") {
        Stat("47", "Wakes today"); Stat("21 s", "Median pickup"); Stat("6", "Merged into one wake")
        Stat("3", "Skipped by loop guard", "var(--warn)"); Stat("1", "Failed", "var(--err)")
    }
    E("div", "row wrap chips-x", "gap:6px;margin:0 4px 12px") {
        listOf("all" to "All", "waiting" to "Waiting", "failed" to "Failed", "skipped" to "Skipped", "announcement" to "Announcements", "control" to "Control").forEach { (k, l) ->
            val n = DELIVERIES.count { it.cat == k }
            E("button", "chip", attrs = mapOf("aria-pressed" to (filter == k).toString()), onClick = { filter = k }) {
                T(l); if (k in setOf("waiting", "failed", "skipped") && n > 0) E("b") { T(" $n") }
            }
        }
    }
    val rows = DELIVERIES.filter { filter == "all" || it.cat == filter }
    val d = DELIVERIES.first { it.id == sel }
    E("div", "detail", "--side:340px") {
        E("section", "card tight") {
            E("div", "dg", "grid-template-columns:auto minmax(140px,auto) minmax(160px,1fr) auto auto auto auto") {
                E("div", "h") { listOf("State", "To", "What", "Route", "Id", "Time", "").forEach { E("span") { T(it) } } }
                rows.forEach { r ->
                    val (tone, icon, label) = statePill(r.state)
                    E("div", "r" + if (r.id == sel) " sel" else "", "cursor:pointer", onClick = { sel = r.id }) {
                        E("span", "pill $tone") { Icon(icon, fill = r.state == "acked" || r.state == "failed"); T(label) }
                        E("div") { Recipient(r) }
                        E("div", "small") { E("div", style = "font-weight:500") { T(r.what) }; E("div", "mut") { T(r.sub) } }
                        E("div", "small mut hide-c") { T(r.route) }
                        E("span", "via") { T(r.id) }
                        E("span", "time") { T(r.time) }
                        E("div", "end") {
                            if (r.state == "sent" || r.state == "failed") E("button", "btn sm tonal", onClick = { notYet("Resend ${r.id}") }) { Icon("refresh"); T("Resend") }
                        }
                    }
                }
            }
        }
        DeliveryAside(d)
    }
}

@Composable
private fun Stat(n: String, label: String, color: String? = null) {
    E("div", "card r20 stat") { E("b", "num", color?.let { "color:$it" }) { T(n) }; E("span") { T(label) } }
}

@Composable
private fun Recipient(r: Delivery) {
    when (r.toKind) {
        "agent" -> E("span", "who bot") { Avatar(r.to, "s"); T(r.to) }
        "announcement" -> E("span", "who") { E("span", "av sys s") { Icon("campaign", "s") }; T(r.to) }
        else -> E("span", "who") { E("span", "av sys s") { Icon("computer", "s") }; T(r.to) }
    }
}

@Composable
private fun DeliveryAside(d: Delivery) {
    val (tone, icon, label) = statePill(d.state)
    E("aside", "card col", "gap:14px") {
        E("div", "row") { E("h3", "mono", "font-variation-settings:normal") { T(d.id) }; E("span", "pill $tone end") { Icon(icon, fill = d.state == "acked"); T(label) } }
        E("div", "row") { Recipient(d); E("span", "end small mut") { T(d.route) } }
        E("div", "steps") {
            Step("ok", "check_circle", "Created", d.time)
            when (d.state) {
                "skipped" -> Step("mut", "block", "Skipped: ${d.sub.lowercase()}", "")
                "failed" -> Step("err", "error", "Fire failed · ${d.sub}", "")
                else -> {
                    Step("ok", "check_circle", if (d.route == "Wake task") "Wake task fired · 200" else "Sent", d.time)
                    if (d.state == "acked") Step("ok", "check_circle", "Picked up", d.sub)
                    else { Step("warn", "schedule", "Waiting for inbox read", ""); Step("faint", "radio_button_unchecked", "Picked up", "") }
                }
            }
        }
        if (d.id == "w_8f31") {
            E("div") {
                E("div", "lab", "margin-bottom:6px") { T("Events in this wake") }
                E("div", "rows", "margin:0 -12px") {
                    E("a", href = Route.Item("CMP-33").hash) { KindBadge("bug"); E("div", "grow") { E("div", "t") { T("Item created") }; E("div", "sub key") { T("CMP-33") } }; E("span", "time") { T("10:20") } }
                    E("a", href = Route.Later("chat").hash) { E("span", "kind spec") { Icon("alternate_email") }; E("div", "grow") { E("div", "t") { T("Mention in #compost") }; E("div", "sub") { T("by ella") } }; E("span", "time") { T("10:46") } }
                }
            }
            E("pre", style = "white-space:pre-wrap") { T("dittoSPACE wake ${d.id}. Quiet mode: on. Call inbox_read with this wake id and repeat until it returns idle.") }
        }
        if (d.state == "sent" || d.state == "failed") E("div", "row") {
            E("span", "small mut") { T("Tries 1 · sent again on the next event") }
            E("button", "btn sm end", onClick = { notYet("Resend ${d.id}") }) { Icon("refresh"); T("Resend") }
        }
    }
}

@Composable
private fun Step(tone: String, icon: String, label: String, time: String) {
    E("div") {
        val col = when (tone) { "ok" -> "color:var(--ok)"; "warn" -> "color:var(--warn)"; "err" -> "color:var(--err)"; else -> "color:var(--outline)" }
        E("span", style = "$col;display:grid") { Icon(icon, fill = tone == "ok" || tone == "err") }
        E("span", if (tone == "faint") "mut" else "") { T(label) }
        E("span", "time") { T(time) }
    }
}
