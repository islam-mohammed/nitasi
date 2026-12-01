package sa.nitasi.core.tenancy.routing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

/**
 * The core started where it cannot read the catalogue: here its password for the catalogue is
 * wrong. It must start, serve nobody, and say that it is not ready, so that the platform sends it
 * no work. It must not say that it should be restarted: that would not help, and a catalogue that
 * goes down later must never restart cores that still serve the tenants they know.
 */
@Tag("integration")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["NITASI_CATALOGUE_DB_PASSWORD=not-the-password", "nitasi.tenancy.connection-timeout=2s"],
)
internal class NotReadyWithoutTheCatalogueIT(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val routing: TenantRouting,
    @Value("\${local.management.port}") private val managementPort: Int,
    @Value("\${local.server.port}") private val port: Int,
) {

    private fun get(path: String): HttpResponse<String> = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://localhost:$managementPort$path")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @Test
    fun `starts, is not ready, and is not told to restart`() {
        assertThat(routing.catalogue.snapshot).isNull()
        assertThat(routing.catalogue.failure!!.message).contains("password authentication failed")

        val readiness = get("/actuator/health/readiness")
        assertThat(readiness.statusCode()).isEqualTo(503)
        assertThat(readiness.body()).contains("OUT_OF_SERVICE")
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200)
        // Why it is not ready stays in the log: the endpoint tells a caller no detail.
        assertThat(readiness.body()).doesNotContain("password", "catalogue")
    }

    @Test
    fun `answers every web request 503, since it knows no address`() {
        listOf("clinic-a.nitasi.test", "localhost").forEach { host ->
            val response = sa.nitasi.core.tenancy.web.RawHttp.get(port, host, "/api/sign-in-page")
            assertThat(response.status).describedAs(host).isEqualTo(503)
            assertThat(response.body).isEqualTo("""{"error":"tenant_unavailable"}""")
        }
    }

    @Test
    fun `serves no tenant`() {
        val anyone = TenantId.of(UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70"))

        assertThatThrownBy { TenantBinder.bind(anyone) { transactions.execute { jdbc.queryForList("select 1") } } }
            .rootCause()
            .isInstanceOfSatisfying(TenantNotServed::class.java) { assertThat(it.reason).isEqualTo(TenantNotServed.Reason.CATALOGUE_NOT_READ) }
    }
}
