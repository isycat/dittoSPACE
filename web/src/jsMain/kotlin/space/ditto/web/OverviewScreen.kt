package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Bold
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.T

/**
 * Overview (mockup "overview"): what needs the owner, projects with their state split and coordinator, activity,
 * today's budget use and devices. The backend does not serve these yet (events, agents, sys/usage, presence),
 * so the screen shows sample values and says so; buttons that would write explain that instead of pretending.
 */
@Composable
fun OverviewScreen() {
    PageHead("Overview")
    E("div", "grid cols-2") {
        E("div", "col", "gap:16px") {
            NeedsYou()
            Projects()
        }
        E("div", "col", "gap:16px") {
            Activity()
            Today()
            Devices()
        }
    }
}

/** Page title plus the sample-data badge every not-yet-live screen carries. */
@Composable
fun PageHead(title: String, extra: @Composable () -> Unit = {}) {
    E("div", "pagehead") {
        E("h1") { T(title) }
        extra()
        E("span", "pill ter", title = "The backend does not serve this screen yet") { Icon("bolt"); T("Sample data") }
    }
}

/** For buttons whose action needs a backend endpoint that is not built yet. */
fun notYet(what: String) = Ui.toast("$what: not wired up yet. It needs the backend endpoint.")

@Composable
private fun NeedsYou() {
    var approved by remember { mutableStateOf<String?>(null) }
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Needs you") }; E("span", "bdg") { T("5") } }
        E("div", "rows", "margin:0 -12px -8px") {
            E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
                Avatar("cmp-coord", "s")
                E("div", "grow", "flex-basis:240px") {
                    E("div", "t") { T("Reconnect timeout of 30 s for the bin sensor?") }
                    E("div", "sub") {
                        E("span", "who bot") { T("cmp-coord") }; T(" asked for approval on ")
                        E("a", "key", href = Route.Item("CMP-33").hash) { T("CMP-33") }; T(" · 10:49 ")
                        if (approved != null) E("span", "verdict" + if (approved == "-1") " no" else "") {
                            Icon(if (approved == "-1") "cancel" else "check_circle", fill = true)
                            E("span") { T(if (approved == "-1") "You said no" else "You approved") }
                        }
                    }
                }
                E("div", "rx acts") {
                    listOf("+1" to "👍", "-1" to "👎").forEach { (code, e) ->
                        E("button", if (approved == code) "me" else "n", "background:var(--sc-hh)", title = if (code == "+1") "Approve" else "Say no",
                            onClick = { approved = if (approved == code) null else code }) { E("span", "e") { T(e) } }
                    }
                }
            }
            NeedRow("pause", "bug", { E("span", "who bot") { T("d3d-coord") }; T(" is paused") }, "Loop guard: 120 writes in the last hour · 3 events waiting") {
                E("button", "btn sm", onClick = { notYet("Resume d3d-coord") }) { T("Resume") }
            }
            NeedRow("schedule", "task", { E("span", "who bot") { T("cmp-coord") }; T(" has not picked up a wake") }, "Sent 10:47 · no inbox read after 10 min") {
                E("button", "btn sm tonal", onClick = { notYet("Resend the wake") }) { T("Resend") }
            }
            NeedRow("adjust", "spec", { T("STEP import drops colours on assemblies") }, null, subMono = "exampleCAD#322", subRest = " by jmk-dev, not a collaborator · triage") {
                E("button", "btn sm tonal", onClick = { notYet("Approve") }) { T("Approve") }
                E("button", "btn sm txt", onClick = { notYet("Dismiss") }) { T("Dismiss") }
            }
            NeedRow("merge", "spec", { T("Bump three-mesh-bvh to 0.8.3") }, null, subMono = "example3D#88", subRest = " by dependabot · triage") {
                E("button", "btn sm tonal", onClick = { notYet("Approve") }) { T("Approve") }
                E("button", "btn sm txt", onClick = { notYet("Dismiss") }) { T("Dismiss") }
            }
        }
    }
}

@Composable
private fun NeedRow(
    icon: String, kind: String, title: @Composable () -> Unit, sub: String?, subMono: String? = null, subRest: String = "",
    actions: @Composable () -> Unit,
) {
    E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
        E("span", "kind $kind", "margin-top:2px") { Icon(icon, fill = true) }
        E("div", "grow", "flex-basis:240px") {
            E("div", "t") { title() }
            E("div", "sub") {
                subMono?.let { E("span", "mono") { T(it) } }
                T(sub ?: subRest)
            }
        }
        E("div", "row acts", "gap:4px") { actions() }
    }
}

private class Proj(val mark: String, val name: String, val accent: String?, val open: Int, val split: List<Int>, val agent: String, val status: String, val tone: String)

private val PROJECTS = listOf(
    Proj("C", "exampleCAD", null, 38, listOf(6, 5, 3, 2, 22), "cad-coord", "Working", "pri"),
    Proj("C", "exampleCODE", "var(--example-code)", 24, listOf(4, 3, 2, 0, 15), "code-coord", "Idle", ""),
    Proj("c", "library", "var(--ter)", 17, listOf(2, 1, 1, 1, 12), "cmp-coord", "Not picked up", "warn"),
    Proj("3", "example3D", null, 41, listOf(7, 6, 4, 3, 21), "d3d-coord", "Paused", "err"),
    Proj("h", "host", "var(--mut)", 12, listOf(2, 1, 0, 0, 9), "host-coord", "Stale", "warn"),
    Proj("[]", "dittoSPACE", null, 29, listOf(5, 4, 2, 1, 17), "dsp-coord", "Idle", ""),
)
private val SPLIT = listOf("var(--ter)" to "Ready", "var(--pri)" to "In progress", "var(--warn)" to "In review", "var(--err)" to "Blocked", "var(--sec-c)" to "Backlog")

