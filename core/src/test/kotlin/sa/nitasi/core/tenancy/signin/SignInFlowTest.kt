package sa.nitasi.core.tenancy.signin

import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_B
import sa.nitasi.migrate.OriginForm
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sign-in and sign-out at the core, and the re-check, with no network (docs/sign-in.md, "Tests that
 * prove it", step 5). The instances are [StandInInstances]: they sign tokens with the test's own keys
 * and keep their refresh tokens as Zitadel does, one use each. The real Zitadel is
 * `SignInAtTheCoreIT`'s; here each rule is broken alone, quickly.
 */
class SignInFlowTest {

    private val clock = MovableClock(Instant.parse("2026-12-08T09:00:00Z"))
    private val key = ByteArray(32).also(SecureRandom()::nextBytes)
    private val seal = Seal(SessionKeys.of(key), clock = clock)
    private val instances = StandInInstances(clock)
    private val tenantOrigin = OriginForm.parse("NITASI_TENANT_ORIGIN", "https://{host}")
    private val signedOut = KeptSignedOutSessions()
    private val flow = core()

    /** A copy of the core: each has its own memory, and all share the instances and the tenants' databases. */
    private fun core() = SignInFlow({ SignInCell.catalogue }, SignInCell.origin, tenantOrigin, seal, instances, clock, signedOut)

    private val account = "348213051230990500"

    private fun request(address: String, path: String, cookies: Map<String, String> = emptyMap(), method: String = "GET") =
        MockHttpServletRequest(method, path).apply {
            serverName = address
            if (cookies.isNotEmpty()) setCookies(*cookies.map { (name, value) -> Cookie(name, value) }.toTypedArray())
        }

    /** A browser at one address, as far as the core can tell. */
    private inner class Browser(val address: String, val core: SignInFlow = flow) {
        val cookies = linkedMapOf<String, String>()

        fun take(response: MockHttpServletResponse): MockHttpServletResponse {
            response.getHeaders("Set-Cookie").forEach { line ->
                val (name, value) = line.substringBefore(';').split('=', limit = 2)
                if (value.isEmpty()) cookies.remove(name) else cookies[name] = value
            }
            return response
        }

        fun start(lang: String? = null): Map<String, String> {
            val response = MockHttpServletResponse()
            core.start(request(address, "/api/sign-in/start").apply { lang?.let { addParameter("lang", it) } }, response)
            take(response)
            assertThat(response.status).isEqualTo(303)
            val location = URI(response.getHeader("Location")!!)
            return location.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) } +
                ("location" to location.toString())
        }

        fun callback(vararg parameters: Pair<String, String>): MockHttpServletResponse {
            val response = MockHttpServletResponse()
            core.callback(request(address, "/api/sign-in/callback", cookies).apply { parameters.forEach { (name, value) -> addParameter(name, value) } }, response)
            return take(response)
        }

        /** A whole sign-in: started here, checked by the stand-in instance as [account], and back. */
        fun signIn(provedAt: Instant? = null): MockHttpServletResponse {
            val asked = start()
            val code = instances.code(SignInCell.instanceOf(address), asked, account, provedAt ?: clock.instant())
            return callback("code" to code, "state" to asked.getValue("state"))
        }

        fun check(): Pair<SignIn, MockHttpServletResponse> {
            val response = MockHttpServletResponse()
            val answer = core.check(request(address, "/api/x", cookies), response)
            take(response)
            return answer to response
        }

        fun signOut(): MockHttpServletResponse {
            val response = MockHttpServletResponse()
            core.signOut(request(address, "/api/sign-out", cookies, "POST"), response)
            return take(response)
        }

        val session: Session get() = Session.read(seal.open(Seal.Purpose.SESSION, address, cookies.getValue("__Host-nitasi-session"))!!)!!
    }

    private fun signedIn(address: String = ADDRESS_A) = Browser(address).also { browser ->
        val back = browser.signIn()
        assertThat(back.getHeader("Location")).describedAs("the callback").isEqualTo("/")
    }

    /** [response] takes the cookie [name] away. (The mock response writes the attributes in an order of its own.) */
    private fun assertTakenAway(response: MockHttpServletResponse, name: String) {
        assertThat(response.getHeaders("Set-Cookie")).anySatisfy { line -> assertThat(line).startsWith("$name=;").contains("Max-Age=0").contains("Path=/") }
    }

    private fun failed(response: MockHttpServletResponse, outcome: String = "failed") {
        assertThat(response.status).isEqualTo(303)
        assertThat(response.getHeader("Location")).isEqualTo("/?sign-in=$outcome")
        assertThat(response.getHeaders("Set-Cookie")).noneMatch { it.startsWith("__Host-nitasi-session=") && !it.startsWith("__Host-nitasi-session=;") }
    }

    @Test
    fun `the start sends the browser to the instance of its address, with PKCE, a state and a nonce, and asks for a new sign-in`() {
        val browser = Browser(ADDRESS_A)
        val asked = browser.start()
        val instance = SignInCell.instanceOf(ADDRESS_A)

        assertThat(asked.getValue("location")).startsWith(instance.issuer + "/oauth/v2/authorize?")
        assertThat(asked).containsEntry("client_id", instance.clientId)
            .containsEntry("redirect_uri", "https://$ADDRESS_A/api/sign-in/callback")
            .containsEntry("response_type", "code").containsEntry("scope", "openid offline_access")
            .containsEntry("code_challenge_method", "S256").containsEntry("prompt", "login")
            .doesNotContainKey("ui_locales")
        // The cookie holds what the answer is checked against, and the browser cannot read it.
        val underWay = SignInUnderWay.read(seal.open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, browser.cookies.getValue("__Host-nitasi-sign-in"))!!)!!
        assertThat(underWay.state).isEqualTo(asked["state"])
        assertThat(underWay.nonce).isEqualTo(asked["nonce"])
        assertThat(underWay.challenge).isEqualTo(asked["code_challenge"])
        assertThat(underWay.verifier).isNotIn(asked.values)
        assertThat(underWay.began).isEqualTo(clock.instant())

        // Each start is a sign-in of its own.
        val other = Browser(ADDRESS_A).start()
        assertThat(other["state"]).isNotEqualTo(asked["state"])
        assertThat(other["nonce"]).isNotEqualTo(asked["nonce"])

        assertThat(Browser(ADDRESS_A).start(lang = "en")).containsEntry("ui_locales", "en")
        assertThat(Browser(ADDRESS_A).start(lang = "fr")).doesNotContainKey("ui_locales")
    }

    @Test
    fun `an address that has no sign-in starts none`() {
        val response = MockHttpServletResponse()
        flow.start(request("unknown.nitasi.test", "/api/sign-in/start"), response)
        assertThat(response.getHeader("Location")).isEqualTo("/?sign-in=unavailable")
        assertThat(response.getHeaders("Set-Cookie")).isEmpty()
    }

    @Test
    fun `the callback seals the session of the person the instance checked, for this address`() {
        val browser = Browser(ADDRESS_A)
        val back = browser.signIn()

        assertThat(back.getHeader("Location")).isEqualTo("/")
        assertTakenAway(back, "__Host-nitasi-sign-in")
        assertThat(back.getHeaders("Set-Cookie")).anySatisfy { line ->
            assertThat(line).startsWith("__Host-nitasi-session=${browser.cookies["__Host-nitasi-session"]};").contains("Max-Age=1800").contains("HttpOnly").contains("SameSite=Strict").contains("Secure").doesNotContain("Domain")
        }
        assertThat(browser.cookies).containsOnlyKeys("__Host-nitasi-session")
        assertThat(browser.session.tenant).isEqualTo(SignInCell.clinicA)
        assertThat(browser.session.account).isEqualTo(account)
        assertThat(browser.check().first).isEqualTo(SignIn.Valid(SignInCell.clinicA, AccountId(account)))
    }

    @Test
    fun `a callback counts only for the sign-in under way in this browser, once, and within ten minutes`() {
        val instance = SignInCell.instanceOf(ADDRESS_A)

        // No sign-in under way in this browser.
        val stranger = Browser(ADDRESS_A)
        val elsewhere = Browser(ADDRESS_A).start()
        failed(stranger.callback("code" to instances.code(instance, elsewhere, account, clock.instant()), "state" to elsewhere.getValue("state")))

        // Another state, two states, none.
        listOf(
            { asked: Map<String, String> -> arrayOf("state" to "x" + asked.getValue("state")) },
            { asked: Map<String, String> -> arrayOf("state" to asked.getValue("state"), "state" to asked.getValue("state")) },
            { _: Map<String, String> -> emptyArray() },
        ).forEach { states ->
            val browser = Browser(ADDRESS_A)
            val asked = browser.start()
            failed(browser.callback("code" to instances.code(instance, asked, account, clock.instant()), *states(asked)))
            // The cookie of the sign-in is gone with the first answer, right or wrong.
            assertThat(browser.cookies).isEmpty()
        }

        // Good for one answer: a callback that counts takes the cookie away as well.
        val once = Browser(ADDRESS_A)
        val asked = once.start()
        val back = once.callback("code" to instances.code(instance, asked, account, clock.instant()), "state" to asked.getValue("state"))
        assertThat(back.getHeader("Location")).isEqualTo("/")
        assertTakenAway(back, "__Host-nitasi-sign-in")

        // Ten minutes, and not a second more.
        listOf(600L to "/", 601L to "/?sign-in=failed").forEach { (seconds, outcome) ->
            val browser = Browser(ADDRESS_A)
            val started = browser.start()
            clock.move(Duration.ofSeconds(seconds))
            val code = instances.code(instance, started, account, clock.instant())
            assertThat(browser.callback("code" to code, "state" to started.getValue("state")).getHeader("Location")).describedAs("%d seconds", seconds).isEqualTo(outcome)
        }

        // The instance said no.
        val refused = Browser(ADDRESS_A)
        val no = refused.start()
        failed(refused.callback("error" to "access_denied", "state" to no.getValue("state"), "code" to instances.code(instance, no, account, clock.instant())))
        // No code.
        val empty = Browser(ADDRESS_A)
        failed(empty.callback("state" to empty.start().getValue("state")))
    }

    @Test
    fun `a sign-in under way at one address does not count at another`() {
        val atA = Browser(ADDRESS_A)
        val asked = atA.start()
        val code = instances.code(SignInCell.instanceOf(ADDRESS_A), asked, account, clock.instant())
        val atB = Browser(ADDRESS_B).apply { cookies.putAll(atA.cookies) }
        failed(atB.callback("code" to code, "state" to asked.getValue("state")))
    }

    @Test
    fun `a sign-in is refused unless the person proved who they are after it began`() {
        val browser = Browser(ADDRESS_A)
        val began = clock.instant()
        failed(browser.signIn(provedAt = began.minusSeconds(61)))
        // Nobody else holds the refresh token of a refused sign-in; the core withdraws it.
        assertThat(instances.revoked).hasSize(1)

        assertThat(browser.signIn(provedAt = began.minusSeconds(60)).getHeader("Location")).isEqualTo("/")
    }

    @Test
    fun `a code that the instance refuses signs nobody in, and an instance that does not answer is said to be unavailable`() {
        val browser = Browser(ADDRESS_A)
        val asked = browser.start()
        failed(browser.callback("code" to "made-up", "state" to asked.getValue("state")))

        instances.answering = false
        val other = Browser(ADDRESS_A)
        val again = other.start()
        failed(other.callback("code" to instances.code(SignInCell.instanceOf(ADDRESS_A), again, account, clock.instant()), "state" to again.getValue("state")), "unavailable")
    }

    @Test
    fun `within five minutes of its last re-check a session goes on without asking the instance`() {
        val browser = signedIn()
        clock.move(Duration.ofSeconds(299))
        val (answer, response) = browser.check()
        assertThat(answer).isInstanceOf(SignIn.Valid::class.java)
        assertThat(response.getHeaders("Set-Cookie")).isEmpty()
        assertThat(instances.refreshes.get()).isZero()
    }

    @Test
    fun `after five minutes the instance is asked, and the session goes on with its answer`() {
        val browser = signedIn()
        val before = browser.session
        clock.move(Duration.ofSeconds(300))
        val (answer, response) = browser.check()

        assertThat(answer).isEqualTo(SignIn.Valid(SignInCell.clinicA, AccountId(account)))
        assertThat(instances.refreshes.get()).isEqualTo(1)
        assertThat(response.getHeaders("Set-Cookie")).singleElement().asString().startsWith("__Host-nitasi-session=").contains("Max-Age=1800;")
        val after = browser.session
        assertThat(after.refreshToken).isNotEqualTo(before.refreshToken)
        assertThat(after.recheckedAt).isEqualTo(clock.instant())
        assertThat(after.madeAt).isEqualTo(before.madeAt)
    }

    @Test
    fun `a session whose refresh the instance refuses is ended, and its cookie taken away`() {
        val browser = signedIn()
        instances.refuseEverything = true
        clock.move(Duration.ofMinutes(6))
        val (answer, response) = browser.check()
        assertThat(answer).isEqualTo(SignIn.Invalid)
        assertTakenAway(response, "__Host-nitasi-session")
    }

    @Test
    fun `when the instance cannot be asked the request is refused and the session kept for when it answers again`() {
        val browser = signedIn()
        val sealed = browser.cookies.toMap()
        instances.answering = false
        clock.move(Duration.ofMinutes(6))
        val (answer, response) = browser.check()
        assertThat(answer).isEqualTo(SignIn.Unavailable)
        assertThat(response.getHeaders("Set-Cookie")).isEmpty()
        assertThat(browser.cookies).isEqualTo(sealed)

        instances.answering = true
        assertThat(browser.check().first).isInstanceOf(SignIn.Valid::class.java)
    }

    @Test
    fun `a session over is ended without asking the instance`() {
        val browser = signedIn()
        clock.move(Session.IDLE)
        val (answer, response) = browser.check()
        assertThat(answer).isEqualTo(SignIn.Invalid)
        assertTakenAway(response, "__Host-nitasi-session")
        assertThat(instances.refreshes.get()).isZero()
    }

    @Test
    fun `requests of one session that find its re-check due at once ask the instance once, and all go on`() {
        val browser = signedIn()
        clock.move(Duration.ofMinutes(5))
        val cookies = browser.cookies.toMap()
        instances.slow = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val answers = (1..6).map {
                pool.submit(
                    Callable {
                        val response = MockHttpServletResponse()
                        flow.check(request(ADDRESS_A, "/api/x", cookies), response) to response
                    },
                )
            }
            // All six are in before the instance answers the first.
            Thread.sleep(300)
            instances.slow!!.countDown()
            val done = answers.map { it.get(10, TimeUnit.SECONDS) }
            assertThat(done.map { it.first }).allMatch { it == SignIn.Valid(SignInCell.clinicA, AccountId(account)) }
            assertThat(instances.refreshes.get()).isEqualTo(1)
            val tokens = done.map { (_, response) ->
                val line = response.getHeaders("Set-Cookie").single()
                Session.read(seal.open(Seal.Purpose.SESSION, ADDRESS_A, line.substringAfter('=').substringBefore(';'))!!)!!.refreshToken
            }
            assertThat(tokens.toSet()).hasSize(1)
        } finally {
            pool.shutdownNow()
        }

        // A request that left the browser with the old cookie a little later goes on too, without asking again.
        clock.move(Duration.ofSeconds(30))
        val late = MockHttpServletResponse()
        assertThat(flow.check(request(ADDRESS_A, "/api/x", cookies), late)).isInstanceOf(SignIn.Valid::class.java)
        assertThat(instances.refreshes.get()).isEqualTo(1)
        // After a minute, the old cookie asks the instance itself, which no longer takes its refresh token.
        clock.move(Duration.ofSeconds(31))
        assertThat(flow.check(request(ADDRESS_A, "/api/x", cookies), MockHttpServletResponse())).isEqualTo(SignIn.Invalid)
    }

    @Test
    fun `a sign-out that meets a re-check under way ends the session that the re-check gave, and its cookie is refused at once`() {
        val browser = signedIn()
        val first = browser.session
        clock.move(Duration.ofMinutes(5))
        val cookies = browser.cookies.toMap()
        instances.slow = CountDownLatch(1)
        instances.entered = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // A request of the page finds the re-check due and asks the instance; the person signs out meanwhile.
            val page = pool.submit(Callable { MockHttpServletResponse().let { response -> flow.check(request(ADDRESS_A, "/api/x", cookies), response) to response } })
            assertThat(instances.entered!!.await(5, TimeUnit.SECONDS)).isTrue()
            val out = pool.submit(Callable { MockHttpServletResponse().also { flow.signOut(request(ADDRESS_A, "/api/sign-out", cookies, "POST"), it) } })
            Thread.sleep(200)
            instances.slow!!.countDown()
            val (answer, response) = page.get(10, TimeUnit.SECONDS)
            assertThat(out.get(10, TimeUnit.SECONDS).status).isEqualTo(204)

            // The page's request went on, with a new session...
            assertThat(answer).isInstanceOf(SignIn.Valid::class.java)
            val given = response.getHeaders("Set-Cookie").single().substringAfter('=').substringBefore(';')
            val next = Session.read(seal.open(Seal.Purpose.SESSION, ADDRESS_A, given)!!)!!
            assertThat(next.refreshToken).isNotEqualTo(first.refreshToken)
            // ...which sign-out ended at the instance, its refresh token withdrawn.
            assertThat(instances.ended).containsExactly(first.instanceSession)
            assertThat(instances.live).isEmpty()
            // Should that cookie reach the browser after sign-out's answer, it is refused at once.
            assertThat(Browser(ADDRESS_A).apply { this.cookies["__Host-nitasi-session"] = given }.check().first).isEqualTo(SignIn.Invalid)
            assertThat(Browser(ADDRESS_A).apply { this.cookies.putAll(cookies) }.check().first).isEqualTo(SignIn.Invalid)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a re-check that starts while the person signs out finds the session ended, and asks nothing`() {
        val browser = signedIn()
        clock.move(Duration.ofMinutes(5))
        val cookies = browser.cookies.toMap()
        instances.slow = CountDownLatch(1)
        instances.entered = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val out = pool.submit(Callable { MockHttpServletResponse().also { flow.signOut(request(ADDRESS_A, "/api/sign-out", cookies, "POST"), it) } })
            // Sign-out is asking the instance; a request of the page arrives with the same cookie, due for its re-check.
            assertThat(instances.entered!!.await(5, TimeUnit.SECONDS)).isTrue()
            val page = pool.submit(Callable { flow.check(request(ADDRESS_A, "/api/x", cookies), MockHttpServletResponse()) })
            Thread.sleep(200)
            instances.slow!!.countDown()
            assertThat(page.get(10, TimeUnit.SECONDS)).isEqualTo(SignIn.Invalid)
            assertThat(out.get(10, TimeUnit.SECONDS).status).isEqualTo(204)
            // Only sign-out asked the instance.
            assertThat(instances.refreshes.get()).isEqualTo(1)
            assertThat(instances.live).isEmpty()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `an answer of the instance that cannot be checked keeps no refresh token alive`() {
        val browser = signedIn()
        clock.move(Duration.ofMinutes(6))
        // The instance signs with a key that its list does not hold yet, and the list cannot be read again.
        instances.newKey = true
        instances.keyListFails = true
        assertThat(browser.check().first).isEqualTo(SignIn.Invalid)
        assertThat(instances.refreshes.get()).isEqualTo(1)
        assertThat(instances.live).isEmpty()

        // At the callback too.
        instances.newKey = false
        val other = Browser(ADDRESS_A)
        val asked = other.start()
        instances.newKey = true
        clock.move(Duration.ofMinutes(2))
        failed(other.callback("code" to instances.code(SignInCell.instanceOf(ADDRESS_A), asked, account, clock.instant()), "state" to asked.getValue("state")), "unavailable")
        assertThat(instances.live).isEmpty()
    }

    @Test
    fun `a session of another tenant, which only a holder of the session key could seal here, is ended and its refresh token sent nowhere`() {
        val browser = signedIn(ADDRESS_A)
        val forged = Browser(ADDRESS_B).apply { cookies["__Host-nitasi-session"] = sealedByHand(key, "session", ADDRESS_B, browser.session.write()) }
        // Within its five minutes it opens, and TenantFromAddress refuses it for naming another tenant.
        assertThat(forged.check().first).isEqualTo(SignIn.Valid(SignInCell.clinicA, AccountId(account)))
        clock.move(Duration.ofMinutes(5))
        assertThat(forged.check().first).isEqualTo(SignIn.Invalid)
        assertThat(instances.refreshes.get()).isZero()
    }

    @Test
    fun `the answer of one session's re-check is never given to another session`() {
        // Only a holder of the session key could make two sessions with one refresh token.
        val browser = signedIn()
        val session = browser.session
        clock.move(Duration.ofMinutes(5))
        assertThat(browser.check().first).isInstanceOf(SignIn.Valid::class.java)
        @Suppress("UNCHECKED_CAST")
        val written = json.readValue(session.write(), LinkedHashMap::class.java) as LinkedHashMap<String, Any>
        written["account"] = "348213051230990501"
        val another = Browser(ADDRESS_A).apply { cookies["__Host-nitasi-session"] = sealedByHand(key, "session", ADDRESS_A, json.writeValueAsBytes(written)) }
        assertThat(another.check().first).isEqualTo(SignIn.Invalid)
    }

    @Test
    fun `a session is re-checked only at an address of its own tenant`() {
        val browser = signedIn()
        clock.move(Duration.ofMinutes(5))
        val atB = Browser(ADDRESS_B).apply { cookies.putAll(browser.cookies) }
        assertThat(atB.check().first).isEqualTo(SignIn.Invalid)
        assertThat(instances.refreshes.get()).isZero()
    }

    @Test
    fun `signing out ends the session at the instance, withdraws its refresh token, and takes the cookie away`() {
        val browser = signedIn()
        val session = browser.session
        val kept = browser.cookies.toMap()
        val response = browser.signOut()

        assertThat(response.status).isEqualTo(204)
        assertTakenAway(response, "__Host-nitasi-session")
        assertThat(browser.cookies).isEmpty()
        assertThat(instances.ended).containsExactly(session.instanceSession)
        assertThat(instances.revoked).hasSize(1)
        assertThat(instances.live).isEmpty()

        // A copy of the cookie from before is refused at once in this copy of the core...
        val copy = Browser(ADDRESS_A).apply { cookies.putAll(kept) }
        assertThat(copy.check().first).isEqualTo(SignIn.Invalid)
        // ...and anywhere at its next re-check, for the instance no longer takes its refresh token.
        clock.move(Duration.ofMinutes(7))
        assertThat(Browser(ADDRESS_A).apply { cookies.putAll(kept) }.check().first).isEqualTo(SignIn.Invalid)

        // Without a session there is nothing to end, and the answer is the same.
        assertThat(Browser(ADDRESS_A).signOut().status).isEqualTo(204)
        assertThat(instances.ended).hasSize(1)
    }

    /** Signs [browser] out while its instance does not answer, and gives back a copy of its cookie taken before. */
    private fun signedOutUntold(browser: Browser): Map<String, String> {
        val kept = browser.cookies.toMap()
        instances.answering = false
        val out = browser.signOut()
        assertThat(out.status).isEqualTo(204)
        assertTakenAway(out, "__Host-nitasi-session")
        assertThat(instances.ended).isEmpty()
        return kept
    }

    @Test
    fun `a sign-out that the instance cannot be told of keeps a copy of the cookie refused after this copy of the core forgets it, and tells the instance then`() {
        val browser = signedIn()
        val session = browser.session
        val kept = signedOutUntold(browser)
        assertThat(signedOut.rows.keys.map { it.first }).containsExactly(session.tenant)

        // The instance answers again but has not been told yet, and this copy's memory of the sign-out has lapsed.
        instances.answering = true
        clock.move(Rechecks.SIGNED_OUT_KEPT.plusMinutes(1))
        val (answer, response) = Browser(ADDRESS_A).apply { cookies.putAll(kept) }.check()
        assertThat(answer).isEqualTo(SignIn.Invalid)
        assertTakenAway(response, "__Host-nitasi-session")
        // The copy that turned up carried the refresh token, so the instance is told of the sign-out now.
        assertThat(instances.live.keys).doesNotContain(session.refreshToken)
        assertThat(instances.live).isEmpty()
        assertThat(instances.ended).containsExactly(session.instanceSession)
    }

    @Test
    fun `a sign-out that the instance cannot be told of is refused by every copy of the core, and by one that has just started`() {
        val browser = signedIn()
        val kept = signedOutUntold(browser)
        instances.answering = true

        // Another copy, or this one restarted: it never saw the sign-out. The copy of the cookie is due for its re-check.
        val restarted = core()
        clock.move(SignInFlow.RECHECK_EVERY)
        val copy = Browser(ADDRESS_A, restarted).apply { cookies.putAll(kept) }
        assertThat(copy.check().first).isEqualTo(SignIn.Invalid)
        assertThat(instances.live).isEmpty()

        // Its own sessions go on as before.
        assertThat(signedIn(ADDRESS_A).check().first).isInstanceOf(SignIn.Valid::class.java)
    }

    @Test
    fun `the instance is told of a sign-out as soon as it answers again, and once`() {
        val browser = signedIn()
        val session = browser.session
        signedOutUntold(browser)

        flow.tellUntold()
        assertThat(instances.live.keys).contains(session.refreshToken)
        assertThat(instances.ended).isEmpty()

        instances.answering = true
        clock.move(Rechecks.TELL_EVERY)
        flow.tellUntold()
        assertThat(instances.live).isEmpty()
        assertThat(instances.ended).containsExactly(session.instanceSession)

        flow.tellUntold()
        assertThat(instances.ended).hasSize(1)
    }

    @Test
    fun `a sign-out is told and refused only until its session would be over anyway`() {
        val browser = signedIn()
        val session = browser.session
        signedOutUntold(browser)
        val overAt = signedOut.rows.values.single()
        assertThat(overAt).isEqualTo(session.over.plus(Session.CLOCK_DIFFERENCE))

        clock.move(Duration.between(clock.instant(), overAt))
        assertThat(signedOut.holds(session.tenant, signedOut.rows.keys.single().second, clock.instant())).isFalse()
        instances.answering = true
        flow.tellUntold()
        // Given up: by now the instance has dropped the unused refresh token by itself, and the cookie is over at the core.
        assertThat(instances.ended).isEmpty()
        flow.tellUntold()
        assertThat(instances.refreshes.get()).isZero()
    }

    @Test
    fun `when the record cannot be written this copy still refuses the cookie, and a re-check that cannot read it keeps the session for later`() {
        val browser = signedIn()
        signedOut.failing = true
        val kept = signedOutUntold(browser)
        assertThat(Browser(ADDRESS_A).apply { cookies.putAll(kept) }.check().first).isEqualTo(SignIn.Invalid)

        // A session due for its re-check whose tenant's record cannot be read: refused for now, and its cookie kept.
        instances.answering = true
        val other = signedIn()
        val sealed = other.cookies.toMap()
        clock.move(SignInFlow.RECHECK_EVERY)
        val (answer, response) = other.check()
        assertThat(answer).isEqualTo(SignIn.Unavailable)
        assertThat(response.getHeaders("Set-Cookie")).isEmpty()
        assertThat(other.cookies).isEqualTo(sealed)

        signedOut.failing = false
        assertThat(other.check().first).isInstanceOf(SignIn.Valid::class.java)
    }
}

