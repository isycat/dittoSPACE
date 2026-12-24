import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version libs.versions.kotlin.get()
}

// Compiling needs JDK 25, because CredentialStore.kt uses java.lang.foreign.
// The jar itself starts on Java 8 and newer.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

tasks.jar {
    archiveFileName.set("dittospace-java-test.jar")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to "space.ditto.javacheck.MainKt",
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
    from(configurations.runtimeClasspath.map { files -> files.map { if (it.isDirectory) it else zipTree(it) } }) {
        exclude("META-INF/versions/**", "META-INF/maven/**", "META-INF/*.kotlin_module", "**/*.kotlin_builtins")
    }
}
