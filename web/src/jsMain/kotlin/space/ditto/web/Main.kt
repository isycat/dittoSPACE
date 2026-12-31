package space.ditto.web

import space.ditto.web.fb.User
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import space.ditto.web.ai.AiWebPlugin
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.core.WebPluginRegistry
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.compose.web.renderComposable
import org.w3c.dom.HTMLElement
import org.jetbrains.compose.web.dom.TagElement
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.Wordmark

fun main() {
    if (leaveOldAddress()) return
    chooseSizes()
    // Session and Ui hold Compose state, so they are first touched inside the composition (after the runtime is up).
    renderComposable(rootElementId = "root") { App() }
    Hotkeys.install()
    space.ditto.web.ui.LongPress.install()
    space.ditto.web.ui.MenuSwitch.install()
    space.ditto.web.ui.PressArea.install()
    space.ditto.web.ui.Tooltips.install()
}

@Composable
fun App() {
    val reportRoute = Ui.route as? Route.ReportSubmit
    if (reportRoute != null) {
        ReportSubmitScreen(reportRoute.token, Session.state)
        space.ditto.web.ui.RxPicker()
        space.ditto.web.ui.MenuLayer()
        return
    }
    if (Ui.route == Route.Privacy) {
        PrivacyScreen()
        return
    }
    when (val s = Session.state) {
        SessionState.Loading, is SessionState.Checking -> Splash()
        SessionState.SignedOut -> SignIn(null)
        is SessionState.Failed -> SignIn(s.message, s.fixUrl)
        is SessionState.NotMember -> TurnedAway(s.user, "lock", "Not on the member list", "Ask the owner to add this account.")
        is SessionState.NoNewAccounts -> TurnedAway(s.user, "schedule", "No new accounts right now", "Try again later.")
        is SessionState.Member -> {
            val plugins = WebPluginRegistry(
                if (!Features.ai) emptyList() else listOf(
                    AiWebPlugin(
                        renderCoordinators = { tab -> CoordinatorsScreen(initialTab = tab) },
                        renderDeliveries = { DeliveriesScreen() },
                        renderOverviewRobotsCell = { pid -> OverviewRobotsCell(pid) },
                        renderReviewSection = { fields -> RobotsWillGet(fields) },
                    ),
                ),
            )
            CompositionLocalProvider(LocalWebPlugins provides plugins) {
                Workspace(s)
            }
        }
    }
}

@Composable
private fun Splash() {
    Div({ classes("bare", "center") }) {
        Span({ classes("mark", "logo", "lg", "pulse"); attr("aria-label", "Loading") }) { RawHtml(LOGO_SVG) }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Div({ classes("bare", "center") }) {
        Section({ classes("card", "signin") }) { content() }
    }
}

@Composable
internal fun Brand() {
    Div({ classes("row"); style { property("gap", "14px"); property("margin-bottom", "28px") } }) {
        Span({ classes("mark", "logo", "lg") }) { RawHtml(LOGO_SVG) }
        Wordmark("30px")
    }
}

private const val G_SVG = """<svg class="i" viewBox="0 0 24 24" aria-hidden="true"><path d="M21.6 12.2c0-.7-.1-1.3-.2-1.9H12v3.7h5.4a4.6 4.6 0 0 1-2 3v2.5h3.2c1.9-1.7 3-4.3 3-7.3z" fill="#4285F4"/><path d="M12 22c2.7 0 5-.9 6.6-2.4l-3.2-2.5a6 6 0 0 1-9-3.2H3.1v2.6A10 10 0 0 0 12 22z" fill="#34A853"/><path d="M6.4 13.9a6 6 0 0 1 0-3.8V7.5H3.1a10 10 0 0 0 0 9z" fill="#FBBC05"/><path d="M12 6a5.4 5.4 0 0 1 3.8 1.5l2.9-2.9A10 10 0 0 0 3.1 7.5l3.3 2.6A6 6 0 0 1 12 6z" fill="#EA4335"/></svg>"""
private const val GH_SVG = """<svg class="i" viewBox="0 0 24 24" aria-hidden="true" fill="currentColor"><path d="M12 2a10 10 0 0 0-3.2 19.5c.5.1.7-.2.7-.5v-1.8c-2.8.6-3.4-1.2-3.4-1.2-.4-1.1-1.1-1.4-1.1-1.4-.9-.6.1-.6.1-.6 1 .1 1.5 1 1.5 1 .9 1.5 2.4 1.1 2.9.8.1-.6.4-1.1.6-1.3-2.2-.3-4.5-1.1-4.5-5 0-1.1.4-2 1-2.7-.1-.3-.4-1.3.1-2.7 0 0 .8-.3 2.8 1a9.5 9.5 0 0 1 5 0c1.9-1.3 2.8-1 2.8-1 .5 1.4.2 2.4.1 2.7.6.7 1 1.6 1 2.7 0 3.9-2.3 4.7-4.6 5 .4.3.7.9.7 1.8V21c0 .3.2.6.7.5A10 10 0 0 0 12 2z"/></svg>"""

@Composable
private fun SignIn(error: String?, fixUrl: String? = null) {
    Card {
        Brand()
        H1({ style { property("margin-bottom", "8px") } }) { Text("Sign in") }
        P({ classes("mut"); style { property("margin-bottom", "24px") } }) { Text(if (Config.openSignIn) "If you're new, signing in creates an account." else "Use an account that has been added as a member.") }
        Div({ classes("col"); style { property("gap", "10px") } }) {
            if ("google" in Config.providers) ProviderButton("google", "Continue with Google", G_SVG)
            if ("github" in Config.providers) ProviderButton("github", "Continue with GitHub", GH_SVG)
        }
        Session.linkHint?.let { hint ->
            Div({ classes("banner"); style { property("margin-top", "20px") }; attr("role", "status") }) {
                Icon("link"); Span({ classes("grow", "small") }) { Text(hint) }
            }
        }
        if (error != null) {
            Div({ classes("banner", "err"); style { property("margin-top", "20px") }; attr("role", "alert") }) {
                Icon("error"); Span({ classes("grow", "small") }) {
                    Text(error)
                    if (fixUrl != null) {
                        Text(" ")
                        A(fixUrl, { attr("target", "_blank"); attr("rel", "noopener noreferrer") }) { Text("Turn it on in Firebase") }
                    }
                }
            }
        }
        PrivacyLink()
    }
}

@Composable
private fun ProviderButton(id: String, label: String, svg: String) {
    val busy = Session.busy
    Button({
        classes("btn", "lg", "tonal", "block")
        if (busy != null) attr("disabled", "")
        onClick { Session.signIn(id) }
    }) { RawHtml(svg); Text(if (busy == id) "Waiting for $label…".replace("Continue with ", "") else label) }
}

@Composable
private fun TurnedAway(user: User, icon: String, title: String, what: String) {
    Card {
        Span({ classes("kind", "bug", "big-kind") }) { Icon(icon, "l") }
        H1({ style { property("margin-bottom", "8px") } }) { Text(title) }
        P({ classes("mut"); style { property("margin-bottom", "24px") } }) {
            Text("You signed in as ")
            TagElement<HTMLElement>("b", { style { property("color", "var(--ink)") } }) { Text(user.label()) }
            Text(". $what")
        }
        Button({ classes("btn", "out"); onClick { Session.signOutNow() } }) { Text("Sign out") }
        PrivacyLink()
    }
}
