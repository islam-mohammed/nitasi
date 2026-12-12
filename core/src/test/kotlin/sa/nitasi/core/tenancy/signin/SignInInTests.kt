package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.tenancy.web.RawHttp
import sa.nitasi.core.tenancy.web.TenantFromAddress
import sa.nitasi.migrate.SignInSettings
import sa.nitasi.migrate.TestSignIn
import sa.nitasi.migrate.Zitadel
import sa.nitasi.migrate.ZitadelFailure
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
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
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Signing in for real in the tests (docs/sign-in.md, "Tests that prove it", steps 5 and 6), against
 * the Zitadel of the developer machine or the pipeline, without a browser: the test does what
 * Zitadel's own sign-in pages do, with their System API user (`login-client`), and what a browser
 * does with the core's answers. Every account, password and code is made up.
 */

/** A session of a tenant's instance, as Zitadel's sign-in pages hold one after checking the person. */
internal class InstanceSession(val id: String, val token: String)

/**
 * Zitadel as its sign-in pages use it: the Session API with the pages' own key. The sign-in pages'
 * key can do all of this for any account (known limit 11), which is what lets a test sign in
 * without a browser.
 *
 * One for the whole run ([shared]): Zitadel takes each authenticator code once, so the codes that
 * each account has used must be known wherever it signs in.
 */
internal class SignInPagesInTests private constructor(private val settings: SignInSettings) {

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
    private val accountLocks = ConcurrentHashMap<String, Any>()

    private fun token() = pages.systemToken()

    /** The sign-in address of [tenant]'s Nitasi address. Any sign-in address of the instance names it to Zitadel. */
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

    /**
     * The person checked by the sign-in pages: their account, password and authenticator code. A new
     * session of the instance. A sign-in counts only if the person proved who they are after it
     * began, with a minute allowed between clocks (rule 14), so one such session signs in every
     * browser whose sign-in starts within the minute after it.
     */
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

    /**
     * A whole sign-in in [browser] as [tenant]'s first administrator, the way a person signs in: the
     * start at the core, the instance's sign-in pages with [session] (by default, one that checked
     * them just now), and the callback at the core. The core's answer to the callback.
     */
    fun signIn(browser: BrowserAt, tenant: SyntheticTenant, session: InstanceSession = checkedSession(tenant)): RawHttp.Response {
        val start = browser.get(TenantFromAddress.START_PATH)
        if (start.status != 303) throw AssertionError("The start of a sign-in at ${browser.address} was answered $start")
        val authRequest = authorize(start.header("location")!!)
        return browser.get(pathOf(finish(tenant, authRequest, session)))
    }

    /** [browser], signed in for real as [tenant]'s first administrator: it holds the session cookie that the core sealed. */
    fun signedIn(browser: BrowserAt, tenant: SyntheticTenant, session: InstanceSession = checkedSession(tenant)): BrowserAt {
        val back = signIn(browser, tenant, session)
        if (back.status != 303 || back.header("location") != "/" || browser.sessionCookie == null) {
            throw AssertionError("The sign-in of $tenant at ${browser.address} did not count: $back")
        }
        return browser
    }

    /** Sets up the authenticator of [tenant]'s first administrator now, so that its first sign-in need not wait for a code it has not used. */
    fun prepare(tenant: SyntheticTenant) {
        nextCode(signInHostOf(tenant), tenant.signIn!!.firstAdminId, register = true)
    }

    /** Whether the instance still holds its session [id]. */
    fun sessionExists(tenant: SyntheticTenant, id: String): Boolean = try {
        pages.instance(signInHostOf(tenant), token(), "GET", "/v2/sessions/$id")
        true
    } catch (e: ZitadelFailure) {
        if (e.status == 404) false else throw e
    }

    fun deactivate(tenant: SyntheticTenant) = userCall(tenant, "deactivate")

