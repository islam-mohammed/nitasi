package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.migrate.OriginForm
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Flow
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession

/**
 * How the core asks a tenant's instance, with no network: an HTTP client that answers what the test
 * says, and keeps what the core sent (docs/sign-in.md, step 5, point 2: reaching Zitadel).
 */
class ZitadelInstanceCallsTest {

    @TempDir
    lateinit var keys: Path

    private val instance = SignInCell.instanceOf(ADDRESS_A)
    private val zitadel = URI("http://zitadel:8080")
    private val clock = Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC)
    private val applicationKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    /** The key file that Zitadel makes for the core's application, in its own form: PKCS#1 PEM. */
    private fun writeKey(clientId: String = instance.clientId, type: String = "application", name: String = instance.keyName) {
        val pkcs8 = applicationKeyPair.private.encoded
        // PKCS#8 wraps PKCS#1 in a fixed header of 26 bytes for a 2048-bit key; Zitadel writes the PKCS#1 inside.
        val pkcs1 = pkcs8.copyOfRange(26, pkcs8.size)
        check((applicationKeyPair.private as RSAPrivateCrtKey).modulus.bitLength() == 2048)
        // The marker is put together, so that no text of the repository looks like a key to the secret scan.
        val kind = "RSA PRIVATE" + " KEY"
        val pem = "-----BEGIN $kind-----\n" + Base64.getMimeEncoder().encodeToString(pkcs1) + "\n-----END $kind-----\n"
        Files.writeString(keys.resolve("$name.json"), json.writeValueAsString(mapOf("type" to type, "keyId" to "403055727729442900", "key" to pem, "appId" to "1", "clientId" to clientId)))
    }

    private class Sent(val method: String, val uri: URI, val headers: HttpHeaders, val body: String)

    /** An HTTP client that answers each request with what [answer] says, and keeps what was sent. */
    private class Answering(private val answer: (Sent) -> Pair<Int, String>) : HttpClient() {
        val sent = mutableListOf<Sent>()

        override fun <T : Any?> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
            val body = request.bodyPublisher().map { publisher ->
                val collected = StringBuilder()
                publisher.subscribe(object : Flow.Subscriber<ByteBuffer> {
                    override fun onSubscribe(subscription: Flow.Subscription) = subscription.request(Long.MAX_VALUE)
                    override fun onNext(item: ByteBuffer) {
                        collected.append(Charsets.UTF_8.decode(item))
                    }
                    override fun onError(throwable: Throwable) = throw throwable
                    override fun onComplete() {}
                })
                collected.toString()
            }.orElse("")
            val one = Sent(request.method(), request.uri(), request.headers(), body)
            sent += one
            val (status, text) = answer(one)
            @Suppress("UNCHECKED_CAST")
            return Answer(request, status, ByteArrayInputStream(text.toByteArray())) as HttpResponse<T>
        }

        override fun <T : Any?> sendAsync(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
        override fun <T : Any?> sendAsync(request: HttpRequest, handler: HttpResponse.BodyHandler<T>, push: HttpResponse.PushPromiseHandler<T>?): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<Duration> = Optional.empty()
        override fun followRedirects(): Redirect = Redirect.NEVER
        override fun proxy(): Optional<ProxySelector> = Optional.empty()
        override fun sslContext(): SSLContext = SSLContext.getDefault()
        override fun sslParameters(): SSLParameters = SSLParameters()
        override fun authenticator(): Optional<Authenticator> = Optional.empty()
        override fun version(): Version = Version.HTTP_1_1
        override fun executor(): Optional<Executor> = Optional.empty()
    }

    private class Answer(private val request: HttpRequest, private val status: Int, private val body: InputStream) : HttpResponse<InputStream> {
        override fun statusCode() = status
        override fun request() = request
        override fun previousResponse(): Optional<HttpResponse<InputStream>> = Optional.empty()
        override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
        override fun body() = body
        override fun sslSession(): Optional<SSLSession> = Optional.empty()
        override fun uri(): URI = request.uri()
        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }

    private fun calls(http: HttpClient) = ZitadelInstanceCalls(zitadel, OriginForm.parse("NITASI_TENANT_ORIGIN", "https://{host}"), ApplicationKeys(keys), clock, http = http)

    private fun form(body: String): Map<String, String> = body.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }

    @Test
    fun `every call goes to Zitadel inside the cell and names the instance by the sign-in address that the catalogue gave`() {
        writeKey()
        val http = Answering { sent ->
            when (sent.uri.path) {
                "/.well-known/openid-configuration" -> 200 to """{"issuer":"${instance.issuer}"}"""
                "/oauth/v2/keys" -> 200 to """{"keys":[]}"""
                else -> 200 to """{"id_token":"a.b.c","refresh_token":"r"}"""
            }
        }
        val calls = calls(http)
        calls.keyList(instance)
        calls.signIn(instance, "the-code", "the-verifier")
        calls.refresh(instance, "the-refresh-token")
        calls.revoke(instance, "the-refresh-token")
        calls.endSession(instance, "a.b.c")

        assertThat(http.sent).hasSize(6).allSatisfy { sent ->
            assertThat("${sent.uri.scheme}://${sent.uri.authority}").isEqualTo("http://zitadel:8080")
            assertThat(sent.headers.allValues("x-zitadel-instance-host")).containsExactly(instance.signInAddress)
            // So that Zitadel names the instance exactly as the core expects: https://clinic-a.login.nitasi.test.
            assertThat(sent.headers.allValues("x-zitadel-public-host")).containsExactly("clinic-a.login.nitasi.test")
        }
        assertThat(http.sent.map { "${it.method} ${it.uri.path}" }).containsExactly(
            "GET /.well-known/openid-configuration", "GET /oauth/v2/keys", "POST /oauth/v2/token", "POST /oauth/v2/token", "POST /oauth/v2/revoke", "POST /oidc/v1/end_session",
        )

        val code = form(http.sent[2].body)
        assertThat(code).containsEntry("grant_type", "authorization_code").containsEntry("code", "the-code").containsEntry("code_verifier", "the-verifier")
            .containsEntry("redirect_uri", "https://$ADDRESS_A/api/sign-in/callback")
            .containsEntry("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
        assertThat(http.sent[2].headers.firstValue("Content-Type")).hasValue("application/x-www-form-urlencoded")
        assertThat(form(http.sent[3].body)).containsEntry("grant_type", "refresh_token").containsEntry("refresh_token", "the-refresh-token")
        assertThat(form(http.sent[4].body)).containsEntry("token", "the-refresh-token").containsEntry("token_type_hint", "refresh_token")
        assertThat(http.sent[5].uri.rawQuery).describedAs("the ID token in no address").isNull()
        assertThat(form(http.sent[5].body)).containsEntry("id_token_hint", "a.b.c").containsEntry("client_id", instance.clientId)

        // The core proves itself with its key: a statement for this instance alone, good for one minute.
        val assertion = code.getValue("client_assertion").split('.')
        val claims = json.readTree(Base64.getUrlDecoder().decode(assertion[1]))
        assertThat(claims.path("iss").asString()).isEqualTo(instance.clientId)
        assertThat(claims.path("sub").asString()).isEqualTo(instance.clientId)
        assertThat(claims.path("aud").asString()).isEqualTo(instance.issuer)
        assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isEqualTo(60)
        assertThat(claims.path("jti").asString()).isNotEmpty().isNotEqualTo(json.readTree(Base64.getUrlDecoder().decode(form(http.sent[3].body).getValue("client_assertion").split('.')[1])).path("jti").asString())
        assertThat(json.readTree(Base64.getUrlDecoder().decode(assertion[0])).path("kid").asString()).isEqualTo("403055727729442900")
        val verified = Signature.getInstance("SHA256withRSA").run {
            initVerify(applicationKeyPair.public)
            update("${assertion[0]}.${assertion[1]}".toByteArray())
            verify(Base64.getUrlDecoder().decode(assertion[2]))
        }
        assertThat(verified).isTrue()
    }

    @Test
    fun `an instance that Zitadel names otherwise than the core expects is not used`() {
        listOf("http://clinic-a.login.nitasi.test", "https://clinic-a.login.nitasi.test:443", "https://clinic-b.login.nitasi.test", "${instance.issuer}/").forEach { named ->
            val http = Answering { sent -> if (sent.uri.path == "/oauth/v2/keys") 200 to """{"keys":[]}""" else 200 to """{"issuer":"$named"}""" }
            assertThatThrownBy { calls(http).keyList(instance) }.describedAs(named).isInstanceOf(SignInUnavailable::class.java).hasMessageContaining("NITASI_SIGN_IN_ORIGIN")
            assertThat(http.sent).hasSize(1)
        }
    }

    @Test
    fun `what the instance answers for tokens`() {
        writeKey()
        fun answer(status: Int, text: String) = calls(Answering { status to text }).refresh(instance, "r")

        assertThat(answer(200, """{"id_token":"a.b.c","refresh_token":"r2"}""")).isInstanceOf(InstanceCalls.Answer.Tokens::class.java)
        // A refresh token that is not good any more, or an account that is not active: the session ends.
        assertThat(answer(400, """{"error":"invalid_request","error_description":"Errors.User.NotActive"}"""))
            .isEqualTo(InstanceCalls.Answer.Refused("invalid_request: Errors.User.NotActive"))
        assertThat(answer(400, """{"error":"invalid_grant"}""")).isInstanceOf(InstanceCalls.Answer.Refused::class.java)
        // Any other refusal is the core's own request at fault, which signs nobody out.
        listOf("invalid_client", "unauthorized_client", "unsupported_grant_type", "invalid_scope", "x").forEach { error ->
            assertThat(answer(400, """{"error":"$error"}""")).describedAs(error).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        }
        assertThat(answer(400, "not json")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        // The core's own proof refused, or Zitadel in trouble: nobody is signed out for it.
        listOf(401, 403, 404, 500, 502, 503, 302).forEach { status ->
            assertThat(answer(status, """{"error":"x"}""")).describedAs("%d", status).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        }
        // An answer without what a sign-in needs, or longer than any Zitadel gives.
        assertThat(answer(200, """{"id_token":"a.b.c"}""")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        assertThat(answer(200, """{"refresh_token":"r2"}""")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        assertThat(answer(200, """{"id_token":"a.b.c","refresh_token":"${"r".repeat(2001)}"}""")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        assertThat(answer(200, "x".repeat(64 * 1024 + 1))).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
    }

    @Test
    fun `the core's key must be the key of the application that the catalogue names`() {
        val http = Answering { 200 to """{"id_token":"a.b.c","refresh_token":"r2"}""" }
        // None in the store.
        assertThat(calls(http).refresh(instance, "r")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        // Another application's, or not an application's key.
        writeKey(clientId = "348213051230990342")
        assertThat(calls(http).refresh(instance, "r")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        writeKey(type = "user")
        assertThat(calls(http).refresh(instance, "r")).isInstanceOf(InstanceCalls.Answer.Unreachable::class.java)
        assertThat(http.sent).isEmpty()
        writeKey()
        assertThat(calls(http).refresh(instance, "r")).isInstanceOf(InstanceCalls.Answer.Tokens::class.java)
    }

    @Test
    fun `a key name from the catalogue is only ever a file name in the store`() {
        Files.writeString(keys.resolveSibling("outside.json"), "{}")
        listOf("../outside", "a/b", "A", "", "sign-in-a.json", "-a").forEach { name ->
            val listed = SignInCell.listed(SignInCell.clinicA, "active", null, ADDRESS_A to "clinic-a.login.nitasi.test")
            val withName = listed.copy(signInClient = sa.nitasi.core.tenancy.routing.SignInClient(instance.clientId, name))
            val at = InstanceOfAddress.of(SignInCell.snapshot(withName), ADDRESS_A, SignInCell.origin)!!
            assertThatThrownBy { ApplicationKeys(keys).of(at) }.describedAs(name).isInstanceOf(SignInUnavailable::class.java).hasMessageContaining("not a key name")
        }
    }
}
