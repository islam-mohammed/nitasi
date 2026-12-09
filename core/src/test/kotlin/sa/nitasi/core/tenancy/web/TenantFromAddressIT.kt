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
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.RoutingConfiguration
import sa.nitasi.core.tenancy.routing.ScratchCell
import sa.nitasi.core.tenancy.routing.TenantRouting
import sa.nitasi.migrate.EnvironmentCredentials
import sa.nitasi.migrate.TestSignIn
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Finding the tenant from the address (docs/tenancy.md, "Finding the tenant"), through the whole
 * core over a scratch cell: two synthetic clinics in a shared database, a synthetic hospital in a
 * dedicated one with an address of its own domain too, a clinic still being set up, and a clinic
 * whose database cannot be reached. Sign-in is a stand-in ([TestSignInConfiguration]); everything
 * else is the core as it runs.
 *
 * The core is started as on Kubernetes, where Spring Boot would read forwarded headers by itself,
 * to show that the core's own setting turns that off.
 */
@Tag("integration")
@ExtendWith(OutputCaptureExtension::class)
@ActiveProfiles(ADDRESS_TEST_PROFILE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["spring.main.cloud-platform=kubernetes"])
internal class TenantFromAddressIT(
    @Autowired private val routing: TenantRouting,
    @Autowired private val whoAmI: WhoAmIController,
    @Value("\${local.server.port}") private val port: Int,
    @Value("\${local.management.port}") private val managementPort: Int,
) {

    companion object {
        private val cell = ScratchCell("web")
        private lateinit var settingUp: TenantId
        private lateinit var unreachable: TenantId

        const val CLINIC_A = "clinic-a.nitasi.test"
        const val CLINIC_B = "clinic-b.nitasi.test"
        const val HOSPITAL = "hospital-c.nitasi.test"
        const val HOSPITAL_OWN_DOMAIN = "portal.hospital-c.example"
        const val SETTING_UP = "clinic-d.nitasi.test"
        const val UNREACHABLE = "clinic-e.nitasi.test"

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheScratchCell(registry: DynamicPropertyRegistry) {
            cell.create()
            cell.addAddress(CLINIC_A, cell.clinicA)
            cell.addAddress(CLINIC_B, cell.clinicB)
            cell.addAddress(HOSPITAL, cell.hospital)
            cell.addAddress(HOSPITAL_OWN_DOMAIN, cell.hospital)

            settingUp = cell.addTenant("clinic-d", cell.shared, cell.sharedId, "shared", "عيادة تجريبية د", "Synthetic Clinic D")
            cell.setStatus(settingUp, "setting_up")
            cell.addAddress(SETTING_UP, settingUp)

            // A database listed at a port where nothing answers.
            val nowhere = ServerSocket(0).use { it.localPort }
            val unreachableDatabase = cell.registerAt(cell.serverHost, nowhere, cell.shared, "shared")
            unreachable = cell.addTenant(
                "clinic-e", cell.shared, unreachableDatabase, "shared", "عيادة تجريبية هـ", "Synthetic Clinic E", inItsDatabase = false,
            )
            cell.addAddress(UNREACHABLE, unreachable)

            registry.add("nitasi.tenancy.catalogue-url") { cell.catalogue.jdbcUrl }
            registry.add("nitasi.tenancy.catalogue-username") { cell.catalogue.coreCredential.user }
            registry.add(RoutingConfiguration.CATALOGUE_PASSWORD) { cell.catalogue.coreCredential.password }
            registry.add("nitasi.tenancy.connection-timeout") { "3s" }
            listOf(cell.shared, cell.dedicated).forEach { database ->
                val base = EnvironmentCredentials.variableBase(cell.credentialName(database))
                registry.add("${base}_USER") { database.coreCredential.user }
                registry.add("${base}_PASSWORD") { database.coreCredential.password }
            }
        }

        @JvmStatic
        @AfterAll
        fun removeCell() = cell.remove()
    }

    private fun get(host: String?, path: String, vararg headers: String) = RawHttp.get(port, host, path, *headers)

    private fun signedInAs(tenant: TenantId) = testSignIn(tenant)

    private fun whoAmI(host: String, tenant: TenantId, vararg headers: String) =
        get(host, "/api/test/who-am-i", signedInAs(tenant), *headers)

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
    fun `each address leads to its own tenant, once the sign-in names that tenant`() {
        listOf(
            Triple(CLINIC_A, cell.clinicA, cell.shared.database),
            Triple(CLINIC_B, cell.clinicB, cell.shared.database),
            Triple(HOSPITAL, cell.hospital, cell.dedicated.database),
            Triple(HOSPITAL_OWN_DOMAIN, cell.hospital, cell.dedicated.database),
        ).forEach { (host, tenant, database) ->
            val response = whoAmI(host, tenant)
            assertThat(response.status).describedAs(host).isEqualTo(200)
            assertThat(response.body).describedAs(host).isEqualTo("bound=$tenant;database=$database;tenants=$tenant")
        }
    }

    @Test
    fun `an address is read in any case, with or without its final dot and its port`() {
        listOf("Clinic-A.NITASI.Test", "$CLINIC_A.", "$CLINIC_A:8443", "CLINIC-A.NITASI.TEST.:80").forEach { host ->
            val response = whoAmI(host, cell.clinicA)
            assertThat(response.status).describedAs(host).isEqualTo(200)
            assertThat(response.body).describedAs(host).startsWith("bound=${cell.clinicA};")
        }
    }

    @Test
    fun `an address that leads nowhere is answered 404 with nothing more, whatever the sign-in says`() {
        val calls = whoAmI.calls.get()
        listOf("unknown.nitasi.test", "nitasi.test", "a.$CLINIC_A", "localhost", "127.0.0.1", "[::1]", SETTING_UP).forEach { host ->
            assertRefused(whoAmI(host, cell.clinicA), 404, null)
            assertRefused(get(host, TenantFromAddress.SIGN_IN_PAGE_PATH), 404, null)
        }
        assertRefused(whoAmI(SETTING_UP, settingUp), 404, null)
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a suspended or a closed tenant is refused from the next reading of the catalogue, and the others are not`() {
        listOf("suspended", "closed").forEach { status ->
            try {
                cell.setStatus(cell.clinicB, status)
                routing.refreshCatalogue()

                assertRefused(whoAmI(CLINIC_B, cell.clinicB), 403, "tenant_not_active")
                assertRefused(get(CLINIC_B, TenantFromAddress.SIGN_IN_PAGE_PATH), 403, "tenant_not_active")
                assertThat(whoAmI(CLINIC_A, cell.clinicA).status).isEqualTo(200)
            } finally {
                cell.setStatus(cell.clinicB, "active")
                routing.refreshCatalogue()
            }
        }
        assertThat(whoAmI(CLINIC_B, cell.clinicB).status).isEqualTo(200)
    }

    @Test
    fun `before sign-in only the sign-in page is answered, and it reads no tenant database`() {
        val page = get(CLINIC_A, TenantFromAddress.SIGN_IN_PAGE_PATH)
        assertThat(page.status).isEqualTo(200)
        assertThat(page.body).contains("\"ar\":\"عيادة تجريبية أ\"", "\"en\":\"Synthetic Clinic A\"", "\"languages\":[\"ar\",\"en\"]")
        // A clinic whose database cannot be reached still has its sign-in page.
        assertThat(get(UNREACHABLE, TenantFromAddress.SIGN_IN_PAGE_PATH).body).contains("Synthetic Clinic E")

        val calls = whoAmI.calls.get()
        val refused = get(CLINIC_A, "/api/test/who-am-i")
        assertRefused(refused, 401, "sign_in_required")
        assertThat(refused.header("www-authenticate")).isEqualTo("Bearer")
        // Only that one path, read only.
        listOf("/api/sign-in-page/", "/api/sign-in-page;x", "/api/Sign-In-Page", "/api/sign-in-page/../test/who-am-i").forEach { path ->
            assertThat(get(CLINIC_A, path).status).describedAs(path).isIn(400, 401)
        }
        assertRefused(RawHttp.send(port, "POST /api/sign-in-page HTTP/1.1\r\nHost: $CLINIC_A\r\nOrigin: ${TestSignIn.settings().tenantOrigin.of(CLINIC_A)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"), 401, "sign_in_required")
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a sign-in that is not valid is refused`() {
        assertRefused(get(CLINIC_A, "/api/test/who-am-i", INVALID_TEST_SIGN_IN), 401, "sign_in_required")
    }

    @Test
    fun `a sign-in for another tenant is refused and recorded as a security event`(output: CapturedOutput) {
        val calls = whoAmI.calls.get()

        assertRefused(whoAmI(CLINIC_A, cell.clinicB), 403, "wrong_tenant")
        assertRefused(whoAmI(HOSPITAL, cell.clinicA), 403, "wrong_tenant")

        assertThat(whoAmI.calls.get()).isEqualTo(calls)
        assertThat(output.out).contains(
            "its address leads to tenant ${cell.clinicA} and its sign-in names tenant ${cell.clinicB}",
            "its address leads to tenant ${cell.hospital} and its sign-in names tenant ${cell.clinicA}",
        )
    }

    @Test
    fun `the tenant never comes from a forwarded header, another header or the query`() {
        val elsewhere = arrayOf(
            "X-Forwarded-Host: $CLINIC_B",
            "Forwarded: host=$CLINIC_B;proto=https",
            "X-Forwarded-Server: $CLINIC_B",
            "X-Original-Host: $CLINIC_B",
            "X-Tenant: ${cell.clinicB}",
            "X-Tenant-Id: ${cell.clinicB}",
        )
        val asClinicA = RawHttp.get(port, CLINIC_A, "", signedInAs(cell.clinicA), *elsewhere, requestTarget = "/api/test/who-am-i?tenant=${cell.clinicB}")
        assertThat(asClinicA.status).isEqualTo(200)
        assertThat(asClinicA.body).startsWith("bound=${cell.clinicA};")

        assertRefused(whoAmI(CLINIC_A, cell.clinicB, *elsewhere), 403, "wrong_tenant")
        assertThat(get(CLINIC_A, TenantFromAddress.SIGN_IN_PAGE_PATH, *elsewhere).body).contains("Synthetic Clinic A").doesNotContain("Synthetic Clinic B")
    }

    @Test
    fun `a request that names two hosts is refused by the server before the core sees it`() {
        val calls = whoAmI.calls.get()
        // The request line names one host and the Host header another.
        val twoNames = RawHttp.get(port, CLINIC_A, "", signedInAs(cell.clinicB), requestTarget = "http://$CLINIC_B/api/test/who-am-i")
        assertThat(twoNames.status).describedAs(twoNames.toString()).isEqualTo(400)
        // Two Host headers.
        val twoHeaders = RawHttp.get(port, CLINIC_A, "/api/test/who-am-i", "Host: $CLINIC_B", signedInAs(cell.clinicB))
        assertThat(twoHeaders.status).describedAs(twoHeaders.toString()).isEqualTo(400)
        // No Host header at all.
        assertThat(RawHttp.get(port, null, "/api/test/who-am-i", signedInAs(cell.clinicA)).status).isEqualTo(400)
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `an HTTP 1_0 request without a Host header reaches the check and leads nowhere`() {
        // HTTP/1.0 does not require a Host header, so the server lets this one through. The core
        // then has no address, and answers as for an unknown one.
        val calls = whoAmI.calls.get()
        val noHost = RawHttp.send(port, "GET /api/test/who-am-i HTTP/1.0\r\n${signedInAs(cell.clinicA)}\r\n\r\n")
        assertRefused(noHost, 404, null)
        assertRefused(RawHttp.send(port, "GET ${TenantFromAddress.SIGN_IN_PAGE_PATH} HTTP/1.0\r\n\r\n"), 404, null)
        assertThat(whoAmI.calls.get()).isEqualTo(calls)
    }

    @Test
    fun `a tenant whose database cannot be used is answered 503, and only that tenant`() {
        val refused = whoAmI(UNREACHABLE, unreachable)
        assertRefused(refused, 503, "tenant_unavailable")
        assertThat(refused.body).doesNotContain("nitasi_", cell.shared.database, cell.serverHost)

        assertThat(whoAmI(CLINIC_A, cell.clinicA).status).isEqualTo(200)
    }

    @Test
    fun `many requests at once for different tenants each see only their own`() {
        val asked = listOf(CLINIC_A to cell.clinicA, CLINIC_B to cell.clinicB, HOSPITAL to cell.hospital)
        val pool = Executors.newFixedThreadPool(12)
        try {
            val answers = (1..60).map { asked[it % asked.size] }.map { (host, tenant) ->
                tenant to pool.submit(Callable { whoAmI(host, tenant) })
            }
            answers.forEach { (tenant, answer) ->
                val response = answer.get()
                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).startsWith("bound=$tenant;").endsWith(";tenants=$tenant")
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
            assertThat(RawHttp.get(managementPort, CLINIC_A, path, signedInAs(cell.clinicA)).status).describedAs(path).isEqualTo(404)
        }
        assertThat(whoAmI.calls.get()).isEqualTo(calls)

        assertRefused(get("localhost", "/actuator/health"), 404, null)
        assertRefused(get(CLINIC_A, "/actuator/health"), 401, "sign_in_required")
        assertThat(get(CLINIC_A, "/actuator/health", signedInAs(cell.clinicA)).status).isEqualTo(404)
    }
}
