package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.T

/**
 * Hands pairing to the companion: opens `dittospace://pair?backend=<origin>`. The tray asks yes or no, then runs
 * PKCE pairing through /pair on that backend and ends at dittospace://paired?code=. The origin comes from config.
 */
fun connectThisPc() {
    val url = "dittospace://pair?backend=" + js("encodeURIComponent")(Config.backendOrigin) as String
    window.location.href = url
    Ui.toast("Asking the dittoSPACE companion on this PC. If nothing happens, install or start it first.")
}

private val SECTIONS = listOf(
    "s-people" to ("group" to "People"), "s-projects" to ("folder" to "Projects"), "s-devices" to ("computer" to "Devices"),
    "s-github" to ("hub" to "GitHub"), "s-limits" to ("shield" to "Limits"), "s-billing" to ("bolt" to "Spend guard"),
    "s-import" to ("download" to "Import"),
)

/** Settings (mockup "settings"): people, projects, devices, GitHub, limits, spend guard, import. */
@Composable
fun SettingsScreen() {
    var current by remember { mutableStateOf("s-people") }
    PageHead("Settings")
    E("div", "settings") {
        E("nav", "snav") {
            SECTIONS.forEach { (id, v) ->
                E("a", href = "#/settings", attrs = buildMap {
                    put("role", "tab"); put("aria-selected", (id == current).toString()); if (id == current) put("aria-current", "page")
                }, onClick = {
                    current = id
                    document.getElementById(id)?.asDynamic()?.scrollIntoView(js("({behavior:'smooth', block:'start'})"))
                }) { Icon(v.first); T(v.second) }
            }
        }
        E("div", "col", "gap:16px;min-width:0") {
            People(); Projects(); Devices(); GitHub(); Limits(); Billing(); Import()
        }
    }
}

@Composable
private fun Sec(id: String, title: String, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    E("section", "card", attrs = mapOf("id" to id)) {
        E("div", "ch") { E("h3") { T(title) }; actions() }
        content()
    }
}

@Composable
private fun People() {
    val people = LocalPeople.current.values.sortedWith(compareBy({ it.agent }, { it.role != "owner" }, { it.name }))
    Sec("s-people", "People", { E("button", "btn sm tonal", onClick = { notYet("Add a member") }) { Icon("add"); T("Add member") } }) {
        E("div", "rows", "margin:0 -12px -8px") {
            people.forEach { p ->
                E("div", "hov") {
                    Avatar(p.id)
                    E("div", "grow") {
                        E("div", "t" + if (p.agent) " who bot" else "") { T(p.name) }
                        E("div", "sub") { T(if (p.agent) p.role else p.role.replaceFirstChar { it.uppercase() }) }
                    }
                    when {
                        p.agent -> E("span", "pill ter") { T("🤖 Coordinator") }
                        p.role == "owner" -> E("span", "pill pri") { T("Owner") }
                        else -> E("span", "pill") { T("Member") }
                    }
                }
            }
            if (people.isEmpty()) E("div") { E("span", "mut small") { T("The people directory is empty.") } }
        }
    }
}

@Composable
private fun Projects() {
    Sec("s-projects", "Projects") {
        E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px") {
            E("div", "card flat r20 col", "gap:12px") {
                E("div", "row") {
                    E("span", "mark logo") { RawHtml(LOGO_SVG) }
                    E("div", "grow") { ProjectWordmark("dittoSPACE", "17px"); E("div", "small mut mono") { T("example/dittoSPACE") } }
                }
                E("div", "lab") { T("Coordinator") }
                E("div") { E("span", "who bot") { Avatar("dsp-coord", "s"); T("dsp-coord") } }
                E("div", "lab") { T("Participants") }
                E("div", "row wrap", "gap:6px") {
                    listOf("code-coord", "cad-coord").forEach { E("span", "chip in") { Avatar(it, "xs"); E("span", "who bot") { T(it) } } }
                    E("button", "chip", onClick = { notYet("Add a participant") }) { Icon("add"); T("Add") }
                }
            }
            E("div", "card flat r20 col", "gap:12px") {
                E("div", style = "font-weight:600") { T("New project") }
                E("div", "grid", "grid-template-columns:2fr 1fr;gap:10px") {
                    E("div", "tf") { E("label") { T("Name") }; Input(InputType.Text) { classes("inp"); attr("placeholder", "LSP + CAD demo") } }
                    E("div", "tf") { E("label") { T("Key") }; Input(InputType.Text) { classes("inp", "mono"); attr("placeholder", "DEMO") } }
                }
                E("div", "row") { E("button", "btn sm end", onClick = { notYet("Create project") }) { T("Create") } }
            }
        }
    }
}

