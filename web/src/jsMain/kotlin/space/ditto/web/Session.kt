package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import org.w3c.fetch.RequestInit
import space.ditto.web.fb.Auth
import space.ditto.web.fb.AuthCredential
import space.ditto.web.fb.AuthProvider
import space.ditto.web.fb.Firestore
import space.ditto.web.fb.GithubAuthProvider
import space.ditto.web.fb.GoogleAuthProvider
import space.ditto.web.fb.User
import space.ditto.web.fb.connectAuthEmulator
import space.ditto.web.fb.connectFirestoreEmulator
import space.ditto.web.fb.getAuth
import space.ditto.web.fb.getFirestore
import space.ditto.web.fb.initializeApp
import space.ditto.web.fb.linkWithCredential
import space.ditto.web.fb.onAuthStateChanged
import space.ditto.web.fb.signInWithCredential
import space.ditto.web.fb.signInWithPopup
import space.ditto.web.fb.signOut
import kotlin.js.json

/**
 * Runtime config, set by `config.js` before the bundle loads. The backend serves that file in production,
 * so the bundle itself carries no project ids. Locally it points at the Firebase emulators.
 */
object Config {
    private val c: dynamic = window.asDynamic().DITTOSPACE_CONFIG

    /**
     * Firebase signs in through `<project>.firebaseapp.com` by default, and Google shows that address to the person.
     * On an address listed in `authDomains`, sign-in stays on the address that is open: `/__/auth/` is served there too.
     */
    val firebase: dynamic = run {
        val own = window.location.host
        if ((c.authDomains as Array<String>?)?.contains(own) == true) js("Object").assign(js("({})"), c.firebase, json("authDomain" to own))
        else c.firebase
    }

    /** Firestore database id. The emulator seed uses the default database. */
    val database: String = (c.database as String?) ?: "(default)"

    /** Sign-in providers that are enabled in Firebase Auth. */
    val providers: List<String> = (c.providers as Array<String>?)?.toList() ?: listOf("google", "github")
    val authEmulator: String? = c.emulators?.auth as String?
    val firestoreEmulatorHost: String? = c.emulators?.firestoreHost as String?
    val firestoreEmulatorPort: Int = (c.emulators?.firestorePort as Number?)?.toInt() ?: 8080
    /** Local preview only: no sign-in, sample data. The backend-served config.js never sets it. */
    val demo: Boolean = c.demo == true
    /** Local preview only, with [demo]: the ops screens still call /api (a local mock server answers). */
    val demoApi: Boolean = c.demoApi == true
    /** Localhost-only companion vault mode: real local REST backend on 127.0.0.1 with no sign-in or Firebase. */
    val local: Boolean = c.local == true
    /** The notice at /privacy names who runs this server, so pages for people who haven't signed in link to it. */
    val privacy: Boolean = c.privacy == true
    /** Anyone can sign in, and gets an account as a visitor. */
    val openSignIn: Boolean = c.openSignIn == true
    /** Web URL of the data repo (for "Open file" on items that fail to parse); from the served config, never a literal. */
    val dataRepoUrl: String? = c.dataRepoUrl as String?
    /** The address for programs: MCP and the companion pairing link. Defaults to this page's origin (the backend serves the app). */
    val backendOrigin: String = (c.backendOrigin as String?) ?: (kotlinx.browser.window.location.origin + basePath)
    /** The open project: starts from config, then follows /p/{project}/ in the URL and the project switcher. */
    var project: String by androidx.compose.runtime.mutableStateOf((c.project as String?)?.ifBlank { null } ?: kotlinx.browser.localStorage.getItem("ds-project").orEmpty())
    var projectName: String by androidx.compose.runtime.mutableStateOf((c.projectName as String?) ?: "")
}

sealed interface SessionState {
    data object Loading : SessionState
    data object SignedOut : SessionState
    data class Checking(val user: User) : SessionState
    data class NotMember(val user: User) : SessionState
    /** Anyone can sign in, but too many new people did lately. */
    data class NoNewAccounts(val user: User) : SessionState
    /** [mid] is the member id from the `mid` claim (spec §3.1), the id used in assignees, chat and rules. */
    /** [guest]: somebody from outside. The rules let them read nothing directly, so the screens ask the server (see [RestData]). */
    data class Member(val user: User, val role: String, val mid: String? = null, val guest: Boolean = false) : SessionState
    /** [fixUrl] is where the site's owner can put it right, shown as a link. */
    data class Failed(val message: String, val fixUrl: String? = null) : SessionState
}

