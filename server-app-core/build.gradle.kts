plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    linuxX64 {
        binaries {
            executable {
                entryPoint = "space.ditto.server.coreapp.main"
                baseName = "dittospace-core"
            }
        }
    }
    mingwX64 {
        binaries {
            executable {
                entryPoint = "space.ditto.server.coreapp.main"
                baseName = "dittospace-core"
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // Strictly core-only: ZERO AI/coordinator/MCP modules compiled into this binary.
            implementation(project(":server-core"))
        }
    }
}
