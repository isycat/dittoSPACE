import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

val generatedWebDir = layout.buildDirectory.dir("generated/embeddedWeb/kotlin")

val generateEmbeddedWeb by tasks.registering {
    group = "build"
    description = "Embeds the compiled :web production distribution (gzipped scripts + CSS/HTML/PNG) into the native binary."
    mustRunAfter(":web:jsBrowserDistribution")
    val webDistOverride = providers.gradleProperty("webDistDir").orNull?.takeIf { it.isNotBlank() }
    val webDistDir = if (webDistOverride != null) file(webDistOverride) else rootProject.file("web/build/dist/js/productionExecutable")
    inputs.dir(webDistDir).optional()
    outputs.dir(generatedWebDir)

    doLast {
        val outDir = generatedWebDir.get().asFile.resolve("space/ditto/companion")
        outDir.mkdirs()
        val outFile = outDir.resolve("EmbeddedWebAssets.kt")
        val distRoot = webDistDir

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

val generatedPreferencesDir = layout.buildDirectory.dir("generated/embeddedPreferences/kotlin")

/** The Preferences page of Linux and macOS. */
val generateEmbeddedPreferences by tasks.registering {
    val pages = layout.projectDirectory.dir("src/preferences")
    inputs.dir(pages)
    outputs.dir(generatedPreferencesDir)
    doLast {
        val b64 = Base64.getEncoder()
        val files = pages.asFile.listFiles()!!.sortedBy { it.name }.joinToString("\n") { file ->
            // In pieces, because one string constant holds at most 65535 bytes.
            val text = b64.encodeToString(file.readBytes()).chunked(16_000).joinToString(" +\n            ") { "\"$it\"" }
            "        \"/${file.name}\" to\n            $text,"
        }
        val out = generatedPreferencesDir.get().file("space/ditto/companion/EmbeddedPreferences.kt").asFile
        out.parentFile.mkdirs()
        out.writeText(
            "package space.ditto.companion\n\nimport kotlin.io.encoding.Base64\n\n" +
                "object EmbeddedPreferences {\n    private val files = mapOf(\n$files\n    )\n\n" +
                "    fun read(path: String): ByteArray = Base64.decode(files.getValue(path))\n}\n",
        )
    }
}

val generatedIconsDir = layout.buildDirectory.dir("generated/embeddedIcons/kotlin")

val generateEmbeddedIcons by tasks.registering {
    group = "build"
    description = "Embeds pre-scaled 64x64 ARGB pixels from the official dittoSPACE PNG icons into the native companion."
    val resDir = project.layout.projectDirectory.dir("src/mingwX64Main/resources")
    val solidFile = resDir.file("dittoSPACE.png")
    val transFile = resDir.file("dittoSPACE-transparent.png")
    inputs.files(solidFile, transFile)
    outputs.dir(generatedIconsDir)

    doLast {
        fun scaleTo64Argb(src: BufferedImage, cropAlpha: Boolean): ByteArray {
            var sx0 = 0
            var sy0 = 0
            var sx1 = src.width
            var sy1 = src.height
            if (cropAlpha) {
                var minX = src.width
                var minY = src.height
                var maxX = -1
                var maxY = -1
                for (y in 0 until src.height) {
                    for (x in 0 until src.width) {
                        if (((src.getRGB(x, y) ushr 24) and 0xFF) > 16) {
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                        }
                    }
                }
                if (maxX >= minX && maxY >= minY) {
                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    val side = maxOf(bw, bh)
                    val cx = (minX + maxX) / 2.0
                    val cy = (minY + maxY) / 2.0
                    val padded = (side * 1.14).toInt()
                    sx0 = (cx - padded / 2.0).toInt().coerceAtLeast(0)
                    sy0 = (cy - padded / 2.0).toInt().coerceAtLeast(0)
                    sx1 = (sx0 + padded).coerceAtMost(src.width)
                    sy1 = (sy0 + padded).coerceAtMost(src.height)
                }
            }
            val size = 64
            val dst = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g = dst.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.drawImage(src, 0, 0, size, size, sx0, sy0, sx1, sy1, null)
            g.dispose()
            val bb = ByteBuffer.allocate(size * size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    bb.putInt(dst.getRGB(x, y))
                }
            }
            return bb.array()
        }

        val solidB64 = Base64.getEncoder().encodeToString(scaleTo64Argb(ImageIO.read(solidFile.asFile), cropAlpha = false))
        val transB64 = Base64.getEncoder().encodeToString(scaleTo64Argb(ImageIO.read(transFile.asFile), cropAlpha = true))
        val outFile = generatedIconsDir.get().file("space/ditto/companion/EmbeddedAppIcons.kt").asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            buildString {
                appendLine("package space.ditto.companion")
                appendLine()
                appendLine("import kotlin.io.encoding.Base64")
                appendLine("import kotlin.io.encoding.ExperimentalEncodingApi")
                appendLine()
                appendLine("/** Pre-scaled 64x64 BGRA (little-endian ARGB) pixel buffers from the official dittoSPACE PNGs. */")
                appendLine("object EmbeddedAppIcons {")
                appendLine("    const val SIZE = 64")
                appendLine()
                appendLine("    @OptIn(ExperimentalEncodingApi::class)")
                appendLine("    val appTile64: ByteArray by lazy { Base64.decode(APP_TILE_B64) }")
                appendLine()
                appendLine("    @OptIn(ExperimentalEncodingApi::class)")
                appendLine("    val trayMark64: ByteArray by lazy { Base64.decode(TRAY_MARK_B64) }")
                appendLine()
                appendLine("    private const val APP_TILE_B64 = \"$solidB64\"")
                appendLine("    private const val TRAY_MARK_B64 = \"$transB64\"")
                appendLine("}")
            },
        )
    }
}

