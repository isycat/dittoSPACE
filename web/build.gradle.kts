// dittoSPACE web UI: Compose HTML (Kotlin/JS, real DOM, no canvas). See docs/spec.md §11 and §12 proof 7.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    js {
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
            implementation(project(":shared-core"))
            implementation(project(":shared-ai"))
            implementation(project(":web-core"))
            implementation(project(":web-ai"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.html.core)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            // Firebase JS SDK, modular build: only auth + firestore are bundled.
            npm("firebase", "13.5.1")
        }
    }
}