/** The tenants' tables of signed-out sessions, in memory and shared by every copy of the core in a test. */
internal class KeptSignedOutSessions : SignedOutSessions {
    val rows = ConcurrentHashMap<Pair<sa.nitasi.core.tenancy.TenantId, String>, Instant>()

    @Volatile var failing = false

    override fun record(tenant: sa.nitasi.core.tenancy.TenantId, keys: Collection<String>, overAt: Instant, now: Instant) {
        if (failing) throw SignInUnavailable("the tenant's database does not answer")
        keys.forEach { rows.putIfAbsent(tenant to it, overAt) }
    }

    override fun holds(tenant: sa.nitasi.core.tenancy.TenantId, key: String, now: Instant): Boolean {
        if (failing) throw SignInUnavailable("the tenant's database does not answer")
        return rows[tenant to key]?.isAfter(now) == true
    }
}

/** A clock that the test moves. */
internal class MovableClock(private var now: Instant) : Clock() {
    @Synchronized
    fun move(by: Duration) {
        now = now.plus(by)
    }

    @Synchronized
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}

/**
 * The tenants' instances as the core talks to them, in memory: they give a code for a sign-in that
 * the test says was checked, exchange it once for tokens signed with the test's own keys, and take
 * each refresh token once, as Zitadel does.
 */
