package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.web.TenancyWebConfiguration
import java.util.UUID

/**
 * The two-tenant setup itself (`TwoTenants.kt`): that its checks fail when they should, and that
 * its parts work for a class other than the one that first used them. A check that cannot fail
 * would let every module's tests pass on a table that leaks.
 */
@WithTwoTenants
internal class TwoTenantsSetupIT(
    @Autowired private val tenants: TwoTenantCell,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val signInCheck: SignInCheck,
    @Value("\${local.server.port}") private val port: Int,
) {

    private val clinicA get() = tenants.clinicA
    private val clinicB get() = tenants.clinicB
    private val hospital get() = tenants.hospital

    private fun bound() = CurrentTenant.get()

    @Test
    fun `the check of a record passes when only its own clinic finds it`() {
        tenants.assertSeenOnlyBy(clinicA) { bound() == clinicA.id }
        tenants.assertSeenOnlyBy(clinicB) { bound() == clinicB.id }
    }

    @Test
    fun `the check of a record fails when its own clinic does not find it, or when another tenant does`() {
        assertThatThrownBy { tenants.assertSeenOnlyBy(clinicA) { bound() == hospital.id } }
            .isInstanceOf(AssertionError::class.java).hasMessageContaining("clinic-a finds its own record")
        // The other clinic of the same database, and the hospital in another.
        assertThatThrownBy { tenants.assertSeenOnlyBy(clinicA) { bound() != hospital.id } }
            .isInstanceOf(AssertionError::class.java).hasMessageContaining("clinic-b finds a record of clinic-a")
        assertThatThrownBy { tenants.assertSeenOnlyBy(clinicA) { bound() != clinicB.id } }
            .isInstanceOf(AssertionError::class.java).hasMessageContaining("hospital-c finds a record of clinic-a")
    }

    @Test
    fun `the check of a record fails when the lookup answers with no tenant bound`() {
        // A lookup that never asks for the tenant, such as one that reads a cache with no tenant in its keys.
        val answersAnyone = { CurrentTenant.orNull() == clinicA.id }
        assertThatThrownBy { tenants.assertSeenOnlyBy(clinicA, answersAnyone) }
            .isInstanceOf(AssertionError::class.java).hasMessageContaining("with no tenant bound")
    }

    @Test
    fun `the check of a record refuses the hospital, which is alone in its database`() {
        assertThatThrownBy { tenants.assertSeenOnlyBy(hospital) { bound() == hospital.id } }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("Write the record as a clinic")
    }

    @Test
    fun `the check of a table passes where both clinics hold rows, and refuses what is not a table`() {
        // Every tenant has its first facility, and the event for it.
        tenants.assertEachClinicReadsOnlyItsOwnRows("facility", jdbc, transactions)
        tenants.assertEachClinicReadsOnlyItsOwnRows("outbox_event", jdbc, transactions)

        // A table that does not exist fails the check, and a name that is not a table's is refused before it reaches the database.
        assertThatThrownBy { tenants.assertEachClinicReadsOnlyItsOwnRows("no_such_table", jdbc, transactions) }.hasMessageContaining("no_such_table")
        assertThatThrownBy { tenants.assertEachClinicReadsOnlyItsOwnRows("facility; drop table facility", jdbc, transactions) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a request at a tenant's address is served as that tenant with a real session, and another's session is refused there`() {
        // The core's own check of a sign-in, not a stand-in: each session comes from a real sign-in.
        assertThat(signInCheck.javaClass.name).startsWith(TenancyWebConfiguration::class.java.name)
        val web = tenants.web(port)
        listOf(clinicA, clinicB, hospital).forEach { tenant ->
            val served = web.get(tenant, "/api/test/who-am-i")
            assertThat(served.status).describedAs("%s", served).isEqualTo(200)
            assertThat(served.body).isEqualTo("bound=${tenant.id};database=${tenant.database.database};tenants=${tenant.id}")
        }
        // Another clinic's session does not open at this address; nor does the hospital's.
        listOf(clinicB, hospital).forEach { other ->
            val carried = web.get(clinicA, "/api/test/who-am-i", signedInAs = other)
            assertThat(carried.status to carried.body).describedAs("%s", other).isEqualTo(401 to """{"error":"sign_in_required"}""")
        }
        assertThat(web.get(clinicA, "/api/test/who-am-i", signedInAs = null).status).isEqualTo(401)
        // Carried elsewhere by hand, the kept sessions are as they were.
        assertThat(web.get(clinicB, "/api/test/who-am-i").status).isEqualTo(200)
        assertThat(web.post(clinicA, "/api/test/who-am-i").status).describedAs("only GET is answered there").isEqualTo(405)
    }

    @Test
    fun `the cell is the one that the core serves, and one core serves every class of the run`() {
        val served: List<UUID> = clinicA.bound { transactions.execute { jdbc.queryForList("select id from tenant", UUID::class.java) }!! }.filterNotNull()
        assertThat(served).containsExactly(clinicA.id.value)

        // A second core means that some class marked @WithTwoTenants brought settings, profiles or
        // beans of its own (see the annotation). That works, and costs every run one more start.
        // If it is meant, say so here.
        assertThat(SharedTwoTenants.coresStarted).describedAs("cores started over the shared cell").isEqualTo(1)
    }
}
