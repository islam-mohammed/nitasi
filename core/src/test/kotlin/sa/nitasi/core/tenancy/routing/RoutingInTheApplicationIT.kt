package sa.nitasi.core.tenancy.routing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.NoTransaction
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.migrate.EnvironmentCredentials
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.util.UUID

/**
 * The whole core over a scratch cell that has tenants: two synthetic clinics in a shared
 * database and a synthetic hospital in a dedicated one. It shows that the template and the
 * transaction manager that Spring Boot gives every module work through the routing with nothing
 * added, which is how module code will reach its data.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
internal class RoutingInTheApplicationIT(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val client: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val routing: TenantRouting,
    @Value("\${local.management.port}") private val managementPort: Int,
) {

    companion object {
        private val cell = ScratchCell("app")

        /** Runs before the core starts: builds the cell and points the core at its catalogue. */
        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheScratchCell(registry: DynamicPropertyRegistry) {
            cell.create()
            registry.add("nitasi.tenancy.catalogue-url") { cell.catalogue.jdbcUrl }
            registry.add("nitasi.tenancy.catalogue-username") { cell.catalogue.coreCredential.user }
            registry.add(RoutingConfiguration.CATALOGUE_PASSWORD) { cell.catalogue.coreCredential.password }
            // The core's logins to the two databases, under the names that the scratch catalogue gives.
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

    private fun <T : Any> asTenant(tenant: TenantId, work: () -> T): T = TenantBinder.bind(tenant) { transactions.execute { work() }!! }

    private fun tenantsVisible(): List<UUID> = jdbc.queryForList("select id from tenant", UUID::class.java).filterNotNull()

    @Test
    fun `each tenant reads its own rows from its own database, through the template every module gets`() {
        assertThat(transactionManager.javaClass.simpleName).describedAs("Spring Boot's own transaction manager").isEqualTo("JdbcTransactionManager")

        listOf(cell.clinicA to cell.shared, cell.clinicB to cell.shared, cell.hospital to cell.dedicated).forEach { (tenant, database) ->
            asTenant(tenant) {
                assertThat(tenantsVisible()).containsExactly(tenant.value)
                assertThat(client.sql("select id from tenant").query(UUID::class.java).list()).containsExactly(tenant.value)
                assertThat(jdbc.queryForObject("select current_database()", String::class.java)).isEqualTo(database.database)
                assertThat(jdbc.queryForObject("select current_user::text", String::class.java)).isEqualTo(database.login)
            }
        }
    }

    @Test
    fun `a write by one clinic is not seen by the other, and a rolled back one by nobody`() {
        val run = "app-${System.nanoTime()}"
        val insert = "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) " +
            "values (?, 'synthetic', ?, 'synthetic.happened', '{}'::jsonb)"
        val count = "select count(*) from outbox_event where aggregate_id = ?"

        asTenant(cell.clinicA) { jdbc.update(insert, cell.clinicA.value, run) }
        assertThatThrownBy {
            asTenant(cell.clinicA) {
                jdbc.update(insert, cell.clinicA.value, run)
                throw IllegalStateException("the work fails after it wrote")
            }
        }.hasMessage("the work fails after it wrote")

        assertThat(asTenant(cell.clinicA) { jdbc.queryForObject(count, Int::class.java, run)!! }).isEqualTo(1)
        assertThat(asTenant(cell.clinicB) { jdbc.queryForObject(count, Int::class.java, run)!! }).isZero()
        // One clinic cannot write a row for the other, whatever the code asks.
        assertThatThrownBy { asTenant(cell.clinicB) { jdbc.update(insert, cell.clinicA.value, run) } }
            .rootCause().hasMessageContaining("row-level security")
    }

    @Test
    fun `outside a transaction module code gets no statement`() {
        assertThatThrownBy { TenantBinder.bind(cell.clinicA) { tenantsVisible() } }.isInstanceOf(NoTransaction::class.java)
    }

    @Test
    fun `the core cannot create a table, a temporary table or change a table`() {
        listOf(
            "create table not_allowed (id int)",
            "create temporary table not_allowed (id int)",
            "alter table outbox_event add column not_allowed int",
            "truncate outbox_event",
        ).forEach { statement ->
            assertThatThrownBy { asTenant(cell.clinicA) { jdbc.execute(statement) } }
                .describedAs(statement)
                .rootCause()
                .hasMessageMatching("(?s).*(permission denied|must be owner).*")
        }
    }

    @Test
    fun `a suspended tenant is refused once the core has read the catalogue again`() {
        try {
            cell.setStatus(cell.hospital, "suspended")
            routing.refreshCatalogue()

            assertThatThrownBy { asTenant(cell.hospital) { tenantsVisible() } }
                .rootCause()
                .isInstanceOfSatisfying(TenantNotServed::class.java) { assertThat(it.reason).isEqualTo(TenantNotServed.Reason.TENANT_NOT_ACTIVE) }
            assertThat(asTenant(cell.clinicA) { tenantsVisible() }).containsExactly(cell.clinicA.value)
        } finally {
            cell.setStatus(cell.hospital, "active")
            routing.refreshCatalogue()
        }
        assertThat(asTenant(cell.hospital) { tenantsVisible() }).containsExactly(cell.hospital.value)
    }

    @Test
    fun `is ready once a database has passed its check`() {
        fun readiness() = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://localhost:$managementPort/actuator/health/readiness")).build(),
            java.net.http.HttpResponse.BodyHandlers.ofString(),
        ).statusCode()

        // The core checks its databases in the background as soon as it starts.
        repeat(100) { if (readiness() != 200) Thread.sleep(100) }
        assertThat(readiness()).isEqualTo(200)
        assertThat(routing.databases.hasServed).isTrue()
    }
}
