package sa.nitasi.core.tenancy.signin

import org.slf4j.LoggerFactory
import sa.nitasi.migrate.OriginForm
import sa.nitasi.migrate.SignInInstances
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/*
 * How the core reaches a tenant's instance (docs/sign-in.md, "Sign-in at the core, as built
 * (step 5)"). Always inside the cell, at Zitadel's own address, never through the gateway, and
 * always naming the instance by the sign-in address that the catalogue led to: never by an address
 * that a token, a browser or an answer of Zitadel names.
 */

/** The core cannot ask the instance now: Zitadel does not answer, answers what it should not, or the core's own key is missing. */
internal class SignInUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * The key with which the core proves itself to one instance (`private_key_jwt`, RFC 7523), as
 * Zitadel made it for the core's application there. The setup command put it into the secrets
 * store under the name that the catalogue records; the core reads it from there and never writes it.
 */
internal class ApplicationKey(val clientId: String, private val keyId: String, private val key: PrivateKey) {

    /** A statement that the core's application signs, good for one minute, that only [issuer] accepts. */
    fun assertion(issuer: String, now: Instant, random: SecureRandom): String {
        val header = mapOf("alg" to "RS256", "kid" to keyId, "typ" to "JWT")
        val second = now.epochSecond
        val claims = mapOf(
            "iss" to clientId, "sub" to clientId, "aud" to issuer, "iat" to second, "exp" to second + 60,
            "jti" to Base64Url.encode(ByteArray(16).also(random::nextBytes)),
        )
        val signed = Base64Url.encode(StrictJson.write(header)) + "." + Base64Url.encode(StrictJson.write(claims))
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(signed.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return signed + "." + Base64Url.encode(signature)
    }

    override fun toString() = "the core's key $keyId for application $clientId"
}

/**
 * The core's keys for the instances, read from the secrets store when first needed and kept. Until
 * the cell's secrets store exists (P1-29, P1-30), the store is a directory, as for the command.
 */
internal class ApplicationKeys(private val directory: Path) {

    private val held = ConcurrentHashMap<String, ApplicationKey>()

    /** The core's key for [instance]. It must be for the very application that the catalogue names for it. */
    fun of(instance: InstanceOfAddress): ApplicationKey {
        val known = held[instance.keyName]
        if (known != null && known.clientId == instance.clientId) return known
        return read(instance).also { held[instance.keyName] = it }
    }

    private fun read(instance: InstanceOfAddress): ApplicationKey {
        val name = instance.keyName
        // The name comes from the catalogue, never from a request. It is still only ever a file name.
        if (!KEY_NAME.matches(name)) throw SignInUnavailable("The catalogue names the key of $instance \"$name\", which is not a key name")
        val file = directory.resolve("$name.json")
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            throw SignInUnavailable("The secrets store holds no key named $name for $instance")
        } catch (e: IOException) {
            throw SignInUnavailable("The key named $name for $instance could not be read", e)
        }
        // Zitadel's key file: {"type":"application","keyId":…,"key":PEM,"appId":…,"clientId":…}. The message never repeats it.
        val written = StrictJson.objectIn(bytes) ?: throw SignInUnavailable("The key named $name is not one of Zitadel's key files")
        val clientId = written.text("clientId")
        if (written.text("type") != "application" || clientId != instance.clientId) {
            throw SignInUnavailable("The key named $name is not the key of the application that the catalogue names for $instance")
        }
        val keyId = written.text("keyId")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: throw SignInUnavailable("The key named $name has no key ID")
        val pem = written.text("key") ?: throw SignInUnavailable("The key named $name holds no key")
        return ApplicationKey(clientId, keyId, privateKey(pem, name))
    }