    fun reactivate(tenant: SyntheticTenant) = userCall(tenant, "reactivate")

    /** Locks the account, as Zitadel does after too many wrong passwords or codes (decision 7). */
    fun lock(tenant: SyntheticTenant) = userCall(tenant, "lock")

    fun unlock(tenant: SyntheticTenant) = userCall(tenant, "unlock")

    private fun userCall(tenant: SyntheticTenant, what: String) {
        pages.instance(signInHostOf(tenant), token(), "POST", "/v2/users/${tenant.signIn!!.firstAdminId}/$what", emptyMap<String, Any>())
    }

    /**
     * A code of the account's authenticator, set up the first time, never one that it gave before.
     * Each account waits for its own next code; other accounts do not wait for it.
     */
    private fun nextCode(host: String, user: String, register: Boolean = false): String {
        val key = "$host/$user"
        synchronized(accountLocks.computeIfAbsent(key) { Any() }) {
            val secret = secrets[key] ?: run {
                val registered = eventually("an authenticator for $user") { pages.instance(host, token(), "POST", "/v2/users/$user/totp", emptyMap<String, Any>()) }
                val secret = registered.path("secret").asString()
                val step = step()
                pages.instance(host, token(), "POST", "/v2/users/$user/totp/verify", mapOf("code" to code(secret, step)))
                lastStep[key] = step
                secrets[key] = secret
                secret
            }
            if (register) return ""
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
        /** The sign-in pages of the machine or the pipeline, for every test of the run. */
        val shared: SignInPagesInTests by lazy { SignInPagesInTests(TestSignIn.settings()) }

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
 * it, sends them back, and sends the origin of a page of the address with what it posts. Several
 * threads may use one, as the requests of one page do.
 */
internal class BrowserAt(private val port: Int, val address: String, private val origin: String) {

    private val sessionCookieName = SessionCookie(origin.startsWith("https:")).name

    /** The cookies it holds: name to value. */
    val cookies: MutableMap<String, String> = java.util.Collections.synchronizedMap(linkedMapOf())

    /** When the core last gave it a session cookie: the sign-in, or the session's last re-check. */
    @Volatile
    var sessionGivenAt: Instant? = null
        private set

    /** The session cookie it holds, if any. */
    val sessionCookie: String? get() = cookies[sessionCookieName]

    fun get(path: String, vararg headers: String): RawHttp.Response = kept(RawHttp.get(port, address, path, *cookieLine(), *headers))

    /**
     * A GET with [host] written as the request's host: the same address written another way (its
     * case, a final dot, a port), which a browser treats as the same address and keeps the cookies
     * of. [requestTarget] as for [RawHttp.get].
     */
    fun getAt(host: String, path: String, vararg headers: String, requestTarget: String = path): RawHttp.Response =
        kept(RawHttp.get(port, host, path, *cookieLine(), *headers, requestTarget = requestTarget))

    fun post(path: String, vararg headers: String, from: String? = origin, body: String = ""): RawHttp.Response =
        kept(RawHttp.request(port, "POST", address, path, body, *cookieLine(), *listOfNotNull(from?.let { "Origin: $it" }).toTypedArray(), *headers))

    /** The `Set-Cookie` lines of [response], as a browser takes them. */
    private fun kept(response: RawHttp.Response): RawHttp.Response {
        response.headers["set-cookie"].orEmpty().forEach { line ->
            val (name, value) = line.substringBefore(';').split('=', limit = 2)
            if (line.contains("Max-Age=0;") || value.isEmpty()) {
                cookies.remove(name)
            } else {
                cookies[name] = value
                if (name == sessionCookieName) sessionGivenAt = Instant.now()
            }
        }
        return response
    }

    /** The `Cookie` line that it sends with each request, or none. Another address never gets it from a browser; a test may carry it there by hand. */
    fun cookieLine(): Array<String> = synchronized(cookies) {
        if (cookies.isEmpty()) emptyArray() else arrayOf("Cookie: " + cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
    }
}

/**
 * Real sessions at the addresses of one cell, as the browsers of its staff hold them: one browser
 * for each address, signed in when it is first needed, and again only when the core would soon end
 * its session for want of use (30 minutes after its last re-check). In between the core re-checks
 * each session every five minutes at the real instance, as it does for everyone.
 *
 * A sign-in costs a code of the account's authenticator, and Zitadel takes each code once, which is
 * why a run signs each address in once and keeps the session.
 */
internal class KeptSessions(private val origin: (String) -> String) {

    private val held = ConcurrentHashMap<String, BrowserAt>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val pages get() = SignInPagesInTests.shared

    /** The signed-in browser at [address] of [tenant], reaching the core on [port]. */
    fun at(port: Int, tenant: SyntheticTenant, address: String = tenant.address): BrowserAt {
        val key = "$port/$address"
        synchronized(locks.computeIfAbsent(key) { Any() }) {
            val browser = held[key]
            val given = browser?.sessionGivenAt
            if (browser != null && browser.sessionCookie != null && given != null && Duration.between(given, Instant.now()) < SIGN_IN_AGAIN_AFTER) return browser
            return pages.signedIn(BrowserAt(port, address, origin(address)), tenant).also { held[key] = it }
        }
    }

    companion object {
        /** Well before the 30 minutes without a re-check that end a session (decision 7). */
        val SIGN_IN_AGAIN_AFTER: Duration = Duration.ofMinutes(25)
    }
}

/**
 * A relay between the core and Zitadel, as a stand-in for the network inside the cell: it passes
 * every byte on unchanged, and can be cut and put back on the same port, so that a test sees what
 * the core does when the real Zitadel cannot be reached, without stopping the Zitadel that other
 * tests and other work on the machine use.
 */
internal class ZitadelRelay(private val to: URI) : AutoCloseable {

    private var server: ServerSocket? = null
    private val open = CopyOnWriteArrayList<Socket>()

    /** The port it listens on, the same after each [cut] and [restore]. */
    val port: Int = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort }

    /** Where the core reaches Zitadel through the relay. */
    val url: String get() = "http://localhost:$port"

    init {
        restore()
    }

    /** Zitadel answers again. */
    @Synchronized
    fun restore() {
        if (server != null) return
        val listening = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        }
        server = listening
        Thread.ofPlatform().daemon().name("zitadel-relay-$port").start {
            while (!listening.isClosed) {
                val inbound = try {
                    listening.accept()
                } catch (_: Exception) {
                    break
                }
                relay(inbound)
            }
        }
    }

    /** Zitadel cannot be reached: nothing listens, and what was under way is cut. */
    @Synchronized
    fun cut() {
        server?.close()
        server = null
        open.forEach { runCatching { it.close() } }
        open.clear()
    }

    override fun close() = cut()

    private fun relay(inbound: Socket) {
        val outbound = try {
            Socket(to.host, if (to.port > 0) to.port else 80)
        } catch (_: Exception) {
            inbound.close()
            return
        }
        open += inbound
        open += outbound
        fun pipe(from: InputStream, into: OutputStream, vararg closing: Socket) = Thread.ofPlatform().daemon().start {
            try {
                from.transferTo(into)
            } catch (_: Exception) {
                // Cut, or closed at the other end.
            } finally {
                closing.forEach { runCatching { it.close() } }
                closing.forEach(open::remove)
            }
        }
        pipe(inbound.getInputStream(), outbound.getOutputStream(), inbound, outbound)
        pipe(outbound.getInputStream(), inbound.getOutputStream(), inbound, outbound)
    }
}

/** The path and query of [uri], as a browser asks for it at the address it names. */
internal fun pathOf(uri: URI): String = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")

/** [node] as JSON text, for a message. */
internal fun JsonNode.shown(): String = toString().take(300)