/**
 * Sign-in flow from spec §3.1: Firebase Auth popup (Google or GitHub), then POST the ID token to /api/session.
 * The backend checks the allow-list, sets the `member` claim, and the client refreshes its ID token once so
 * Firestore rules see the claim. Non-members get 403 and see only "Not on the member list".
 */
object Session {
    private val scope = MainScope()
    lateinit var auth: Auth
        private set
    lateinit var db: Firestore
        private set

    var state: SessionState by mutableStateOf(SessionState.Loading)
        private set

    /** Where to go after sign-in (MCP approve page). Only same-origin /oauth/authorize? and /pair are allowed, so ?next= is no open redirect. Read once at load, before the router rewrites the URL. */
    private val next: String? = safeNext(js("new URLSearchParams(window.location.search)").get("next") as String?)

    private fun safeNext(raw: String?): String? {
        if (raw == null || raw.contains('\\')) return null
        val stripped = stripBasePath(raw)
        if (!(stripped.startsWith("/oauth/authorize?") || stripped == "/pair" || stripped.startsWith("/pair?") || stripped.startsWith("/report/") || stripped == "/github/app-manifest/start" || stripped == "/github/setup")) return null
        val u: dynamic = try { js("new URL(raw, window.location.origin)") } catch (_: Throwable) { return null }
        val p = stripBasePath(u.pathname as String)
        return if (u.origin == window.location.origin && (p == "/oauth/authorize" || p == "/pair" || p.startsWith("/report/") || p == "/github/app-manifest/start" || p == "/github/setup")) "${withBasePath(p)}${u.search}" else null
    }
    var busy: String? by mutableStateOf(null)
        private set

    /** GitHub credential waiting to be linked: its email already signs in with Google (one account per email). */
    private var pendingGithub: AuthCredential? = null
    /** Shown on the sign-in card while [pendingGithub] waits for the Google sign-in. */
    var linkHint: String? by mutableStateOf(null)
        private set

    init {
        when {
            Config.demo -> startDemo()
            Config.local -> startLocal()
            else -> startFirebase()
        }
    }

    private fun startDemo() {
        val u: dynamic = js("({})")
        u.uid = "alex"; u.displayName = "alex"; u.email = null; u.providerData = arrayOf<dynamic>()
        state = SessionState.Member(u.unsafeCast<User>(), "owner", "alex")
    }

    private fun startLocal() {
        scope.launch {
            Features.load()
            Profile.load()
            val id = Profile.me?.id ?: "local"
            val u: dynamic = js("({})")
            u.uid = id; u.displayName = id; u.email = null; u.providerData = arrayOf<dynamic>()
            state = SessionState.Member(u.unsafeCast<User>(), "owner", id)
        }
    }

    private fun startFirebase() {
        val app = initializeApp(Config.firebase)
        auth = getAuth(app)
        db = getFirestore(app, Config.database)
        Config.authEmulator?.let {
            connectAuthEmulator(auth, it, json("disableWarnings" to true))
            // Emulator only: headless tests sign in without the popup, which needs apis.google.com.
            // The Auth emulator accepts an unsigned JSON id token for federated providers [observed with
            // firebase-tools 15.40.0 on 2026-12-15; doc page not re-checked: firebase.google.com was unreachable].
            window.asDynamic().dsEmulatorSignIn = { email: String ->
                val claims = JSON.stringify(json("sub" to "test-" + email, "email" to email, "email_verified" to true))
                signInWithCredential(auth, GoogleAuthProvider.credential(claims))
            }
        }
        Config.firestoreEmulatorHost?.let { connectFirestoreEmulator(db, it, Config.firestoreEmulatorPort) }
        onAuthStateChanged(auth) { user ->
            if (user == null) {
                forgetSubmitProjects()
                state = SessionState.SignedOut
            } else scope.launch { check(user) }
        }
    }

