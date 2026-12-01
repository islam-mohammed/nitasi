package sa.nitasi.core.organisation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.routing.RoutingConfiguration
import sa.nitasi.core.tenancy.routing.ScratchCell
import sa.nitasi.migrate.EnvironmentCredentials
import java.time.ZoneId

/**
 * The organisation module as the application wires it, over a scratch cell: what another module
 * gets when it asks Spring for the lookup and the changes.
 */
@Tag("integration")
@SpringBootTest
internal class OrganisationInTheApplicationIT(
    @Autowired private val directory: OrganisationDirectory,
    @Autowired private val changes: OrganisationChanges,
    @Autowired private val client: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
) {

    companion object {
        private val cell = ScratchCell("orgapp")

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheScratchCell(registry: DynamicPropertyRegistry) {
            cell.create()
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
    fun `a module that has no transaction of its own gets one for each call`() {
        // No transaction here: the routing refuses a statement outside one, so each call working
        // shows that the module opens its own.
        val facility = TenantBinder.bind(cell.hospital) {
            changes.addFacility(NewFacility(Code.of("APP-MAIN"), Names("المستشفى التجريبي", "Synthetic Hospital"), ZoneId.of("Asia/Riyadh")))
        }
        val found = TenantBinder.bind(cell.hospital) { directory.facility(facility.id) }
        assertThat(found).isEqualTo(facility)
        assertThat(TenantBinder.bind(cell.clinicA) { directory.facility(facility.id) }).isNull()

        val events = TenantBinder.bind(cell.hospital) {
            transactions.execute {
                client.sql("select event_type from outbox_event where aggregate_id = :id").param("id", facility.id.value.toString())
                    .query(String::class.java).list()
            }
        }
        assertThat(events).containsExactly("FacilityAdded")
    }

    @Test
    fun `a refused change leaves nothing behind`() {
        val before = eventCount()
        val code = Code.of("APP-TWICE")
        TenantBinder.bind(cell.clinicB) { changes.addFacility(NewFacility(code, Names("عيادة", "Clinic"), ZoneId.of("Asia/Riyadh"))) }
        val refused = runCatching {
            TenantBinder.bind(cell.clinicB) { changes.addFacility(NewFacility(code, Names("عيادة", "Clinic"), ZoneId.of("Asia/Riyadh"))) }
        }.exceptionOrNull()
        assertThat((refused as OrganisationChangeRefused).reason).isEqualTo(OrganisationChangeRefused.Reason.CODE_TAKEN)
        assertThat(eventCount()).isEqualTo(before + 1)
    }

    private fun eventCount(): Long = TenantBinder.bind(cell.clinicB) {
        transactions.execute { client.sql("select count(*) from outbox_event").query(Long::class.javaObjectType).single() }!!
    }
}