internal class StandInInstances(private val clock: Clock) : InstanceCalls {

    class Grant(val instance: InstanceOfAddress, val nonce: String, val challenge: String, val account: String, val instanceSession: String, val provedAt: Instant)

    private val codes = ConcurrentHashMap<String, Grant>()

    /** Refresh tokens that the instances still take. */
    val live = ConcurrentHashMap<String, Grant>()
    val refreshes = AtomicInteger()
    val ended: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val revoked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var answering = true
    @Volatile var refuseEverything = false
    @Volatile var slow: CountDownLatch? = null

    /** Counted down when a refresh reaches the instance, before [slow] holds it. */
    @Volatile var entered: CountDownLatch? = null

    /** The key list cannot be read, while tokens are still given. */
    @Volatile var keyListFails = false

    /** Tokens are signed with a key that the key list does not hold, as just after the instance changed its key. */
    @Volatile var newKey = false

    private val random = SecureRandom()
    private fun randomText() = base64Url(ByteArray(24).also(random::nextBytes))

    /** The code that the instance gives once its sign-in pages have checked [account], who proved who they are at [provedAt]. */
    fun code(instance: InstanceOfAddress, asked: Map<String, String>, account: String, provedAt: Instant): String =
        randomText().also { codes[it] = Grant(instance, asked.getValue("nonce"), asked.getValue("code_challenge"), account, "session-" + randomText(), provedAt) }

