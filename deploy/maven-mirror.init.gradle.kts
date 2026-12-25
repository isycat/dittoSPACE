// Asks Google's mirror of Maven Central first, because Maven Central answers 429 to busy build machines.
// Used by deploy/build.mjs: ./gradlew --init-script deploy/maven-mirror.init.gradle.kts <tasks>
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"
beforeSettings {
    pluginManagement.repositories.maven { url = uri(mirror) }
    dependencyResolutionManagement.repositories.maven { url = uri(mirror) }
}
