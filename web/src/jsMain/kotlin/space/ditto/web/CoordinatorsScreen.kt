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
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.T

/** One agent row (spec §2.5 agents/{agent} plus its runtime from config). Sample values until the API serves them. */
private class AgentRow(
    val id: String, val project: String, val status: String, val tone: String, val note: String,
    val runtime: String, val routeLabel: String, val cloud: Boolean,
    val wakesH: Int, val writesH: Int, val wakesD: Int, val writesD: Int,
    val action: String? = null, val actionIcon: String? = null,
)

private val AGENTS = listOf(
    AgentRow("cad-coord", "dittoCAD", "Working", "pri", "CAD-142 · read 10:58", "claude-1", "Wake task", true, 4, 31, 19, 162),
    AgentRow("cad-ui-coord", "dittoCAD", "Idle", "", "Last wake 09:30", "claude-2", "Wake task", true, 1, 6, 4, 22),
    AgentRow("code-coord", "dittoCODE", "Idle", "", "Last wake 09:12", "codex-local", "App server", false, 1, 8, 6, 40),
    AgentRow("lsp-coord", "dittoCODE", "Working", "pri", "CODE-57 · read 10:44", "codex-local", "App server", false, 2, 18, 7, 51),
    AgentRow("cmp-coord", "compost", "Not picked up", "warn", "Sent 10:47 · no read after 10 min", "claude-2", "Wake task", true, 2, 3, 9, 20, "Resend", "refresh"),
    AgentRow("d3d-coord", "ditto3D", "Paused", "err", "Loop guard · 3 events waiting", "antigravity", "Tray", false, 5, 120, 22, 310, "Resume", "play_arrow"),
    AgentRow("host-coord", "host", "Stale", "warn", "No inbox read for 22 min", "claude-1", "Wake task", true, 2, 14, 8, 60, "Wake", "send"),
    AgentRow("dsp-coord", "dittoSPACE", "Idle", "", "Last wake 10:02", "claude-2", "Wake task", true, 3, 22, 12, 90),
)

private const val WAKES_H = 12
private const val WRITES_H = 120
private const val WAKES_D = 80
private const val WRITES_D = 400

/**
 * Coordinators (mockup "agents", renamed by the owner 13:24): a project has many coordinators, grouped here under
 * their project, with status, runtime and budgets, then runtimes, then one coordinator's details.
 */
@Composable
fun CoordinatorsScreen() {
    var sel by remember { mutableStateOf("cad-coord") }
    val a = AGENTS.first { it.id == sel }
    PageHead("Coordinators") {
        E("button", "btn out", onClick = { notYet("Pause all coordinators") }) { Icon("pause"); T("Pause all") }
    }
    AGENTS.filter { it.status == "Paused" }.forEach { p ->
        E("div", "banner err", "margin-bottom:16px") {
            Icon("pause", fill = true)
            E("div", "grow", "flex-basis:220px") { E("b", "who bot") { T(p.id) }; T(" is paused. It made ${p.writesH} writes in the last hour.") }
            E("button", "btn sm inv", onClick = { notYet("Resume ${p.id}") }) { E("span") { T("Resume") } }
        }
    }
    E("div", "detail", "--side:360px") {
        E("div", "col", "gap:16px") {
            AGENTS.groupBy { it.project }.forEach { (project, rows) ->
            E("section", "card tight") {
                E("div", "ch", "padding:10px 12px 0") { ProjectWordmark(project, "17px"); E("span", "small mut num") { T("${rows.size} coordinator${if (rows.size == 1) "" else "s"}") } }
                E("div", "dg", "grid-template-columns:minmax(200px,1.2fr) minmax(150px,1.3fr) minmax(120px,.8fr) auto auto auto") {
                    E("div", "h") { listOf("Coordinator", "Status", "Runtime", "Wakes / h", "Writes / h", "").forEach { E("span") { T(it) } } }
                    rows.forEach { r -> AgentLine(r, r.id == sel) { sel = r.id } }
                }
            }
            }
            Runtimes()
        }
        AgentAside(a)
    }
}

@Composable
private fun AgentLine(r: AgentRow, selected: Boolean, onSelect: () -> Unit) {
    E("div", "r" + if (selected) " sel" else "", "cursor:pointer", onClick = onSelect) {
        E("div", "row", "gap:12px") {
            E("span", "av bot") { T("🤖"); E("i", "st ${when (r.tone) { "" -> "ok"; else -> r.tone }}") }
            E("div") {
                E("div", "who bot", "font-weight:600") { T(r.id) }
                E("div", "small mut row", "gap:6px") { ProjectWordmark(r.project, "13px") }
            }
        }
        E("div") { E("span", "pill ${r.tone}") { T(r.status) }; E("div", "small mut hide-c", "margin-top:4px") { T(r.note) } }
        E("div", "small") {
            E("div", "row", "gap:6px;font-weight:500") { Icon(if (r.cloud) "cloud" else "computer", "s"); T(r.runtime) }
            E("div", "mut") { T(r.routeLabel) }
        }
        E("div", "hide-c") { MiniBar(r.wakesH, WAKES_H) }
        E("div", "hide-c") { MiniBar(r.writesH, WRITES_H) }
        E("div", "end") {
            if (r.action != null) E("button", "btn sm" + if (r.action == "Resume") "" else " tonal", onClick = { notYet("${r.action} ${r.id}") }) {
                Icon(r.actionIcon ?: "send", fill = r.action == "Resume"); T(r.action)
            } else E("button", "ib s", title = "Pause, message, open inbox", onClick = { notYet("Agent menu") }) { Icon("more_vert") }
        }
    }
}

