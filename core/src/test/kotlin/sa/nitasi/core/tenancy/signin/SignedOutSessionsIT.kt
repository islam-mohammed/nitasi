package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.TwoTenantCell
import sa.nitasi.core.WithTwoTenants
import sa.nitasi.core.tenancy.TenantAlreadyBound
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.HexFormat

/**
 * The record of sessions signed out while their instance could not be told (`signed_out_session`,
 * docs/sign-in.md, "Signing out while the instance cannot be reached"), over the two-tenant setup,
 * through the core's own template and transactions.
 *
 * [TenantSignedOutSessions] binds the tenant it is given by itself, as sign-out and the re-check
 * need, so the two-tenant check of a record (`assertSeenOnlyBy`), which binds the tenant first,
 * cannot call it. The same is shown here with each tenant named in turn; the table's policy by
 * itself is shown with `assertEachClinicReadsOnlyItsOwnRows`.
 */
@WithTwoTenants
internal class SignedOutSessionsIT(
    @Autowired private val tenants: TwoTenantCell,
    @Autowired private val jdbcClient: JdbcClient,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
) {

    private val signedOut = TenantSignedOutSessions(jdbcClient, transactions)
    private val all get() = listOf(tenants.clinicA, tenants.clinicB, tenants.hospital)
    private val random = SecureRandom()

    /** A key of this test's own, as the core makes one: 64 hexadecimal digits. */
    private fun key(): String = HexFormat.of().formatHex(ByteArray(32).also(random::nextBytes))

    private fun rowsOf(tenant: SyntheticTenant, key: String): Long =
        tenant.database.asAdmin { it.queryForObject("select count(*) from signed_out_session where tenant_id = ? and token_hash = ?", Long::class.java, tenant.id.value, key)!! }

    @Test
    fun `a sign-out recorded for one tenant is found by that tenant only, and each clinic reads only its own rows`() {
        val now = Instant.now()
        val keys = all.associateWith { key() }
        all.forEach { tenant -> signedOut.record(tenant.id, listOf(keys.getValue(tenant)), now.plus(Duration.ofMinutes(30)), now) }

        all.forEach { tenant ->
            assertThat(signedOut.holds(tenant.id, keys.getValue(tenant), now)).describedAs("%s finds its own sign-out", tenant).isTrue()
            assertThat(rowsOf(tenant, keys.getValue(tenant))).isEqualTo(1)
            (all - tenant).forEach { other ->
                assertThat(signedOut.holds(other.id, keys.getValue(tenant), now)).describedAs("%s finds a sign-out of %s", other, tenant).isFalse()
            }
        }
        tenants.assertEachClinicReadsOnlyItsOwnRows("signed_out_session", jdbc, transactions)
    }

    @Test
    fun `a sign-out is found until its session would be over, recorded once however often, and gone when its tenant next records one`() {
        val clinic = tenants.clinicA
        val now = Instant.now()
        val over = now.plus(Duration.ofMinutes(30))
        val first = key()
        val second = key()
        signedOut.record(clinic.id, listOf(first, second, first), over, now)
        signedOut.record(clinic.id, listOf(first), over.plus(Duration.ofHours(1)), now)
        assertThat(rowsOf(clinic, first)).isEqualTo(1)
        assertThat(signedOut.holds(clinic.id, first, over.minusSeconds(1))).isTrue()
        assertThat(signedOut.holds(clinic.id, second, over)).isFalse()

        // Once over, the rows go at the tenant's next record.
        signedOut.record(clinic.id, listOf(key()), over.plus(Duration.ofMinutes(30)), over)
        assertThat(rowsOf(clinic, first) + rowsOf(clinic, second)).isZero()
    }

    @Test
    fun `it binds the tenant by itself and refuses to work under a tenant already bound`() {
        val now = Instant.now()
        val key = key()
        val refused = runCatching { tenants.clinicB.bound { signedOut.holds(tenants.clinicA.id, key, now) } }.exceptionOrNull()
        assertThat(refused).isInstanceOf(SignInUnavailable::class.java)
        assertThat(generateSequence(refused) { it.cause }.any { it is TenantAlreadyBound }).isTrue()
        assertThatThrownBy { tenants.clinicA.bound { signedOut.record(tenants.clinicA.id, listOf(key), now.plusSeconds(60), now) } }
            .isInstanceOf(SignInUnavailable::class.java)
        assertThat(rowsOf(tenants.clinicA, key)).isZero()
    }
}
