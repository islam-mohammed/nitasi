package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.tenancy.web.RawHttp
import sa.nitasi.migrate.SignInSettings
import sa.nitasi.migrate.TestSignIn
import sa.nitasi.migrate.Zitadel
import sa.nitasi.migrate.ZitadelFailure
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Signing in for real in the tests (docs/sign-in.md, "Tests that prove it", step 5), against the
 * Zitadel of the developer machine or the pipeline, without a browser: the test does what Zitadel's
 * own sign-in pages do, with their System API user (`login-client`), and what a browser does with
 * the core's answers. Every account, password and code is made up.
 */

/** A session of a tenant's instance, as Zitadel's sign-in pages hold one after checking the person. */
internal class InstanceSession(val id: String, val token: String)

/**
 * Zitadel as its sign-in pages use it: the Session API with the pages' own key. The sign-in pages'
 * key can do all of this for any account (known limit 11), which is what lets a test sign in
 * without a browser.
 */
internal class SignInPagesInTests(private val settings: SignInSettings = TestSignIn.settings()) {

    private val pages = Zitadel(
        SignInSettings.from { name ->
            when (name) {
                SignInSettings.SYSTEM_USER -> "login-client"
                SignInSettings.SYSTEM_KEY_FILE -> Path.of(System.getenv(name)).resolveSibling("login-client.pem").toString()
                else -> System.getenv(name)
            }
        },
    )
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()

    /** Each account's authenticator secret, and the last 30-second step whose code it used: Zitadel takes each code once. */
    private val secrets = ConcurrentHashMap<String, String>()
    private val lastStep = ConcurrentHashMap<String, Long>()

    private fun token() = pages.systemToken()

    /** The sign-in address of [tenant]'s Nitasi address. */
    fun signInHostOf(tenant: SyntheticTenant): String = tenant.address.replaceFirst(".", ".login.")

    /**
     * What a browser does with the core's answer to the start of a sign-in: it goes to [location],
     * at the instance. Zitadel answers with its sign-in pages for a new sign-in request, whose ID
     * this returns. The test asks Zitadel inside the cell, as for every other call, naming the
     * instance as the browser's address would.
     */
    fun authorize(location: String): String {
        val target = URI(location)
        val host = target.host
        val request = HttpRequest.newBuilder(settings.apiUrl.resolve(target.rawPath + "?" + target.rawQuery))
            .header("x-zitadel-instance-host", host)
            .header("x-zitadel-public-host", target.rawAuthority)
            .timeout(Duration.ofSeconds(30))
            .GET().build()
        repeat(30) {
            val answer = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (answer.statusCode() == 302) {
                val next = answer.headers().firstValue("Location").orElseThrow()
                check("authRequest=" in next) { "Zitadel sent the browser to $next" }
                return URLDecoder.decode(next.substringAfter("authRequest=").substringBefore("&"), Charsets.UTF_8)
            }
            // A new instance may need a moment before it answers for its application.
            Thread.sleep(1000)
        }
        throw AssertionError("Zitadel never took the sign-in request $location")
    }

    /** The person checked by the sign-in pages: their account, password and authenticator code. A new session of the instance. */
    fun checkedSession(tenant: SyntheticTenant): InstanceSession {
        val host = signInHostOf(tenant)
        val admin = tenant.signIn ?: error("$tenant was made without an instance")
        val answer = eventually("a session of $tenant") {
            pages.instance(
                host, token(), "POST", "/v2/sessions",
                mapOf(
                    "checks" to mapOf(
                        "user" to mapOf("userId" to admin.firstAdminId),
                        "password" to mapOf("password" to admin.password!!),
                        "totp" to mapOf("code" to nextCode(host, admin.firstAdminId)),
                    ),
                ),
            )
        }
        return InstanceSession(answer.path("sessionId").asString(), answer.path("sessionToken").asString())
    }

    /** What the sign-in pages do last: they give the sign-in request [authRequest] the session, and Zitadel says where to send the browser. */
    fun finish(tenant: SyntheticTenant, authRequest: String, session: InstanceSession): URI {
        val answer = pages.instance(
            signInHostOf(tenant), token(), "POST", "/v2/oidc/auth_requests/$authRequest",
            mapOf("session" to mapOf("sessionId" to session.id, "sessionToken" to session.token)),
        )
        return URI(answer.path("callbackUrl").asString())
    }

