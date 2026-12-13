package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import sa.nitasi.core.NitasiCoreApplication
import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.TwoTenantCell
import sa.nitasi.core.tenancy.routing.TenantRouting
import sa.nitasi.core.tenancy.web.RawHttp
import sa.nitasi.core.tenancy.web.TEST_ENDPOINT_PROFILE
import sa.nitasi.core.tenancy.web.TenantFromAddress
import sa.nitasi.migrate.SignInSettings
import sa.nitasi.migrate.TestSignIn
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Sign-in and sign-out at the core, against the real Zitadel of the developer machine or the
 * pipeline (docs/sign-in.md, "Tests that prove it", steps 5 and 6). The core runs as it is built,
 * with no stand-in for sign-in: the only way to its tenants' data is a session that it sealed after
 * a sign-in at the tenant's own instance. The test does what a browser and Zitadel's sign-in pages
 * do ([BrowserAt], [SignInPagesInTests]).
 *
 * The core reaches Zitadel through a relay ([ZitadelRelay]) that a test can cut, to see what the
 * core does when the real Zitadel cannot be reached. The sign-in pages reach it directly, as they
 * do in the cell.
 *
 * Where a test needs a session as it would be minutes or hours later, it seals one by hand with the
 * cell's session key ([TwoTenantCell.asIfEarlier]), with the real refresh token in it, so that the
 * instance is asked as it would be then.
 */
