@file:JsModule("firebase/app")
@file:JsNonModule

package space.ditto.web.fb

/** Firebase JS SDK v13, modular API: https://firebase.google.com/docs/reference/js/app */
external interface FirebaseApp

external fun initializeApp(options: dynamic): FirebaseApp
