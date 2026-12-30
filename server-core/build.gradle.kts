plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    linuxX64()
    linuxArm64()
    macosArm64()
    mingwX64()

    sourceSets {
        commonMain.dependencies {
            api(project(":shared-core"))
            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.jetbrains.markdown)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.server.core)
            api(libs.ktor.server.cio)
            api(libs.ktor.server.status.pages)
            api(libs.ktor.client.core)
        }
        // Shared as source, because the systems have different types behind the same POSIX names.
        linuxX64Main {
            kotlin.srcDir("src/posixMain/kotlin")
            dependencies {
                implementation(libs.ktor.client.curl)
            }
        }
        linuxArm64Main {
            kotlin.srcDir("src/posixMain/kotlin")
            kotlin.srcDir("src/linuxX64Main/kotlin")
            dependencies {
                implementation(libs.ktor.client.curl)
            }
        }
        macosArm64Main {
            kotlin.srcDir("src/posixMain/kotlin")
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        mingwX64Main.dependencies {
            implementation(libs.ktor.client.winhttp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.server.test.host)
            implementation(libs.ktor.client.mock)
        }
    }
}