    /** An RSA key in PKCS#1 PEM form, as Zitadel writes it, or in PKCS#8. */
    private fun privateKey(pem: String, name: String): PrivateKey {
        fun body(kind: String) = pem.substringAfter("-----BEGIN $kind-----", "").substringBefore("-----END $kind-----", "").takeIf { it.isNotBlank() }
        return try {
            val der = body("RSA PRIVATE KEY")?.let { Pkcs1.toPkcs8(Base64.getMimeDecoder().decode(it)) }
                ?: body("PRIVATE KEY")?.let { Base64.getMimeDecoder().decode(it) }
                ?: throw SignInUnavailable("The key named $name is not a private key in PEM form")
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
        } catch (e: GeneralSecurityException) {
            throw SignInUnavailable("The key named $name is not an RSA private key", e)
        } catch (e: IllegalArgumentException) {
            throw SignInUnavailable("The key named $name is not written in base64", e)
        }
    }

    companion object {
        /** As the setup command names a key: `sign-in-` and the tenant's short name. */
        private val KEY_NAME = Regex("^[a-z0-9][a-z0-9-]{0,99}$")
    }
}

/** Zitadel writes the application's key in PKCS#1; Java reads PKCS#8, which wraps it with the name of RSA. */
internal object Pkcs1 {
    private val rsaAlgorithm = byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00)

    fun toPkcs8(pkcs1: ByteArray): ByteArray = der(0x30, byteArrayOf(0x02, 0x01, 0x00) + rsaAlgorithm + der(0x04, pkcs1))

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val encodedLength = when {
            length < 0x80 -> byteArrayOf(length.toByte())
            length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            else -> byteArrayOf(0x83.toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
        }
        return byteArrayOf(tag.toByte()) + encodedLength + content
    }
}

/** The calls that the core makes to a tenant's instance: its key list, the code of a sign-in, the refresh of a re-check, and the end of a sign-in. */
internal interface InstanceCalls {

    /** What the instance answered a request for tokens. */
    sealed interface Answer {
        /** Tokens: the ID token to check, and the refresh token that goes with it. */
        class Tokens(val idToken: String, val refreshToken: String) : Answer {
            override fun toString() = "tokens"
        }

        /** The instance refused: the code, or the refresh token, is not good (any more). [error] is for the log. */
        data class Refused(val error: String) : Answer

        /** The instance could not be asked, or answered what it should not. Nothing is known of the sign-in. */
        data class Unreachable(val reason: String) : Answer
    }

    /** Where the instance sends a browser back at [instance]'s address. Written out in full, as the setup command registered it. */
    fun callbackOf(instance: InstanceOfAddress): String

    /** The key list of [instance], once the instance has shown that it names itself as the core expects. Throws [SignInUnavailable]. */
    fun keyList(instance: InstanceOfAddress): ByteArray

    /** The tokens for [code], the one-time code of a sign-in at [instance], with the [verifier] of its PKCE challenge. */
    fun signIn(instance: InstanceOfAddress, code: String, verifier: String): Answer

    /** The tokens that keep a session going: the instance's answer for [refreshToken]. */
    fun refresh(instance: InstanceOfAddress, refreshToken: String): Answer

    /** Ends the instance's own session that [idToken] names. True if the instance took it. */
    fun endSession(instance: InstanceOfAddress, idToken: String): Boolean

    /** Withdraws [refreshToken] at the instance. True if the instance took it. */
    fun revoke(instance: InstanceOfAddress, refreshToken: String): Boolean
}

/**
 * [InstanceCalls] at Zitadel. Plain HTTP and JSON, as the setup command does, so that no client
 * library stands between the core and what Zitadel answers.
 *
 * Every call goes to Zitadel inside the cell ([zitadel]) and names the instance with Zitadel's two
 * headers: the sign-in address that the catalogue gave, and the host of the issuer that the core
 * expects. Zitadel then names the instance exactly as the core expects (point 2 for step 5, found in
 * step 4), and [keyList] proves it before any token of that instance is read.
 */