    fun signIn(provider: String) {
        val p: AuthProvider = if (provider == "github") GithubAuthProvider() else GoogleAuthProvider()
        busy = provider
        scope.launch {
            try {
                val res = signInWithPopup(auth, p).await()
                val pending = pendingGithub
                if (provider == "google" && pending != null) {
                    pendingGithub = null; linkHint = null
                    // Best effort: the Google sign-in already succeeded, so a failed link only means GitHub stays unlinked.
                    runCatching { linkWithCredential(res.user.unsafeCast<User>(), pending).await() }
                }
            } catch (e: Throwable) {
                val code = e.asDynamic().code as String?
                if (code == "auth/account-exists-with-different-credential" && provider == "github") {
                    // Firebase keeps one account per email. Link GitHub to it after the next Google sign-in
                    // (a second popup here would be blocked: it is no longer inside the click).
                    pendingGithub = GithubAuthProvider.credentialFromError(e)
                    linkHint = "This email already signs in with Google. Continue with Google once and your GitHub account is linked, so GitHub works next time."
                } else if (code == "auth/operation-not-allowed") {
                    val name = if (provider == "github") "GitHub" else "Google"
                    state = SessionState.Failed(
                        "$name sign-in isn't turned on for this site yet.",
                        "https://console.firebase.google.com/project/${Config.firebase.projectId}/authentication/providers",
                    )
                } else if (code != "auth/popup-closed-by-user" && code != "auth/cancelled-popup-request") {
                    state = SessionState.Failed(e.message ?: "Sign-in failed")
                }
            } finally {
                busy = null
            }
        }
    }

    fun signOutNow() {
        if (Config.demo) { Ui.toast("Demo mode has no sign-in"); return }
        if (Config.local) { Ui.toast("Local mode has no sign-in"); return }
        scope.launch {
            runCatching {
                window.fetch(
                    withBasePath("/api/session"),
                    RequestInit(method = "DELETE", credentials = "same-origin".asDynamic()),
                ).await()
            }
            signOut(auth).await()
        }
    }

    private suspend fun check(user: User) {
        state = SessionState.Checking(user)
        try {
            val features = scope.launch { Features.load() }
            val claims = user.getIdTokenResult().await().claims
            // Always post: this also renews the session cookie that the web API needs.
            val token = user.getIdToken().await()
            val res = window.fetch(
                withBasePath("/api/session"),
                RequestInit(method = "POST", headers = json("Content-Type" to "application/json"), body = JSON.stringify(json("idToken" to token)), credentials = "same-origin".asDynamic()),
            ).await()
            when (res.status.toInt()) {
                200 -> {
                    val body: dynamic = runCatching { res.json().await() }.getOrNull()
                    val serverRole = if (body != null) body.role as? String else null
                    val serverMid = if (body != null) body.id as? String else null
                    val guest = body != null && body.guest == true
                    next?.let { window.location.replace(it); return }
                    val claimsStale = claims.member != true ||
                        (serverRole != null && claims.role != serverRole) ||
                        (serverMid != null && claims.mid != serverMid) ||
                        (claims.guest == true) != guest
                    val fresh = if (!claimsStale) claims else user.getIdTokenResult(true).await().claims
                    features.join()
                    state = if (fresh.member == true) SessionState.Member(user, (fresh.role as String?) ?: "contributor", fresh.mid as String?, guest)
                    else SessionState.Failed("Signed in, but the member claim did not arrive. Reload to try again.")
                }
                403 -> {
                    forgetSubmitProjects()
                    state = SessionState.NotMember(user)
                }
                429 -> {
                    val body: dynamic = runCatching { res.json().await() }.getOrNull()
                    state = if (body?.error == "no_new_accounts") SessionState.NoNewAccounts(user)
                    else SessionState.Failed((body?.message as? String) ?: "Too many requests. Please wait a moment and try again.")
                }
                else -> state = SessionState.Failed("Session check failed (HTTP ${res.status}).")
            }
        } catch (e: Throwable) {
            state = SessionState.Failed(e.message ?: "Session check failed")
        }
    }
}

/** Shown name for the signed-in user: GitHub login or Google email, as the allow-list knows them. */
fun User.label(): String = displayName ?: email ?: providerData.firstOrNull()?.displayName ?: uid