val winIconResFile = layout.buildDirectory.file("generated/winres/dittospace.res")

val compileWindowsIconRes by tasks.registering {
    group = "build"
    description = "Compiles the Windows .ico resource object so dittospace-companion.exe carries the official icon."
    dependsOn(tasks.matching { it.name == "downloadKotlinNativeDistribution" })
    val resDir = project.layout.projectDirectory.dir("src/mingwX64Main/resources")
    val rcFile = resDir.file("dittospace.rc")
    val icoFile = resDir.file("dittospace.ico")
    inputs.files(rcFile, icoFile)
    outputs.file(winIconResFile)

    doLast {
        val out = winIconResFile.get().asFile
        out.parentFile.mkdirs()
        val konanHome = System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.konan"
        val konanDeps = file("$konanHome/dependencies")
        val windres = konanDeps.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64") }
            ?.map { it.resolve("bin/windres.exe") }
            ?.firstOrNull { it.isFile }
        if (windres != null) {
            val pb = ProcessBuilder(
                windres.absolutePath,
                "--use-temp-file",
                "-I", resDir.asFile.absolutePath,
                "-i", rcFile.asFile.absolutePath,
                "-O", "coff",
                "-o", out.absolutePath,
            )
            val env = pb.environment()
            val curPath = env["PATH"] ?: env["Path"] ?: ""
            env["PATH"] = "${windres.parentFile.absolutePath};$curPath"
            val proc = pb.inheritIO().start()
            val code = proc.waitFor()
            if (code != 0) throw GradleException("windres failed with exit code $code")
        }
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
                val conpty by creating {
                    defFile(project.file("src/nativeInterop/cinterop/conpty.def"))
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
                if (System.getProperty("os.name").lowercase().contains("win")) {
                    linkerOpts(winIconResFile.get().asFile.absolutePath)
                }
            }
        }
    }

    for (target in listOf(linuxX64(), linuxArm64())) {
        target.compilations.getByName("main").cinterops.create("spawn") {
            defFile(project.file("src/nativeInterop/cinterop/spawn.def"))
        }
        target.binaries {
            executable {
                entryPoint = "space.ditto.companion.main"
                baseName = "dittospace-companion"
                // Without it the program asks for libcrypt.so.1, which it doesn't use and many systems don't have.
                linkerOpts("--as-needed")
            }
        }
    }
    macosArm64 {
        binaries {
            executable {
                entryPoint = "space.ditto.companion.main"
                baseName = "dittospace-companion"
            }
        }
    }

    sourceSets {
        val commonMain by getting {
            kotlin.srcDir(generatedWebDir)
            kotlin.srcDir(generatedIconsDir)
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
        // Shared as source, because the systems have different types behind the same POSIX names.
        listOf("linuxX64", "linuxArm64", "macosArm64").forEach { target ->
            getByName("${target}Main").kotlin.srcDir("src/posixMain/kotlin")
            getByName("${target}Main").kotlin.srcDir(generatedPreferencesDir)
            getByName("${target}Test").kotlin.srcDir("src/posixTest/kotlin")
        }
        getByName("linuxArm64Main").kotlin.srcDir("src/linuxX64Main/kotlin")
        val mingwX64Main by getting {
            dependencies {
                implementation(libs.ktor.client.winhttp)
            }
        }
    }
}