internal class ZitadelInstanceCalls(
    private val zitadel: URI,
    private val tenantOrigin: OriginForm,
    private val keys: ApplicationKeys,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
) : InstanceCalls {
    private val log = LoggerFactory.getLogger(ZitadelInstanceCalls::class.java)

    override fun callbackOf(instance: InstanceOfAddress): String = tenantOrigin.of(instance.address) + SignInInstances.CALLBACK_PATH

    /**
     * The key list of [instance], once the instance has shown that it names itself as the core
     * expects ([InstanceOfAddress.issuer]). A Zitadel that calls the instance anything else, because
     * the core reaches it the wrong way, is refused before any of its tokens is read.
     */
    override fun keyList(instance: InstanceOfAddress): ByteArray {
        val discovery = get(instance, "/.well-known/openid-configuration")
        val named = StrictJson.objectIn(discovery)?.text("issuer")
        if (named != instance.issuer) {
            throw SignInUnavailable(
                "Zitadel names the instance at ${instance.signInAddress} \"${named?.take(200)}\", where the core expects \"${instance.issuer}\". " +
                    "Check NITASI_SIGN_IN_ORIGIN and that the core reaches Zitadel inside the cell",
            )
        }
        return get(instance, "/oauth/v2/keys")
    }

    /** The tokens for [code], the one-time code of a sign-in at [instance], with the [verifier] of its PKCE challenge. */
    override fun signIn(instance: InstanceOfAddress, code: String, verifier: String): InstanceCalls.Answer =
        tokens(instance, "grant_type" to "authorization_code", "code" to code, "redirect_uri" to callbackOf(instance), "code_verifier" to verifier)

    /** The tokens that keep a session going: the instance's answer for [refreshToken]. Zitadel gives a new refresh token each time. */
    override fun refresh(instance: InstanceOfAddress, refreshToken: String): InstanceCalls.Answer =
        tokens(instance, "grant_type" to "refresh_token", "refresh_token" to refreshToken)

    /**
     * Ends the instance's own session that [idToken] names (OpenID Connect RP-Initiated Logout). The
     * core asks from inside the cell, so a browser cannot leave it out. True if the instance took it.
     */
    override fun endSession(instance: InstanceOfAddress, idToken: String): Boolean = try {
        // As a form, so that the token is in no address that a log of Zitadel or of the cell keeps.
        val answer = post(instance, "/oidc/v1/end_session", "id_token_hint" to idToken, "client_id" to instance.clientId)
        // Zitadel answers with the way back for a browser, which the core does not follow.
        answer.status in 200..399
    } catch (e: SignInUnavailable) {
        log.warn("The session of {} could not be ended there: {}", instance, e.message)
        false
    }

    /**
     * Withdraws [refreshToken] at the instance (RFC 7009), so that it keeps no session going.
     * Ending the instance's own session does not do this: Zitadel 4.21 still refreshes after it
     * (found in step 5). True if the instance took it.
     */
    override fun revoke(instance: InstanceOfAddress, refreshToken: String): Boolean = try {
        val answer = post(instance, "/oauth/v2/revoke", "token" to refreshToken, "token_type_hint" to "refresh_token", "client_id" to instance.clientId, *proof(instance))
        answer.status == 200
    } catch (e: SignInUnavailable) {
        log.warn("A refresh token of {} could not be withdrawn there: {}", instance, e.message)
        false
    }

    private fun tokens(instance: InstanceOfAddress, vararg asked: Pair<String, String>): InstanceCalls.Answer {
        val answer = try {
            post(instance, "/oauth/v2/token", *asked, *proof(instance))
        } catch (e: SignInUnavailable) {
            return InstanceCalls.Answer.Unreachable(e.message.orEmpty())
        }
        val written = StrictJson.objectIn(answer.body)
        return when (answer.status) {
            200 -> {
                val idToken = written?.text("id_token")?.takeIf { it.isNotEmpty() && it.length <= CheckedToken.LONGEST_TOKEN_CHARS }
                val refreshToken = written?.text("refresh_token")?.takeIf { it.isNotEmpty() && it.length <= LONGEST_REFRESH_TOKEN }
                if (idToken == null || refreshToken == null) InstanceCalls.Answer.Unreachable("the instance answered without an ID token or a refresh token") else InstanceCalls.Answer.Tokens(idToken, refreshToken)
            }
            // RFC 6749: 400 `invalid_grant` when the code or the refresh token is not good. Zitadel 4.21
            // says `invalid_request` for a refresh token used already and for an account no longer
            // active (found in step 5). Any other error is the core's own request or key at fault, which
            // signs nobody out.
            400 -> if (written?.text("error") in REFUSALS) {
                InstanceCalls.Answer.Refused(listOfNotNull(written?.text("error"), written?.text("error_description")).joinToString(": ").let(::forTheLog))
            } else {
                InstanceCalls.Answer.Unreachable("the instance did not take the core's request: ${forTheLog(written?.text("error") ?: "")} ${forTheLog(written?.text("error_description") ?: "")}")
            }
            // 401 is the core's own proof refused: its key, not the person. Nobody is signed out for that.
            else -> InstanceCalls.Answer.Unreachable("the instance answered ${answer.status}: ${forTheLog(written?.text("error_description") ?: written?.text("error") ?: "")}")
        }
    }

    /** The core's proof of itself for one request to [instance]. */
    private fun proof(instance: InstanceOfAddress): Array<Pair<String, String>> = arrayOf(
        "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
        "client_assertion" to keys.of(instance).assertion(instance.issuer, clock.instant(), random),
    )

    private fun get(instance: InstanceOfAddress, path: String): ByteArray {
        val answer = send(instance, HttpRequest.newBuilder(zitadel.resolve(path)).GET())
        if (answer.status != 200) throw SignInUnavailable("Zitadel answered ${answer.status} for $path of $instance")
        return answer.body
    }

    private fun post(instance: InstanceOfAddress, path: String, vararg pairs: Pair<String, String>): Reply =
        send(
            instance,
            HttpRequest.newBuilder(zitadel.resolve(path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encoded(*pairs))),
        )

    /** What Zitadel answered: its status, and at most [LARGEST_ANSWER_BYTES] of what it said. */
    private class Reply(val status: Int, val body: ByteArray)

    private fun send(instance: InstanceOfAddress, request: HttpRequest.Builder): Reply {
        request.timeout(Duration.ofSeconds(10))
            // Inside the cell, Zitadel takes the instance from these headers. The gateway drops them
            // from every request that comes from outside (docs/sign-in.md, "Zitadel itself").
            .header("x-zitadel-instance-host", instance.signInAddress)
            .header("x-zitadel-public-host", instance.issuer.substringAfter("://"))
            .header("Accept", "application/json")
        val answer = try {
            http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: IOException) {
            throw SignInUnavailable("Zitadel could not be reached for $instance: ${e.javaClass.simpleName}", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SignInUnavailable("The request to Zitadel for $instance was interrupted", e)
        }
        val body = try {
            answer.body().use { it.readNBytes(LARGEST_ANSWER_BYTES + 1) }
        } catch (e: IOException) {
            throw SignInUnavailable("Zitadel's answer for $instance broke off", e)
        }
        if (body.size > LARGEST_ANSWER_BYTES) throw SignInUnavailable("Zitadel's answer for $instance is longer than $LARGEST_ANSWER_BYTES bytes")
        return Reply(answer.statusCode(), body)
    }

    private fun encoded(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }

    companion object {
        /** Zitadel's key lists and token answers are a few kilobytes. */
        const val LARGEST_ANSWER_BYTES = 64 * 1024

        /** As a session keeps one. */
        const val LONGEST_REFRESH_TOKEN = 2000

        /** The errors of the token endpoint that say the person's code or refresh token is not good (any more). */
        private val REFUSALS = setOf("invalid_grant", "invalid_request")

        /** What Zitadel says when it refuses, cut to what a log line should hold. */
        private fun forTheLog(text: String): String = text.filter { it.isLetterOrDigit() || it in " .:_-" }.take(120)
    }
}
