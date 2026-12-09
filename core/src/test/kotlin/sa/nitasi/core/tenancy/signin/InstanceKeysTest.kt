package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.core.tenancy.signin.TestInstance.Companion.keyListOf
import java.time.Instant

/** Reading an instance's key list, with keys that the test makes and throws away (docs/sign-in.md, "The check of a sign-in"). */
class InstanceKeysTest {

    private val atA = SignInCell.instanceOf(ADDRESS_A)
    private val current = SignInCell.zitadelA
    private val next = SignInCell.zitadelB

    @Test
    fun `a key list is read as Zitadel writes it, and says which instance gave it`() {
        // Zitadel lists two keys: the one it signs with and the one that comes next.
        val keys = InstanceKeys.read(atA, keyListOf(current.listedKey(), next.listedKey()))

        assertThat(keys.issuer).isEqualTo(atA.issuer)
        assertThat(keys.ids).containsExactly(current.keyId, next.keyId)
        assertThat(keys.key(current.keyId)).isEqualTo(current.keys.public)
        assertThat(keys.key(next.keyId)).isEqualTo(next.keys.public)
        assertThat(keys.key("402155165764870000")).isNull()

        // "use" and "alg" are optional in a key list.
        val bare = InstanceKeys.read(atA, keyListOf(current.listedKey("use" to null, "alg" to null)))
        assertThat(bare.key(current.keyId)).isEqualTo(current.keys.public)
    }

    @Test
    fun `a key that may not sign a token for the core is left out`() {
        val good = current.listedKey()
        val leftOut = listOf(
            next.listedKey("use" to "enc"),
            next.listedKey("use" to listOf("sig")),
            next.listedKey("alg" to "RS512"),
            next.listedKey("alg" to "HS256"),
            next.listedKey("alg" to "none"),
            next.listedKey("kty" to "EC"),
            next.listedKey("kty" to "oct"),
            next.listedKey("kty" to null),
            next.listedKey("kid" to null),
            next.listedKey("kid" to ""),
            next.listedKey("kid" to 7),
            next.listedKey("kid" to "k".repeat(201)),
            next.listedKey("n" to null),
            next.listedKey("e" to null),
            next.listedKey("n" to "not base64url!"),
            next.listedKey("e" to "AQAB=="),
            // A public exponent of 1 or 3.
            next.listedKey("e" to "AQ"),
            next.listedKey("e" to "Aw"),
            // Longer than any key in use: 8,808 bits. Checking a signature with it would only cost time.
            next.listedKey("n" to base64Url(ByteArray(1101) { 0xFF.toByte() })),
        )
        leftOut.forEach { key ->
            val keys = InstanceKeys.read(atA, keyListOf(good, key))
            assertThat(keys.ids).describedAs("%s", key - "n").containsExactly(current.keyId)
        }
        assertThat(InstanceKeys.read(atA, json.writeValueAsBytes(mapOf("keys" to listOf(good, "text", 7, listOf(good))))).ids).containsExactly(current.keyId)
    }

    @Test
    fun `a key too short to trust is left out, so a token signed with it finds no key`() {
        val now = Instant.parse("2026-12-02T09:00:00Z")
        val short = TestInstance("402155165764879999", bits = 1024)
        val keys = InstanceKeys.read(atA, keyListOf(current.listedKey(), short.listedKey()))
        assertThat(keys.ids).containsExactly(current.keyId)

        val nonce = "made-up-nonce-0123456789-made-up"
        val claims = mapOf(
            "iss" to atA.issuer, "sub" to "348213051230990500", "aud" to atA.clientId, "iat" to now.epochSecond, "exp" to now.epochSecond + 300,
            "auth_time" to now.epochSecond, "nonce" to nonce, "amr" to listOf("user", "mfa"), "sid" to "348213051230990600",
        )
        assertThat(CheckedToken.atCallback(short.token(claims), atA, keys, nonce, now, now)).isEqualTo(TokenAnswer.Refused(TokenAnswer.Why.UNKNOWN_KEY))
        assertThat(CheckedToken.atCallback(current.token(claims), atA, keys, nonce, now, now)).isInstanceOf(TokenAnswer.Counts::class.java)
    }

    @Test
    fun `what is not a key list, or holds no key for the core, is refused as a whole`() {
        val good = current.listedKey()
        val refused = mapOf(
            "".toByteArray() to "not a key list",
            "not json".toByteArray() to "not a key list",
            "[]".toByteArray() to "not a key list",
            "{}".toByteArray() to "not a key list",
            """{"keys":{}}""".toByteArray() to "not a key list",
            """{"keys":"x"}""".toByteArray() to "not a key list",
            // A name written twice.
            """{"keys":[],"keys":[${json.writeValueAsString(good)}]}""".toByteArray() to "not a key list",
            """{"keys":[${json.writeValueAsString(good).replaceFirst("{", """{"kty":"RSA",""")}]}""".toByteArray() to "not a key list",
            // In an encoding other than UTF-8.
            keyListOf(good).toString(Charsets.UTF_8).toByteArray(Charsets.UTF_16BE) to "not a key list",
            keyListOf() to "no key that the core accepts",
            keyListOf(next.listedKey("use" to "enc")) to "no key that the core accepts",
            // Two keys under one name: nothing says which one signs.
            keyListOf(good, next.listedKey("kid" to current.keyId)) to "names two keys alike",
            keyListOf(good, good) to "names two keys alike",
            json.writeValueAsBytes(mapOf("keys" to listOf(good), "padding" to "x".repeat(InstanceKeys.LARGEST_DOCUMENT_BYTES))) to "longer than",
        )
        refused.forEach { (document, reason) ->
            assertThatThrownBy { InstanceKeys.read(atA, document) }
                .describedAs(reason)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining(reason)
                .hasMessageContaining(atA.issuer)
                // The message never repeats what the instance answered.
                .satisfies({ assertThat(it.message).doesNotContain(good["n"] as String) })
        }
    }
}
