package space.ditto.web

import space.ditto.web.ui.tipAttrs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.w3c.dom.HTMLInputElement
import org.w3c.files.FileReader
import org.w3c.files.get
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T
import space.ditto.web.ui.dialogBehavior
import kotlin.js.json

/** The signed-in member as dittoSPACE knows them (GET /api/me, backend 4334afb), never as Google or Firebase name them. */
data class MeInfo(
    val id: String, val name: String, val handle: String, val status: String,
    val avatarKind: String, val avatarUrl: String, val providers: List<String>,
    val providerPhoto: String?, val hasUpload: Boolean, val uploads: Boolean,
    /** Each linked account's own photo: google.com (sign-in picture), github.com (the GitHub account's avatar). */
    val photos: Map<String, String> = emptyMap(),
    /** On your own local vault. Elsewhere, handles are set by whoever runs the server. */
    val canChangeHandle: Boolean = false,
    /** Whether self-service GDPR account deletion (DELETE /api/me) is available for this member. */
    val canDeleteAccount: Boolean = false,
) {
    /** The avatar picture to show, or null for the initial. */
    val pictureUrl: String? get() = avatarUrl.takeIf { avatarKind != "initial" }?.let { Sanitize.safeImageUrl(it) }
}

private fun parseMe(m: dynamic) = MeInfo(
    id = (m.id as String?) ?: "", name = (m.name as String?) ?: "", handle = (m.handle as String?) ?: (m.id as String?) ?: "",
    status = (m.status as String?) ?: "", avatarKind = (m.avatar?.kind as String?) ?: "initial", avatarUrl = (m.avatar?.url as String?) ?: "",
    providers = (m.providers as Array<dynamic>?)?.map { it.id as String } ?: emptyList(),
    providerPhoto = (m.provider_photo as String?)?.ifBlank { null }, hasUpload = m.has_upload == true, uploads = m.uploads == true,
    photos = strMap(m.provider_photos),
    canChangeHandle = (m.editable as Array<String>?)?.contains("handle") == true,
    canDeleteAccount = m.can_delete_account == true,
)

object Profile {
    var me: MeInfo? by mutableStateOf(null)
        private set
    var open: Boolean by mutableStateOf(false)
    private var loaded = false

    suspend fun load() {
        if (loaded || (Config.demo && !Config.demoApi)) return
        loaded = true
        try { set(parseMe(api("GET", "/api/me"))) } catch (_: Throwable) { loaded = false }
    }

    /**
     * [avatar] is initial | upload | google.com | github.com (a provider photo, by whose). [name] and [handle] are
     * null when they stay as they are.
     */
    suspend fun save(name: String?, status: String, avatar: String, handle: String? = null) {
        val body = if (avatar.contains('.')) json("status" to status, "avatar" to "provider", "provider" to avatar)
        else json("status" to status, "avatar" to avatar)
        if (name != null) body["name"] = name
        if (handle != null) body["handle"] = handle
        set(parseMe(api("PATCH", "/api/me", body)))
    }

    /** One source of truth: the saved avatar goes to every place that shows this member, live. */
    private fun set(m: MeInfo) {
        me = m
        if (m.id.isNotEmpty()) MemberAvatars.put(m.id, m.pictureUrl)
    }

    suspend fun upload(dataUrl: String) {
        set(parseMe(api("POST", "/api/me/avatar", json("data_url" to dataUrl))))
    }

    suspend fun deleteAccount(confirmHandle: String) {
        api("DELETE", "/api/me", json("confirm_handle" to confirmHandle))
        me = null
        loaded = false
    }
}

/** GET /api/members: real members from config, with display names and avatars (never sample sys/people entries). */
suspend fun loadMembers(): Map<String, Person> = try {
    val ms = api("GET", "/api/members").members as Array<dynamic>
    ms.forEach { m -> MemberAvatars.put(m.id as String, (m.avatar?.url as String?)?.takeIf { (m.avatar?.kind as String?) != "initial" }?.let { Sanitize.safeImageUrl(it) }) }
    ms.associate {
        val id = it.id as String
        val name = (it.name as String?)?.ifBlank { null } ?: (it.handle as String?) ?: id
        val role = (it.role as String?)?.ifBlank { null } ?: "contributor"
        id to Person(id, name, false, role, canEdit = it.can_edit == true, canRemove = it.can_remove == true,
            outside = it.outside == true, trustedIn = (it.trusted_in as? Array<String>).orEmpty().map { p -> p.lowercase() }.toSet())
    }
} catch (_: Throwable) { emptyMap() }

