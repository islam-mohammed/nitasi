package sa.nitasi.core.tenancy.web

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.TwoTenantCell
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.routing.TenantRouting
import sa.nitasi.core.tenancy.signin.BrowserAt
import sa.nitasi.migrate.TestSignIn
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Finding the tenant from the address (docs/tenancy.md, "Finding the tenant"), through the whole
 * core over a cell that the real migrations and the real command built: two synthetic clinics in a
 * shared database, a synthetic hospital in a dedicated one with an address of its own domain too, a
 * clinic still being set up, and a clinic whose database cannot be reached. Each has its own Zitadel
 * instance, and every request that is meant to get past the door carries a real session, signed in
 * at the instance of its own address (P1-02 step 6). Nothing is a stand-in.
 *
 * The core is started as on Kubernetes, where Spring Boot would read forwarded headers by itself,
 * to show that the core's own setting turns that off.
 */
@Tag("integration")
@ExtendWith(OutputCaptureExtension::class)
@ActiveProfiles(TEST_ENDPOINT_PROFILE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["spring.main.cloud-platform=kubernetes", "nitasi.tenancy.connection-timeout=3s"])
internal class TenantFromAddressIT(
    @Autowired private val routing: TenantRouting,
    @Autowired private val whoAmI: WhoAmIController,
    @Autowired private val signInCheck: SignInCheck,
    @Value("\${local.server.port}") private val port: Int,
    @Value("\${local.management.port}") private val managementPort: Int,
) {

    companion object {
        private val cell = TwoTenantCell("web", hospitalOwnDomain = "portal.hospital-${TestSignIn.run}.example")

        /** Made by the command, then put back to `setting_up` in the catalogue: served nowhere. */
        private lateinit var settingUp: SyntheticTenant

        /** Made by the command, then listed in the catalogue at a port where nothing answers. */
        private lateinit var unreachable: SyntheticTenant

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheCell(registry: DynamicPropertyRegistry) {
            cell.create()
            val scratch = cell.scratch
            settingUp = cell.createTenant("clinic-d", scratch.shared, "عيادة تجريبية د", "Synthetic Clinic D")
            scratch.setStatus(settingUp.id, "setting_up")

            unreachable = cell.createTenant("clinic-e", scratch.shared, "عيادة تجريبية هـ", "Synthetic Clinic E")
            val nowhere = ServerSocket(0).use { it.localPort }
            val unreachableDatabase = scratch.registerAt(scratch.serverHost, nowhere, scratch.shared, "shared")
            scratch.catalogue.asOwner { it.update("update tenant set database_id = ? where id = ?", unreachableDatabase, unreachable.id.value) }

            cell.pointTheCoreAt(registry)
        }

        @JvmStatic
        @AfterAll
        fun removeCell() = cell.remove()
    }

    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital
    private val CLINIC_A get() = clinicA.address
    private val CLINIC_B get() = clinicB.address
    private val HOSPITAL get() = hospital.address
    private val HOSPITAL_OWN_DOMAIN get() = hospital.addresses[1]
    private val web get() = cell.web(port)

    /** The kept, real session of [tenant] at [address]. */
    private fun browser(tenant: SyntheticTenant, address: String = tenant.address): BrowserAt = web.browser(tenant, address)

    /**
     * The cookie line of [tenant]'s real session at [address], for a request written by hand to
     * another address, or one that the core refuses before it reads the cookie. At the session's own
     * address use its [browser], which keeps the cookie of a re-check as a browser does.
     */
    private fun sessionOf(tenant: SyntheticTenant, address: String = tenant.address): String = browser(tenant, address).cookieLine().single()

    private fun get(host: String?, path: String, vararg headers: String) = RawHttp.get(port, host, path, *headers)

    /** [host] as an address, the way the core reads it: in any case, without a final dot or a port. */
    private fun asAddress(host: String) = host.lowercase().substringBefore(':').trimEnd('.')

    /**
     * The test endpoint at [host], with the session of [tenant] signed in at [tenant]'s address
     * [from]: from its browser if [host] is that address written in any way, and otherwise carried
     * there by hand, which no browser does.
     */
    private fun whoAmI(host: String, tenant: SyntheticTenant, vararg headers: String, from: String = tenant.address): RawHttp.Response =
        if (asAddress(host) == from) browser(tenant, from).getAt(host, "/api/test/who-am-i", *headers) else get(host, "/api/test/who-am-i", sessionOf(tenant, from), *headers)

    private fun assertRefused(response: RawHttp.Response, status: Int, code: String?) {
        assertThat(response.status).describedAs(response.toString()).isEqualTo(status)
        assertThat(response.header("cache-control")).isEqualTo("no-store")
        if (code == null) {
            assertThat(response.body).isEmpty()
        } else {
            assertThat(response.body).isEqualTo("""{"error":"$code"}""")
        }
    }

    @Test
    fun `each address leads to its own tenant, with a session signed in at that address`() {
        assertThat(signInCheck.javaClass.name).describedAs("the core's own check, not a stand-in").startsWith(TenancyWebConfiguration::class.java.name)
        listOf(
            Triple(CLINIC_A, clinicA, cell.scratch.shared.database),
            Triple(CLINIC_B, clinicB, cell.scratch.shared.database),
            Triple(HOSPITAL, hospital, cell.scratch.dedicated.database),
            // A sign-in at the customer's own domain, at the instance's sign-in address under that domain.
            Triple(HOSPITAL_OWN_DOMAIN, hospital, cell.scratch.dedicated.database),
        ).forEach { (host, tenant, database) ->
            val response = whoAmI(host, tenant, from = host)
            assertThat(response.status).describedAs(host).isEqualTo(200)
            assertThat(response.body).describedAs(host).isEqualTo("bound=${tenant.id};database=$database;tenants=${tenant.id}")
        }
    }

    @Test
    fun `a session is bound to the one address it was signed in at, even another address of the same tenant`() {
        // The hospital's sessions at its Nitasi address and at its own domain are two sessions (docs/sign-in.md, "Choices made while building").
        assertRefused(whoAmI(HOSPITAL_OWN_DOMAIN, hospital, from = HOSPITAL), 401, "sign_in_required")
        assertRefused(whoAmI(HOSPITAL, hospital, from = HOSPITAL_OWN_DOMAIN), 401, "sign_in_required")
        assertThat(whoAmI(HOSPITAL, hospital).status).isEqualTo(200)
    }

    @Test
    fun `an address is read in any case, with or without its final dot and its port`() {
        val mixed = CLINIC_A.replaceFirstChar { it.uppercase() }.replace(".nitasi.", ".NITASI.")
        listOf(mixed, "$CLINIC_A.", "$CLINIC_A:8443", "${CLINIC_A.uppercase()}.:80").forEach { host ->
            val response = whoAmI(host, clinicA)
            assertThat(response.status).describedAs(host).isEqualTo(200)
            assertThat(response.body).describedAs(host).startsWith("bound=${clinicA.id};")
        }
    }

    @Test
    fun `an address that leads nowhere is answered 404 with nothing more, whatever the session`() {
        val calls = whoAmI.calls.get()
        listOf("unknown.${cell.baseDomain}", cell.baseDomain, "a.$CLINIC_A", "localhost", "127.0.0.1", "[::1]", settingUp.address).forEach { host ->
            assertRefused(whoAmI(host, clinicA), 404, null)
            assertRefused(get(host, TenantFromAddress.SIGN_IN_PAGE_PATH), 404, null)
            assertRefused(get(host, TenantFromAddress.START_PATH), 404, null)
        }
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a suspended or a closed tenant is refused from the next reading of the catalogue, whatever its sessions, and the others are not`() {
        val atB = browser(clinicB)
        listOf("suspended", "closed").forEach { status ->
            try {
                cell.scratch.setStatus(clinicB.id, status)
                routing.refreshCatalogue()

                assertRefused(atB.get("/api/test/who-am-i"), 403, "tenant_not_active")
                assertRefused(get(CLINIC_B, TenantFromAddress.SIGN_IN_PAGE_PATH), 403, "tenant_not_active")
                assertRefused(get(CLINIC_B, TenantFromAddress.START_PATH), 403, "tenant_not_active")
                assertThat(whoAmI(CLINIC_A, clinicA).status).isEqualTo(200)
            } finally {
                cell.scratch.setStatus(clinicB.id, "active")
                routing.refreshCatalogue()
            }
        }
        assertThat(atB.get("/api/test/who-am-i").status).isEqualTo(200)
    }

    @Test
    fun `before sign-in only the paths of signing in are answered, and they read no tenant database`() {
        val page = get(CLINIC_A, TenantFromAddress.SIGN_IN_PAGE_PATH)
        assertThat(page.status).isEqualTo(200)
        assertThat(page.body).contains("\"ar\":\"عيادة تجريبية أ\"", "\"en\":\"Synthetic Clinic A\"", "\"languages\":[\"ar\",\"en\"]")
        // A clinic whose database cannot be reached still has its sign-in page, and its staff can sign in.
        assertThat(get(unreachable.address, TenantFromAddress.SIGN_IN_PAGE_PATH).body).contains("Synthetic Clinic E")
        assertThat(browser(unreachable).sessionCookie).isNotNull()

        val calls = whoAmI.calls.get()
        val refused = get(CLINIC_A, "/api/test/who-am-i")
        assertRefused(refused, 401, "sign_in_required")
        assertThat(refused.header("www-authenticate")).isEqualTo("Bearer")
        // Only that one path, read only.
        listOf("/api/sign-in-page/", "/api/sign-in-page;x", "/api/Sign-In-Page", "/api/sign-in-page/../test/who-am-i").forEach { path ->
            assertThat(get(CLINIC_A, path).status).describedAs(path).isIn(400, 401)
        }
        assertRefused(RawHttp.send(port, "POST /api/sign-in-page HTTP/1.1\r\nHost: $CLINIC_A\r\nOrigin: ${cell.tenantOrigin.of(CLINIC_A)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"), 401, "sign_in_required")
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a session cookie that is not the core's, or that was changed, is refused and taken away`() {
        val real = browser(clinicA).sessionCookie!!
        val changed = real.substring(0, 20) + (if (real[20] == 'A') 'B' else 'A') + real.substring(21)
        listOf("nitasi-session=$changed", "nitasi-session=${real.dropLast(4)}", "nitasi-session=not-a-seal", "Authorization: Test ${clinicA.id}").forEach { carried ->
            val line = if (carried.startsWith("Authorization")) carried else "Cookie: $carried"
            val answer = get(CLINIC_A, "/api/test/who-am-i", line)
            assertRefused(answer, 401, "sign_in_required")
        }
        assertThat(whoAmI(CLINIC_A, clinicA).status).isEqualTo(200)
    }

    @Test
    fun `another tenant's session is refused, and one that only a holder of the session key could make is refused and recorded as a security event`(output: CapturedOutput) {
        val calls = whoAmI.calls.get()

        // A real session of another tenant does not open here: the other clinic of the database, and across databases.
        assertRefused(whoAmI(CLINIC_A, clinicB), 401, "sign_in_required")
        assertRefused(whoAmI(HOSPITAL, clinicA), 401, "sign_in_required")
        assertRefused(whoAmI(CLINIC_A, hospital), 401, "sign_in_required")

        // Only a holder of the session key could seal clinic B's real session for clinic A's address
        // (known limit 3). The binding still compares the tenant of the session with the address.
        val ofB = cell.sessionIn(browser(clinicB))
        val ofA = cell.sessionIn(browser(clinicA))
        assertRefused(get(CLINIC_A, "/api/test/who-am-i", cell.sealedForAnotherAddress(ofB, CLINIC_A)), 403, "wrong_tenant")
        assertRefused(get(HOSPITAL, "/api/test/who-am-i", cell.sealedForAnotherAddress(ofA, HOSPITAL)), 403, "wrong_tenant")

        assertThat(whoAmI.calls.get()).isEqualTo(calls)
        assertThat(output.out).contains(
            "its address leads to tenant ${clinicA.id} and its sign-in names tenant ${clinicB.id}",
            "its address leads to tenant ${hospital.id} and its sign-in names tenant ${clinicA.id}",
        )
    }

    @Test
    fun `the tenant never comes from a forwarded header, another header or the query`() {
        val elsewhere = arrayOf(
            "X-Forwarded-Host: $CLINIC_B",
            "Forwarded: host=$CLINIC_B;proto=https",
            "X-Forwarded-Server: $CLINIC_B",
            "X-Original-Host: $CLINIC_B",
            "X-Tenant: ${clinicB.id}",
            "X-Tenant-Id: ${clinicB.id}",
        )
        val asClinicA = browser(clinicA).getAt(CLINIC_A, "", *elsewhere, requestTarget = "/api/test/who-am-i?tenant=${clinicB.id}")
        assertThat(asClinicA.status).isEqualTo(200)
        assertThat(asClinicA.body).startsWith("bound=${clinicA.id};")

        // Clinic B's session at clinic A's address, with every header pointing at clinic B: still not served.
        assertRefused(whoAmI(CLINIC_A, clinicB, *elsewhere), 401, "sign_in_required")
        assertThat(get(CLINIC_A, TenantFromAddress.SIGN_IN_PAGE_PATH, *elsewhere).body).contains("Synthetic Clinic A").doesNotContain("Synthetic Clinic B")
    }

    @Test
    fun `a request that names two hosts is refused by the server before the core sees it`() {
        val calls = whoAmI.calls.get()
        // The request line names one host and the Host header another.
        val twoNames = RawHttp.get(port, CLINIC_A, "", sessionOf(clinicB), requestTarget = "http://$CLINIC_B/api/test/who-am-i")
        assertThat(twoNames.status).describedAs(twoNames.toString()).isEqualTo(400)
        // Two Host headers.
        val twoHeaders = RawHttp.get(port, CLINIC_A, "/api/test/who-am-i", "Host: $CLINIC_B", sessionOf(clinicB))
        assertThat(twoHeaders.status).describedAs(twoHeaders.toString()).isEqualTo(400)
        // No Host header at all.
        assertThat(RawHttp.get(port, null, "/api/test/who-am-i", sessionOf(clinicA)).status).isEqualTo(400)
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `an HTTP 1_0 request without a Host header reaches the check and leads nowhere`() {
        // HTTP/1.0 does not require a Host header, so the server lets this one through. The core
        // then has no address, and answers as for an unknown one.
        val calls = whoAmI.calls.get()
        val noHost = RawHttp.send(port, "GET /api/test/who-am-i HTTP/1.0\r\n${sessionOf(clinicA)}\r\n\r\n")
        assertRefused(noHost, 404, null)
        assertRefused(RawHttp.send(port, "GET ${TenantFromAddress.SIGN_IN_PAGE_PATH} HTTP/1.0\r\n\r\n"), 404, null)
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a tenant whose database cannot be used is answered 503 with a real session, and only that tenant`() {
        val refused = whoAmI(unreachable.address, unreachable)
        assertRefused(refused, 503, "tenant_unavailable")
        assertThat(refused.body).doesNotContain("nitasi_", cell.scratch.shared.database, cell.scratch.serverHost)

        assertThat(whoAmI(CLINIC_A, clinicA).status).isEqualTo(200)
    }

    @Test
    fun `many requests at once for different tenants, each with its own real session, each see only their own`() {
        val asked = listOf(clinicA, clinicB, hospital)
        val pool = Executors.newFixedThreadPool(12)
        try {
            val answers = (1..60).map { asked[it % asked.size] }.map { tenant ->
                tenant to pool.submit(Callable { web.get(tenant, "/api/test/who-am-i") })
            }
            answers.forEach { (tenant, answer) ->
                val response = answer.get()
                assertThat(response.status).describedAs("%s", response).isEqualTo(200)
                assertThat(response.body).startsWith("bound=${tenant.id};").endsWith(";tenants=${tenant.id}")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `health is on a port of its own, which takes any host, and the public port does not serve it`() {
        assertThat(RawHttp.get(managementPort, "anything", "/actuator/health/liveness").status).isEqualTo(200)
        assertThat(RawHttp.get(managementPort, CLINIC_A, "/actuator/health/liveness").status).isEqualTo(200)
        // The health port serves health only: none of the core's own paths are there.
        val calls = whoAmI.calls.get()
        listOf(TenantFromAddress.SIGN_IN_PAGE_PATH, "/api/test/who-am-i").forEach { path ->
            assertThat(RawHttp.get(managementPort, CLINIC_A, path, sessionOf(clinicA)).status).describedAs(path).isEqualTo(404)
        }
        assertThat(whoAmI.calls.get()).isEqualTo(calls)

        assertRefused(get("localhost", "/actuator/health"), 404, null)
        assertRefused(get(CLINIC_A, "/actuator/health"), 401, "sign_in_required")
        assertThat(browser(clinicA).get("/actuator/health").status).isEqualTo(404)
    }
}