    /** Whether the instance still holds its session [id]. */
    fun sessionExists(tenant: SyntheticTenant, id: String): Boolean = try {
        pages.instance(signInHostOf(tenant), token(), "GET", "/v2/sessions/$id")
        true
    } catch (e: ZitadelFailure) {
        if (e.status == 404) false else throw e
    }

    fun deactivate(tenant: SyntheticTenant) {
        pages.instance(signInHostOf(tenant), token(), "POST", "/v2/users/${tenant.signIn!!.firstAdminId}/deactivate", emptyMap<String, Any>())
    }

    fun reactivate(tenant: SyntheticTenant) {
        pages.instance(signInHostOf(tenant), token(), "POST", "/v2/users/${tenant.signIn!!.firstAdminId}/reactivate", emptyMap<String, Any>())
    }

    /** A code of the account's authenticator, set up the first time, never one that it gave before. */
    private fun nextCode(host: String, user: String): String {
        val key = "$host/$user"
        val secret = secrets.computeIfAbsent(key) {
            val registered = eventually("an authenticator for $user") { pages.instance(host, token(), "POST", "/v2/users/$user/totp", emptyMap<String, Any>()) }
            val secret = registered.path("secret").asString()
            pages.instance(host, token(), "POST", "/v2/users/$user/totp/verify", mapOf("code" to code(secret, step())))
            lastStep[key] = step()
            secret
        }
        synchronized(this) {
            while (step() <= (lastStep[key] ?: -1)) Thread.sleep(500)
            val now = step()
            lastStep[key] = now
            return code(secret, now)
        }
    }

    private fun step(): Long = Instant.now().epochSecond / 30

    private fun <T> eventually(what: String, tries: Int = 30, work: () -> T): T {
        var last: Throwable? = null
        repeat(tries) {
            try {
                return work()
            } catch (e: ZitadelFailure) {
                last = e
                Thread.sleep(1000)
            }
        }
        throw AssertionError("$what never worked: ${last?.message}", last)
    }

    companion object {
        /** RFC 6238 with Zitadel's settings: SHA-1, six digits, 30 seconds. */
        fun code(secret: String, step: Long): String {
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(base32(secret), "HmacSHA1")) }.doFinal(ByteBuffer.allocate(8).putLong(step).array())
            val offset = mac.last().toInt() and 0x0f
            val binary = ((mac[offset].toInt() and 0x7f) shl 24) or ((mac[offset + 1].toInt() and 0xff) shl 16) or
                ((mac[offset + 2].toInt() and 0xff) shl 8) or (mac[offset + 3].toInt() and 0xff)
            return (binary % 1_000_000).toString().padStart(6, '0')
        }

        private fun base32(text: String): ByteArray {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            var bits = 0
            var value = 0
            val out = ByteArrayOutputStream()
            for (c in text.trimEnd('=').uppercase()) {
                value = (value shl 5) or alphabet.indexOf(c)
                bits += 5
                if (bits >= 8) {
                    out.write((value shr (bits - 8)) and 0xff)
                    bits -= 8
                }
            }
            return out.toByteArray()
        }
    }
}

/**
 * A browser at one address, as far as the core can tell: it keeps the cookies that the core gives
 * it, sends them back, and sends the origin of a page of the address with what it posts.
 */
internal class BrowserAt(private val port: Int, val address: String, private val origin: String) {

    /** The cookies it holds: name to value. */
    val cookies = linkedMapOf<String, String>()

    fun get(path: String, vararg headers: String): RawHttp.Response = kept(RawHttp.get(port, address, path, *cookieLine(), *headers))

    fun post(path: String, vararg headers: String, from: String? = origin): RawHttp.Response =
        kept(RawHttp.request(port, "POST", address, path, "", *cookieLine(), *listOfNotNull(from?.let { "Origin: $it" }).toTypedArray(), *headers))

    /** The `Set-Cookie` lines of [response], as a browser takes them. */
    private fun kept(response: RawHttp.Response): RawHttp.Response {
        response.headers["set-cookie"].orEmpty().forEach { line ->
            val (name, value) = line.substringBefore(';').split('=', limit = 2)
            if (line.contains("Max-Age=0;") || value.isEmpty()) cookies.remove(name) else cookies[name] = value
        }
        return response
    }

    private fun cookieLine(): Array<String> =
        if (cookies.isEmpty()) emptyArray() else arrayOf("Cookie: " + cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
}

/** The path and query of [uri], as a browser asks for it at the address it names. */
internal fun pathOf(uri: URI): String = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")

/** [node] as JSON text, for a message. */
internal fun JsonNode.shown(): String = toString().take(300)