@Composable
private fun Projects() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Projects") }; E("button", "btn sm txt", onClick = { notYet("New project") }) { Icon("add"); T("New") } }
        E("div", "rows", "margin:0 -12px") {
            PROJECTS.forEach { p ->
                E("a", href = Route.Backlog.hash) {
                    if (p.mark == "[]") E("span", "mark logo") { RawHtml(LOGO_SVG) }
                    else E("span", "mark", p.accent?.let { "color:$it" }) { E("b", style = "font:700 22px/1 var(--md-sys-typescale-font)") { T(p.mark) } }
                    E("div", "grow") {
                        E("div", "row sp", "margin-bottom:8px") {
                            E("span", "wordmark", "font-size:17px") {
                                if (p.name.startsWith("ditto")) E("span", "nw") { T("ditto"); Bold(p.name.removePrefix("ditto"), "color:${p.accent ?: "var(--pri)"}") }
                                else E("span", "nw", "font-weight:600") { T(p.name) }
                            }
                            E("span", "small mut num") { T("${p.open} open") }
                        }
                        E("div", "split") {
                            p.split.forEachIndexed { i, n -> if (n > 0) E("i", style = "flex:$n;background:${SPLIT[i].first}") }
                        }
                    }
                    E("div", "row hide-c", "width:230px;justify-content:flex-end") {
                        E("span", "who bot") { Avatar(p.agent, "s"); T(p.agent) }
                        E("span", "pill ${p.tone}") { T(p.status) }
                    }
                    Icon("chevron_right")
                }
            }
        }
        E("div", "row wrap small mut", "gap:6px 16px;padding:4px 12px 0") {
            SPLIT.forEach { (c, l) -> E("span", "row", "gap:6px") { E("i", "dot", "background:$c"); T(l) } }
        }
    }
}

@Composable
private fun Activity() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Activity") } }
        E("div", "rows", "margin:0 -12px -8px") {
            Act({ Avatar("cad-coord", "s") }, "10:58") { E("span", "who bot") { T("cad-coord") }; T(" moved "); ItemKey("CAD-142"); T(" to "); Bold("In progress", "color:var(--ink)") }
            Act({ Avatar("erin", "s") }, "10:55") { E("span", "who") { T("erin") }; T(" approved comment on "); ItemKey("CAD-142"); T(" 👍") }
            Act({ Avatar("code-coord", "s") }, "10:41") { E("span", "who bot") { T("code-coord") }; T(" opened "); E("span", "mono") { T("exampleCODE#204") }; T(" for "); ItemKey("CODE-57") }
            Act({ E("span", "av sys s") { Icon("shield", "s") } }, "10:37") { E("span", "who bot") { T("sys") }; T(" paused d3d-coord: write budget reached") }
            Act({ Avatar("erin", "s") }, "10:20") { E("span", "who") { T("erin") }; T(" created "); ItemKey("CMP-33") }
            Act({ E("span", "av sys s") { Icon("hub", "s") } }, "10:02") { E("span", "who bot") { T("github") }; T(" "); E("span", "mono") { T("exampleCAD#318") }; T(" merged, linked to "); ItemKey("CAD-139") }
        }
    }
}

@Composable
fun ItemKey(id: String) = E("a", "key", href = Route.Item(id).hash) { T(id) }

@Composable
private fun Act(av: @Composable () -> Unit, time: String, text: @Composable () -> Unit) {
    E("div", style = "align-items:flex-start") {
        av()
        E("div", "grow") { E("span", "mut") { text() } }
        E("span", "time") { T(time) }
    }
}

@Composable
private fun Today() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Today") }; E("span", "small mut") { T("resets 00:00 UTC") } }
        E("div", "col", "gap:16px") {
            Meter("Database writes", "2,140 / 15,000", 14)
            Meter("Database reads", "3,910 / 40,000", 10)
            Meter("Wakes", "47 / 400", 12)
            Meter("Spend this month", "0 / 50 USD", 2)
        }
    }
}

@Composable
fun Meter(label: String, value: String, pct: Int, tone: String = "") {
    E("div", "col", "gap:6px") {
        E("div", "row sp small") { E("span") { T(label) }; E("span", "mut num") { T(value) } }
        E("div", "bar $tone") { E("i", style = "width:$pct%"); E("i", "rest") }
    }
}

@Composable
private fun Devices() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Devices") } }
        E("div", "row", "gap:12px") {
            E("span", "av sys l") { Icon("computer"); E("i", "st ok") }
            E("div", "grow") { E("div", style = "font-weight:600") { T("DESKTOP-ERIN") }; E("div", "small mut") { T("Online · last ack 10:58") } }
            E("span", "pill ter") { Icon("bedtime", fill = true); T("Quiet") }
        }
        E("div", "row wrap", "gap:6px;margin-top:12px") {
            listOf("Codex", "Antigravity", "Claude 1").forEach { E("span", "pill ok") { E("i", "dot ok"); T(it) } }
            E("span", "pill line") { E("i", "dot"); T("Claude 2") }
        }
    }
}
