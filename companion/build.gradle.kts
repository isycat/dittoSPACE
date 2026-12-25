import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

val generatedWebDir = layout.buildDirectory.dir("generated/embeddedWeb/kotlin")

val generateEmbeddedWeb by tasks.registering {
    group = "build"
    description = "Embeds the compiled :web production distribution (gzipped scripts + CSS/HTML/PNG) into the native binary."
    mustRunAfter(":web:jsBrowserDistribution")
    val webDistDir = rootProject.layout.projectDirectory.dir("web/build/dist/js/productionExecutable")
    inputs.dir(webDistDir).optional()
    outputs.dir(generatedWebDir)

    doLast {
        val outDir = generatedWebDir.get().asFile.resolve("space/ditto/companion")
        outDir.mkdirs()
        val outFile = outDir.resolve("EmbeddedWebAssets.kt")
        val distRoot = webDistDir.asFile

        val entries = linkedMapOf<String, ByteArray>()
        if (distRoot.isDirectory) {
            distRoot.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(distRoot).path }
                .forEach { file ->
                    val rel = file.relativeTo(distRoot).path.replace('\\', '/')
                    if (rel.endsWith(".map") || rel.endsWith(".LICENSE.txt") || rel == "config.js") {
                        return@forEach
                    }
                    val raw = file.readBytes()
                    if (rel.endsWith(".js")) {
                        val bos = ByteArrayOutputStream()
                        GZIPOutputStream(bos).use { it.write(raw) }
                        entries["$rel.gz"] = bos.toByteArray()
                    } else {
                        entries[rel] = raw
                    }
                }
        }

        val sb = StringBuilder()
        sb.appendLine("package space.ditto.companion")
        sb.appendLine()
        sb.appendLine("import kotlin.io.encoding.Base64")
        sb.appendLine("import kotlin.io.encoding.ExperimentalEncodingApi")
        sb.appendLine()
        sb.appendLine("/** Build-time embedded static web assets for the self-contained single-exe local server. */")
        sb.appendLine("object EmbeddedWebAssets {")
        sb.appendLine("    private val cache = mutableMapOf<String, ByteArray>()")
        sb.appendLine()
        val b64 = Base64.getEncoder()
        var idx = 0
        val mapLines = mutableListOf<String>()
        for ((rel, bytes) in entries) {
            val fnName = "asset_${idx++}"
            val encoded = b64.encodeToString(bytes)
            sb.appendLine("    private fun $fnName(): String = buildString(${encoded.length}) {")
            var pos = 0
            val chunk = 16000
            while (pos < encoded.length) {
                val end = minOf(pos + chunk, encoded.length)
                sb.append("        append(\"")
                sb.append(encoded, pos, end)
                sb.appendLine("\")")
                pos = end
            }
            sb.appendLine("    }")
            sb.appendLine()
            mapLines += "        \"$rel\" -> $fnName()"
        }
        sb.appendLine("    @OptIn(ExperimentalEncodingApi::class)")
        sb.appendLine("    fun read(relPath: String): ByteArray? {")
        sb.appendLine("        cache[relPath]?.let { return it }")
        sb.appendLine("        val b64 = when (relPath) {")
        for (line in mapLines) {
            sb.appendLine(line)
        }
        sb.appendLine("            else -> return null")
        sb.appendLine("        }")
        sb.appendLine("        val decoded = Base64.decode(b64)")
        sb.appendLine("        cache[relPath] = decoded")
        sb.appendLine("        return decoded")
        sb.appendLine("    }")
        sb.appendLine("}")
        outFile.writeText(sb.toString())
        logger.lifecycle("generateEmbeddedWeb: embedded ${entries.size} web assets (${entries.values.sumOf { it.size }} bytes)")
    }
}

val generatedBuildInfoDir = layout.buildDirectory.dir("generated/buildInfo/kotlin")

/**
 * The commit time is the build number, so a companion can tell a newer release from an older one.
 * `-PreleasePublicKey=<hex>` is the public half of the key that signs this build's updates. Without it, updates are off.
 */
val generateBuildInfo by tasks.registering {
    val commitTime = providers.exec {
        commandLine("git", "log", "-1", "--format=%ct")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().toLongOrNull() ?: 0L }
    val releaseKey = providers.gradleProperty("releasePublicKey").map { it.trim().lowercase() }.orElse("")
    inputs.property("commitTime", commitTime)
    inputs.property("releaseKey", releaseKey)
    outputs.dir(generatedBuildInfoDir)
    doLast {
        val key = releaseKey.get()
        if (key.isNotEmpty() && !Regex("[0-9a-f]{128}").matches(key)) throw GradleException("releasePublicKey is not a P-256 key in hex")
        val file = generatedBuildInfoDir.get().file("space/ditto/companion/BuildInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package space.ditto.companion\n\n" +
                "const val COMPANION_BUILD = ${commitTime.get()}L\n" +
                "const val RELEASE_PUBLIC_KEY = \"$key\"\n",
        )
    }
}

kotlin {
    mingwX64 {
        compilations.getByName("main") {
            cinterops {
                val wincred by creating {
                    defFile(project.file("src/nativeInterop/cinterop/wincred.def"))
                }
                val winui by creating {
                    defFile(project.file("src/nativeInterop/cinterop/winui.def"))
                }
            }
        }
        binaries {
            executable {
                entryPoint = "space.ditto.companion.main"
                baseName = "dittospace-companion"
                linkerOpts(
                    "-Wl,--subsystem,windows",
                    "-lgdi32",
                    "-luser32",
                    "-lshell32",
                    "-ladvapi32",
                    "-lole32",
                    "-lcomctl32",
                    "-ldwmapi",
                    "-lcomdlg32",
                )
            }
        }
    }

    sourceSets {
        val commonMain by getting {
            kotlin.srcDir(generatedWebDir)
            kotlin.srcDir(generatedBuildInfoDir)
            dependencies {
                implementation(project(":server-core"))
                implementation(project(":server-ai"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.client.core)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        val mingwX64Main by getting {
            dependencies {
                implementation(libs.ktor.client.winhttp)
            }
        }
    }
}

tasks.configureEach {
    if (name.startsWith("compileKotlin") || name.startsWith("compileTestKotlin")) {
        dependsOn(generateEmbeddedWeb, generateBuildInfo)
    }
}
