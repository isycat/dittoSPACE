package space.ditto.server.core.auth

import kotlinx.serialization.Serializable

@Serializable
data class Member(
    val id: String,
    val name: String = "",
    val role: String = "member",
    val google: String = "",
    val githubId: Long = 0L,
    val github: String = "",
)

data class SignInInfo(
    val providers: List<String> = emptyList(),
    val email: String = "",
    val picture: String = "",
)

data class MemberPrincipal(
    val member: Member,
    val signIn: SignInInfo = SignInInfo(),
)

/**
 * Parses `config/members.yaml` into a list of [Member] records without pulling in
 * a heavy JVM YAML library. Supports standard YAML sequence-of-mappings format.
 */
fun parseMembersYaml(yaml: String): List<Member> {
    val members = mutableListOf<Member>()
    var current: MutableMap<String, String>? = null

    fun flush() {
        val m = current ?: return
        val id = m["id"].orEmpty().trim()
        if (id.isNotEmpty()) {
            members += Member(
                id = id,
                name = m["name"].orEmpty().trim(),
                role = m["role"].orEmpty().trim().ifEmpty { "member" },
                google = m["google"].orEmpty().trim(),
                githubId = m["github_id"]?.trim()?.toLongOrNull() ?: 0L,
                github = m["github"].orEmpty().trim(),
            )
        }
        current = null
    }

    for (rawLine in yaml.lineSequence()) {
        val noComment = stripYamlComment(rawLine)
        val trimmed = noComment.trim()
        if (trimmed.isEmpty() || trimmed == "members:" || trimmed == "members: []") continue

        if (trimmed.startsWith("- ")) {
            flush()
            current = mutableMapOf()
            val rest = trimmed.removePrefix("- ").trim()
            parseKeyValue(rest)?.let { (k, v) -> current!![k] = v }
        } else if (trimmed == "-") {
            flush()
            current = mutableMapOf()
        } else {
            val map = current ?: continue
            parseKeyValue(trimmed)?.let { (k, v) -> map[k] = v }
        }
    }
    flush()
    return members
}

private fun stripYamlComment(line: String): String {
    var inSingle = false
    var inDouble = false
    for (i in line.indices) {
        val c = line[i]
        when {
            c == '\'' && !inDouble -> inSingle = !inSingle
            c == '"' && !inSingle -> inDouble = !inDouble
            c == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace()) -> return line.substring(0, i)
        }
    }
    return line
}

private fun parseKeyValue(line: String): Pair<String, String>? {
    val colon = line.indexOf(':')
    if (colon <= 0) return null
    val key = line.substring(0, colon).trim()
    val rawVal = line.substring(colon + 1).trim()
    val unquoted = when {
        rawVal.length >= 2 && rawVal.startsWith('"') && rawVal.endsWith('"') ->
            rawVal.substring(1, rawVal.length - 1)
        rawVal.length >= 2 && rawVal.startsWith('\'') && rawVal.endsWith('\'') ->
            rawVal.substring(1, rawVal.length - 1)
        else -> rawVal
    }
    return key to unquoted
}
