package sa.nitasi.core.tenancy.web

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import sa.nitasi.core.tenancy.routing.SignInPage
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

    /** A request to [host] for [path]; [signIn] is what the sign-in check answers for it. */
    private fun run(
        host: String,
        path: String = "/api/x",
        signIn: SignIn = SignIn.Valid(clinicA),
        snapshot: CatalogueSnapshot? = cell,
        chain: FilterChain = FilterChain { _, _ -> },
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", path).apply { serverName = host }
        val response = MockHttpServletResponse()
        TenantFromAddress({ snapshot }, SignInCheck { signIn }).doFilter(request, response, chain)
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
    fun `the tenant is bound for the rest of the request, and only for it`() {
        var during: TenantId? = null
        val response = run("clinic-a.nitasi.test", chain = { _, _ -> during = CurrentTenant.orNull() })

        assertThat(response.status).isEqualTo(200)
        assertThat(during).isEqualTo(clinicA)
        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `the sign-in page is answered with no tenant bound, and only for a GET of its exact path`() {
        var bound: Boolean? = null
        var page: Any? = null
        val request = MockHttpServletRequest("GET", TenantFromAddress.SIGN_IN_PAGE_PATH).apply { serverName = "clinic-a.nitasi.test" }
        TenantFromAddress({ cell }, SignInCheck { SignIn.None }).doFilter(request, MockHttpServletResponse()) { req, _ ->
            bound = CurrentTenant.isBound
            page = req.getAttribute(TenantFromAddress.SIGN_IN_PAGE_ATTRIBUTE)
        }
        assertThat(bound).isFalse()
        assertThat(page).isEqualTo(SignInPage("عيادة", "Clinic $clinicA", listOf("ar", "en")))

        val post = MockHttpServletRequest("POST", TenantFromAddress.SIGN_IN_PAGE_PATH).apply { serverName = "clinic-a.nitasi.test" }
        val refused = MockHttpServletResponse()
        TenantFromAddress({ cell }, SignInCheck { SignIn.None }).doFilter(post, refused) { _, _ -> throw AssertionError("reached") }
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
        check(run("clinic-b.nitasi.test", signIn = SignIn.Valid(clinicB), chain = never), 403, """{"error":"tenant_not_active"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.None, chain = never), 401, """{"error":"sign_in_required"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.Invalid, chain = never), 401, """{"error":"sign_in_required"}""")
        check(run("clinic-a.nitasi.test", signIn = SignIn.Valid(clinicB), chain = never), 403, """{"error":"wrong_tenant"}""")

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
}