tasks.configureEach {
    if (name.startsWith("compileKotlin") || name.startsWith("compileTestKotlin")) {
        dependsOn(generateEmbeddedWeb, generateEmbeddedIcons, generateEmbeddedPreferences, generateBuildInfo)
    }
    if (name.startsWith("link") && name.contains("ExecutableMingwX64")) {
        dependsOn(compileWindowsIconRes)
    }
}

val releaseDir = layout.buildDirectory.dir("release")

/** The Linux downloads. A tar.gz, because a plain download would lose the right to be executed. */
for ((target, processor) in listOf("linuxX64" to "x64", "linuxArm64" to "arm64")) {
    tasks.register<Tar>("pack" + target.replaceFirstChar(Char::uppercase)) {
        group = "distribution"
        dependsOn("linkReleaseExecutable" + target.replaceFirstChar(Char::uppercase))
        from(layout.buildDirectory.file("bin/$target/releaseExecutable/dittospace-companion.kexe")) {
            rename { "dittospace-companion" }
            filePermissions { unix("755") }
        }
        compression = Compression.GZIP
        archiveFileName = "dittospace-companion-linux-$processor.tar.gz"
        destinationDirectory = releaseDir
    }
}

/**
 * The macOS download: dittoSPACE.app in a zip. Only on a Mac. `-PreleaseVersion=1.2.0` is the version that Finder shows.
 * The signature has no certificate behind it, but Apple silicon starts nothing without one.
 */
val packMacos by tasks.registering {
    group = "distribution"
    dependsOn("linkReleaseExecutableMacosArm64", generateBuildInfo)
    val program = layout.buildDirectory.file("bin/macosArm64/releaseExecutable/dittospace-companion.kexe")
    val icon = layout.projectDirectory.file("src/mingwX64Main/resources/dittoSPACE.png")
    val version = providers.gradleProperty("releaseVersion").orElse("0.0.0")
    val work = layout.buildDirectory.dir("macosApp")
    val zip = releaseDir.map { it.file("dittospace-companion-macos-arm64.zip") }
    inputs.files(program, icon)
    inputs.property("version", version)
    outputs.file(zip)
    doLast {
        fun run(vararg command: String) {
            val code = ProcessBuilder(*command).inheritIO().start().waitFor()
            if (code != 0) throw GradleException("${command.first()} failed with exit code $code")
        }
        val dir = work.get().asFile
        dir.deleteRecursively()
        val app = dir.resolve("dittoSPACE.app")
        val executable = app.resolve("Contents/MacOS/dittospace-companion")
        program.get().asFile.copyTo(executable)
        executable.setExecutable(true)

        val iconset = dir.resolve("icon.iconset").also { it.mkdirs() }
        for ((name, size) in listOf("16x16" to 16, "16x16@2x" to 32, "32x32" to 32, "32x32@2x" to 64, "128x128" to 128, "128x128@2x" to 256, "256x256" to 256)) {
            run("sips", "-z", "$size", "$size", icon.asFile.path, "--out", iconset.resolve("icon_$name.png").path)
        }
        val resources = app.resolve("Contents/Resources").also { it.mkdirs() }
        run("iconutil", "-c", "icns", iconset.path, "-o", resources.resolve("icon.icns").path)

        // LSUIElement: an icon in the menu bar, and none in the Dock.
        app.resolve("Contents/Info.plist").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict>
              <key>CFBundleIdentifier</key><string>space.ditto.companion</string>
              <key>CFBundleName</key><string>dittoSPACE</string>
              <key>CFBundleExecutable</key><string>dittospace-companion</string>
              <key>CFBundleIconFile</key><string>icon</string>
              <key>CFBundlePackageType</key><string>APPL</string>
              <key>CFBundleShortVersionString</key><string>${version.get()}</string>
              <key>CFBundleVersion</key><string>${version.get()}</string>
              <key>LSMinimumSystemVersion</key><string>12.0</string>
              <key>LSUIElement</key><true/>
              <key>NSHighResolutionCapable</key><true/>
            </dict></plist>
            """.trimIndent() + "\n",
        )
        run("codesign", "--force", "--sign", "-", app.path)
        val target = zip.get().asFile
        target.parentFile.mkdirs()
        target.delete()
        run("ditto", "-c", "-k", "--keepParent", app.path, target.path)
    }
}
