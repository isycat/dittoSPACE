package space.ditto.core

/** A chat command about subscriptions, read from what someone typed. */
sealed interface SubscriptionCommand {
    data class Subscribe(
        val source: String,
        val packageId: String,
        val snapshots: Boolean = false,
        /** `owners`, `all` or a member id; empty mentions nobody. */
        val mention: String = "",
    ) : SubscriptionCommand

    /** [source] is empty when it was not typed. */
    data class Unsubscribe(val packageId: String, val source: String = "") : SubscriptionCommand
    data object Show : SubscriptionCommand

    /** It is one of these commands, but it cannot run. */
    data class Invalid(val reason: String) : SubscriptionCommand
}

/**
 * `/subscribe <source> <group:package> [snapshots=true|false] [mention=false|@owners|@all|@member]`,
 * `/unsubscribe [source] <group:package>` and `/subscriptions`: reading them, and suggestions while typing.
 */
object SubscriptionCommands {
    const val SUBSCRIBE = "/subscribe"
    const val UNSUBSCRIBE = "/unsubscribe"
    const val SUBSCRIPTIONS = "/subscriptions"

    private val PACKAGE = Regex("[A-Za-z0-9._-]{1,150}:[A-Za-z0-9._-]{1,150}")

    fun isPackageId(text: String): Boolean = PACKAGE.matches(text)

    /** Null when [text] is an ordinary message. */
    fun parse(text: String): SubscriptionCommand? {
        val words = text.trim().split(WHITESPACE)
        return when (words.first()) {
            SUBSCRIBE -> parseSubscribe(words.drop(1))
            UNSUBSCRIBE -> when {
                words.size !in 2..3 -> SubscriptionCommand.Invalid("Use $UNSUBSCRIBE group:package")
                else -> SubscriptionCommand.Unsubscribe(words.last(), if (words.size == 3) words[1] else "")
            }
            SUBSCRIPTIONS -> SubscriptionCommand.Show
            else -> null
        }
    }

    private fun parseSubscribe(args: List<String>): SubscriptionCommand {
        if (args.size < 2 || '=' in args[0] || !isPackageId(args[1])) {
            return SubscriptionCommand.Invalid("Use $SUBSCRIBE source group:package")
        }
        var snapshots = false
        var mention = ""
        for (option in args.drop(2)) {
            val value = option.substringAfter('=', "")
            when (option.substringBefore('=')) {
                "snapshots" -> snapshots = value.toBooleanStrictOrNull()
                    ?: return SubscriptionCommand.Invalid("snapshots is true or false")
                "mention" -> mention = when {
                    value == "false" -> ""
                    value.length > 1 && value.startsWith('@') -> value.drop(1)
                    else -> return SubscriptionCommand.Invalid("mention is false, @owners, @all or @name")
                }
                else -> return SubscriptionCommand.Invalid("$option is not an option. Use snapshots= or mention=")
            }
        }
        return SubscriptionCommand.Subscribe(args[0], args[1], snapshots, mention)
    }

    data class Source(val name: String, val description: String, val packages: List<Package> = emptyList())
    data class Package(val id: String, val latest: String)
    data class Followed(val source: String, val packageId: String)
    data class Person(val id: String, val label: String)

    /** Choosing it replaces the word being typed with [insert]. */
    data class Suggestion(val insert: String, val name: String, val note: String)
    data class Suggestions(val heading: String, val word: String, val list: List<Suggestion>)

    /** What could come next in [text], or null when it is not one of these commands. */
    fun suggest(
        text: String,
        sources: List<Source>,
        followed: List<Followed>,
        people: List<Person>,
        max: Int = 8,
    ): Suggestions? {
        if (!text.startsWith('/') || '\n' in text) return null
        val words = text.split(' ')
        val word = words.last()
        val (heading, all) = when {
            words.size == 1 -> "Commands" to COMMANDS.filter { it.name.startsWith(word) }
            words[0] == UNSUBSCRIBE && words.size == 2 -> "Followed here" to followed
                .filter { word in it.packageId }
                .map { f ->
                    val sameName = followed.count { it.packageId == f.packageId } > 1
                    Suggestion(if (sameName) "${f.source} ${f.packageId}" else f.packageId, f.packageId, f.source)
                }
            words[0] != SUBSCRIBE -> return null
            words.size == 2 -> "Source" to sources
                .filter { it.name.contains(word, ignoreCase = true) }
                .map { Suggestion(it.name + " ", it.name, it.description) }
            words.size == 3 -> {
                val seen = sources.firstOrNull { it.name == words[1] }?.packages.orEmpty()
                    .filter { it.id.contains(word, ignoreCase = true) }
                    .map { Suggestion(it.id + " ", it.id, if (it.latest.isEmpty()) "" else "Latest ${it.latest}") }
                "Packages seen from ${words[1]}" to when {
                    seen.isNotEmpty() -> seen
                    isPackageId(word) -> listOf(Suggestion("$word ", word, "Not seen yet. You can still follow it."))
                    else -> emptyList()
                }
            }
            word.startsWith("mention=") -> "Who to mention" to (
                listOf(
                    Suggestion("mention=false ", "mention=false", "Nobody (default)"),
                    Suggestion("mention=@owners ", "mention=@owners", "Channel owners"),
                    Suggestion("mention=@all ", "mention=@all", "Everyone in this channel"),
                ) + people.map { Suggestion("mention=@${it.id} ", "mention=@${it.id}", it.label) }
                ).filter { it.name.startsWith(word) && it.name != word }
            word.startsWith("snapshots=") -> "Snapshots" to listOf(
                Suggestion("snapshots=false ", "snapshots=false", "Releases only (default)"),
                Suggestion("snapshots=true ", "snapshots=true", "Snapshots too"),
            ).filter { it.name.startsWith(word) && it.name != word }
            else -> "Options" to listOf(
                Suggestion("snapshots=", "snapshots=", "Post snapshots too? Default: false"),
                Suggestion("mention=", "mention=", "Mention someone? Default: false"),
            ).filter { o -> o.name.startsWith(word) && words.subList(3, words.size - 1).none { it.startsWith(o.name) } }
        }
        return Suggestions(heading, word, all.take(max))
    }

    /** True when Enter sends [text] although more options could follow. */
    fun isComplete(text: String): Boolean = text.endsWith(' ') && parse(text) is SubscriptionCommand.Subscribe

    private val WHITESPACE = Regex("\\s+")
    private val COMMANDS = listOf(
        Suggestion("$SUBSCRIBE ", SUBSCRIBE, "Post new versions of a package here"),
        Suggestion("$UNSUBSCRIBE ", UNSUBSCRIBE, "Stop following a package"),
        Suggestion(SUBSCRIPTIONS, SUBSCRIPTIONS, "List what this channel follows"),
    )
}
