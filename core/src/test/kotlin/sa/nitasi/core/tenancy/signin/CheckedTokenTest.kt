package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_B
import sa.nitasi.core.tenancy.signin.SignInCell.OWN_ADDRESS_A
import sa.nitasi.core.tenancy.signin.TokenAnswer.Why
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The check of a sign-in, with no network (docs/sign-in.md, "Tests that prove it", step 4). Every
 * token is made here, with keys that the test makes and throws away, and each test breaks one rule
 * and nothing else, so that the reason for a refusal is the rule under test.
 */
class CheckedTokenTest {

    private val now: Instant = Instant.parse("2026-12-02T09:00:00Z")
    private val nonce = "made-up-nonce-0123456789-made-up"

    /** When the core sent the browser to sign in: before the token was issued, and before the person proved who they are. */
    private val began: Instant = now.minusSeconds(30)

    /** Clinic A's address, the instance it signs in at, and that instance's key list. */
    private val atA = SignInCell.instanceOf(ADDRESS_A)
    private val zitadelA = SignInCell.zitadelA
    private val keysOfA = InstanceKeys.read(atA, zitadelA.keyList())

    private val atB = SignInCell.instanceOf(ADDRESS_B)
    private val zitadelB = SignInCell.zitadelB

    private val account = "348213051230990500"
    private val instanceSession = "348213051230990600"

    /**
     * What Zitadel 4.21 writes into the ID token of a sign-in (read from its code): the
     * application and its project as audiences, the application as the one it was issued for,
     * the account, the instance's session, and the nonce. [changes] replace or, with null, remove one.
     */
    private fun claims(vararg changes: Pair<String, Any?>): Map<String, Any?> = linkedMapOf<String, Any?>(
        "iss" to atA.issuer,
        "sub" to account,
        "aud" to listOf(atA.clientId, "348213051230990300"),
        "exp" to now.epochSecond + 300,
        "iat" to now.epochSecond,
        "auth_time" to now.epochSecond - 20,
        "nonce" to nonce,
        "amr" to listOf("pwd", "otp", "mfa"),
        "azp" to atA.clientId,
        "client_id" to atA.clientId,
        "at_hash" to "made-up",
        "sid" to instanceSession,
    ).apply { putAll(changes) }

    private fun atCallback(token: String, instance: InstanceOfAddress = atA, keys: InstanceKeys = keysOfA, at: Instant = now, since: Instant = began) =
        CheckedToken.atCallback(token, instance, keys, nonce, minOf(since, at), at)

    private fun refusal(answer: TokenAnswer): Why? = (answer as? TokenAnswer.Refused)?.why

    private fun counted(answer: TokenAnswer): CheckedToken {
        assertThat(refusal(answer)).describedAs("the reason for a refusal").isNull()
        return (answer as TokenAnswer.Counts).token
    }

    @Test
    fun `a token that the instance of the address signed counts, and the tenant is the address's`() {
        val token = counted(atCallback(zitadelA.token(claims())))

        assertThat(token.passed).isEqualTo(CheckedToken.Check.CALLBACK)
        assertThat(token.tenant).isEqualTo(SignInCell.clinicA)
        assertThat(token.account).isEqualTo(account)
        assertThat(token.instanceSession).isEqualTo(instanceSession)
        assertThat(token.issuedAt).isEqualTo(now)
        assertThat(token.expiresAt).isEqualTo(now.plusSeconds(300))
    }

    @Test
    fun `no token names its tenant, so a claim that tries changes nothing`() {
        val token = counted(atCallback(zitadelA.token(claims("tenant" to SignInCell.clinicB.toString(), "urn:zitadel:iam:org:id" to "7"))))

        assertThat(token.tenant).isEqualTo(SignInCell.clinicA)
    }