    override fun callbackOf(instance: InstanceOfAddress) = "https://${instance.address}/api/sign-in/callback"

    override fun keyList(instance: InstanceOfAddress): ByteArray {
        if (!answering || keyListFails) throw SignInUnavailable("not answering")
        return SignInCell.zitadelOf(instance.tenant).keyList()
    }

    override fun signIn(instance: InstanceOfAddress, code: String, verifier: String): InstanceCalls.Answer {
        if (!answering) return InstanceCalls.Answer.Unreachable("not answering")
        val grant = codes.remove(code) ?: return InstanceCalls.Answer.Refused("invalid_grant")
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        if (grant.instance.issuer != instance.issuer || grant.challenge != challenge) return InstanceCalls.Answer.Refused("invalid_grant")
        return tokens(grant, nonce = grant.nonce)
    }

    override fun refresh(instance: InstanceOfAddress, refreshToken: String): InstanceCalls.Answer {
        entered?.countDown()
        slow?.await(10, TimeUnit.SECONDS)
        if (!answering) return InstanceCalls.Answer.Unreachable("not answering")
        refreshes.incrementAndGet()
        if (refuseEverything) return InstanceCalls.Answer.Refused("invalid_request: Errors.User.NotActive")
        val grant = live.remove(refreshToken)?.takeIf { it.instance.issuer == instance.issuer } ?: return InstanceCalls.Answer.Refused("invalid_request: Errors.OIDCSession.RefreshTokenInvalid")
        return tokens(grant, nonce = grant.nonce)
    }

