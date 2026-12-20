package space.ditto.server.core.git

/**
 * Core secrets parsed from `DS_SECRETS_FILE` (the same Secret Manager YAML
 * mounted in Cloud Run for the Go backend, so cutover requires zero secret changes).
 */
data class CoreSecrets(
    val dataAppId: Long = 0L,
    val dataAppKeyPem: String = "",
    val dataWebhookSecret: String = "",
    val eventsAppId: Long = 0L,
    val eventsAppKeyPem: String = "",
    val eventsWebhookSecret: String = "",
    val signingKeyPem: String = "",
)

/**
 * Parses top-level scalar and block-scalar (`|` / `|-` / `|+`) fields from
 * `DS_SECRETS_FILE` YAML cleanly without JVM dependencies.
 */
fun parseCoreSecretsYaml(yaml: String): CoreSecrets {
    val map = mutableMapOf<String, String>()
    val lines = yaml.lines()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith('#')) {
            i++
            continue
        }
        val colon = line.indexOf(':')
        if (colon <= 0 || line[0].isWhitespace()) {
            i++
            continue
        }
        val key = line.substring(0, colon).trim()
        val rest = line.substring(colon + 1).trim()
        if (rest == "|" || rest == "|-" || rest == "|+") {
            val block = StringBuilder()
            i++
            var indent = -1
            while (i < lines.size) {
                val bl = lines[i]
                if (bl.isNotBlank() && !bl[0].isWhitespace()) break
                if (bl.isBlank()) {
                    block.append('\n')
                } else {
                    if (indent < 0) indent = bl.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                    val stripped = if (bl.length >= indent) bl.substring(indent) else bl.trimStart()
                    block.append(stripped).append('\n')
                }
                i++
            }
            map[key] = block.toString().trimEnd('\n')
        } else {
            val unquoted = when {
                rest.length >= 2 && rest.startsWith('"') && rest.endsWith('"') ->
                    rest.substring(1, rest.length - 1).replace("\\n", "\n")
                rest.length >= 2 && rest.startsWith('\'') && rest.endsWith('\'') ->
                    rest.substring(1, rest.length - 1)
                else -> rest
            }
            map[key] = unquoted
            i++
        }
    }
    return CoreSecrets(
        dataAppId = map["data_app_id"]?.toLongOrNull() ?: 0L,
        dataAppKeyPem = map["data_app_key_pem"].orEmpty(),
        dataWebhookSecret = map["data_webhook_secret"].orEmpty(),
        eventsAppId = map["events_app_id"]?.toLongOrNull() ?: 0L,
        eventsAppKeyPem = map["events_app_key_pem"].orEmpty(),
        eventsWebhookSecret = map["events_webhook_secret"].orEmpty(),
        signingKeyPem = map["signing_key_pem"].orEmpty(),
    )
}
