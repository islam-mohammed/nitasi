package sa.nitasi.core.tenancy.web

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.CurrentAccount
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import sa.nitasi.core.tenancy.routing.SignInPage
import sa.nitasi.migrate.OriginForm
import java.time.Instant
import java.util.UUID

/** The filter's own rules, with no database and no server (docs/tenancy.md, "Finding the tenant"). */
class TenantFromAddressTest {

    private val clinicA = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    private val clinicB = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f71")
    private val database = UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f7f")

    private fun listed(id: TenantId, status: String, vararg addresses: String) =
        ListedTenant(id, status, database, addresses.toList(), SignInPage("عيادة", "Clinic $id", listOf("ar", "en")))

    private fun snapshot(vararg tenants: ListedTenant) = CatalogueSnapshot(emptyMap(), tenants.associateBy { it.id }, Instant.EPOCH)

    private val cell = snapshot(listed(clinicA, "active", "clinic-a.nitasi.test"), listed(clinicB, "suspended", "clinic-b.nitasi.test"))

    private val account = AccountId("348213051230990500")

    /** How a tenant's address is reached in production. */
    private val origin = OriginForm.parse("NITASI_TENANT_ORIGIN", "https://{host}")

    /** A request to [host] for [path]; [signIn] is what the sign-in check answers for it. */
    private fun run(
        host: String,
        path: String = "/api/x",
        signIn: SignIn = SignIn.Valid(clinicA, account),
        snapshot: CatalogueSnapshot? = cell,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        paths: BeforeSignIn = NoPathsBeforeSignIn,
        chain: FilterChain = FilterChain { _, _ -> },
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest(method, path).apply {
            serverName = host
            headers.forEach { (name, value) -> addHeader(name, value) }
        }
        val response = MockHttpServletResponse()
        TenantFromAddress({ snapshot }, SignInCheck { _, _ -> signIn }, paths, origin).doFilter(request, response, chain)
        return response
    }

    @Test
    fun `an address is read as the catalogue keeps it, and nothing else counts as one`() {
        assertThat(TenantFromAddress.addressOf("Clinic-A.Nitasi.TEST.")).isEqualTo("clinic-a.nitasi.test")
        assertThat(TenantFromAddress.addressOf("clinic-a.nitasi.test")).isEqualTo("clinic-a.nitasi.test")
        listOf(null, "", "localhost", "127.0.0.1", "[::1]", "clinic-a.nitasi.test..", "-a.nitasi.test", "a_b.nitasi.test",
            "clinic-a.nitasi.test:443", "clinic-a.nitasi.test/x", "عيادة.nitasi.test", "a".repeat(250) + ".test").forEach {
            assertThat(TenantFromAddress.addressOf(it)).describedAs(it).isNull()
        }

        // Every label below is valid, so only the length decides: at most 253 characters, as in the
        // catalogue, plus the final dot that may end a full name.
        val labels = List(3) { "a".repeat(63) }.joinToString(".")
        val longest = "$labels.${"b".repeat(56)}.test"
        assertThat(longest).hasSize(253)
        assertThat(TenantFromAddress.addressOf(longest)).isEqualTo(longest)
        assertThat(TenantFromAddress.addressOf("$longest.")).isEqualTo(longest)
        listOf("$labels.${"b".repeat(57)}.test", "$labels.${"b".repeat(57)}.test.", "$labels.$labels.test").forEach {
            assertThat(TenantFromAddress.addressOf(it)).describedAs("%d characters", it.length).isNull()
        }
    }

    @Test
    fun `each refusal of the routing has its answer`() {
        assertThat(TenantNotServed.Reason.entries.associateWith { TenantFromAddress.refusalFor(it) }).isEqualTo(
            mapOf(
                TenantNotServed.Reason.CATALOGUE_NOT_READ to Refusal.UNAVAILABLE,
                TenantNotServed.Reason.UNKNOWN_TENANT to Refusal.NOT_FOUND,
                TenantNotServed.Reason.TENANT_NOT_ACTIVE to Refusal.NOT_ACTIVE,
                TenantNotServed.Reason.DATABASE_REFUSED to Refusal.UNAVAILABLE,
                TenantNotServed.Reason.DATABASE_UNREACHABLE to Refusal.UNAVAILABLE,
            ),
        )
    }

