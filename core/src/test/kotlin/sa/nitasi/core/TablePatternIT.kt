package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * The table pattern at work on the real tables (docs/tenancy.md, "What the database enforces").
 *
 * Two synthetic clinics share one database, built by the real migrations. Everything is done as
 * the core's own login, the only way module code reaches the tables, unless a test says
 * otherwise. Each test shows one thing that PostgreSQL itself refuses, whatever the code asks.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TablePatternIT {

    private val scratch = ScratchTenantDatabase("pattern")

    private lateinit var clinicA: UUID
    private lateinit var clinicB: UUID

    /** A tenant that exists nowhere in this database. */
    private lateinit var stranger: UUID

    @BeforeAll
    fun createScratch() {
        scratch.create()
        scratch.asOwner { owner ->
            clinicA = owner.newId()
            clinicB = owner.newId()
            stranger = owner.newId()
            // Forced row-level security binds the owner too: each tenant is added as itself.
            owner.asTenant(clinicA) { it.addTenant(clinicA, "عيادة تجريبية أ", "Synthetic Clinic A") }
            owner.asTenant(clinicB) { it.addTenant(clinicB, "عيادة تجريبية ب", "Synthetic Clinic B") }
            // A table that the core may also change and delete from, to show those too. The
            // outbox allows neither.
            owner.execute(
                """
                create table clinic_note (
                    tenant_id uuid not null references tenant (id),
                    id        uuid not null default uuidv7(),
                    body      text not null,
                    primary key (tenant_id, id)
                )
                """.trimIndent(),
            )
            owner.execute("alter table clinic_note enable row level security")
            owner.execute("alter table clinic_note force row level security")
            owner.execute(
                """
                create policy tenant_isolation on clinic_note
                    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
                    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid)
                """.trimIndent(),
            )
            owner.execute("grant select, insert, update, delete on clinic_note to nitasi_core")
        }
    }

    @Test
    fun `a tenant cannot change or remove another tenant's rows`() {
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.addNote(clinicA, "synthetic note of A") }
            core.asTenant(clinicB) { it.addNote(clinicB, "synthetic note of B") }

            // Asked to change and then delete every row, the database touches A's only.
            val changed = core.asTenant(clinicA) { it.update("update clinic_note set body = 'changed by A'") }
            val removed = core.asTenant(clinicA) { it.update("delete from clinic_note") }

            assertThat(changed).isEqualTo(1)
            assertThat(removed).isEqualTo(1)
            core.asTenant(clinicB) {
                assertThat(it.queryForList("select body from clinic_note", String::class.java))
                    .containsExactly("synthetic note of B")
            }
        }
    }

    @Test
    fun `a row cannot be moved to another tenant`() {
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.addNote(clinicA, "synthetic note that stays with A") }

            refused("row-level security policy") {
                core.asTenant(clinicA) { it.update("update clinic_note set tenant_id = ?", clinicB) }
            }
            core.asTenant(clinicA) { it.update("delete from clinic_note") }
        }
    }

    @Test
    fun `the core cannot make a large object, which no policy would guard`() {
        scratch.asCore { core ->
            refused("permission denied") { core.queryForObject("select lo_create(0)", Long::class.java) }
            refused("permission denied") {
                core.queryForObject("select lo_from_bytea(0, 'synthetic'::bytea)", Long::class.java)
            }
        }
    }

    @AfterAll
    fun removeScratch() = scratch.remove()

    @Test
    fun `with no tenant set, nothing can be read or written`() {
        scratch.asCore { core ->
            refused("nitasi.tenant_id") { core.queryForObject("select count(*) from outbox_event", Long::class.java) }
            refused("nitasi.tenant_id") { core.queryForObject("select count(*) from tenant", Long::class.java) }
            refused("nitasi.tenant_id") { core.addEvent(clinicA) }
        }
    }

    @Test
    fun `the tenant lasts for one transaction only`() {
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.addEvent(clinicA) }

            // The same connection, after the transaction: the tenant is gone, and reading fails
            // instead of returning the last tenant's rows.
            refused("invalid input syntax for type uuid") {
                core.queryForObject("select count(*) from outbox_event", Long::class.java)
            }
        }
    }

    @Test
    fun `each tenant sees its own rows and none of the other's, on one connection`() {
        scratch.asCore { core ->
            val eventOfA = core.asTenant(clinicA) { it.addEvent(clinicA) }
            val eventOfB = core.asTenant(clinicB) { it.addEvent(clinicB) }

            core.asTenant(clinicA) {
                assertThat(it.tenantsInOutbox()).containsExactly(clinicA)
                assertThat(it.countEvent(eventOfA)).isEqualTo(1)
                assertThat(it.countEvent(eventOfB)).isZero()
            }
            core.asTenant(clinicB) {
                assertThat(it.tenantsInOutbox()).containsExactly(clinicB)
                assertThat(it.countEvent(eventOfB)).isEqualTo(1)
                assertThat(it.countEvent(eventOfA)).isZero()
            }
        }
    }

    @Test
    fun `a row for another tenant is refused`() {
        scratch.asCore { core ->
            refused("row-level security policy") { core.asTenant(clinicA) { it.addEvent(clinicB) } }
        }
    }

    @Test
    fun `a row for a tenant that this database does not hold is refused`() {
        scratch.asCore { core ->
            // The policy is satisfied, because the row is the stranger's own. The reference to
            // the tenant table is what stops a request that was routed to the wrong database.
            refused("violates foreign key constraint") { core.asTenant(stranger) { it.addEvent(stranger) } }
        }
    }

    @Test
    fun `two tenants may hold a row with the same id`() {
        scratch.asCore { core ->
            val sameId = core.asTenant(clinicA) { it.addEvent(clinicA) }

            core.asTenant(clinicB) { it.addEvent(clinicB, sameId) }

            core.asTenant(clinicA) { assertThat(it.countEvent(sameId)).isEqualTo(1) }
            core.asTenant(clinicB) { assertThat(it.countEvent(sameId)).isEqualTo(1) }
        }
    }

    @Test
    fun `a new row gets a version 7 id`() {
        scratch.asCore { core ->
            val event = core.asTenant(clinicA) { it.addEvent(clinicA) }

            assertThat(event.version()).isEqualTo(7)
        }
    }

    @Test
    fun `the core reads its own tenant and no other, and cannot change the tenant table`() {
        scratch.asCore { core ->
            core.asTenant(clinicA) {
                assertThat(it.queryForList("select id from tenant", UUID::class.java)).containsExactly(clinicA)
            }
            refused("permission denied") {
                core.asTenant(stranger) { it.addTenant(stranger, "دخيل", "Stranger") }
            }
            refused("permission denied") {
                core.asTenant(clinicA) { it.update("update tenant set legal_name_en = 'Changed'") }
            }
            refused("permission denied") { core.asTenant(clinicA) { it.update("delete from tenant") } }
        }
    }

    @Test
    fun `the core can add and read events, and cannot change or remove them`() {
        scratch.asCore { core ->
            refused("permission denied") {
                core.asTenant(clinicA) { it.update("update outbox_event set published_at = now()") }
            }
            refused("permission denied") { core.asTenant(clinicA) { it.update("delete from outbox_event") } }
            // V4: the core reads Flyway's record, to check the version of its database (step 4 of
            // P1-01). It holds no customer data, and the core still cannot change it.
            assertThat(core.asTenant(clinicA) { it.queryForObject("select count(*) from flyway_schema_history", Long::class.java)!! })
                .isGreaterThanOrEqualTo(4)
            refused("permission denied") { core.asTenant(clinicA) { it.update("delete from flyway_schema_history") } }
            refused("permission denied") { core.asTenant(clinicA) { it.update("update flyway_schema_history set success = false") } }
        }
    }

    @Test
    fun `the owner role is bound as well`() {
        scratch.asOwner { owner ->
            refused("nitasi.tenant_id") { owner.queryForObject("select count(*) from outbox_event", Long::class.java) }
            refused("nitasi.tenant_id") { owner.addTenant(stranger, "دخيل", "Stranger") }
            // Even the owner cannot add a tenant while acting as another.
            refused("row-level security policy") {
                owner.asTenant(clinicA) { it.addTenant(stranger, "دخيل", "Stranger") }
            }
            owner.asTenant(clinicA) {
                assertThat(it.queryForList("select id from tenant", UUID::class.java)).containsExactly(clinicA)
            }
        }
    }

    private fun refused(reason: String, work: () -> Unit) {
        assertThatThrownBy { work() }.rootCause().hasMessageContaining(reason)
    }

    private fun JdbcTemplate.newId(): UUID = queryForObject("select uuidv7()", UUID::class.java)!!

    private fun JdbcTemplate.addTenant(id: UUID, arabicName: String, englishName: String) =
        update("insert into tenant (id, legal_name_ar, legal_name_en) values (?, ?, ?)", id, arabicName, englishName)

    /** Adds a synthetic event and returns its id. Without [id], the column's default makes one. */
    private fun JdbcTemplate.addEvent(tenant: UUID, id: UUID? = null): UUID {
        val event = "'synthetic', 'synthetic-1', 'synthetic.happened', '{}'::jsonb"
        val columns = "aggregate_type, aggregate_id, event_type, payload"
        return if (id == null) {
            queryForObject(
                "insert into outbox_event (tenant_id, $columns) values (?, $event) returning id",
                UUID::class.java, tenant,
            )!!
        } else {
            queryForObject(
                "insert into outbox_event (tenant_id, id, $columns) values (?, ?, $event) returning id",
                UUID::class.java, tenant, id,
            )!!
        }
    }

    private fun JdbcTemplate.addNote(tenant: UUID, body: String) =
        update("insert into clinic_note (tenant_id, body) values (?, ?)", tenant, body)

    private fun JdbcTemplate.countEvent(id: UUID): Long =
        queryForObject("select count(*) from outbox_event where id = ?", Long::class.java, id)!!

    private fun JdbcTemplate.tenantsInOutbox(): List<UUID> =
        queryForList("select distinct tenant_id from outbox_event", UUID::class.java).filterNotNull()
}