    @Test
    fun `a key of another instance does not count`() {
        // Clinic B's instance signs a token that says everything clinic A's would say, even the
        // name of clinic A's key.
        val forged = zitadelB.token(claims(), header = mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT"))
        assertThat(refusal(atCallback(forged))).isEqualTo(Why.BAD_SIGNATURE)

        // The same under clinic B's own key name: clinic A's instance lists no such key.
        assertThat(refusal(atCallback(zitadelB.token(claims())))).isEqualTo(Why.UNKNOWN_KEY)

        // A true token of clinic B's instance, as that instance writes it, sent to clinic A's address.
        val ofB = zitadelB.token(claims("iss" to atB.issuer, "aud" to listOf(atB.clientId), "azp" to atB.clientId))
        assertThat(counted(CheckedToken.atCallback(ofB, atB, InstanceKeys.read(atB, zitadelB.keyList()), nonce, began, now)).tenant).isEqualTo(SignInCell.clinicB)
        assertThat(refusal(atCallback(ofB))).isEqualTo(Why.UNKNOWN_KEY)
    }

    @Test
    fun `a key list counts only for the instance it was read from`() {
        // Clinic B's key list, handed to the check for clinic A's address by mistake: the token
        // below would pass every other rule.
        val keysOfB = InstanceKeys.read(atB, zitadelB.keyList())
        val forged = zitadelB.token(claims())

        assertThat(refusal(atCallback(forged, keys = keysOfB))).isEqualTo(Why.KEYS_OF_ANOTHER_INSTANCE)

        // Clinic A's own second sign-in address is another issuer too, and its list is kept apart.
        val atOwnAddress = SignInCell.instanceOf(OWN_ADDRESS_A)
        val keysAtOwnAddress = InstanceKeys.read(atOwnAddress, zitadelA.keyList())
        assertThat(refusal(atCallback(zitadelA.token(claims()), keys = keysAtOwnAddress))).isEqualTo(Why.KEYS_OF_ANOTHER_INSTANCE)
    }

    @Test
    fun `a token must name the key that signed it, even when the instance lists one key only`() {
        assertThat(keysOfA.ids).containsExactly(zitadelA.keyId)
        // Rightly signed by that one key, and in every other way a token that counts.
        listOf<Any?>(null, "", 402155165764878343, listOf(zitadelA.keyId), "${zitadelA.keyId} ", zitadelA.keyId.dropLast(1)).forEach { name ->
            val header = mapOf("alg" to "RS256", "kid" to name, "typ" to "JWT")
            assertThat(refusal(atCallback(zitadelA.token(claims(), header)))).describedAs("kid %s", name).isEqualTo(Why.UNKNOWN_KEY)
        }
    }

    @Test
    fun `a key written into the token is never used`() {
        val header = mapOf(
            "alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT",
            "jwk" to zitadelB.listedKey("kid" to zitadelA.keyId),
            "jku" to "https://clinic-b.login.nitasi.test/oauth/v2/keys",
            "x5u" to "https://clinic-b.login.nitasi.test/cert.pem",
        )

        assertThat(refusal(atCallback(zitadelB.token(claims(), header)))).isEqualTo(Why.BAD_SIGNATURE)
    }

    @Test
    fun `the issuer is the instance of the address, character for character`() {
        val right = atA.issuer
        assertThat(right).isEqualTo("https://clinic-a.login.nitasi.test")
        val wrong = listOf(
            "$right/",
            "https://clinic-b.login.nitasi.test",
            "https://clinic-a.login.nitasi.tesu",
            "https://clinic-a.login.nitasi.tes",
            "https://Clinic-A.login.nitasi.test",
            "http://clinic-a.login.nitasi.test",
            "$right:443",
            "$right.",
            "$right.evil.example",
            "https://evil.example/$right",
            "$right/oauth/v2",
            "$right?x=1",
            "$right#x",
            " $right",
            "$right ",
            "clinic-a.login.nitasi.test",
            // Clinic A's own instance, reached at its other sign-in address: the same keys, another issuer.
            SignInCell.instanceOf(OWN_ADDRESS_A).issuer,
            "",
        )
        wrong.forEach { issuer ->
            assertThat(refusal(atCallback(zitadelA.token(claims("iss" to issuer))))).describedAs("issuer \"%s\"", issuer).isEqualTo(Why.WRONG_ISSUER)
        }
        // Not text at all, or not there.
        listOf<Any?>(listOf(right), mapOf("value" to right), 7, true, null).forEach { issuer ->
            assertThat(refusal(atCallback(zitadelA.token(claims("iss" to issuer))))).describedAs("issuer %s", issuer).isEqualTo(Why.WRONG_ISSUER)
        }
    }

    @Test
    fun `the same instance at its other sign-in address counts there, for the same tenant`() {
        val atOwnAddress = SignInCell.instanceOf(OWN_ADDRESS_A)
        val keys = InstanceKeys.read(atOwnAddress, zitadelA.keyList())

        val token = counted(CheckedToken.atCallback(zitadelA.token(claims("iss" to atOwnAddress.issuer)), atOwnAddress, keys, nonce, began, now))

        assertThat(token.tenant).isEqualTo(SignInCell.clinicA)
    }

    @Test
    fun `a token meant for another application does not count`() {
        val ours = atA.clientId
        val other = atB.clientId
        val wrong = listOf<Map<String, Any?>>(
            claims("aud" to other, "azp" to other),
            claims("aud" to listOf(other, "348213051230990300"), "azp" to other),
            // Lists the core's application, but was issued for another.
            claims("aud" to listOf(ours, other), "azp" to other),
            claims("aud" to ours, "azp" to other),
            // Several audiences and no word on which one it was issued for.
            claims("aud" to listOf(ours, other), "azp" to null),
            claims("aud" to null),
            claims("aud" to emptyList<String>()),
            claims("aud" to "$ours "),
            claims("aud" to ours.dropLast(1)),
            claims("aud" to "${ours}0"),
            claims("aud" to ours.toLong()),
            claims("aud" to listOf(ours, 7)),
            claims("aud" to mapOf(ours to true)),
            claims("azp" to listOf(ours)),
            claims("azp" to ""),
        )
        wrong.forEach { claims ->
            assertThat(refusal(atCallback(zitadelA.token(claims)))).describedAs("aud %s, azp %s", claims["aud"], claims["azp"]).isEqualTo(Why.WRONG_AUDIENCE)
        }

        // The ways of writing that a token is meant for the core's application alone.
        counted(atCallback(zitadelA.token(claims("aud" to ours, "azp" to null))))
        counted(atCallback(zitadelA.token(claims("aud" to listOf(ours), "azp" to null))))
        counted(atCallback(zitadelA.token(claims("aud" to ours))))
    }

    @Test
    fun `a token without the nonce that the core sent does not count`() {
        val wrong = listOf<Any?>(
            null, "", "another-nonce-of-the-same-length", nonce.dropLast(1), nonce + "a", nonce.uppercase(), " $nonce",
            listOf(nonce), mapOf("nonce" to nonce), 7,
        )
        wrong.forEach { carried ->
            assertThat(refusal(atCallback(zitadelA.token(claims("nonce" to carried))))).describedAs("nonce %s", carried).isEqualTo(Why.WRONG_NONCE)
        }
        // The core always sends one. A caller that has none to compare with has lost it.
        assertThatThrownBy { CheckedToken.atCallback(zitadelA.token(claims("nonce" to "")), atA, keysOfA, "", began, now) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a token issued before the core asked for it does not count, with a minute allowed between clocks`() {
        // At the callback, the core asked when it sent the browser to sign in.
        assertThat(refusal(atCallback(zitadelA.token(claims("iat" to began.epochSecond - 61, "exp" to now.epochSecond + 200))))).isEqualTo(Why.ISSUED_BEFORE_ASKED)
        counted(atCallback(zitadelA.token(claims("iat" to began.epochSecond - 60, "exp" to now.epochSecond + 200))))

        // At a re-check, when it sent the refresh token. The token of the sign-in is in date, and no answer.
        val session = Session.begin(counted(atCallback(zitadelA.token(claims()))), "refresh-token-1", now)
        val askedAt = now.plusSeconds(200)
        fun atRecheck(issued: Long) =
            CheckedToken.atRecheck(zitadelA.token(claims("iat" to issued, "exp" to askedAt.epochSecond + 240, "nonce" to null)), atA, keysOfA, session, askedAt, askedAt.plusSeconds(1))
        assertThat(refusal(atRecheck(askedAt.epochSecond - 61))).isEqualTo(Why.ISSUED_BEFORE_ASKED)
        counted(atRecheck(askedAt.epochSecond - 60))
        counted(atRecheck(askedAt.epochSecond))
        assertThat(refusal(atRecheck(now.epochSecond))).describedAs("the token of the sign-in itself").isEqualTo(Why.ISSUED_BEFORE_ASKED)
    }

    @Test
    fun `a sign-in counts only if the person proved who they are after it began`() {
        // Zitadel writes when the session of the instance last checked a factor (auth_time). A
        // browser that still has such a session comes back with the time of that check, asked nothing.
        val second = now.epochSecond
        listOf<Any?>(null, began.epochSecond - 61, began.epochSecond - 3600, second + 61, (second - 20).toString(), second - 20.5, -1, listOf(second - 20), true)
            .forEach { proved ->
                assertThat(refusal(atCallback(zitadelA.token(claims("auth_time" to proved))))).describedAs("auth_time %s", proved).isEqualTo(Why.NOT_PROVED_NOW)
            }
        listOf(began.epochSecond - 60, began.epochSecond, second, second + 60).forEach { proved ->
            counted(atCallback(zitadelA.token(claims("auth_time" to proved))))
        }

        // A re-check does not ask again: the tokens of a refresh repeat the time of the sign-in.
        val session = Session.begin(counted(atCallback(zitadelA.token(claims()))), "refresh-token-1", now)
        val later = now.plusSeconds(1800 - 60)
        counted(
            CheckedToken.atRecheck(
                zitadelA.token(claims("iat" to later.epochSecond, "exp" to later.epochSecond + 300, "auth_time" to began.epochSecond - 3600)),
                atA, keysOfA, session, later, later,
            ),
        )
    }

    @Test
    fun `a token out of date does not count, with a minute allowed between clocks`() {
        val second = now.epochSecond
        // Expired: the core's clock has reached the end and the minute after it.
        assertThat(refusal(atCallback(zitadelA.token(claims("exp" to second - 60, "iat" to second - 360))))).isEqualTo(Why.NOT_IN_DATE)
        assertThat(refusal(atCallback(zitadelA.token(claims("exp" to second - 3600, "iat" to second - 3900))))).isEqualTo(Why.NOT_IN_DATE)
        counted(atCallback(zitadelA.token(claims("exp" to second - 59, "iat" to second - 359)), since = now.minusSeconds(400)))

        // Issued in the future, beyond the minute.
        assertThat(refusal(atCallback(zitadelA.token(claims("iat" to second + 61, "exp" to second + 361))))).isEqualTo(Why.NOT_IN_DATE)
        counted(atCallback(zitadelA.token(claims("iat" to second + 60, "exp" to second + 360))))

        // Not valid yet.
        assertThat(refusal(atCallback(zitadelA.token(claims("nbf" to second + 61))))).isEqualTo(Why.NOT_IN_DATE)
        counted(atCallback(zitadelA.token(claims("nbf" to second + 60))))
        counted(atCallback(zitadelA.token(claims("nbf" to second - 5))))

        // A token that does not say, or says it in a way the core does not read, is not in date.
        // A number too large for any clock is refused like any other, and stops nothing.
        val tooLarge = BigInteger("99999999999999999999999")
        listOf("exp", "iat").forEach { name ->
            listOf<Any?>(null, (second + 300).toString(), second + 300.5, -1, Long.MAX_VALUE, tooLarge, tooLarge.negate(), listOf(second + 300), true).forEach { value ->
                assertThat(refusal(atCallback(zitadelA.token(claims(name to value))))).describedAs("%s %s", name, value).isEqualTo(Why.NOT_IN_DATE)
            }
        }
        listOf<Any?>((second - 5).toString(), second - 5.5, true).forEach { value ->
            assertThat(refusal(atCallback(zitadelA.token(claims("nbf" to value))))).describedAs("nbf %s", value).isEqualTo(Why.NOT_IN_DATE)
        }
    }

    @Test
    fun `a token that does not show two factors does not count`() {
        // What Zitadel 4.21 wrote for a session with no password at all, with a password alone and
        // with an authenticator code alone, when its sign-in pages' own key asked (seen in step 4).
        val oneFactorOrNone = listOf<Any?>(null, emptyList<String>(), listOf("pwd"), listOf("otp"), listOf("user"), listOf("pwd", "pwd"))
        // And what is not a list that holds the word.
        val notSaid = listOf<Any?>("mfa", listOf("MFA"), listOf("mfa "), listOf("pwd,mfa"), listOf(listOf("mfa")), mapOf("mfa" to true), mapOf("x" to "mfa"), 2, true)
        (oneFactorOrNone + notSaid).forEach { checked ->
            assertThat(refusal(atCallback(zitadelA.token(claims("amr" to checked))))).describedAs("amr %s", checked).isEqualTo(Why.NO_SECOND_FACTOR)
        }

        // A password with an authenticator code, a passkey, a password with a security key.
        listOf(listOf("pwd", "otp", "mfa"), listOf("user", "mfa"), listOf("pwd", "user", "mfa")).forEach { checked ->
            counted(atCallback(zitadelA.token(claims("amr" to checked))))
        }
    }

    @Test
    fun `a token that says it has no signature does not count`() {
        listOf("none", "None", "NONE", "nOnE").forEach { algorithm ->
            val unsigned = base64Url(json.writeValueAsString(mapOf("alg" to algorithm, "typ" to "JWT"))) + "." + base64Url(json.writeValueAsString(claims()))
            assertThat(refusal(atCallback("$unsigned."))).describedAs(algorithm).isEqualTo(Why.ALGORITHM_NOT_ALLOWED)
            assertThat(refusal(atCallback(unsigned))).describedAs("$algorithm, two parts").isEqualTo(Why.NOT_A_TOKEN)

            // Even with the name of the instance's key, and even when that key did sign it.
            val named = mapOf("alg" to algorithm, "kid" to zitadelA.keyId, "typ" to "JWT")
            assertThat(refusal(atCallback(zitadelA.token(claims(), named)))).describedAs("$algorithm, signed").isEqualTo(Why.ALGORITHM_NOT_ALLOWED)
        }
        // A header that names no algorithm, or not as text.
        listOf<Any?>(null, "", listOf("RS256"), 256).forEach { algorithm ->
            val header = mapOf("alg" to algorithm, "kid" to zitadelA.keyId, "typ" to "JWT")
            assertThat(refusal(atCallback(zitadelA.token(claims(), header)))).describedAs("alg %s", algorithm).isEqualTo(Why.ALGORITHM_NOT_ALLOWED)
        }
        // RS256 by name, with nothing where the signature belongs.
        val empty = zitadelA.token(claims()).substringBeforeLast('.') + "."
        assertThat(refusal(atCallback(empty))).isEqualTo(Why.BAD_SIGNATURE)
    }

    @Test
    fun `a token signed with a shared secret does not count`() {
        // The well-known trick: the instance's public key, which anyone can read, used as the
        // secret of a keyed hash, in each form in which a careless check might hold that key.
        val public = zitadelA.keys.public as RSAPublicKey
        val pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(public.encoded) + "\n-----END PUBLIC KEY-----\n"
        val secrets = listOf(public.encoded, pem.toByteArray(), TestInstance.unsigned(public.modulus.toByteArray()), zitadelA.keyList(), atA.clientId.toByteArray())
        listOf("HS256" to "HmacSHA256", "HS384" to "HmacSHA384", "HS512" to "HmacSHA512").forEach { (algorithm, mac) ->
            secrets.forEach { secret ->
                val signedPart = base64Url(json.writeValueAsString(mapOf("alg" to algorithm, "kid" to zitadelA.keyId, "typ" to "JWT"))) + "." +
                    base64Url(json.writeValueAsString(claims()))
                val signature = Mac.getInstance(mac).apply { init(SecretKeySpec(secret, mac)) }.doFinal(signedPart.toByteArray(Charsets.US_ASCII))

                assertThat(refusal(atCallback("$signedPart.${base64Url(signature)}"))).describedAs(algorithm).isEqualTo(Why.ALGORITHM_NOT_ALLOWED)
            }
        }
    }

    @Test
    fun `only the algorithm on the core's list counts, even with the instance's own key`() {
        assertThat(CheckedToken.ALGORITHMS).containsExactly("RS256")
        listOf("RS384" to "SHA384withRSA", "RS512" to "SHA512withRSA", "PS256" to "SHA256withRSA", "ES256" to "SHA256withRSA", "EdDSA" to "SHA256withRSA").forEach { (algorithm, jdk) ->
            val header = json.writeValueAsString(mapOf("alg" to algorithm, "kid" to zitadelA.keyId, "typ" to "JWT"))
            val token = zitadelA.signed(header, json.writeValueAsString(claims()), algorithm = jdk)
            assertThat(refusal(atCallback(token))).describedAs(algorithm).isEqualTo(Why.ALGORITHM_NOT_ALLOWED)
        }
        // The name says RS256, and the signature is of another kind.
        val header = json.writeValueAsString(mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT"))
        assertThat(refusal(atCallback(zitadelA.signed(header, json.writeValueAsString(claims()), algorithm = "SHA512withRSA")))).isEqualTo(Why.BAD_SIGNATURE)
    }

    @Test
    fun `a token changed after it was signed does not count`() {
        val token = zitadelA.token(claims())
        val (header, content, signature) = token.split('.')

        // Another account, another tenant's issuer, a later end: any other content under the same signature.
        listOf(claims("sub" to "348213051230990501"), claims("exp" to now.epochSecond + 86_400), claims("extra" to 1)).forEach { changed ->
            val altered = "$header.${base64Url(json.writeValueAsString(changed))}.$signature"
            assertThat(refusal(atCallback(altered))).isEqualTo(Why.BAD_SIGNATURE)
        }
        // The same content written differently: one space more.
        val respaced = String(Base64.getUrlDecoder().decode(content)).replaceFirst(",", ", ")
        assertThat(refusal(atCallback("$header.${base64Url(respaced)}.$signature"))).isEqualTo(Why.BAD_SIGNATURE)
        // The header changed, the key's name kept.
        val newHeader = base64Url(json.writeValueAsString(mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT", "x" to 1)))
        assertThat(refusal(atCallback("$newHeader.$content.$signature"))).isEqualTo(Why.BAD_SIGNATURE)
        // The signature of another token of the same instance.
        val other = zitadelA.token(claims("sub" to "348213051230990501")).substringAfterLast('.')
        assertThat(refusal(atCallback("$header.$content.$other"))).isEqualTo(Why.BAD_SIGNATURE)
        // One bit of the signature.
        val bytes = Base64.getUrlDecoder().decode(signature)
        listOf(0, bytes.size / 2, bytes.size - 1).forEach { at ->
            val flipped = bytes.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertThat(refusal(atCallback("$header.$content.${base64Url(flipped)}"))).isEqualTo(Why.BAD_SIGNATURE)
        }
        // Cut short, or longer.
        assertThat(refusal(atCallback("$header.$content.${base64Url(bytes.copyOf(bytes.size - 1))}"))).isEqualTo(Why.BAD_SIGNATURE)
        assertThat(refusal(atCallback("$header.$content.${base64Url(bytes + 0.toByte())}"))).isEqualTo(Why.BAD_SIGNATURE)
        // The content taken out altogether.
        assertThat(refusal(atCallback("$header..$signature"))).isEqualTo(Why.BAD_SIGNATURE)
    }

    @Test
    fun `a token is read in one way only, and anything written another way is not a token`() {
        val token = zitadelA.token(claims())
        val (header, content, signature) = token.split('.')

        // The last character of a signature of 256 bytes has four bits that stand for nothing.
        // Java would read a changed one as the same signature.
        val last = signature.last()
        val loose = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".let { letters -> letters[letters.indexOf(last) xor 1] }
        assertThat(Base64.getUrlDecoder().decode(signature.dropLast(1) + loose)).isEqualTo(Base64.getUrlDecoder().decode(signature))
        assertThat(refusal(atCallback("$header.$content.${signature.dropLast(1)}$loose"))).isEqualTo(Why.NOT_A_TOKEN)

        val notTokens = listOf(
            "", ".", "..", "...", "abc", "$header.$content", "$header.$content.$signature.", "$header.$content.$signature.$signature",
            ".$content.$signature",
            // Padding, the other base64 alphabet, and anything around or inside the token.
            "$header.$content.$signature==", "$header=.$content.$signature", "$header.$content.+${signature.drop(1)}", "$header.$content./${signature.drop(1)}",
            " $token", "$token ", "$token\n", "$header.$content.${signature.take(10)}\n${signature.drop(10)}", "Bearer $token",
            // Longer than any token of Zitadel's.
            "$header.$content.$signature" + "A".repeat(CheckedToken.LONGEST_TOKEN_CHARS),
        )
        notTokens.forEach { text ->
            assertThat(refusal(atCallback(text))).describedAs("\"%s\"", text.take(40)).isEqualTo(Why.NOT_A_TOKEN)
        }

        // A header that is not one JSON object.
        listOf("", "{", "[]", "\"RS256\"", "null", """{"alg":"RS256","kid":"${zitadelA.keyId}"} {}""", """{"alg":"none","alg":"RS256","kid":"${zitadelA.keyId}"}""").forEach { written ->
            assertThat(refusal(atCallback(zitadelA.signed(written, json.writeValueAsString(claims()))))).describedAs("header %s", written).isEqualTo(Why.NOT_A_TOKEN)
        }
        // An extension that a reader must understand or refuse.
        val critical = mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT", "crit" to listOf("exp"), "exp" to now.epochSecond + 300)
        assertThat(refusal(atCallback(zitadelA.token(claims(), critical)))).isEqualTo(Why.NOT_A_TOKEN)
    }

    @Test
    fun `content that the instance signed but that is not one plain JSON object is not a token`() {
        val header = json.writeValueAsString(mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT"))
        val good = json.writeValueAsString(claims())
        counted(atCallback(zitadelA.signed(header, good)))

        val right = atA.issuer
        val other = atB.issuer
        val written = listOf(
            "", "[]", "\"text\"", "null", "$good $good", "$good x", good.dropLast(1),
            // A name written twice. Readers differ on which one counts, so neither does.
            good.replaceFirst("{", """{"iss":"$other","""),
            good.dropLast(1) + ""","iss":"$other"}""",
            good.dropLast(1) + ""","iss":"$right"}""",
            good.dropLast(1) + ""","aud":"${atB.clientId}"}""",
            good.dropLast(1) + ""","nonce":"$nonce"}""",
        )
        written.forEach { content ->
            assertThat(refusal(atCallback(zitadelA.signed(header, content)))).describedAs("content %s", content.takeLast(60)).isEqualTo(Why.NOT_A_TOKEN)
        }
    }

    @Test
    fun `a token is JSON in UTF-8, and in no other encoding`() {
        val header = json.writeValueAsString(mapOf("alg" to "RS256", "kid" to zitadelA.keyId, "typ" to "JWT"))
        val content = json.writeValueAsString(claims())
        counted(atCallback(zitadelA.signedBytes(header.toByteArray(Charsets.UTF_8), content.toByteArray(Charsets.UTF_8))))
        // Letters beyond ASCII, in UTF-8, are read as any reader reads them.
        assertThat(counted(atCallback(zitadelA.token(claims("sub" to "حساب-é")))).account).isEqualTo("حساب-é")

        val byteOrderMark = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        // The hyphen of "at_hash", which nothing checks, written in two bytes where UTF-8 allows one only.
        val overlong = content.toByteArray(Charsets.UTF_8).let { bytes ->
            val at = content.indexOf("\"made-up\"") + 5
            bytes.copyOfRange(0, at) + byteArrayOf(0xC0.toByte(), 0xAD.toByte()) + bytes.copyOfRange(at + 1, bytes.size)
        }
        val others = mapOf(
            // The JSON spec once allowed these, and a reader of bytes may still guess them from the first bytes.
            "the content in UTF-16BE" to (header.toByteArray(Charsets.UTF_8) to content.toByteArray(Charsets.UTF_16BE)),
            "the content in UTF-16LE" to (header.toByteArray(Charsets.UTF_8) to content.toByteArray(Charsets.UTF_16LE)),
            "the content in UTF-16, with its mark" to (header.toByteArray(Charsets.UTF_8) to content.toByteArray(Charsets.UTF_16)),
            "the content in UTF-32BE" to (header.toByteArray(Charsets.UTF_8) to content.toByteArray(charset("UTF-32BE"))),
            // The header is read before the signature is checked.
            "the header in UTF-16BE" to (header.toByteArray(Charsets.UTF_16BE) to content.toByteArray(Charsets.UTF_8)),
            "the header in UTF-32LE" to (header.toByteArray(charset("UTF-32LE")) to content.toByteArray(Charsets.UTF_8)),
            "the header after a byte-order mark" to (byteOrderMark + header.toByteArray(Charsets.UTF_8) to content.toByteArray(Charsets.UTF_8)),
            "the content after a byte-order mark" to (header.toByteArray(Charsets.UTF_8) to byteOrderMark + content.toByteArray(Charsets.UTF_8)),
            // Bytes that are not UTF-8: a letter in Latin-1, and a letter written longer than UTF-8 writes it.
            "the content in Latin-1" to (header.toByteArray(Charsets.UTF_8) to json.writeValueAsString(claims("sub" to "$account-é")).toByteArray(Charsets.ISO_8859_1)),
            "a letter written too long" to (header.toByteArray(Charsets.UTF_8) to overlong),
        )
        others.forEach { (what, parts) ->
            assertThat(refusal(atCallback(zitadelA.signedBytes(parts.first, parts.second)))).describedAs(what).isEqualTo(Why.NOT_A_TOKEN)
        }
    }

    @Test
    fun `a token that names no account or no session of the instance does not count`() {
        listOf<Any?>(null, "", 348213051230990500, listOf(account), "a".repeat(201)).forEach { sub ->
            assertThat(refusal(atCallback(zitadelA.token(claims("sub" to sub))))).describedAs("sub %s", sub).isEqualTo(Why.NO_ACCOUNT)
        }
        listOf<Any?>(null, "", 348213051230990600, listOf(instanceSession), "a".repeat(201)).forEach { sid ->
            assertThat(refusal(atCallback(zitadelA.token(claims("sid" to sid))))).describedAs("sid %s", sid).isEqualTo(Why.NO_INSTANCE_SESSION)
        }
    }

    @Test
    fun `a re-check counts for the same account and the same session of the instance, by the same rules`() {
        val session = Session.begin(counted(atCallback(zitadelA.token(claims()))), "refresh-token-1", now)
        val later = now.plusSeconds(300)
        fun again(vararg changes: Pair<String, Any?>) = zitadelA.token(claims("iat" to later.epochSecond, "exp" to later.epochSecond + 300, *changes))
        fun atRecheck(token: String, of: Session = session, instance: InstanceOfAddress = atA, keys: InstanceKeys = keysOfA) =
            CheckedToken.atRecheck(token, instance, keys, of, later, later)

        // Zitadel repeats the nonce of the sign-in in the tokens of a re-check. With or without it.
        assertThat(counted(atRecheck(again())).account).isEqualTo(account)
        assertThat(counted(atRecheck(again())).passed).isEqualTo(CheckedToken.Check.RECHECK)
        assertThat(counted(atRecheck(again("nonce" to null))).tenant).isEqualTo(SignInCell.clinicA)

        listOf<Any?>("348213051230990501", account + "0", "", null, listOf(account)).forEach { sub ->
            assertThat(refusal(atRecheck(again("sub" to sub)))).describedAs("sub %s", sub).isEqualTo(Why.ANOTHER_ACCOUNT)
        }
        listOf<Any?>("348213051230990601", "", null, listOf(instanceSession)).forEach { sid ->
            assertThat(refusal(atRecheck(again("sid" to sid)))).describedAs("sid %s", sid).isEqualTo(Why.ANOTHER_SESSION)
        }

        // Every rule of a new sign-in but the nonce holds for a re-check too.
        assertThat(refusal(atRecheck(zitadelB.token(claims("iat" to later.epochSecond, "exp" to later.epochSecond + 300), mapOf("alg" to "RS256", "kid" to zitadelA.keyId)))))
            .isEqualTo(Why.BAD_SIGNATURE)
        assertThat(refusal(atRecheck(again("iss" to atA.issuer + "/")))).isEqualTo(Why.WRONG_ISSUER)
        assertThat(refusal(atRecheck(again("aud" to atB.clientId, "azp" to atB.clientId)))).isEqualTo(Why.WRONG_AUDIENCE)
        assertThat(refusal(atRecheck(again("amr" to listOf("pwd"))))).isEqualTo(Why.NO_SECOND_FACTOR)
        assertThat(refusal(atRecheck(zitadelA.token(claims())))).describedAs("the token of the sign-in, still in date five minutes later").isEqualTo(Why.ISSUED_BEFORE_ASKED)
        assertThat(refusal(CheckedToken.atRecheck(zitadelA.token(claims()), atA, keysOfA, session, now.plusSeconds(360), now.plusSeconds(360)))).isEqualTo(Why.NOT_IN_DATE)
        assertThat(refusal(atRecheck(again(), keys = InstanceKeys.read(atB, zitadelB.keyList())))).isEqualTo(Why.KEYS_OF_ANOTHER_INSTANCE)
    }

    @Test
    fun `a session that is over is not re-checked, whatever the instance answers`() {
        val session = Session.begin(counted(atCallback(zitadelA.token(claims()))), "refresh-token-1", now)
        // The instance answers each time with a token that is good in every way.
        fun atRecheck(at: Instant) =
            CheckedToken.atRecheck(zitadelA.token(claims("iat" to at.epochSecond, "exp" to at.epochSecond + 300)), atA, keysOfA, session, at, at)

        // Unused for thirty minutes, to the second.
        val idle = now.plus(Session.IDLE)
        counted(atRecheck(idle.minusSeconds(1)))
        assertThat(refusal(atRecheck(idle))).isEqualTo(Why.SESSION_OVER)
        // And at its end and after.
        assertThat(refusal(atRecheck(session.endsAt))).isEqualTo(Why.SESSION_OVER)
        assertThat(refusal(atRecheck(session.endsAt.plusSeconds(86_400)))).isEqualTo(Why.SESSION_OVER)
    }

    @Test
    fun `a session is re-checked only at an address of its own tenant`() {
        val session = Session.begin(counted(atCallback(zitadelA.token(claims()))), "refresh-token-1", now)
        // Clinic B's instance answers for the same account number and session number, as it well may.
        val ofB = zitadelB.token(claims("iss" to atB.issuer, "aud" to listOf(atB.clientId), "azp" to atB.clientId))
        val keysOfB = InstanceKeys.read(atB, zitadelB.keyList())
        assertThat(counted(CheckedToken.atCallback(ofB, atB, keysOfB, nonce, began, now)).account).isEqualTo(session.account)

        assertThat(refusal(CheckedToken.atRecheck(ofB, atB, keysOfB, session, now, now))).isEqualTo(Why.ANOTHER_TENANT)
    }
}
