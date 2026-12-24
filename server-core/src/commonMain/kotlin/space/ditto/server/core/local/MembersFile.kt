package space.ditto.server.core.local

import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.parseMembersYaml

/** Edits to the text of `config/members.yaml` that leave the rest of it, comments too, as it was. */
internal object MembersFile {
    private val ID_LINE = Regex("""^(\s*(?:-\s+)?id:\s*)(["']?)([^"'#\s]+)\2(\s*(?:#.*)?)$""")
    private val ENTRY = Regex("""^(\s*)-(\s.*)?$""")

    fun add(yaml: String, member: Member): String {
        val lines = yaml.trimEnd().lines().filterNot { it.isEmpty() && yaml.isBlank() }.toMutableList()
        val indent = lines.firstNotNullOfOrNull { ENTRY.matchEntire(it)?.groupValues?.get(1) } ?: "  "
        val header = lines.indexOfFirst { it.trimEnd().removeSuffix("[]").trimEnd() == "members:" }
        if (header >= 0) lines[header] = "members:" else if (parseMembersYaml(yaml).isEmpty()) lines += "members:"
        lines += "$indent- id: ${member.id}"
        if (member.name.isNotBlank()) lines += "$indent  name: ${member.name}"
        lines += "$indent  role: ${member.role}"
        return lines.joinToString("\n", postfix = "\n")
    }

    fun rename(yaml: String, from: String, to: String): String {
        var done = false
        return yaml.split('\n').joinToString("\n") { line ->
            val match = ID_LINE.matchEntire(line.removeSuffix("\r"))
            if (done || match == null || match.groupValues[3] != from) return@joinToString line
            done = true
            match.groupValues[1] + to + match.groupValues[4] + if (line.endsWith('\r')) "\r" else ""
        }
    }

    fun remove(yaml: String, id: String): String {
        val lines = yaml.split('\n')
        val starts = lines.indices.filter { ENTRY.matches(lines[it].removeSuffix("\r")) && lines[it].takeWhile(Char::isWhitespace).length <= 2 }
        for ((n, start) in starts.withIndex()) {
            val end = starts.getOrNull(n + 1) ?: lines.size
            val isIt = (start until end).any { ID_LINE.matchEntire(lines[it].removeSuffix("\r"))?.groupValues?.get(3) == id }
            if (isIt) return (lines.take(start) + lines.drop(end)).joinToString("\n").trimEnd() + "\n"
        }
        return yaml
    }
}
