package space.ditto.server.core.profile

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the privacy notice of this server has to say besides what is the same everywhere. */
data class PrivacyFacts(
    /** Who runs this server and how to reach them. Left out of the notice when it is empty. */
    val contact: String = "",
    /** Accounts and messages are in Google's Firestore. */
    val googleCloud: Boolean = false,
    /** Items and wiki pages are in a repository on GitHub. */
    val github: Boolean = false,
    /** Robots can be connected. */
    val robots: Boolean = false,
    /** A vault on somebody's own computer, without sign-in. */
    val local: Boolean = false,
)

/**
 * What the website shows at `/privacy`, to people who haven't signed in too. Every sentence says what the code does: change it
 * together with what is stored, who can read it and how long it is kept.
 */
internal fun privacyNotice(facts: PrivacyFacts): JsonObject {
    val sections = if (facts.local) localSections else hostedSections(facts)
    return buildJsonObject {
        put("sections", buildJsonArray {
            for ((title, text) in sections) {
                add(buildJsonObject {
                    put("title", title)
                    put("text", buildJsonArray { text.forEach { add(JsonPrimitive(it)) } })
                })
            }
        })
    }
}

private val localSections = listOf(
    "What is stored" to listOf(
        "This is a local vault. Items, messages, wiki pages, your name and your picture are files in the vault's directory on this computer. There is no account and no sign-in.",
        "Your browser saves display settings, such as the theme and hidden columns.",
    ),
    "How long it is kept" to listOf("Until you delete the files."),
)

private fun hostedSections(facts: PrivacyFacts): List<Pair<String, List<String>>> = listOfNotNull(
    facts.contact.takeIf { it.isNotBlank() }?.let { "Who runs this" to listOf(it) },
    "What is stored" to listOf(
        "Your account: handle, name, role, and the Google email or GitHub user id that you sign in with.",
        "If the owners let anyone sign in, your first sign-in makes an account for you, with a random handle and the name from your Google or GitHub account. To limit how many accounts are made, the server remembers your network address in memory for up to a day and doesn't save it.",
        "Your profile: status, picture, and how far you have read in each channel.",
        "What you write and upload: items, comments, reactions, messages, wiki pages and files, under your handle.",
        "Sign-in goes through Firebase Authentication, a Google service. It keeps its own record of your sign-in, with your email and name.",
        "Feedback sent from an app without signing in is stored without a name. To limit how often somebody can send, the server remembers their network address in memory for up to a day and doesn't save it.",
    ),
    "Who sees it" to listOfNotNull(
        "People here see your name, handle, role, status and picture, and what you write in the projects and channels they can open. Visitors don't see other visitors' names and pictures, only the handle on what they wrote.",
        "Owners, and others who may manage people, can also see and change how you sign in. That is written to a log which only owners can read. The log also says who added, removed, restored or deleted somebody, who got an account by signing in, and who downloaded their own data. It holds handles and times, never the details themselves.",
        "Anybody on the internet can read what the owners put on the public site: a project's name, icon and description, its roadmap, its public wiki pages, and the items that were made public. Those items show no comments and no names, but the texts are shown as they were written. A public roadmap can also be shown as a picture on other sites.",
        "Google processes your sign-in.".takeIf { !facts.googleCloud },
        "Google processes your sign-in, and hosts the database with accounts, profiles and messages.".takeIf { facts.googleCloud },
        "GitHub hosts the repository with items, comments and wiki pages. They name people by handle. An account that was set up in that repository, such as the first owner's, is stored there with its email.".takeIf { facts.github },
        "Robots can be connected here. They read the projects and channels they have access to, and the company behind a robot's AI processes what it reads.".takeIf { facts.robots },
    ),
    "Cookies and your browser" to listOf(
        "One cookie, __session, keeps you signed in for up to 14 days.",
        "Your browser also saves your sign-in, and settings such as the theme, hidden columns and filters.",
        "There are no advertising or analytics cookies.",
    ),
    "How long it is kept" to listOfNotNull(
        "Your account and profile: until you or an owner deletes the account. If you are only removed, you can't sign in any more, but can be restored for 30 days. After that the server deletes both by itself, within a day of the next time it is used.",
        "What you wrote: until it is deleted. It stays under your handle when your account is deleted, and nobody else can get that handle.",
        "What is taken off the public site is gone there within minutes. Copies that others made, such as search engines or GitHub's copy of a picture, are not ours to delete.",
        "Deleted or changed items and wiki pages stay in the history of the repository on GitHub.".takeIf { facts.github },
        "The record at Firebase Authentication stays when your account here is deleted, because other apps can use the same one.",
        "The log of who opened or changed sign-in details: 12 months, and then until the end of that month.",
        "What was sent to wake a robot, with a copy of the message: 30 days, and then until the server next starts. The newest one stays until there is a newer one.".takeIf { facts.robots },
        "Google keeps a log of requests to this server, which can hold network addresses. The settings of the Google Cloud project decide for how long.".takeIf { facts.googleCloud },
    ),
    "What you can do" to listOf(
        "In your profile, under Data & privacy, you can download a copy of your account, profile, messages, items and comments, and delete your account. The last owner, and accounts set up in the server's configuration, can't be deleted there.",
        "You can change your name, status and picture in your profile.",
        "For anything else, ask an owner. You can also complain to your data protection authority.",
    ),
)