    @Test
    fun `the tenant and the account that signed in are bound for the rest of the request, and only for it`() {
        var during: TenantId? = null
        var signedIn: AccountId? = null
        val response = run("clinic-a.nitasi.test", chain = { _, _ -> during = CurrentTenant.orNull(); signedIn = CurrentAccount.orNull() })

        assertThat(response.status).isEqualTo(200)
        assertThat(during).isEqualTo(clinicA)
        assertThat(signedIn).isEqualTo(account)
        assertThat(CurrentTenant.isBound).isFalse()
        assertThat(CurrentAccount.isBound).isFalse()
    }

    @Test
    fun `the sign-in page is answered with no tenant bound, and only for a GET of its exact path`() {
        var bound: Boolean? = null
        var page: Any? = null
        val request = MockHttpServletRequest("GET", TenantFromAddress.SIGN_IN_PAGE_PATH).apply { serverName = "clinic-a.nitasi.test" }
        TenantFromAddress({ cell }, SignInCheck { _, _ -> SignIn.None }, NoPathsBeforeSignIn, origin).doFilter(request, MockHttpServletResponse()) { req, _ ->
            bound = CurrentTenant.isBound
            page = req.getAttribute(TenantFromAddress.SIGN_IN_PAGE_ATTRIBUTE)
        }
        assertThat(bound).isFalse()
        assertThat(page).isEqualTo(SignInPage("عيادة", "Clinic $clinicA", listOf("ar", "en")))

        val post = MockHttpServletRequest("POST", TenantFromAddress.SIGN_IN_PAGE_PATH).apply { serverName = "clinic-a.nitasi.test"; addHeader("Origin", "https://clinic-a.nitasi.test") }
        val refused = MockHttpServletResponse()
        TenantFromAddress({ cell }, SignInCheck { _, _ -> SignIn.None }, NoPathsBeforeSignIn, origin).doFilter(post, refused) { _, _ -> throw AssertionError("reached") }
        assertThat(refused.status).isEqualTo(401)
    }

    @Test
    fun `refusals before any work is done`() {
        val never = FilterChain { _, _ -> throw AssertionError("the request went on") }
        fun check(response: MockHttpServletResponse, status: Int, body: String) {
            assertThat(response.status).isEqualTo(status)
            assertThat(response.contentAsString).isEqualTo(body)
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store")
        }
        check(run("clinic-a.nitasi.test", snapshot = null, chain = never), 503, """{"error":"tenant_unavailable"}""")
        check(run("unknown.nitasi.test", chain = never), 404, "")
        check(run("clinic-b.nitasi.test", signIn = SignIn.Valid(clinicB, account), chain = never), 403, """{"error":"tenant_not_active"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.None, chain = never), 401, """{"error":"sign_in_required"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.Invalid, chain = never), 401, """{"error":"sign_in_required"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.Unavailable, chain = never), 503, """{"error":"sign_in_unavailable"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.Valid(clinicB, account), chain = never), 403, """{"error":"wrong_tenant"}""")

        val settingUp = snapshot(listed(clinicA, "setting_up", "clinic-a.nitasi.test"))
        check(run("clinic-a.nitasi.test", snapshot = settingUp, chain = never), 404, "")
        val closed = snapshot(listed(clinicA, "closed", "clinic-a.nitasi.test"))
        check(run("clinic-a.nitasi.test", snapshot = closed, chain = never), 403, """{"error":"tenant_not_active"}""")
    }

