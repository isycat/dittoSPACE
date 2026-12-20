import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

allprojects {
    group = "space.ditto"
    version = "0.1.0"
}

tasks.register("literalCheck") {
    group = "verification"
    description = "Fails if tracked files contain deployment-specific values listed in tools/literalcheck/banned.txt."
    doLast {
        fun sha256Hex(s: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(s.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        val bannedFile = rootProject.file("tools/literalcheck/banned.txt")
        if (!bannedFile.isFile) {
            throw GradleException("literalCheck: missing required ${bannedFile.path}")
        }
        val banned = mutableSetOf<String>()
        bannedFile.readLines().forEach { raw ->
            val line = raw.trim()
            if (line.isNotEmpty() && !line.startsWith("#")) {
                banned += line.split(Regex("\\s+")).first()
            }
        }
        if (banned.isEmpty()) {
            throw GradleException("literalCheck: ${bannedFile.path} contains no hashes")
        }
        val deployFileProp = project.findProperty("deployFile")?.toString()
        if (!deployFileProp.isNullOrBlank()) {
            file(deployFileProp).readLines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0 && !line.substring(0, idx).trim().startsWith("#")) {
                    val v = line.substring(idx + 1).substringBefore('#').trim().trim('"', '\'')
                    if (v.length >= 6) banned += sha256Hex(v.lowercase())
                }
            }
        }

        val proc = ProcessBuilder("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard")
            .directory(rootProject.projectDir)
            .redirectErrorStream(false)
            .start()
        val rawList = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        val tracked = rawList.split('\u0000').filter { it.isNotBlank() }
        val exit = proc.waitFor()
        if (exit != 0) throw GradleException("git ls-files failed with exit $exit")

        val splitAlnum = Regex("[^a-z0-9]+")
        val splitHost = Regex("[^a-z0-9.@-]+")
        val splitDomain = Regex("[^a-z0-9.-]+")
        val splitLabel = Regex("[^a-z0-9-]+")
        val tokenizers = listOf(splitAlnum, splitHost, splitDomain, splitLabel)
        val hits = mutableListOf<String>()

        for (rel in tracked) {
            val path = rel.replace('\\', '/')
            if (path.startsWith("docs/") || path == "tools/literalcheck/banned.txt") continue
            val f = rootProject.file(path)
            if (!f.isFile) continue
            val bytes = f.readBytes()
            if (bytes.indexOf(0.toByte()) >= 0) continue
            bytes.toString(Charsets.UTF_8).lineSequence().forEachIndexed { i, rawLine ->
                val line = rawLine.lowercase()
                var matchedHash: String? = null
                for (re in tokenizers) {
                    for (tok in re.split(line)) {
                        val w = tok.trim('.', '-', '@')
                        if (w.isNotEmpty()) {
                            val h = sha256Hex(w)
                            if (h in banned) {
                                matchedHash = h.take(12)
                                break
                            }
                        }
                    }
                    if (matchedHash != null) break
                }
                if (matchedHash != null) {
                    hits += "$path:${i + 1}: banned deployment literal (sha256:${matchedHash}...)"
                }
            }
        }

        if (hits.isNotEmpty()) {
            hits.sorted().forEach { logger.error(it) }
            throw GradleException("${hits.size} line(s) hold deployment-specific values. Move them to deploy.yaml, the data repo or device settings (spec §0).")
        }
        logger.lifecycle("literalCheck: ${tracked.size} files clean")
    }
}