@Composable
private fun Devices() {
    Sec("s-devices", "Devices", {
        E("button", "btn sm tonal", title = "Pair the dittoSPACE companion on this computer", onClick = { connectThisPc() }) { Icon("computer"); T("Connect this PC") }
    }) {
        E("div", "set") {
            E("span", "av sys l") { Icon("computer"); E("i", "st ok") }
            E("div", "l") { E("b") { T("DESKTOP-ELLA") }; E("div") { T("Paired 4 Dec · Codex, Antigravity · companion 0.1.0") } }
            E("span", "pill ter") { Icon("bedtime", fill = true); T("Quiet") }
            E("button", "btn sm dng", onClick = { notYet("Unpair") }) { T("Unpair") }
        }
        Toggle("Quiet mode", "Coordinators keep working but skip heavy local builds", true)
        Toggle("Pause local wakes", "Cloud agents are not affected", false)
    }
}

@Composable
private fun Toggle(title: String, sub: String, on: Boolean) {
    E("div", "set") {
        E("div", "l") { E("b") { T(title) }; E("div") { T(sub) } }
        Input(InputType.Checkbox) { classes("tg"); checked(on); onChange { notYet(title) } }
    }
}

@Composable
private fun GitHub() {
    Sec("s-github", "GitHub") {
        E("div", "set") {
            Icon("hub", "l")
            E("div", "l") { E("b", "mono") { T("dittospace-data") }; E("div") { T("Data repo · in sync at "); E("span", "mono") { T("a91f3e2") }; T(" · 10:58") } }
            E("span", "pill ok") { Icon("check_circle", fill = true); T("Installed") }
        }
        E("div", "set") {
            Icon("hub", "l")
            E("div", "l") { E("b", "mono") { T("dittospace-events") }; E("div") { T("6 repos · last event 10:55 · triage 7 of 50 today") } }
            E("button", "btn sm txt", onClick = { notYet("Resync") }) { T("Resync") }
            E("span", "pill ok") { Icon("check_circle", fill = true); T("Installed") }
        }
    }
}

@Composable
private fun Limits() {
    Sec("s-limits", "Limits") {
        E("div", "grid", "grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:12px") {
            listOf(
                "Wakes per hour, per agent" to "12", "Wakes per day, per agent" to "80", "Writes per hour, per agent" to "120",
                "Writes per day, per agent" to "400", "Pickup timeout" to "10 min", "Stale after" to "15 min",
                "Agent-to-agent depth" to "3", "Same pair per hour" to "3", "Daily write breaker" to "15,000", "Daily read breaker" to "40,000",
            ).forEach { (l, v) -> E("div", "tf") { E("label") { T(l) }; E("div", "inp num") { T(v) } } }
        }
        E("div", "row", "margin-top:16px") {
            E("span", "small mut") { T("Limits live in config/limits.yaml in the data repo.") }
            E("button", "btn end", onClick = { notYet("Save limits") }) { T("Save") }
        }
    }
}

@Composable
private fun Billing() {
    Sec("s-billing", "Spend guard") {
        E("div", "set") {
            E("div", "l") { E("b") { T("Monthly budget") }; E("div") { T("Email at 10, 50, 90 and 100%") } }
            E("div", "inp num", "width:120px") { T("500 SEK") }
        }
        E("div", style = "padding:8px 0 16px") {
            E("div", "row sp small", "margin-bottom:8px") { E("span") { T("0 SEK spent") }; E("span", "mut") { T("Traffic stops at 250 SEK · dittoSPACE shuts down at 500 SEK") } }
            E("div", style = "position:relative") {
                E("div", "bar") { E("i", style = "width:2%"); E("i", "rest") }
                E("i", style = "position:absolute;left:50%;top:-4px;height:16px;width:3px;border-radius:2px;background:var(--warn)")
                E("i", style = "position:absolute;right:0;top:-4px;height:16px;width:3px;border-radius:2px;background:var(--err)")
            }
        }
        Toggle("Stop traffic at 50%", "Blocks all traffic to dittoSPACE. Nothing is deleted.", true)
        Toggle("Shut down dittoSPACE at 100%", "Stops only dittoSPACE. Billing stays on for the rest of the project.", true)
    }
}

@Composable
private fun Import() {
    Sec("s-import", "Import") {
        E("div", "set") {
            E("span", "mark") { E("b", style = "font:700 22px/1 var(--md-sys-typescale-font)") { T("C") } }
            E("div", "l") { E("b") { T("docs/backlog.md") }; E("div") { T("Dry run by cad-coord · 154 items · 3 ids renumbered") } }
            E("span", "pill ok") { Icon("check_circle", fill = true); T("Lossless") }
            E("button", "btn sm", onClick = { notYet("Commit the import") }) { T("Commit") }
        }
    }
}
