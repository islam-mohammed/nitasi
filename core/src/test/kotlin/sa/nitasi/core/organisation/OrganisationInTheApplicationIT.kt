package sa.nitasi.core.organisation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.TwoTenantCell
import sa.nitasi.core.WithTwoTenants
import java.time.ZoneId

/**
 * The organisation module as the application wires it, over the two-tenant setup: what another
 * module gets when it asks Spring for the lookup and the changes. It is also the first module
 * test written on that setup, and the one to copy:
 *
 * - each kind of record is written as a clinic and checked with `assertSeenOnlyBy`, because only
 *   the other clinic shares its database;
 * - each table is checked with `assertEachClinicReadsOnlyItsOwnRows`, which looks past the
 *   module's own filter at what the table's policy does by itself;
 * - everything a test writes has a code of its own, and nothing counts rows it did not write.
 */
@WithTwoTenants
internal class OrganisationInTheApplicationIT(
    @Autowired private val directory: OrganisationDirectory,
    @Autowired private val changes: OrganisationChanges,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val tenants: TwoTenantCell,
) {

    private val riyadh = ZoneId.of("Asia/Riyadh")
    private val clinics get() = listOf(tenants.clinicA, tenants.clinicB)
    private val all get() = clinics + tenants.hospital

    @Test
    fun `each tenant finds the first facility that the command gave it, and no other tenant does`() {
        all.forEach { tenant ->
            assertThat(tenant.bound { directory.facility(tenant.facility) }?.code).describedAs("%s", tenant).isEqualTo(Code.of(TwoTenantCell.FIRST_FACILITY_CODE))
            (all - tenant).forEach { other ->
                assertThat(other.bound { directory.facility(tenant.facility) }).describedAs("%s asks for the facility of %s", other, tenant).isNull()
            }
        }
        clinics.forEach { clinic -> tenants.assertSeenOnlyBy(clinic) { directory.facility(clinic.facility) != null } }
    }

    @Test
    fun `a facility and a department are seen by their own clinic only, and each table shows a clinic its own rows only`() {
        // No transaction here: the routing refuses a statement outside one, so each call working
        // shows that the module opens its own.
        clinics.forEach { clinic ->
            val facility = clinic.bound { changes.addFacility(NewFacility(Code.of("APP-BRANCH"), Names("فرع تجريبي", "Synthetic Branch"), riyadh)) }
            val department = clinic.bound {
                changes.addDepartment(NewDepartment(facility.id, Code.of("APP-WARD"), Names("جناح تجريبي", "Synthetic Ward"), DepartmentKind.WARD))
            }

            assertThat(clinic.bound { directory.facility(facility.id) }).isEqualTo(facility)
            tenants.assertSeenOnlyBy(clinic) { directory.facility(facility.id) != null }
            tenants.assertSeenOnlyBy(clinic) { directory.facility(Code.of("APP-BRANCH"))?.id == facility.id }
            tenants.assertSeenOnlyBy(clinic) { directory.department(department.id) != null }
            tenants.assertSeenOnlyBy(clinic) { directory.departments(facility.id).isNotEmpty() }
        }

        // Past the module's own filter: what each table's policy does by itself.
        listOf("facility", "department", "outbox_event").forEach { table -> tenants.assertEachClinicReadsOnlyItsOwnRows(table, jdbc, transactions) }
    }

    @Test
    fun `a change and its event are written together, and a refused change leaves nothing behind`() {
        val clinic = tenants.clinicB
        val code = Code.of("APP-TWICE")
        fun eventsAboutTheCode(): List<String> = clinic.bound {
            transactions.execute { jdbc.queryForList("select event_type from outbox_event where payload ->> 'code' = ?", String::class.java, code.value) }!!
        }.filterNotNull()

        clinic.bound { changes.addFacility(NewFacility(code, Names("عيادة", "Clinic"), riyadh)) }
        assertThat(eventsAboutTheCode()).containsExactly(OrganisationEvents.FACILITY_ADDED)

        val refused = runCatching {
            clinic.bound { changes.addFacility(NewFacility(code, Names("عيادة", "Clinic"), riyadh)) }
        }.exceptionOrNull()
        assertThat((refused as OrganisationChangeRefused).reason).isEqualTo(OrganisationChangeRefused.Reason.CODE_TAKEN)
        assertThat(eventsAboutTheCode()).containsExactly(OrganisationEvents.FACILITY_ADDED)
    }
}
