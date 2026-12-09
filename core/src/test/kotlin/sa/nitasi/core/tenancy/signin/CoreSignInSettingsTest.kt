package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64

/** The settings of sign-in at the core: none has a default, and a session key is 32 random bytes (docs/sign-in.md, step 5). */
class CoreSignInSettingsTest {

    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val other = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })

    private val complete = mapOf(
        "NITASI_ZITADEL_API_URL" to "http://zitadel:8080",
        "NITASI_SIGN_IN_ORIGIN" to "https://{host}",
        "NITASI_TENANT_ORIGIN" to "https://{host}",
        "NITASI_SIGN_IN_KEYS_DIR" to "/secrets/sign-in",
        "NITASI_SESSION_KEY" to key,
    )

    private fun read(settings: Map<String, String?>) = CoreSignInSettings.from { settings[it] }

    @Test
    fun `a core without any one of its settings does not start, and the message names the setting, never a value`() {
        complete.keys.forEach { name ->
            assertThatThrownBy { read(complete - name) }.describedAs(name).isInstanceOf(IllegalArgumentException::class.java).hasMessageStartingWith("$name is not set")
            assertThatThrownBy { read(complete + (name to "  ")) }.describedAs(name).hasMessageStartingWith("$name is not set")
        }
        val settings = read(complete)
        assertThat(settings.tenantOrigin.secure).isTrue()
        assertThat(settings.toString()).doesNotContain(key)
    }

    @Test
    fun `Zitadel is an address with no path`() {
        listOf("zitadel:8080", "ftp://zitadel", "http://zitadel:8080/x", "http://zitadel:8080?x=1", "http://").forEach { value ->
            assertThatThrownBy { read(complete + ("NITASI_ZITADEL_API_URL" to value)) }.describedAs(value).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(read(complete + ("NITASI_ZITADEL_API_URL" to "http://localhost:8181/")).zitadel.toString()).isEqualTo("http://localhost:8181/")
    }

    @Test
    fun `a session key is 32 random bytes in base64, and the one also accepted is another`() {
        listOf("not base64!", Base64.getEncoder().encodeToString(ByteArray(16)), Base64.getEncoder().encodeToString(ByteArray(33))).forEach { value ->
            assertThatThrownBy { read(complete + ("NITASI_SESSION_KEY" to value)) }.isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("NITASI_SESSION_KEY").hasMessageNotContaining(value)
        }
        assertThatThrownBy { read(complete + ("NITASI_SESSION_KEY_ALSO_ACCEPTED" to key)) }.hasMessageContaining("the same key")
        assertThatThrownBy { read(complete + ("NITASI_SESSION_KEY_ALSO_ACCEPTED" to "short")) }.hasMessageContaining("NITASI_SESSION_KEY_ALSO_ACCEPTED")

        // While the key is changed, a cookie sealed with either opens.
        val before = Seal(read(complete).sessionKeys).sealUnderWay(byteArrayOf(1), "clinic-a.nitasi.test")
        val changing = Seal(read(complete + ("NITASI_SESSION_KEY" to other) + ("NITASI_SESSION_KEY_ALSO_ACCEPTED" to key)).sessionKeys)
        assertThat(changing.open(Seal.Purpose.SIGN_IN_UNDER_WAY, "clinic-a.nitasi.test", before)).isNotNull()
        assertThat(Seal(read(complete + ("NITASI_SESSION_KEY" to other)).sessionKeys).open(Seal.Purpose.SIGN_IN_UNDER_WAY, "clinic-a.nitasi.test", before)).isNull()
    }
}
