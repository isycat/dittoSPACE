// dittoSPACE web UI: Compose HTML (Kotlin/JS, real DOM, no canvas). See docs/spec.md §11 and §12 proof 7.
plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
}

// Compose HTML 1.13.0 + Kotlin 2.5.0 (current stable, 2026-12-15). Bump the two together: Kotlin 2.5
// with the old Compose 1.7.3 runtime crashed at startup. The runtime comes from Google Maven.
val composeVersion = "1.13.0"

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
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            // Firebase JS SDK, modular build: only auth + firestore are bundled.
            implementation(npm("firebase", "13.5.1"))
        }
    }
}