    override fun endSession(instance: InstanceOfAddress, idToken: String): Boolean {
        if (!answering) return false
        val content = json.readTree(java.util.Base64.getUrlDecoder().decode(idToken.split('.')[1]))
        ended += content.path("sid").asString()
        return true
    }

    override fun revoke(instance: InstanceOfAddress, refreshToken: String): Boolean {
        if (!answering) return false
        revoked += refreshToken
        live.remove(refreshToken)
        return true
    }

    private fun tokens(grant: Grant, nonce: String): InstanceCalls.Answer.Tokens {
        val now = clock.instant().epochSecond
        val instance = grant.instance
        val signing = SignInCell.zitadelOf(instance.tenant)
        val idToken = signing.token(
            header = mapOf("alg" to "RS256", "kid" to if (newKey) "a-key-not-listed-yet" else signing.keyId, "typ" to "JWT"),
            claims = mapOf(
                "iss" to instance.issuer, "sub" to grant.account, "aud" to listOf(instance.clientId, "348213051230990300"), "azp" to instance.clientId,
                "iat" to now, "exp" to now + 300, "auth_time" to grant.provedAt.epochSecond, "nonce" to nonce,
                "amr" to listOf("pwd", "otp", "mfa"), "sid" to grant.instanceSession,
            ),
        )
        val refreshToken = randomText()
        live[refreshToken] = grant
        return InstanceCalls.Answer.Tokens(idToken, refreshToken)
    }
}
