package space.ditto.web

import kotlinx.browser.window

/** Set by `config.js` when this installation has more than one address, see `MainAddress` on the server. */
private val served: dynamic = window.asDynamic().DITTOSPACE_CONFIG
private val mainUrl: String? = served?.mainUrl as String?

/** On a page at an old address: opens the same page at the main one, and says so. The part after # goes along, which a server never sees. */
fun leaveOldAddress(): Boolean {
    val main = mainUrl ?: return false
    if ((served.oldHosts as Array<String>?)?.contains(window.location.host) != true) return false
    val here = window.location
    here.replace(main + stripBasePath(here.pathname) + here.search + here.hash)
    return true
}

/** The app path in [url] when it is a full address of this installation, main or old. Older texts are full of them. */
fun ownPath(url: String): String? {
    val main = mainUrl ?: return null
    val own = listOfNotNull(main, served.backendOrigin as String?).firstOrNull { url.startsWith("$it/") } ?: return null
    return url.removePrefix(own)
}

/** [url], or the same page at the main address when it starts with the old one. */
fun atMainAddress(url: String): String = ownPath(url)?.let { mainUrl + it } ?: url