@Composable
private fun MiniBar(n: Int, max: Int) {
    val pct = (n * 100 / max).coerceIn(0, 100)
    E("div", "col", "gap:4px;min-width:84px") {
        E("span", "small num") { T("$n"); E("span", "faint") { T(" / $max") } }
        E("div", "bar" + if (pct >= 100) " err" else "") { E("i", style = "width:$pct%"); if (pct < 100) E("i", "rest") }
    }
}

@Composable
private fun Runtimes() {
    class Rt(val name: String, val id: String, val cloud: Boolean, val where: String, val used: Int)
    val rts = listOf(
        Rt("Claude account 1", "claude-1", true, "Connector · 3 coordinators", 7),
        Rt("Claude account 2", "claude-2", true, "Connector · 3 coordinators", 5),
        Rt("Codex", "codex-local", false, "DESKTOP-ELLA · 2 coordinators", 1),
        Rt("Antigravity", "antigravity", false, "DESKTOP-ELLA · 2 coordinators", 5),
    )
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Runtimes") } }
        E("div", "grid", "grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:12px") {
            rts.forEach { r ->
                E("div", "card flat r20 col", "gap:10px") {
                    E("div", "row") {
                        E("span", "av sys") { Icon(if (r.cloud) "cloud" else "computer"); E("i", "st ok") }
                        E("div", "grow") { E("div", style = "font-weight:600") { T(r.name) }; E("div", "small mut mono") { T(r.id) } }
                        E("button", "ib s", title = if (r.cloud) "Reconnect" else "Rotate token", onClick = { notYet(if (r.cloud) "Reconnect" else "Rotate token") }) { Icon("more_vert") }
                    }
                    E("div", "row sp small") { E("span", "mut") { T(r.where) }; E("span", "num") { T("${r.used} / 60") } }
                    E("div", "bar") { E("i", style = "width:${r.used * 100 / 60}%"); E("i", "rest") }
                }
            }
        }
    }
}

@Composable
private fun AgentAside(a: AgentRow) {
    E("aside", "card col", "gap:16px") {
        E("div", "row", "gap:16px") {
            Avatar(a.id, "xl")
            E("div") {
                E("h2", "mono", "font-variation-settings:normal") { T(a.id) }
                E("div", "mut") { T("Coordinator of "); ProjectWordmark(a.project, "15px") }
                E("div", "row wrap", "gap:6px;margin-top:8px") {
                    E("span", "pill ${a.tone}") { T(a.status) }
                    if (!a.cloud) E("span", "pill ter") { Icon("bedtime", fill = true); T("Quiet PC") }
                }
            }
        }
        E("div", "row") {
            E("a", "btn sm tonal grow", href = Route.Later("chat").hash) { Icon("forum"); T("Message") }
            E("button", "btn sm out grow", onClick = { notYet("Pause ${a.id}") }) { Icon("pause"); T("Pause") }
        }
        E("dl", "kv") {
            E("dt") { T("Runtime") }; E("dd") { T(a.runtime) }
            E("dt") { T("Route") }; E("dd") { T(a.routeLabel + if (a.cloud) " · cloud" else " · this PC") }
            E("dt") { T("Follows") }; E("dd", "row wrap", "gap:4px") { E("span", "lbl") { T(a.project.lowercase()) } }
        }
        E("div") {
            E("div", "lab", "margin-bottom:10px") { T("Budgets") }
            E("div", "grid", "grid-template-columns:1fr 1fr;gap:14px 16px") {
                Meter("Wakes / hour", "${a.wakesH} / $WAKES_H", a.wakesH * 100 / WAKES_H)
                Meter("Wakes / day", "${a.wakesD} / $WAKES_D", a.wakesD * 100 / WAKES_D)
                Meter("Writes / hour", "${a.writesH} / $WRITES_H", (a.writesH * 100 / WRITES_H).coerceAtMost(100), if (a.writesH >= WRITES_H) "err" else "")
                Meter("Writes / day", "${a.writesD} / $WRITES_D", (a.writesD * 100 / WRITES_D).coerceAtMost(100))
            }
        }
        if (a.id == "cad-coord") E("div") {
            E("div", "lab", "margin-bottom:4px") { T("Assigned") }
            E("div", "rows", "margin:0 -12px") {
                listOf(Triple("CAD-142", "bug", "Fillet fails on coplanar faces") to "in_progress", Triple("CAD-139", "feature", "Variable-radius fillets") to "review").forEach { (t, st) ->
                    E("a", href = Route.Item(t.first).hash) {
                        KindBadge(t.second)
                        E("div", "grow") { E("div", "t ell") { T(t.third) }; E("div", "sub key") { T(t.first) } }
                        StateIcon(st)
                    }
                }
            }
        }
    }
}
