plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    linuxX64 {
        binaries {
            executable {
                entryPoint = "space.ditto.server.main"
                baseName = "dittospace-server"
            }
        }
    }
    mingwX64 {
        binaries {
            executable {
                entryPoint = "space.ditto.server.main"
                baseName = "dittospace-server"
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":server-core"))
            implementation(project(":server-ai"))
        }
    }
}