/** Display name for the signed-in member: dittoSPACE's own, never the Google/Firebase displayName. */
@Composable
fun myName(s: SessionState.Member): String {
    val id = me(s)
    return Profile.me?.name?.takeIf { it.isNotBlank() }
        ?: id?.let { LocalPeople.current[it]?.name?.takeIf { n -> n.isNotBlank() } }
        ?: id ?: s.user.email?.substringBefore('@') ?: s.user.uid
}

private fun providerName(id: String) = when (id) { "google.com", "google" -> "Google"; "github.com", "github" -> "GitHub"; else -> id }

/** Edit profile, for any member: name, handle (where the server allows it), avatar, status, linked sign-ins. */
@Composable
fun ProfileDialog(s: SessionState.Member) {
    if (!Profile.open) return
    val scope = rememberCoroutineScope()
    val shown = myName(s)
    val p = Profile.me
    val handle = p?.handle?.ifBlank { null } ?: me(s) ?: ""
    var newHandle by remember(handle) { mutableStateOf(handle) }
    var name by remember { mutableStateOf(shown) }
    var status by remember { mutableStateOf(p?.status ?: "") }
    // initial | upload | google.com | github.com
    fun choiceOf(m: MeInfo?): String = when {
        m == null -> "initial"
        m.avatarKind == "provider" -> m.photos.entries.firstOrNull { it.value == m.avatarUrl }?.key ?: (if (m.avatarUrl.contains("github.com/")) "github.com" else "google.com")
        else -> m.avatarKind
    }
    var avatar by remember { mutableStateOf(choiceOf(p)) }
    var busy by remember { mutableStateOf(false) }
    var askDiscard by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { Profile.load(); Profile.me?.let { name = it.name.ifBlank { name }; status = it.status; avatar = choiceOf(it) } }
    val linked = (p?.providers?.ifEmpty { null } ?: s.user.providerData.map { it.providerId }).map(::providerName).distinct()
    // Each account's own photo, under its own name.
    val photos = p?.photos.orEmpty()
    val imgUrl = when (avatar) { "upload" -> p?.avatarUrl?.takeIf { p.avatarKind == "upload" } ?: p?.hasUpload?.takeIf { it }?.let { "/api/avatars/${p.id}" }; "initial" -> null; else -> photos[avatar] }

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

    fun saveProfile() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                Profile.save(name.trim().takeIf { it != shown }, status.trim(), avatar, newHandle.takeIf { it != handle })
                // The handle is the member's id, which every open screen holds on to.
                if (newHandle != handle) window.location.reload()
                else { Ui.toast("Profile saved"); Profile.open = false }
            }
            catch (e: Throwable) { Ui.toast("Not saved: ${e.message}") }
            busy = false
        }
    }

    val behavior = dialogBehavior(
        onEnter = { if (!askDiscard) saveProfile() },
        onEscape = {
            if (!busy && !askDiscard) {
                val changed = name.trim() != shown || status.trim() != p?.status.orEmpty() || newHandle != handle || avatar != choiceOf(p)
                if (changed) askDiscard = true else Profile.open = false
            }
        },
    )
    E("div", "itemscrim", onClick = { if (!busy) askDiscard = true })
    Div({
        classes("itemmodal", "dsdlg", "profile")
        attr("role", "dialog")
        attr("aria-modal", "true")
        attr("aria-label", "Edit profile")
        ref(behavior)
    }) {
        E("div", "imbar") {
            E("h3") { T("Edit profile") }
            E("button", "ib end", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { Profile.open = false }) { Icon("close") }
        }
        E("div", "imbody col") {
            E("div", "row", "gap:16px") {
                if (imgUrl != null) E("span", "av xl") { space.ditto.web.ui.AvImg(imgUrl) }
                else E("span", "av xl") { T(initialOf(name)) }
                E("div", "row wrap", "gap:6px") {
                    E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == "initial").toString()), onClick = { avatar = "initial" }) { if (avatar == "initial") Icon("check", "s"); T("Initial") }
                    listOf("google.com" to "Google", "github.com" to "GitHub").forEach { (k, label) ->
                        if (photos[k] != null) E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == k).toString()), onClick = { avatar = k }) { if (avatar == k) Icon("check", "s"); T(label) }
                    }
                    if (p?.hasUpload == true) E("button", "chip", attrs = mapOf("aria-pressed" to (avatar == "upload").toString()), onClick = { avatar = "upload" }) { if (avatar == "upload") Icon("check", "s"); T("My picture") }
                    if (p?.uploads == true) E("button", "btn out", onClick = { pickFile() }) { Icon("upload"); T("Upload…") }
                }
            }
            E("label", "dlgrow") {
                E("span", "lab") { T("Display name") }
                Input(InputType.Text) { classes("inp"); value(name); attr("maxlength", "40"); onInput { name = it.value } }
            }
            E("label", "dlgrow") {
                E("span", "lab") { T("Handle") }
                Input(InputType.Text) { classes("inp", "mono"); 
                    if (p?.canChangeHandle == true) {
                        value("@$newHandle"); attr("maxlength", "41"); attr("autocapitalize", "none"); attr("spellcheck", "false")
                        onInput { newHandle = it.value.trim().removePrefix("@").lowercase() }
                    } else {
                        value("@$handle"); attr("readonly", ""); attr("title", "Only whoever runs this server can change handles")
                    }
                }
                if (newHandle != handle) E("span", "help") { T("What you've written here moves to the new handle.") }
            }
            E("label", "dlgrow") {
                E("span", "lab") { T("Status") }
                Input(InputType.Text) { classes("inp"); value(status); attr("placeholder", "What are you up to?"); attr("maxlength", "80"); onInput { status = it.value } }
            }
            if (!Config.local) E("div", "dlgrow") {
                E("span", "lab") { T("Sign-in methods") }
                listOf("Google", "GitHub").forEach { pv ->
                    E("div", "row", "min-height:var(--field)") {
                        E("span", "grow") { T(pv) }
                        if (pv in linked) E("span", "pill ok") { Icon("check_circle"); T("Linked") }
                        else E("span", "small mut") { T("Not linked") }
                    }
                }
            }
            if (!Config.demo || Config.demoApi) E("div", "dlgrow") {
                E("span", "lab") { T("Data & privacy") }
                E("span", "help") {
                    T(
                        if (Config.local) "Your data stays on this computer in your local vault."
                        else "Your personal sign-in details stay in runtime storage, never in the workspace repo.",
                    )
                }
                E("a", "linkbtn small", href = Route.Privacy.path, attrs = mapOf("target" to "_blank", "rel" to "noopener")) { T("What is stored, and who sees it") }
                E("div", "row wrap", "gap:8px;margin-top:4px") {
                    E(
                        "a",
                        "btn out",
                        attrs = mapOf(
                            "href" to "/api/me/export",
                            "download" to "dittospace-data-${handle.ifBlank { "member" }}.json",
                        ),
                    ) {
                        Icon("download")
                        T("Download my data")
                    }
                    if (!Config.local && p?.canDeleteAccount == true) {
                        E("button", "btn danger", attrs = mapOf("type" to "button"), onClick = {
                            Dlg.form(
                                title = "Delete account",
                                fields = listOf(
                                    Dlg.Field(
                                        key = "handle",
                                        label = "Confirm your handle (@$handle)",
                                        placeholder = handle,
                                        hint = "Type @$handle to confirm. Permanently deletes your dittoSPACE account record, profile, uploaded picture, and read state, and retires your handle so nobody else can reuse it. Your underlying Firebase sign-in record is kept in case it is shared with other apps.",
                                        mono = true,
                                    ),
                                ),
                                ok = "Delete account",
                                okIcon = "delete_forever",
                                danger = true,
                            ) { v ->
                                val typed = v["handle"].orEmpty().trim().removePrefix("@").lowercase()
                                if (typed != handle.lowercase()) throw Exception("Enter @$handle to confirm.")
                                Profile.deleteAccount(typed)
                                Profile.open = false
                                window.location.reload()
                            }
                        }) {
                            Icon("delete_forever")
                            T("Delete account")
                        }
                    }
                }
            }
        }
        E("div", "dlgfoot") {
            E("button", "btn out", onClick = { Profile.open = false }) { T("Cancel") }
            E("button", "btn", onClick = { saveProfile() }) { T(if (busy) "Saving…" else "Save") }
        }
    }
    DiscardConfirmDialog(
        open = askDiscard,
        onContinue = { askDiscard = false },
        onDiscard = { askDiscard = false; Profile.open = false },
    )
}

/** Member id -> avatar picture URL (from /api/members and /api/me). Avatar() reads it, so a saved choice shows everywhere at once. */
object MemberAvatars {
    var urls: Map<String, String> by mutableStateOf(emptyMap())
        private set
    fun put(id: String, url: String?) { urls = if (url == null) urls - id else urls + (id to url) }
}

/** First letter of a display name, for the initial avatar. */
fun initialOf(name: String): String = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

/** A JS object of string values as a map; non-string or empty values are left out. (Extension calls like let don't work on dynamic.) */
private fun strMap(o: dynamic): Map<String, String> {
    if (o == null || o == undefined) return emptyMap()
    val keys = js("Object").keys(o) as Array<String>
    return keys.mapNotNull { k -> (o[k] as? String)?.takeIf { it.isNotBlank() }?.let { k to it } }.toMap()
}