    @Test
    fun `a refusal of the routing, however wrapped, becomes its answer and says nothing of the database`() {
        val refused = TenantNotServed(TenantNotServed.Reason.DATABASE_UNREACHABLE, "db.internal:5432/nitasi_shared_01 cannot be reached")
        val wrapped = ServletException("Request processing failed", CannotCreateTransactionException("Could not open JDBC Connection for transaction", refused))

        val response = run("clinic-a.nitasi.test", chain = { _, res -> res.writer.write("half"); throw wrapped })

        assertThat(response.status).isEqualTo(503)
        assertThat(response.contentAsString).isEqualTo("""{"error":"tenant_unavailable"}""")
    }

    @Test
    fun `any other failure is left as it is, and so is one after the answer has started`() {
        assertThatThrownBy { run("clinic-a.nitasi.test", chain = { _, _ -> throw IllegalStateException("module fault") }) }
            .hasMessage("module fault")

        val refused = TenantNotServed(TenantNotServed.Reason.DATABASE_UNREACHABLE, "gone")
        assertThatThrownBy {
            run("clinic-a.nitasi.test", chain = { _, res -> res.flushBuffer(); throw refused })
        }.isSameAs(refused)
    }

    @Test
    fun `a request that may change something must come from a page of this very address`() {
        val reached = mutableListOf<String>()
        val counted = FilterChain { req, _ -> reached += (req as jakarta.servlet.http.HttpServletRequest).method }
        val home = "https://clinic-a.nitasi.test"

        listOf("POST", "PUT", "PATCH", "DELETE").forEach { method ->
            assertThat(run("clinic-a.nitasi.test", method = method, headers = mapOf("Origin" to home), chain = counted).status).describedAs(method).isEqualTo(200)
            assertThat(run("clinic-a.nitasi.test", method = method, headers = mapOf("Sec-Fetch-Site" to "same-origin"), chain = counted).status).describedAs(method).isEqualTo(200)
            listOf(
                emptyMap(),
                mapOf("Origin" to "https://clinic-b.nitasi.test"),
                mapOf("Origin" to "http://clinic-a.nitasi.test"),
                mapOf("Origin" to "https://clinic-a.nitasi.test:8443"),
                mapOf("Origin" to "null"),
                mapOf("Origin" to "https://evil.example", "Sec-Fetch-Site" to "same-origin"),
                mapOf("Sec-Fetch-Site" to "same-site"),
                mapOf("Sec-Fetch-Site" to "cross-site"),
                mapOf("Sec-Fetch-Site" to "none"),
                mapOf("Referer" to "$home/"),
            ).forEach { headers ->
                val response = run("clinic-a.nitasi.test", method = method, headers = headers, chain = { _, _ -> throw AssertionError("reached") })
                assertThat(response.status).describedAs("%s %s", method, headers).isEqualTo(403)
                assertThat(response.contentAsString).isEqualTo("""{"error":"wrong_origin"}""")
            }
        }
        assertThat(reached).hasSize(8)

        // Reading changes nothing, and is answered from wherever it comes.
        listOf("GET", "HEAD", "OPTIONS").forEach { method ->
            assertThat(run("clinic-a.nitasi.test", method = method, headers = mapOf("Origin" to "https://clinic-b.nitasi.test")).status).describedAs(method).isEqualTo(200)
        }
    }

