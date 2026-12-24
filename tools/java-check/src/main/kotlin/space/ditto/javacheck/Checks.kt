package space.ditto.javacheck

import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.UUID

class CheckResult(val name: String, val passed: Boolean, val detail: String)

/** Java's version as one number: 8 for "1.8", 25 for "25". */
val javaVersion: Int =
    System.getProperty("java.specification.version").removePrefix("1.").substringBefore('.').toInt()

val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

fun runChecks(tray: Tray): List<CheckResult> = listOf(
    check("Java starts") {
        "Java ${System.getProperty("java.version")} (${System.getProperty("java.vendor")}), ${System.getProperty("java.home")}"
    },
    check("Tray icon") {
        tray.show()
        "Added to the notification area."
    },
    check("Notification") {
        tray.notify("Notifications work on this PC.")
        "Sent. It passes if a notification from the Java test appeared."
    },
    check("Credential store", ::checkCredentialStore),
    check("Local web server", ::checkLocalServer),
)

fun report(results: List<CheckResult>): String = buildString {
    appendLine("dittoSPACE Java test")
    appendLine("${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
    for (result in results) {
        appendLine("${if (result.passed) "OK  " else "FAIL"} ${result.name}: ${result.detail}")
    }
}

// Throwable, because a missing class or native function arrives as an Error, and one check must not stop the rest.
private fun check(name: String, body: () -> String): CheckResult =
    try {
        CheckResult(name, true, body())
    } catch (e: Throwable) {
        CheckResult(name, false, e.message ?: e.javaClass.name)
    }

private fun checkCredentialStore(): String {
    check(isWindows) { "This check is for Windows only." }
    check(javaVersion >= 22) { "Needs Java 22 or newer, and this is Java $javaVersion." }
    val target = "dittoSPACE Java test ${UUID.randomUUID()}"
    val secret = UUID.randomUUID().toString()
    CredentialStore().use { store ->
        store.write(target, secret)
        try {
            check(store.read(target) == secret) { "The value that came back is not the one that was saved." }
        } finally {
            store.delete(target)
        }
        check(store.read(target) == null) { "The test credential is still there after deleting it." }
    }
    return "Saved, read and deleted a test credential in Windows Credential Manager."
}

private fun checkLocalServer(): String {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val expected = UUID.randomUUID().toString()
    server.createContext("/") { exchange ->
        val body = expected.toByteArray()
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        @Suppress("DEPRECATION") // its replacement needs Java 20
        val url = URL("http", server.address.address.hostAddress, server.address.port, "/")
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        val answer = connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        check(answer == expected) { "The server gave a different answer than expected." }
    } finally {
        server.stop(0)
    }
    return "Started one on this PC only and got an answer from it."
}
