package sa.nitasi.core.tenancy.web

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.routing.RoutingConfiguration
import sa.nitasi.core.tenancy.routing.ScratchCell
import sa.nitasi.migrate.EnvironmentCredentials
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * The core exactly as it is built until sign-in exists (P1-02): no stand-in, no test endpoint.
 * Every address answers its sign-in page and nothing else, whatever the request carries, so no
 * address returns a tenant's data (docs/tenancy.md, "Finding the tenant").
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
internal class TenantFromAddressBeforeSignInIT(
    @Autowired private val signInCheck: SignInCheck,
    @Value("\${local.server.port}") private val port: Int,
) {

    companion object {
        private val cell = ScratchCell("presignin")
        const val CLINIC_A = "clinic-a.nitasi.test"

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheScratchCell(registry: DynamicPropertyRegistry) {
            cell.create()
            cell.addAddress(CLINIC_A, cell.clinicA)
            registry.add("nitasi.tenancy.catalogue-url") { cell.catalogue.jdbcUrl }
            registry.add("nitasi.tenancy.catalogue-username") { cell.catalogue.coreCredential.user }
            registry.add(RoutingConfiguration.CATALOGUE_PASSWORD) { cell.catalogue.coreCredential.password }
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

    @Test
    fun `the core's own sign-in check accepts nobody`() {
        assertThat(signInCheck).isSameAs(NoSignInYet)
    }

    @Test
    fun `an address answers its sign-in page and refuses everything else, whatever the request carries`() {
        assertThat(RawHttp.get(port, CLINIC_A, TenantFromAddress.SIGN_IN_PAGE_PATH).body).contains("Synthetic Clinic A")

        listOf(
            arrayOf(),
            arrayOf("Authorization: Bearer anything"),
            arrayOf("Authorization: Test ${cell.clinicA}"),
            arrayOf("Cookie: session=anything", "X-Tenant: ${cell.clinicA}"),
        ).forEach { headers ->
            listOf("/", "/api/anything", "/error", "/actuator/health").forEach { path ->
                val response = RawHttp.get(port, CLINIC_A, path, *headers)
                assertThat(response.status).describedAs("$path ${headers.toList()}").isEqualTo(401)
                assertThat(response.body).isEqualTo("""{"error":"sign_in_required"}""")
            }
        }
    }
}
