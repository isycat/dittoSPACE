package space.ditto.server.core

import space.ditto.server.core.git.parseCoreSecretsYaml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SecretsConfigTest {
    @Test
    fun parsesSecretsFileYamlWithBlockScalarPem() {
        val yaml = """
            owner_key: secret-owner
            data_app_id: 987654
            data_app_key_pem: |
              -----BEGIN RSA PRIVATE KEY-----
              MIIBOgIBAAJBALe+test
              -----END RSA PRIVATE KEY-----
            data_webhook_secret: hook-123
            events_app_id: 112233
            signing_key_pem: |
              -----BEGIN PRIVATE KEY-----
              MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgtest
              -----END PRIVATE KEY-----
        """.trimIndent()
        val parsed = parseCoreSecretsYaml(yaml)
        assertEquals(987654L, parsed.dataAppId)
        assertTrue(parsed.dataAppKeyPem.startsWith("-----BEGIN RSA PRIVATE KEY-----"))
        assertTrue(parsed.dataAppKeyPem.endsWith("-----END RSA PRIVATE KEY-----"))
        assertEquals("hook-123", parsed.dataWebhookSecret)
        assertEquals(112233L, parsed.eventsAppId)
        assertTrue(parsed.signingKeyPem.startsWith("-----BEGIN PRIVATE KEY-----"))
        assertTrue(parsed.signingKeyPem.endsWith("-----END PRIVATE KEY-----"))
    }
}
