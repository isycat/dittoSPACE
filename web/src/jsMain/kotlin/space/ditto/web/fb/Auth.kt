@file:JsModule("firebase/auth")
@file:JsNonModule

package space.ditto.web.fb

import kotlin.js.Promise

/** https://firebase.google.com/docs/reference/js/auth */
external interface Auth

external interface User {
    val uid: String
    val email: String?
    val displayName: String?
    val photoURL: String?
    val providerData: Array<UserInfo>
    fun getIdToken(forceRefresh: Boolean = definedExternally): Promise<String>
    fun getIdTokenResult(forceRefresh: Boolean = definedExternally): Promise<IdTokenResult>
}

external interface UserInfo {
    val providerId: String
    val uid: String
    val displayName: String?
    val email: String?
}

external interface IdTokenResult {
    val claims: dynamic
}

external interface AuthProvider

external interface AuthCredential

external class GoogleAuthProvider : AuthProvider {
    companion object {
        fun credential(idToken: String?, accessToken: String? = definedExternally): AuthCredential
    }
}
external class GithubAuthProvider : AuthProvider {
    companion object {
        fun credentialFromError(error: dynamic): AuthCredential?
    }
}

external fun getAuth(app: FirebaseApp = definedExternally): Auth
external fun connectAuthEmulator(auth: Auth, url: String, options: dynamic = definedExternally)
external fun signInWithPopup(auth: Auth, provider: AuthProvider): Promise<dynamic>
external fun onAuthStateChanged(auth: Auth, nextOrObserver: (User?) -> Unit): () -> Unit
external fun linkWithCredential(user: User, credential: AuthCredential): Promise<dynamic>
external fun signInWithCredential(auth: Auth, credential: AuthCredential): Promise<dynamic>
external fun signOut(auth: Auth): Promise<Unit>
