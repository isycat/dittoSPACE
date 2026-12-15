package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Input
import org.w3c.dom.HTMLInputElement
import org.w3c.files.FileReader
import org.w3c.files.get
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T
import kotlin.js.json

/** The signed-in member as dittoSPACE knows them (GET /api/me, backend 4334afb), never as Google or Firebase name them. */
data class MeInfo(
    val id: String, val name: String, val handle: String, val status: String,
    val avatarKind: String, val avatarUrl: String, val providers: List<String>,
    val providerPhoto: String?, val hasUpload: Boolean, val uploads: Boolean,
)

private fun parseMe(m: dynamic) = MeInfo(
    id = (m.id as String?) ?: "", name = (m.name as String?) ?: "", handle = (m.handle as String?) ?: (m.id as String?) ?: "",
    status = (m.status as String?) ?: "", avatarKind = (m.avatar?.kind as String?) ?: "initial", avatarUrl = (m.avatar?.url as String?) ?: "",
    providers = (m.providers as Array<dynamic>?)?.map { it.id as String } ?: emptyList(),
    providerPhoto = (m.provider_photo as String?)?.ifBlank { null }, hasUpload = m.has_upload == true, uploads = m.uploads == true,
)

object Profile {
    var me: MeInfo? by mutableStateOf(null)
        private set
    var open: Boolean by mutableStateOf(false)
    private var loaded = false

    suspend fun load() {
        if (loaded || (Config.demo && !Config.demoApi)) return
        loaded = true
        try { me = parseMe(api("GET", "/api/me")) } catch (_: Throwable) { loaded = false }
    }

    suspend fun save(name: String, status: String, avatar: String) {
        me = parseMe(api("PATCH", "/api/me", json("name" to name, "status" to status, "avatar" to avatar)))
    }

    suspend fun upload(dataUrl: String) {
        me = parseMe(api("POST", "/api/me/avatar", json("data_url" to dataUrl)))
    }
}

/** GET /api/members: everyone's dittoSPACE display name, for chips and avatars (never the provider name). */
suspend fun loadMemberNames(): Map<String, String> = try {
    (api("GET", "/api/members").members as Array<dynamic>).associate { (it.id as String) to ((it.name as String?)?.ifBlank { null } ?: (it.handle as String?) ?: (it.id as String)) }
} catch (_: Throwable) { emptyMap() }

/** Display name for the signed-in member: dittoSPACE's own (ella), never the Google/Firebase displayName. */
@Composable
fun myName(s: SessionState.Member): String {
    val id = me(s)
    return Profile.me?.name?.takeIf { it.isNotBlank() }
        ?: id?.let { LocalPeople.current[it]?.name?.takeIf { n -> n.isNotBlank() } }
        ?: id ?: s.user.email?.substringBefore('@') ?: s.user.uid
}

private fun providerName(id: String) = when (id) { "google.com", "google" -> "Google"; "github.com", "github" -> "GitHub"; else -> id }

