@file:JsModule("firebase/firestore")
@file:JsNonModule

package space.ditto.web.fb

import kotlin.js.Promise

/** https://firebase.google.com/docs/reference/js/firestore_ */
external interface Firestore
external interface DocumentReference

external interface DocumentSnapshot {
    val id: String
    fun exists(): Boolean
    fun data(): dynamic
}

external interface FirestoreError {
    val code: String
    val message: String
}

external fun getFirestore(app: FirebaseApp = definedExternally): Firestore
external fun connectFirestoreEmulator(db: Firestore, host: String, port: Int)
external fun doc(db: Firestore, path: String, vararg pathSegments: String): DocumentReference
external fun getDoc(ref: DocumentReference): Promise<DocumentSnapshot>
external fun onSnapshot(
    ref: DocumentReference,
    onNext: (DocumentSnapshot) -> Unit,
    onError: (FirestoreError) -> Unit,
): () -> Unit