    @Test
    fun `the start of a sign-in, its callback and sign-out are answered with no tenant bound, and only by their method and exact path`() {
        val reached = mutableListOf<String>()
        val paths = object : BeforeSignIn {
            override fun start(request: jakarta.servlet.http.HttpServletRequest, response: jakarta.servlet.http.HttpServletResponse) { reached += "start bound=${CurrentTenant.isBound}" }
            override fun callback(request: jakarta.servlet.http.HttpServletRequest, response: jakarta.servlet.http.HttpServletResponse) { reached += "callback bound=${CurrentTenant.isBound}" }
            override fun signOut(request: jakarta.servlet.http.HttpServletRequest, response: jakarta.servlet.http.HttpServletResponse) { reached += "sign-out bound=${CurrentTenant.isBound}" }
        }
        val never = FilterChain { _, _ -> throw AssertionError("the request went on") }
        val home = mapOf("Origin" to "https://clinic-a.nitasi.test")
        run("clinic-a.nitasi.test", path = "/api/sign-in/start", signIn = SignIn.None, paths = paths, chain = never)
        run("clinic-a.nitasi.test", path = "/api/sign-in/callback", signIn = SignIn.None, paths = paths, chain = never)
        run("clinic-a.nitasi.test", path = "/api/sign-out", method = "POST", headers = home, signIn = SignIn.None, paths = paths, chain = never)
        assertThat(reached).containsExactly("start bound=false", "callback bound=false", "sign-out bound=false")

        // Another method, or the path written another way, needs a sign-in like any other path.
        listOf(
            "POST" to "/api/sign-in/start", "POST" to "/api/sign-in/callback", "GET" to "/api/sign-out",
            "GET" to "/api/sign-in/start/", "GET" to "/api/Sign-In/start", "GET" to "/api/sign-in/callback/x", "POST" to "/api/sign-out/",
        ).forEach { (method, path) ->
            assertThat(run("clinic-a.nitasi.test", path = path, method = method, headers = home, signIn = SignIn.None, paths = paths, chain = never).status)
                .describedAs("%s %s", method, path).isEqualTo(401)
        }
        // Sign-out too must come from a page of the address.
        assertThat(run("clinic-a.nitasi.test", path = "/api/sign-out", method = "POST", signIn = SignIn.None, paths = paths, chain = never).status).isEqualTo(403)
        // And a suspended tenant's address starts no sign-in.
        assertThat(run("clinic-b.nitasi.test", path = "/api/sign-in/start", signIn = SignIn.None, paths = paths, chain = never).status).isEqualTo(403)
        // But its staff can still sign out, which takes the cookie away and reads nothing of the tenant.
        run("clinic-b.nitasi.test", path = "/api/sign-out", method = "POST", headers = mapOf("Origin" to "https://clinic-b.nitasi.test"), signIn = SignIn.None, paths = paths, chain = never)
        assertThat(reached).hasSize(4).last().isEqualTo("sign-out bound=false")
    }

    @Test
    fun `a cookie that the sign-in check gave is kept when the routing refuses the request`() {
        val refused = TenantNotServed(TenantNotServed.Reason.DATABASE_UNREACHABLE, "gone")
        val request = MockHttpServletRequest("GET", "/api/x").apply { serverName = "clinic-a.nitasi.test" }
        val response = MockHttpServletResponse()
        val check = SignInCheck { _, res ->
            res.addHeader("Set-Cookie", "__Host-nitasi-session=renewed; Path=/")
            SignIn.Valid(clinicA, account)
        }
        TenantFromAddress({ cell }, check, NoPathsBeforeSignIn, origin).doFilter(request, response) { _, res -> (res as jakarta.servlet.http.HttpServletResponse).addHeader("X-Half", "1"); throw refused }

        assertThat(response.status).isEqualTo(503)
        assertThat(response.getHeaders("Set-Cookie")).containsExactly("__Host-nitasi-session=renewed; Path=/")
        assertThat(response.getHeader("X-Half")).isNull()
    }

    @Test
    fun `what a client sends reaches the security log only as the signs of an origin`() {
        assertThat(TenantFromAddress.forTheLog("https://clinic-b.nitasi.test:8443")).isEqualTo("https://clinic-b.nitasi.test:8443")
        val forged = "https://x" + Char(13) + Char(10) + "2026-12-08 INFO Signed in: admin"
        assertThat(TenantFromAddress.forTheLog(forged)).isEqualTo("https://x2026-12-08INFOSignedin:admin")
        assertThat(TenantFromAddress.forTheLog("a".repeat(500))).hasSize(100)
        assertThat(TenantFromAddress.forTheLog(null)).isEqualTo("none")
    }
}