@Tag("integration")
@ActiveProfiles(TEST_ENDPOINT_PROFILE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["nitasi.tenancy.catalogue-refresh=1h"])
internal class SignInAtTheCoreIT(
    @Autowired private val routing: TenantRouting,
    @Value("\${local.server.port}") private val port: Int,
) {

    companion object {
        private val cell = TwoTenantCell("signin")
        private val pages = SignInPagesInTests.shared
        private val relay = ZitadelRelay(TestSignIn.settings().apiUrl)

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheCell(registry: DynamicPropertyRegistry) {
            cell.create()
            cell.pointTheCoreAt(registry)
            registry.add(SignInSettings.API_URL) { relay.url }
        }

        @JvmStatic
        @AfterAll
        fun removeCell() {
            relay.close()
            cell.remove()
        }

        private const val WHO = "/api/test/who-signed-in"
    }

    private val sessionCookie get() = cell.sessionCookie
    private val underWayCookie get() = UnderWayCookie(cell.tenantOrigin.secure).name
    private val signInOrigin = TestSignIn.settings().signInOrigin

    private fun browserAt(tenant: SyntheticTenant) = cell.browserAt(port, tenant)

    private fun query(uri: URI): Map<String, String> =
        uri.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }

    /** The start of a sign-in in [browser]: where the core sends it. */
    private fun start(browser: BrowserAt): URI {
        val answer = browser.get(TenantFromAddress.START_PATH)
        assertThat(answer.status).describedAs("the start of a sign-in: %s", answer).isEqualTo(303)
        return URI(answer.header("location")!!)
    }

    /** A whole sign-in in [browser] as [tenant]'s first administrator, with [session] of the instance (by default, one that checked them just now). */
    private fun signIn(browser: BrowserAt, tenant: SyntheticTenant, session: InstanceSession = pages.checkedSession(tenant)): RawHttp.Response =
        pages.signIn(browser, tenant, session)

    private fun signedIn(tenant: SyntheticTenant): BrowserAt = cell.signedIn(port, tenant).also { browser ->
        assertThat(browser.cookies).containsOnlyKeys(sessionCookie)
    }

    /** The session that [browser] holds, opened with the cell's session key. */
    private fun sessionIn(browser: BrowserAt): Session = cell.sessionIn(browser)

    /** [session] as it would be if it had been made [made] seconds ago and last re-checked [rechecked] seconds ago, sealed into [browser]'s cookie. */
    private fun asIfEarlier(browser: BrowserAt, session: Session, made: Long, rechecked: Long) = cell.asIfEarlier(browser, session, made, rechecked)

    /** The instance of [tenant]'s address, and the core's calls to Zitadel as the core makes them, past the relay. */
    private fun callsAt(tenant: SyntheticTenant): Pair<InstanceOfAddress, ZitadelInstanceCalls> =
        InstanceOfAddress.of(routing.catalogue.snapshot!!, tenant.address, signInOrigin)!! to
            ZitadelInstanceCalls(TestSignIn.settings().apiUrl, cell.tenantOrigin, ApplicationKeys(cell.signInKeys), Clock.systemUTC())

    private fun assertSignInRequired(answer: RawHttp.Response) {
        assertThat(answer.status).describedAs("%s", answer).isEqualTo(401)
        assertThat(answer.body).isEqualTo("""{"error":"sign_in_required"}""")
    }

    @Test
    fun `each tenant's staff sign in at the tenant's own instance, and its modules see the tenant and the account`() {
        listOf(cell.clinicA, cell.clinicB, cell.hospital).forEach { tenant ->
            val browser = browserAt(tenant)
            val startAnswer = browser.get(TenantFromAddress.START_PATH)
            assertThat(startAnswer.status).isEqualTo(303)
            assertThat(startAnswer.header("cache-control")).isEqualTo("no-store")

            // Sent to the tenant's own instance, by the sign-in address that the catalogue keeps for this address.
            val location = URI(startAnswer.header("location")!!)
            assertThat("${location.scheme}://${location.rawAuthority}").isEqualTo(signInOrigin.of(pages.signInHostOf(tenant)))
            assertThat(location.rawPath).isEqualTo("/oauth/v2/authorize")
            val asked = query(location)
            assertThat(asked).containsEntry("client_id", tenant.signIn!!.clientId)
                .containsEntry("redirect_uri", cell.tenantOrigin.of(tenant.address) + TenantFromAddress.CALLBACK_PATH)
                .containsEntry("response_type", "code").containsEntry("scope", "openid offline_access")
                .containsEntry("code_challenge_method", "S256").containsEntry("prompt", "login")
            assertThat(asked["state"]).hasSize(43)
            assertThat(asked["nonce"]).hasSize(43).isNotEqualTo(asked["state"])
            assertThat(asked["code_challenge"]).hasSize(43)
            // What the callback needs is kept sealed in the browser, and nowhere else.
            assertThat(startAnswer.headers["set-cookie"]).singleElement().satisfies({ line ->
                assertThat(line).startsWith("$underWayCookie=").endsWith("; Max-Age=600; Path=/; HttpOnly; SameSite=Strict").doesNotContain("Domain")
            })
            assertThat(browser.cookies.getValue(underWayCookie)).doesNotContain(asked["state"]).doesNotContain(asked["nonce"])

            val back = browser.get(pathOf(pages.finish(tenant, pages.authorize(location.toString()), pages.checkedSession(tenant))))
            assertThat(back.status).describedAs("%s", back).isEqualTo(303)
            assertThat(back.header("location")).isEqualTo("/")
            assertThat(back.headers["set-cookie"]).containsExactlyInAnyOrder(
                "$underWayCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict",
                "$sessionCookie=${browser.cookies[sessionCookie]}; Max-Age=1800; Path=/; HttpOnly; SameSite=Strict",
            )

            val who = browser.get(WHO)
            assertThat(who.status).describedAs("%s", who).isEqualTo(200)
            assertThat(who.body).isEqualTo("tenant=${tenant.id};account=${tenant.signIn!!.firstAdminId}")
            assertThat(sessionIn(browser).tenant).isEqualTo(tenant.id)
        }
    }

    @Test
    fun `a session is refused at another tenant's address, and so is a code of another tenant's instance`() {
        val atA = signedIn(cell.clinicA)
        assertThat(atA.get(WHO).status).isEqualTo(200)

        listOf(cell.clinicB, cell.hospital).forEach { other ->
            val carried = browserAt(other).apply { cookies.putAll(atA.cookies) }
            val answer = carried.get(WHO)
            assertSignInRequired(answer)
            assertThat(answer.headers["set-cookie"]).containsExactly("$sessionCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict")
        }

        // Clinic B's browser has a sign-in under way. A code that clinic A's instance gave is sent to
        // clinic B's callback with clinic B's own state: the core asks clinic B's instance, which
        // never gave that code.
        val atB = browserAt(cell.clinicB)
        val stateOfB = query(start(atB))["state"]!!
        val ofA = pages.finish(cell.clinicA, pages.authorize(start(browserAt(cell.clinicA)).toString()), pages.checkedSession(cell.clinicA))
        val codeOfA = query(ofA)["code"]!!
        val answer = atB.get("${TenantFromAddress.CALLBACK_PATH}?code=$codeOfA&state=$stateOfB")
        assertThat(answer.status).isEqualTo(303)
        assertThat(answer.header("location")).isEqualTo("/?sign-in=failed")
        assertThat(atB.cookies).isEmpty()
        assertSignInRequired(atB.get(WHO))
    }

    @Test
    fun `the re-check moves a session on after five minutes, and requests that find it due at once all go on`() {
        val browser = signedIn(cell.hospital)
        val before = sessionIn(browser)
        // Still within the five minutes: no re-check, no new cookie.
        asIfEarlier(browser, before, made = 240, rechecked = 240)
        assertThat(browser.get(WHO).headers["set-cookie"]).isNull()

        asIfEarlier(browser, before, made = 301, rechecked = 301)
        val cookie = "Cookie: $sessionCookie=${browser.cookies[sessionCookie]}"
        val asked = Instant.now()
        val pool = Executors.newFixedThreadPool(4)
        val answers = try {
            pool.invokeAll(List(4) { Callable { RawHttp.get(port, browser.address, WHO, cookie) } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
        answers.forEach { answer ->
            assertThat(answer.status).describedAs("%s", answer).isEqualTo(200)
            assertThat(answer.body).isEqualTo("tenant=${cell.hospital.id};account=${before.account}")
        }
        val next = answers.map { answer ->
            val line = answer.headers["set-cookie"]!!.single()
            Session.read(Seal(SessionKeys.of(cell.sessionKey)).open(Seal.Purpose.SESSION, browser.address, line.substringAfter("=").substringBefore(";"))!!)!!
        }
        // One re-check for all four: the instance's new refresh token, the same in each.
        assertThat(next.map { it.refreshToken }.toSet()).singleElement().isNotEqualTo(before.refreshToken)
        assertThat(next.first().recheckedAt).isAfterOrEqualTo(asked.minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
        assertThat(next.first().instanceSession).isEqualTo(before.instanceSession)

        // A request that left the browser with the old cookie before the new one arrived goes on too.
        val late = RawHttp.get(port, browser.address, WHO, cookie)
        assertThat(late.status).isEqualTo(200)
        assertThat(late.headers["set-cookie"]).singleElement().asString().startsWith("$sessionCookie=")
    }

    @Test
    fun `a session ends at its re-check once the account is deactivated at the instance`() {
        val browser = signedIn(cell.clinicB)
        val session = sessionIn(browser)
        pages.deactivate(cell.clinicB)
        try {
            // Until the re-check is due, the session goes on (known limit 4).
            assertThat(browser.get(WHO).status).isEqualTo(200)
            asIfEarlier(browser, session, made = 301, rechecked = 301)
            assertSignInRequired(browser.get(WHO))
            assertThat(browser.cookies).isEmpty()
        } finally {
            pages.reactivate(cell.clinicB)
        }
    }

    @Test
    fun `a session ends at its re-check once the account is locked at the instance, at its own address as at another`() {
        val browser = signedIn(cell.clinicA)
        val session = sessionIn(browser)
        // A session of the same account at the hospital's address is no way round it: it does not open there.
        val carried = cell.browserAt(port, cell.hospital).apply { cookies.putAll(browser.cookies) }
        pages.lock(cell.clinicA)
        try {
            // Until the re-check is due, the session goes on (known limit 4).
            assertThat(browser.get(WHO).status).isEqualTo(200)
            assertSignInRequired(carried.get(WHO))
            asIfEarlier(browser, session, made = 301, rechecked = 301)
            assertSignInRequired(browser.get(WHO))
            assertThat(browser.cookies).isEmpty()
            // The instance refuses the refresh token of a locked account.
            val (instance, calls) = callsAt(cell.clinicA)
            assertThat(calls.refresh(instance, session.refreshToken)).isInstanceOf(InstanceCalls.Answer.Refused::class.java)
        } finally {
            pages.unlock(cell.clinicA)
        }
        // Unlocked, the person signs in again.
        assertThat(signedIn(cell.clinicA).get(WHO).status).isEqualTo(200)
    }

    @Test
    fun `when the instance cannot be reached nobody signs in, a session due for its re-check is refused and kept, and it goes on once the instance answers`() {
        // One check of the person at the instance signs in both browsers, and the newcomer below.
        val checked = pages.checkedSession(cell.hospital)
        val browser = cell.signedIn(port, cell.hospital, session = checked)
        val fresh = cell.signedIn(port, cell.hospital, session = checked)
        val session = sessionIn(browser)
        asIfEarlier(browser, session, made = 301, rechecked = 301)
        val due = browser.cookies.getValue(sessionCookie)
        relay.cut()
        try {
            // Not yet due: no need to ask, so the session goes on.
            assertThat(fresh.get(WHO).status).isEqualTo(200)

            // Due: refused, and the cookie kept for when the instance answers again.
            val refused = browser.get(WHO)
            assertThat(refused.status to refused.body).isEqualTo(503 to """{"error":"sign_in_unavailable"}""")
            assertThat(refused.headers["set-cookie"]).isNull()
            assertThat(browser.cookies.getValue(sessionCookie)).isEqualTo(due)

            // A new sign-in starts (the core needs nothing from the instance for that), and its callback cannot exchange the code.
            val newcomer = browserAt(cell.hospital)
            val back = signIn(newcomer, cell.hospital, checked)
            assertThat(back.status).isEqualTo(303)
            assertThat(back.header("location")).isEqualTo("/?sign-in=unavailable")
            assertThat(newcomer.cookies).isEmpty()
        } finally {
            relay.restore()
        }
        val again = browser.get(WHO)
        assertThat(again.status).describedAs("%s", again).isEqualTo(200)
        assertThat(sessionIn(browser).refreshToken).isNotEqualTo(session.refreshToken)
        assertThat(sessionIn(browser).instanceSession).isEqualTo(session.instanceSession)
    }

    /** How many sign-outs of [tenant] its database keeps under the key of [session] at [tenant]'s address. */
    private fun recorded(tenant: SyntheticTenant, session: Session): Long {
        val key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("${callsAt(tenant).first.issuer}\n${session.refreshToken}".toByteArray(Charsets.UTF_8)))
        return tenant.database.asAdmin { it.queryForObject("select count(*) from signed_out_session where tenant_id = ? and token_hash = ?", Long::class.java, tenant.id.value, key)!! }
    }

    @Test
    fun `signing out while the instance cannot be reached keeps the session refused in the tenant's database, and the instance is told once it answers`() {
        val browser = signedIn(cell.clinicB)
        val session = sessionIn(browser)
        val copy = browserAt(cell.clinicB).apply { cookies.putAll(browser.cookies) }
        relay.cut()
        try {
            val out = browser.post(TenantFromAddress.SIGN_OUT_PATH)
            assertThat(out.status).isEqualTo(204)
            assertThat(browser.cookies).isEmpty()
            // This copy of the core refuses a copy of the cookie at once, and every copy finds the sign-out in the tenant's database.
            assertSignInRequired(copy.get(WHO))
            assertThat(recorded(cell.clinicB, session)).isEqualTo(1)
            assertThat(pages.sessionExists(cell.clinicB, session.instanceSession)).isTrue()
        } finally {
            relay.restore()
        }
        // Told at the core's next turn: the instance's session ends, and its refresh token is withdrawn.
        val until = Instant.now().plus(Rechecks.TELL_EVERY.multipliedBy(3))
        while (pages.sessionExists(cell.clinicB, session.instanceSession) && Instant.now().isBefore(until)) Thread.sleep(1000)
        assertThat(pages.sessionExists(cell.clinicB, session.instanceSession)).describedAs("the instance's session, %s after it answers again", Rechecks.TELL_EVERY.multipliedBy(3)).isFalse()
        val (instance, calls) = callsAt(cell.clinicB)
        assertThat(calls.refresh(instance, session.refreshToken)).isInstanceOf(InstanceCalls.Answer.Refused::class.java)
    }

    /**
     * Another copy of the core, over the same cell and Zitadel, reaching Zitadel through [through].
     * Started as the core starts, with nothing of this core's memory: stopping it and starting
     * another is what a restart does.
     */
    private fun anotherCopy(through: ZitadelRelay): ConfigurableApplicationContext {
        val settings = cell.coreSettings() + mapOf(
            SignInSettings.API_URL to through.url,
            "server.port" to "0",
            "management.server.port" to "0",
            "nitasi.tenancy.catalogue-refresh" to "1h",
        )
        // As arguments, which come before the machine's variables and application.yaml, as a test's own settings do.
        return SpringApplicationBuilder(NitasiCoreApplication::class.java).run(*settings.map { (name, value) -> "--$name=$value" }.toTypedArray())
    }

    @Test
    fun `a sign-out that the instance could not be told of is refused by a copy of the core that never saw it, as after a restart, and that copy tells the instance`() {
        val itsOwnRelay = ZitadelRelay(TestSignIn.settings().apiUrl)
        val session: Session
        val copy: BrowserAt
        try {
            anotherCopy(itsOwnRelay).use { other ->
                val otherPort = (other as WebServerApplicationContext).webServer!!.port
                val browser = cell.signedIn(otherPort, cell.hospital)
                session = sessionIn(browser)
                // A copy of the cookie, which will come to this copy of the core.
                copy = browserAt(cell.hospital).apply { cookies.putAll(browser.cookies) }
                itsOwnRelay.cut()
                assertThat(browser.post(TenantFromAddress.SIGN_OUT_PATH).status).isEqualTo(204)
                assertThat(recorded(cell.hospital, session)).isEqualTo(1)
            }
            // That copy is stopped: what it remembered of the sign-out, and its turns of telling the instance, are gone.
        } finally {
            itsOwnRelay.close()
        }
        // Here, with the instance answering, the copy of the cookie is due for its re-check. Without the
        // record the instance would take its refresh token and the session would go on.
        assertThat(pages.sessionExists(cell.hospital, session.instanceSession)).isTrue()
        asIfEarlier(copy, session, made = 301, rechecked = 301)
        assertSignInRequired(copy.get(WHO))
        assertThat(copy.cookies).isEmpty()

        // The copy carried the refresh token, and this copy of the core told the instance with it.
        assertThat(pages.sessionExists(cell.hospital, session.instanceSession)).isFalse()
        val (instance, calls) = callsAt(cell.hospital)
        assertThat(calls.refresh(instance, session.refreshToken)).isInstanceOf(InstanceCalls.Answer.Refused::class.java)
    }

    @Test
    fun `signing out ends the session at the core and at the instance`() {
        val browser = signedIn(cell.clinicA)
        val session = sessionIn(browser)
        assertThat(pages.sessionExists(cell.clinicA, session.instanceSession)).isTrue()
        val copy = browserAt(cell.clinicA).apply { cookies.putAll(browser.cookies) }

        // Only a page of the address itself can sign its person out.
        assertThat(browser.post(TenantFromAddress.SIGN_OUT_PATH, from = null).status).isEqualTo(403)
        assertThat(browser.post(TenantFromAddress.SIGN_OUT_PATH, from = cell.tenantOrigin.of(cell.clinicB.address)).status).isEqualTo(403)
        assertThat(browser.cookies).containsOnlyKeys(sessionCookie)

        val out = browser.post(TenantFromAddress.SIGN_OUT_PATH)
        assertThat(out.status).isEqualTo(204)
        assertThat(out.headers["set-cookie"]).containsExactly("$sessionCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict")
        assertThat(browser.cookies).isEmpty()
        assertSignInRequired(browser.get(WHO))

        // The instance's own session is gone, so its sign-in pages would ask again.
        assertThat(pages.sessionExists(cell.clinicA, session.instanceSession)).isFalse()
        // And its refresh token is withdrawn, which ending that session does not do (found in step 5).
        val (instance, calls) = callsAt(cell.clinicA)
        assertThat(calls.refresh(instance, session.refreshToken)).isInstanceOf(InstanceCalls.Answer.Refused::class.java)

        // A copy of the cookie taken before is refused at its next re-check.
        asIfEarlier(copy, session, made = 301, rechecked = 301)
        assertSignInRequired(copy.get(WHO))

        // Signing out again, or with no session, is answered the same.
        assertThat(browser.post(TenantFromAddress.SIGN_OUT_PATH).status).isEqualTo(204)
    }

    @Test
    fun `a session is over after thirty minutes without use, and twelve hours after the sign-in`() {
        val browser = signedIn(cell.hospital)
        val session = sessionIn(browser)

        // Due for its re-check, and not over: the instance is asked and answers. The margin covers the
        // time the instance takes: a session over by the time its answer comes gets no next session.
        asIfEarlier(browser, session, made = 1780, rechecked = 1780)
        assertThat(browser.get(WHO).status).isEqualTo(200)

        asIfEarlier(browser, session, made = 1800, rechecked = 1800)
        assertSignInRequired(browser.get(WHO))

        val end = Session.LONGEST.seconds
        asIfEarlier(browser, session, made = end, rechecked = 60)
        assertSignInRequired(browser.get(WHO))
    }

    @Test
    fun `a suspended tenant is refused at once, whatever its sessions`() {
        val suspended = cell.createTenant("clinic-s", cell.scratch.shared, "عيادة تجريبية س", "Synthetic Clinic S")
        routing.refreshCatalogue()
        val browser = signedIn(suspended)
        assertThat(browser.get(WHO).status).isEqualTo(200)

        cell.scratch.setStatus(suspended.id, "suspended")
        routing.refreshCatalogue()

        listOf(browser.get(WHO), browser.get(TenantFromAddress.START_PATH)).forEach { answer ->
            assertThat(answer.status).describedAs("%s", answer).isEqualTo(403)
            assertThat(answer.body).isEqualTo("""{"error":"tenant_not_active"}""")
        }
        // Its staff can still sign out, which takes the cookie away.
        assertThat(browser.post(TenantFromAddress.SIGN_OUT_PATH).status).isEqualTo(204)
        assertThat(browser.cookies).isEmpty()
        // The others are served as before.
        assertThat(signedIn(cell.clinicB).get(WHO).status).isEqualTo(200)
    }

    @Test
    fun `a sign-in that comes back with nothing asked is refused, however the request was changed`() {
        // A person signs in. Zitadel's sign-in pages keep their session of the instance in the browser.
        val browser = browserAt(cell.clinicA)
        val instanceSession = pages.checkedSession(cell.clinicA)
        assertThat(signIn(browser, cell.clinicA, instanceSession).header("location")).isEqualTo("/")

        // More than a minute later the core's session has ended, here by the browser dropping it, and
        // someone at the same browser starts a sign-in. The pages find their session and send the
        // browser straight back, with nothing asked: the person proved who they are before this
        // sign-in began.
        Thread.sleep(62_000)
        browser.cookies.clear()
        val answer = signIn(browser, cell.clinicA, instanceSession)
        assertThat(answer.status).isEqualTo(303)
        assertThat(answer.header("location")).isEqualTo("/?sign-in=failed")
        assertThat(browser.cookies).isEmpty()

        // Asked again, the person signs in.
        assertThat(signIn(browser, cell.clinicA).header("location")).isEqualTo("/")
    }

    @Test
    fun `a callback counts only for the sign-in under way in this browser, once, and within ten minutes`() {
        val browser = browserAt(cell.hospital)
        fun failed(answer: RawHttp.Response) {
            assertThat(answer.status).describedAs("%s", answer).isEqualTo(303)
            assertThat(answer.header("location")).isEqualTo("/?sign-in=failed")
            assertThat(browser.cookies).doesNotContainKey(sessionCookie)
        }
        val callback = TenantFromAddress.CALLBACK_PATH
        // The person is checked once, just now; each case below gets a real code of the instance for
        // its own sign-in, so that only the rule under test stands between it and a session.
        val checked = pages.checkedSession(cell.hospital)
        fun codeFor(location: URI): String = query(pages.finish(cell.hospital, pages.authorize(location.toString()), checked))["code"]!!

        // No sign-in under way in this browser: the code and state of another browser's.
        val elsewhere = start(browserAt(cell.hospital))
        failed(browser.get("$callback?code=${codeFor(elsewhere)}&state=${query(elsewhere)["state"]}"))

        // Another state than the one this browser was given; and the cookie of the sign-in is used up.
        val first = start(browser)
        val state = query(first)["state"]!!
        val code = codeFor(first)
        failed(browser.get("$callback?code=$code&state=x$state"))
        assertThat(browser.cookies).isEmpty()
        failed(browser.get("$callback?code=$code&state=$state"))

        // The instance said no, though it gave a code as well.
        val again = start(browser)
        failed(browser.get("$callback?error=access_denied&code=${codeFor(again)}&state=${query(again)["state"]}"))

        // Begun more than ten minutes ago.
        val lateStart = start(browser)
        val late = query(lateStart)["state"]!!
        val lateCode = codeFor(lateStart)
        val sealed = browser.cookies.getValue(underWayCookie)
        val now = Instant.now()
        val underWay = SignInUnderWay.read(Seal(SessionKeys.of(cell.sessionKey)).open(Seal.Purpose.SIGN_IN_UNDER_WAY, browser.address, sealed)!!)!!
        @Suppress("UNCHECKED_CAST")
        val written = json.readValue(underWay.write(), LinkedHashMap::class.java) as LinkedHashMap<String, Any>
        written["began"] = now.epochSecond - 601
        browser.cookies[underWayCookie] = sealedByHand(
            cell.sessionKey, "sign-in-under-way", browser.address, json.writeValueAsBytes(written), keyLabel = "sign-in-under-way/${now.epochSecond / 3600}",
        )
        failed(browser.get("$callback?code=$lateCode&state=$late"))

        // And the same person, with nothing broken, is signed in.
        val good = start(browser)
        assertThat(browser.get("$callback?code=${codeFor(good)}&state=${query(good)["state"]}").header("location")).isEqualTo("/")
    }

    @Test
    fun `a request that changes something is refused unless a page of the address itself sent it`() {
        val browser = signedIn(cell.clinicB)
        val fromA = browser.post(WHO, from = cell.tenantOrigin.of(cell.clinicA.address))
        assertThat(fromA.status).isEqualTo(403)
        assertThat(fromA.body).isEqualTo("""{"error":"wrong_origin"}""")
        assertThat(browser.post(WHO, from = null).status).isEqualTo(403)
        // From its own page the request passes the door and meets the endpoint, which takes no POST.
        assertThat(browser.post(WHO).status).isEqualTo(405)
        assertThat(browser.post(WHO, "Sec-Fetch-Site: same-origin", from = null).status).isEqualTo(405)
    }
}