/** Edit profile (owner 14:27), for any member: name, handle (read-only), avatar, status, linked sign-ins. */
@Composable
fun ProfileDialog(s: SessionState.Member) {
    if (!Profile.open) return
    val scope = rememberCoroutineScope()
    val shown = myName(s)
    val p = Profile.me
    val handle = p?.handle?.ifBlank { null } ?: me(s) ?: ""
    var name by remember { mutableStateOf(shown) }
    var status by remember { mutableStateOf(p?.status ?: "") }
    var avatar by remember { mutableStateOf(p?.avatarKind ?: "initial") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { Profile.load(); Profile.me?.let { name = it.name.ifBlank { name }; status = it.status; avatar = it.avatarKind } }
    val linked = (p?.providers?.ifEmpty { null } ?: s.user.providerData.map { it.providerId }).map(::providerName).distinct()
    val photo = p?.providerPhoto ?: s.user.photoURL
    val imgUrl = when (avatar) { "provider" -> photo; "upload" -> p?.avatarUrl?.ifBlank { null }; else -> null }

    fun pickFile() {
        val inp = document.createElement("input") as HTMLInputElement
        inp.type = "file"; inp.accept = "image/png,image/jpeg,image/webp,image/gif"
        inp.onchange = {
            inp.files?.get(0)?.let { f ->
                if (f.size.toDouble() > 256 * 1024) Ui.toast("Pictures up to 256 KB")
                else {
                    val r = FileReader()
                    r.onload = {
                        busy = true
                        scope.launch {
                            try { Profile.upload(r.result as String); avatar = "upload"; Ui.toast("Picture uploaded") }
                            catch (e: Throwable) { Ui.toast("Upload failed: ${e.message}") }
                            busy = false
                        }
                    }
                    r.readAsDataURL(f)
                }
            }
        }
        inp.click()
    }

    E("div", "itemscrim", onClick = { Profile.open = false })
    E("div", "itemmodal profile", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to "Edit profile")) {
        E("div", "imbar") {
            E("h3") { T("Edit profile") }
            E("button", "ib end", title = "Close  Esc", onClick = { Profile.open = false }) { Icon("close") }
        }
        E("div", "imbody col", "gap:18px") {
            E("div", "row wrap", "gap:16px") {
                if (imgUrl != null) E("img", "av xl", attrs = mapOf("src" to imgUrl, "alt" to "", "referrerpolicy" to "no-referrer"))
                else E("span", "av xl") { T(name.take(1).uppercase()) }
                E("div", "row wrap", "gap:8px") {
                    E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == "initial").toString()), onClick = { avatar = "initial" }) { T("Initial") }
                    if (photo != null) E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == "provider").toString()), onClick = { avatar = "provider" }) { T("${linked.firstOrNull() ?: "Sign-in"} photo") }
                    if (p?.hasUpload == true) E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == "upload").toString()), onClick = { avatar = "upload" }) { T("My picture") }
                    if (p == null || p.uploads) E("button", "btn sm out", onClick = { if (p == null) notYet("Upload a picture") else pickFile() }) { Icon("upload"); T("Upload…") }
                }
            }
            E("label", "col", "gap:6px") {
                E("span", "lab") { T("Display name") }
                Input(InputType.Text) { classes("inp"); value(name); attr("maxlength", "40"); onInput { name = it.value } }
            }
            E("label", "col", "gap:6px") {
                E("span", "lab") { T("Handle") }
                Input(InputType.Text) { classes("inp", "mono"); value("@$handle"); attr("readonly", ""); attr("title", "Handles can't be changed") }
            }
            E("label", "col", "gap:6px") {
                E("span", "lab") { T("Status") }
                Input(InputType.Text) { classes("inp"); value(status); attr("placeholder", "What are you up to?"); attr("maxlength", "80"); onInput { status = it.value } }
            }
            E("div", "col", "gap:8px") {
                E("span", "lab") { T("Sign-in methods") }
                listOf("Google", "GitHub").forEach { pv ->
                    E("div", "row", "gap:10px") {
                        Icon(if (pv == "GitHub") "hub" else "account_circle")
                        E("span", "grow") { T(pv) }
                        if (pv in linked) E("span", "pill ok") { Icon("check_circle", fill = true); T("Linked") }
                        else E("span", "small mut") { T("Not linked") }
                    }
                }
            }
            E("div", "row", "justify-content:flex-end;gap:8px") {
                E("button", "btn txt", onClick = { Profile.open = false }) { T("Cancel") }
                E("button", "btn", onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try { Profile.save(name.trim(), status.trim(), avatar); Ui.toast("Profile saved"); Profile.open = false }
                            catch (e: Throwable) { Ui.toast("Not saved: ${e.message}") }
                            busy = false
                        }
                    }
                }) { T(if (busy) "Saving…" else "Save") }
            }
        }
    }
}
