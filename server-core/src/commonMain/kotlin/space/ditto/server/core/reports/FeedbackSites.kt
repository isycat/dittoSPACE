package space.ditto.server.core.reports

/**
 * The sites whose web apps can hand feedback in: each of [addresses], and everything under it. Never what is above it:
 * on a shared domain, such as `my-site.web.app`, that would be everybody's.
 *
 * [addresses] come from the settings, never from a request. They are domains, with or without `https://` and a path.
 */
class FeedbackSites(addresses: List<String> = emptyList()) {
    private val hosts = addresses
        .map { it.trim().lowercase().substringAfter("://").substringBefore('/').substringBefore(':').removePrefix("*.") }
        .filter { it == LOCALHOST || DOMAIN_RE.matches(it) }
        .toSet()

    /** Whether a browser's `Origin` header names one of the sites. Only https counts, except on localhost. */
    fun allow(origin: String): Boolean {
        val (scheme, host) = ORIGIN_RE.matchEntire(origin)?.destructured ?: return false
        if (host == LOCALHOST) return LOCALHOST in hosts
        return scheme == "https" && hosts.any { it != LOCALHOST && (host == it || host.endsWith(".$it")) }
    }

    private companion object {
        const val LOCALHOST = "localhost"
        val DOMAIN_RE = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$")
        val ORIGIN_RE = Regex("^(https?)://([a-z0-9.-]+)(?::[0-9]{1,5})?$")
    }
}
