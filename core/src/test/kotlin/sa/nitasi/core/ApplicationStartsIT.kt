package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.TenantRouting
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.sql.DataSource

/**
 * Starts the whole core with the settings that the pipeline and a developer machine give it: the
 * real catalogue, which lists the two development databases. The databases were migrated
 * beforehand by the separate migration step, which `integrationTest` runs first.
 *
 * `integrationTest` makes no tenant in the development catalogue (`createDevelopmentTenants` does,
 * when a developer asks for them), so this shows the start, the health and the refusals. `RoutingInTheApplicationIT` starts the core
 * over a scratch cell that has tenants.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
internal class ApplicationStartsIT(
    @Autowired private val context: ApplicationContext,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val routing: TenantRouting,
    @Value("\${local.management.port}") private val managementPort: Int,
) {

    private fun get(path: String): HttpResponse<String> = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://localhost:$managementPort$path")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @Test
    fun `starts, has read the catalogue, and says it is ready`() {
        assertThat(routing.catalogue.snapshot!!.databases.values.map { it.name })
            .contains("nitasi_shared_01", "nitasi_dedicated_01")

        // Ready once one database has passed its check, which the core runs as soon as it starts.
        repeat(100) { if (get("/actuator/health/readiness").statusCode() != 200) Thread.sleep(100) }
        assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(200)
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200)
        assertThat(get("/actuator/health").body()).contains("\"UP\"")
    }

    @Test
    fun `both development databases pass the check of the core's own login and of their version`() {
        // The core runs this in the background after it starts; here it is run now.
        routing.databases.checkDatabases()

        val development = routing.databases.statuses().filter { "nitasi_shared_01" in it.database || "nitasi_dedicated_01" in it.database }
        assertThat(development).hasSize(2)
        assertThat(development).allSatisfy { assertThat(it.problems).describedAs(it.database).isEmpty() }
        assertThat(context.getBean("tenancyHealthIndicator", HealthIndicator::class.java).health()!!.status).isEqualTo(Status.UP)
    }

    @Test
    fun `does not migrate at start`() {
        assertThat(context.getBeanProvider(Flyway::class.java).ifAvailable).isNull()
    }

    @Test
    fun `the only way to a database is the routing, and with no tenant bound it gives no connection`() {
        assertThat(context.getBeansOfType(DataSource::class.java).keys).containsExactly("dataSource")
        assertThat(context.getBean(DataSource::class.java).javaClass.simpleName).isEqualTo("TenantRoutingDataSource")

        assertThatThrownBy { jdbc.queryForList("select 1") }.rootCause().isInstanceOf(NoTenantBound::class.java)
        assertThatThrownBy { transactions.execute { jdbc.queryForList("select 1") } }.rootCause().isInstanceOf(NoTenantBound::class.java)
    }

    @Test
    fun `a tenant that the catalogue does not list gets no connection`() {
        val stranger = TenantId.of(UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70"))

        assertThatThrownBy { TenantBinder.bind(stranger) { transactions.execute { jdbc.queryForList("select 1") } } }
            .rootCause()
            .isInstanceOfSatisfying(TenantNotServed::class.java) { assertThat(it.reason).isEqualTo(TenantNotServed.Reason.UNKNOWN_TENANT) }
    }
}
