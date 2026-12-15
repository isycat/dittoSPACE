// dittoSPACE web UI: Compose HTML (Kotlin/JS, real DOM, no canvas). See docs/spec.md §11 and §12 proof 7.
plugins {
    kotlin("multiplatform") version "2.1.21"
    kotlin("plugin.compose") version "2.1.21"
}

// Kotlin 2.1.x matches what Compose 1.7.3 was built against; Kotlin 2.5 + runtime 1.7.3 throws a
// ClassCastException inside the snapshot system at startup (seen 2026-12-15).
// Compose HTML 1.7.3 is the newest release whose runtime does not pull androidx artifacts
// from Google Maven (1.8+ does). Bump to the current 1.13.x once Google Maven is reachable
// from every build environment; the code uses nothing version-specific.
val composeVersion = "1.7.3"

kotlin {
    js(IR) {
        browser {
            commonWebpackConfig {
                outputFileName = "app.js"
                cssSupport { enabled.set(false) }
            }
        }
        binaries.executable()
    }
    sourceSets {
        jsMain.dependencies {
            implementation("org.jetbrains.compose.runtime:runtime:$composeVersion")
            implementation("org.jetbrains.compose.html:html-core:$composeVersion")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
            // Firebase JS SDK, modular build: only auth + firestore are bundled.
            implementation(npm("firebase", "13.5.1"))
        }
    }
}
