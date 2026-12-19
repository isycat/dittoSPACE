rootProject.name = "dittospace"

pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

include(":shared-core")
include(":shared-ai")
include(":server-core")
include(":server-ai")
include(":server-app")
include(":web")
