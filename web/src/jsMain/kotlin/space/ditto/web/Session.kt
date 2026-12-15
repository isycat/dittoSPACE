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
    val firebase: dynamic = c.firebase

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
    /** Web URL of the data repo (for "Open file" on items that fail to parse); from the served config, never a literal. */
    val dataRepoUrl: String? = c.dataRepoUrl as String?
    /** Backend https origin, for the companion pairing link. Defaults to this page's origin (the backend serves the app). */
    val backendOrigin: String = (c.backendOrigin as String?) ?: kotlinx.browser.window.location.origin
    val project: String = (c.project as String?) ?: "examplecad"
    val projectName: String = (c.projectName as String?) ?: "exampleCAD"
}

sealed interface SessionState {
    data object Loading : SessionState
    data object SignedOut : SessionState
    data class Checking(val user: User) : SessionState
    data class NotMember(val user: User) : SessionState
    /** [mid] is the member id from the `mid` claim (spec §3.1), the id used in assignees, chat and rules. */
    data class Member(val user: User, val role: String, val mid: String? = null) : SessionState
    data class Failed(val message: String) : SessionState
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
    var busy: String? by mutableStateOf(null)
        private set

    init {
        if (Config.demo) startDemo() else startFirebase()
    }

    private fun startDemo() {
        val u: dynamic = js("({})")
        u.uid = "erin"; u.displayName = "erin"; u.email = null; u.providerData = arrayOf<dynamic>()
        state = SessionState.Member(u.unsafeCast<User>(), "owner", "erin")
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
            if (user == null) state = SessionState.SignedOut else scope.launch { check(user) }
        }
    }

    fun signIn(provider: String) {
        val p: AuthProvider = if (provider == "github") GithubAuthProvider() else GoogleAuthProvider()
        busy = provider
        scope.launch {
            try {
                signInWithPopup(auth, p).await()
            } catch (e: Throwable) {
                val code = e.asDynamic().code as String?
                if (code != "auth/popup-closed-by-user" && code != "auth/cancelled-popup-request") {
                    state = SessionState.Failed(e.message ?: "Sign-in failed")
                }
            } finally {
                busy = null
            }
        }
    }

    fun signOutNow() {
        if (Config.demo) { Ui.toast("Demo mode has no sign-in"); return }
        scope.launch { signOut(auth).await() }
    }

    private suspend fun check(user: User) {
        state = SessionState.Checking(user)
        try {
            val claims = user.getIdTokenResult().await().claims
            // Always post: this also renews the session cookie that the web API needs.
            val token = user.getIdToken().await()
            val res = window.fetch(
                "/api/session",
                RequestInit(method = "POST", headers = json("Content-Type" to "application/json"), body = JSON.stringify(json("idToken" to token)), credentials = "same-origin".asDynamic()),
            ).await()
            when (res.status.toInt()) {
                200 -> {
                    val fresh = if (claims.member == true) claims else user.getIdTokenResult(true).await().claims
                    state = if (fresh.member == true) SessionState.Member(user, (fresh.role as String?) ?: "member", fresh.mid as String?)
                    else SessionState.Failed("Signed in, but the member claim did not arrive. Reload to try again.")
                }
                403 -> state = SessionState.NotMember(user)
                else -> state = SessionState.Failed("Session check failed (HTTP ${res.status}).")
            }
        } catch (e: Throwable) {
            state = SessionState.Failed(e.message ?: "Session check failed")
        }
    }
}

/** Shown name for the signed-in user: GitHub login or Google email, as the allow-list knows them. */
fun User.label(): String = displayName ?: email ?: providerData.firstOrNull()?.displayName ?: uid
