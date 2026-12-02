package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/** How the command reads its sign-in settings and proves itself to Zitadel, with no Zitadel. Every key here is made for the test and thrown away. */
class SignInSettingsTest {

    companion object {
        /** A complete set of the settings, as a developer machine has them. */
        val complete = mapOf(
            SignInSettings.API_URL to "http://localhost:8181",
            SignInSettings.AUDIENCE to "http://login.nitasi.localhost:8180",
            SignInSettings.SYSTEM_USER to "nitasi-setup",
            SignInSettings.SYSTEM_KEY_FILE to "/nowhere/nitasi-setup.pem",
            SignInSettings.SIGN_IN_ORIGIN to "http://{host}:8180",
            SignInSettings.TENANT_ORIGIN to "http://{host}:8080",
            SignInSettings.KEYS_DIRECTORY to "/nowhere/sign-in-keys",
        )

        private val keys: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }

        private fun pem(label: String, der: ByteArray) =
            "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $label-----\n"
    }

    private fun with(vararg changes: Pair<String, String?>): (String) -> String? = (complete + changes)::get

    @Test
    fun `an origin is written with the host left open, and a port only where one is needed`() {
        assertThat(OriginForm.parse("X", "https://{host}").of("demo.login.nitasi.sa")).isEqualTo("https://demo.login.nitasi.sa")
        assertThat(OriginForm.parse("X", "http://{host}:8180").of("demo.login.nitasi.localhost")).isEqualTo("http://demo.login.nitasi.localhost:8180")
        listOf("https://login.nitasi.sa", "https://{host}/", "https://{host}/path", "ftp://{host}", "https://{host}:0", "https://{host}:65536", "https://x.{host}", "{host}").forEach {
            assertThatThrownBy { OriginForm.parse("NITASI_SIGN_IN_ORIGIN", it) }.describedAs(it).hasMessageContaining("NITASI_SIGN_IN_ORIGIN")
        }
    }

    @Test
    fun `every setting must be there, and each is checked`() {
        val read = SignInSettings.from(complete::get)
        assertThat(read.apiUrl.toString()).isEqualTo("http://localhost:8181")
        assertThat(read.systemUser).isEqualTo("nitasi-setup")
        assertThat(read.tenantOrigin.of("a.nitasi.test")).isEqualTo("http://a.nitasi.test:8080")

        complete.keys.forEach { name ->
            assertThatThrownBy { SignInSettings.from(with(name to null)) }.describedAs(name).hasMessageContaining("$name is not set")
            assertThatThrownBy { SignInSettings.from(with(name to "  ")) }.describedAs(name).hasMessageContaining("$name is not set")
        }
        listOf("zitadel:8080", "http://zitadel:8080/admin", "http://zitadel:8080?x=1", "file:///x").forEach {
            assertThatThrownBy { SignInSettings.from(with(SignInSettings.API_URL to it)) }.describedAs(it).hasMessageContaining(SignInSettings.API_URL)
        }
        listOf("login.nitasi.sa", "https://login.nitasi.sa/", "https://Login.nitasi.sa").forEach {
            assertThatThrownBy { SignInSettings.from(with(SignInSettings.AUDIENCE to it)) }.describedAs(it).hasMessageContaining(SignInSettings.AUDIENCE)
        }
        assertThatThrownBy { SignInSettings.from(with(SignInSettings.SYSTEM_USER to "Nitasi Setup")) }.hasMessageContaining(SignInSettings.SYSTEM_USER)
    }

    @Test
    fun `the system key is read from PKCS#8 only, and a message never shows the file's content`() {
        val pkcs8 = pem("PRIVATE KEY", keys.private.encoded)
        assertThat(Pem.privateKey(pkcs8, "key.pem").encoded).isEqualTo(keys.private.encoded)

        // The same key in the older form that some tools write.
        val pkcs1 = pem("RSA PRIVATE KEY", keys.private.encoded)
        assertThatThrownBy { Pem.privateKey(pkcs1, "key.pem") }
            .hasMessageContaining("key.pem does not hold a private key in PKCS#8 PEM form")
            .satisfies({ assertThat(it.message).doesNotContain(pkcs1.lines()[1]) })
    }

    @Test
    fun `the command's token for the System API is signed with its key and names its user and Zitadel, for five minutes`(@TempDir directory: Path) {
        val keyFile = Files.writeString(directory.resolve("nitasi-setup.pem"), pem("PRIVATE KEY", keys.private.encoded))
        val settings = SignInSettings.from(with(SignInSettings.SYSTEM_KEY_FILE to keyFile.toString()))
        val now = Instant.parse("2026-12-02T10:00:00Z")

        val token = Zitadel(settings, Clock.fixed(now, ZoneOffset.UTC)).systemToken()

        val (header, payload, signature) = token.split('.')
        val decode = Base64.getUrlDecoder()
        val json = JsonMapper.builder().build()
        assertThat(json.readTree(decode.decode(header)).path("alg").asString()).isEqualTo("RS256")
        val claims = json.readTree(decode.decode(payload))
        assertThat(claims.path("iss").asString()).isEqualTo("nitasi-setup")
        assertThat(claims.path("sub").asString()).isEqualTo("nitasi-setup")
        assertThat(claims.path("aud").asString()).isEqualTo("http://login.nitasi.localhost:8180")
        assertThat(claims.path("iat").asLong()).isEqualTo(now.epochSecond)
        assertThat(claims.path("exp").asLong()).isEqualTo(now.epochSecond + 300)
        val verified = Signature.getInstance("SHA256withRSA").run {
            initVerify(keys.public)
            update("$header.$payload".toByteArray())
            verify(decode.decode(signature))
        }
        assertThat(verified).isTrue()
    }
}
