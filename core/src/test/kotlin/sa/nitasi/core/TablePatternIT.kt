package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import sa.nitasi.core.TestDatabases.use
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
            // outbox allows only marking an event as published, and deleting it once marked (V7).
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

            // Written as the owner role: the core gives no event an ID of its own (V7).
            scratch.asOwner { owner -> owner.asTenant(clinicB) { it.addEvent(clinicB, sameId) } }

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
    fun `the core can mark its own tenant's events as published and delete them later, never another's, and cannot change what an event says`() {
        val ownLongPublished = scratch.asOwner { it.addPublishedEvent(clinicA, "2 hours") }
        val othersLongPublished = scratch.asOwner { it.addPublishedEvent(clinicB, "2 hours") }
        scratch.asCore { core ->
            val own = core.asTenant(clinicA) { it.addEvent(clinicA) }
            val others = core.asTenant(clinicB) { it.addEvent(clinicB) }

            // V7: the relay marks the events that Kafka confirmed, and deletes them later (docs/events.md,
            // "Marking and clearing"). Another tenant's events are not there to touch.
            assertThat(core.asTenant(clinicA) { it.update("update outbox_event set published_at = now() where id in (?, ?)", own, others) }).isEqualTo(1)
            assertThat(core.asTenant(clinicB) { it.queryForObject("select published_at is null from outbox_event where id = ?", Boolean::class.java, others)!! }).isTrue()
            // The other's event published long ago, which the trigger would let go, is kept by the policy alone.
            assertThat(core.asTenant(clinicA) { it.update("delete from outbox_event where id = ?", othersLongPublished) }).isZero()
            assertThat(core.asTenant(clinicB) { it.countEvent(othersLongPublished) }).isEqualTo(1)

            // What an event says stays as the module wrote it.
            listOf(
                "payload = '{}'::jsonb", "event_type = 'Changed'", "aggregate_type = 'Changed'", "aggregate_id = 'changed'",
                "occurred_at = now()", "id = uuidv7()", "tenant_id = '$clinicB'",
            ).forEach { change ->
                refused("permission denied") { core.asTenant(clinicA) { it.update("update outbox_event set $change where id = ?", own) } }
            }

            assertThat(core.asTenant(clinicA) { it.update("delete from outbox_event where id = ?", ownLongPublished) }).isEqualTo(1)
            assertThat(core.asTenant(clinicB) { it.countEvent(others) }).isEqualTo(1)
            // V4: the core reads Flyway's record, to check the version of its database (step 4 of
            // P1-01). It holds no customer data, and the core still cannot change it.
            assertThat(core.asTenant(clinicA) { it.queryForObject("select count(*) from flyway_schema_history", Long::class.java)!! })
                .isGreaterThanOrEqualTo(4)
            refused("permission denied") { core.asTenant(clinicA) { it.update("delete from flyway_schema_history") } }
            refused("permission denied") { core.asTenant(clinicA) { it.update("update flyway_schema_history set success = false") } }
        }
    }

    @Test
    fun `no event can be lost by deleting it, by marking and deleting it at once, or by a mark of another time, and a mark never changes`() {
        scratch.asCore { core ->
            val waiting = core.asTenant(clinicA) { it.addEvent(clinicA) }
            fun mark(to: String) = core.asTenant(clinicA) { it.update("update outbox_event set published_at = $to where id = ?", waiting) }
            fun delete() = core.asTenant(clinicA) { it.update("delete from outbox_event where id = ?", waiting) }

            // V7's trigger (docs/events.md, "Marking and clearing"): an event cannot be lost by deleting it.
            refused("An event that is not published cannot be deleted") { delete() }
            // Asked to delete every row, the database stops at the first that it may not delete, and deletes none.
            refused("be deleted") { core.asTenant(clinicA) { it.update("delete from outbox_event") } }
            assertThat(core.asTenant(clinicA) { it.countEvent(waiting) }).isEqualTo(1)

            // A mark is the moment of marking, so no event can be made to look published long ago and be cleared unsent.
            listOf("now() - interval '8 days'", "now() + interval '1 day'", "null").forEach { other ->
                refused("marked as published at the moment it is marked") { mark(other) }
            }
            // Marked now, it waits an hour before it may be deleted, so marking and deleting in one go loses nothing.
            assertThat(mark("now()")).isEqualTo(1)
            refused("An event can be deleted an hour after it was published") { delete() }

            // Nor can an event that was sent be shown as waiting, or as sent at another time.
            listOf("null", "now() + interval '1 day'").forEach { other ->
                refused("An event marked as published keeps its mark") { mark(other) }
            }
        }
        // The guard is the table's, so it holds for the owner role too, for deleting and marking alike.
        scratch.asOwner { owner ->
            val waiting = owner.asTenant(clinicB) { it.addEvent(clinicB) }
            refused("An event that is not published cannot be deleted") { owner.asTenant(clinicB) { it.update("delete from outbox_event where id = ?", waiting) } }
            assertThat(owner.asTenant(clinicB) { it.update("update outbox_event set published_at = now() where id = ?", waiting) }).isEqualTo(1)
            refused("An event marked as published keeps its mark") {
                owner.asTenant(clinicB) { it.update("update outbox_event set published_at = null where id = ?", waiting) }
            }
        }
    }

    @Test
    fun `the core writes what happened and nothing more - no mark, ID or time of its own - and no role may call the guard by itself`() {
        scratch.asCore { core ->
            listOf("published_at" to "now()", "id" to "uuidv7()", "occurred_at" to "now()").forEach { (column, value) ->
                refused("permission denied") {
                    core.asTenant(clinicA) {
                        it.update(
                            "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload, $column) " +
                                "values (?, 'Synthetic', 'synthetic-1', 'synthetic.happened', '{}'::jsonb, $value)",
                            clinicA,
                        )
                    }
                }
            }
        }
        scratch.asAdmin { admin ->
            listOf("nitasi_core", scratch.login, "public").forEach { role ->
                assertThat(admin.queryForObject("select has_function_privilege(?, 'outbox_event_keeps_what_was_sent()', 'execute')", Boolean::class.java, role))
                    .describedAs("%s may call the trigger's function", role).isFalse()
            }
        }
    }

    @Test
    fun `the outbox refuses a kind of record that no topic can be named after, and a payload over 512 KiB`() {
        val insert = "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) values (?, ?, 'synthetic-1', 'Happened', ?::jsonb)"
        scratch.asCore { core ->
            listOf("synthetic", "Lab Order", "Lab-Order", "Lab.Order", "", "F".repeat(101), "مرفق").forEach { kind ->
                refused("outbox_event_kind_is_a_name") { core.asTenant(clinicA) { it.update(insert, clinicA, kind, "{}") } }
            }
            assertThat(core.asTenant(clinicA) { it.update(insert, clinicA, "LabOrder", "{}") }).isEqualTo(1)

            fun note(characters: Int) = """{"note": "${"x".repeat(characters)}"}"""
            refused("outbox_event_payload_at_most_512_kib") { core.asTenant(clinicA) { it.update(insert, clinicA, "Synthetic", note(524288)) } }
            assertThat(core.asTenant(clinicA) { it.update(insert, clinicA, "Synthetic", note(524288 - 100)) }).isEqualTo(1)
        }
    }

    @Test
    fun `the relay's read of a tenant's unpublished events uses its index under the policy`() {
        scratch.asCore { core ->
            val plan = core.asTenant(clinicA) {
                it.execute("set local enable_seqscan = off")
                it.queryForList(
                    "explain select id from outbox_event where tenant_id = '$clinicA' and published_at is null order by id limit 100 for update nowait",
                    String::class.java,
                ).joinToString("\n")
            }
            assertThat(plan).contains("outbox_event_unpublished")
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

    // ---- The rest of "What holds" (docs/tenancy.md, "Tried on PostgreSQL 18.7"), added by step 9 of P1-01 ----

    @Test
    fun `the core cannot drop the policy, switch row-level security off, lift the force or empty a table`() {
        scratch.asCore { core ->
            listOf(
                "drop policy tenant_isolation on clinic_note",
                "alter table clinic_note disable row level security",
                "alter table clinic_note no force row level security",
                "alter policy tenant_isolation on clinic_note using (true)",
                "create policy another on clinic_note using (true)",
                "truncate clinic_note",
                "create table not_allowed (id int)",
                "create temporary table not_allowed (id int)",
            ).forEach { statement ->
                assertThatThrownBy { core.asTenant(clinicA) { it.execute(statement) } }
                    .describedAs(statement)
                    .rootCause()
                    .hasMessageMatching("(?s).*(permission denied|must be owner).*")
            }
        }
    }

    @Test
    fun `asked to leave row-level security out, as a dump asks, PostgreSQL refuses the owner and the core instead of showing every tenant`() {
        val asEither = listOf<(work: (JdbcTemplate) -> Unit) -> Unit>({ scratch.asOwner(it) }, { scratch.asCore(it) })
        asEither.forEach { asRole ->
            // With a tenant set, inside a transaction.
            refused("row-level security policy") {
                asRole { role ->
                    role.asTenant(clinicA) {
                        it.execute("set local row_security = off")
                        it.queryForObject("select count(*) from outbox_event", Long::class.java)!!
                    }
                }
            }
            // With none, for the whole session, which is how pg_dump connects.
            refused("row-level security policy") {
                asRole { role ->
                    role.execute("set row_security = off")
                    role.queryForObject("select count(*) from outbox_event", Long::class.java)
                }
            }
        }
    }

    @Test
    fun `a partition is reached through its parent only, and each tenant finds its own rows there`() {
        scratch.asOwner { owner ->
            owner.execute(
                """
                create table clinic_log (
                    tenant_id uuid not null references tenant (id),
                    id        uuid not null default uuidv7(),
                    at        date not null,
                    primary key (tenant_id, id, at)
                ) partition by range (at)
                """.trimIndent(),
            )
            owner.execute("create table clinic_log_2026 partition of clinic_log for values from ('2026-01-01') to ('2027-01-01')")
            // Each carries the pattern itself; only the parent is granted (rule T8).
            listOf("clinic_log", "clinic_log_2026").forEach { table ->
                owner.execute("alter table $table enable row level security")
                owner.execute("alter table $table force row level security")
                owner.execute(
                    "create policy tenant_isolation on $table using (tenant_id = current_setting('nitasi.tenant_id')::uuid) " +
                        "with check (tenant_id = current_setting('nitasi.tenant_id')::uuid)",
                )
            }
            owner.execute("grant select, insert on clinic_log to nitasi_core")
        }
        try {
            scratch.asCore { core ->
                listOf(clinicA, clinicB).forEach { clinic ->
                    core.asTenant(clinic) { it.update("insert into clinic_log (tenant_id, at) values (?, date '2026-06-01')", clinic) }
                }
                core.asTenant(clinicA) {
                    assertThat(it.queryForList("select tenant_id from clinic_log", UUID::class.java)).containsExactly(clinicA)
                }
                // Read directly, the partition is refused. With a tenant set, the missing right is what
                // refuses it. With none, PostgreSQL meets the missing tenant first, while it plans.
                refused("permission denied for table clinic_log_2026") {
                    core.asTenant(clinicA) { it.queryForList("select tenant_id from clinic_log_2026", UUID::class.java) }
                }
                assertThatThrownBy { core.queryForList("select tenant_id from clinic_log_2026", UUID::class.java) }
                    .rootCause().hasMessageMatching("(?s).*(permission denied for table clinic_log_2026|$NO_TENANT).*")
            }
        } finally {
            scratch.asOwner { it.execute("drop table clinic_log") }
        }
    }

    /**
     * The route for a role with one job that must read every tenant, such as a relay that
     * publishes events (rule T7, known limit 5): a second policy that names that role alone.
     */
    @Test
    fun `a second policy that names one other role lets that role read every tenant, and the core still its own only`() {
        val relay = "nitasi_pattern_relay"
        val password = UUID.randomUUID().toString()
        TestDatabases.admin().use { admin ->
            admin.execute("drop role if exists $relay")
            admin.execute("create role $relay login password '$password'")
            admin.execute("grant connect on database ${scratch.database} to $relay")
        }
        scratch.asOwner { owner ->
            owner.execute("create table relayed_note (tenant_id uuid not null references tenant (id), id uuid not null default uuidv7(), primary key (tenant_id, id))")
            owner.execute("alter table relayed_note enable row level security")
            owner.execute("alter table relayed_note force row level security")
            owner.execute(
                "create policy tenant_isolation on relayed_note using (tenant_id = current_setting('nitasi.tenant_id')::uuid) " +
                    "with check (tenant_id = current_setting('nitasi.tenant_id')::uuid)",
            )
            owner.execute("grant select, insert on relayed_note to nitasi_core")
            owner.execute("create policy relay_reads on relayed_note for select to $relay using (true)")
            owner.execute("grant select on relayed_note to $relay")
        }
        try {
            scratch.asCore { core ->
                listOf(clinicA, clinicB).forEach { clinic ->
                    core.asTenant(clinic) { it.update("insert into relayed_note (tenant_id) values (?)", clinic) }
                }
                core.asTenant(clinicA) {
                    assertThat(it.queryForList("select tenant_id from relayed_note", UUID::class.java)).containsExactly(clinicA)
                }
                refusedForWantOfATenant { core.queryForList("select tenant_id from relayed_note", UUID::class.java) }
            }
            val readByTheRelay = TestDatabases.connect(scratch.jdbcUrl, relay, password).use {
                it.queryForList("select tenant_id from relayed_note", UUID::class.java)
            }
            assertThat(readByTheRelay).containsExactlyInAnyOrder(clinicA, clinicB)
        } finally {
            scratch.asOwner { it.execute("drop table relayed_note") }
            TestDatabases.admin().use { admin ->
                admin.execute("revoke connect on database ${scratch.database} from $relay")
                admin.execute("drop role $relay")
            }
        }
    }

    /**
     * What module code has to live with (docs/tenancy.md): under the policy PostgreSQL uses an
     * index only for comparisons it trusts not to leak. The plans are asked for with whole-table
     * scans switched off, so they show what the planner can do, not what it finds cheapest today.
     */
    @Test
    fun `a lookup by its key uses the index that starts with the tenant, and a pattern or full-text match cannot use its index under the policy`() {
        val isThisTenant = "tenant_id = current_setting('nitasi.tenant_id')::uuid"
        scratch.asOwner { owner ->
            owner.execute("create table searched (tenant_id uuid not null references tenant (id), id uuid not null default uuidv7(), body text not null, primary key (tenant_id, id))")
            owner.execute("alter table searched enable row level security")
            owner.execute("alter table searched force row level security")
            owner.execute("create policy tenant_isolation on searched using ($isThisTenant) with check ($isThisTenant)")
            // The same table with no policy, to show what the policy costs.
            owner.execute("create table unguarded (id uuid not null default uuidv7() primary key, body text not null)")
            listOf("searched", "unguarded").forEach { table ->
                owner.execute("create index ${table}_prefix on $table (body text_pattern_ops)")
                owner.execute("create index ${table}_words on $table using gin (to_tsvector('simple', body))")
                owner.execute("grant select on $table to nitasi_core")
            }
        }
        val prefix = "body like 'synthetic%'"
        val words = "to_tsvector('simple', body) @@ to_tsquery('simple', 'synthetic')"
        try {
            scratch.asCore { core ->
                fun plan(query: String): String = core.asTenant(clinicA) {
                    it.execute("set local enable_seqscan = off")
                    it.queryForList("explain $query", String::class.java).joinToString("\n")
                }

                assertThat(plan("select body from searched where id = '$stranger'")).contains("searched_pkey").containsPattern("Index Cond: .*tenant_id = .*id = ")

                assertThat(plan("select id from unguarded where $prefix")).contains("unguarded_prefix")
                assertThat(plan("select id from unguarded where $words")).contains("unguarded_words")
                // Under the policy the match runs row by row, after the tenant has narrowed the rows.
                assertThat(plan("select id from searched where $prefix")).doesNotContain("searched_prefix").containsPattern("Filter: .*body")
                assertThat(plan("select id from searched where $words")).doesNotContain("searched_words").containsPattern("Filter: .*to_tsvector")
            }
        } finally {
            scratch.asOwner { it.execute("drop table searched, unguarded") }
        }
    }

    private fun refused(reason: String, work: () -> Unit) {
        assertThatThrownBy { work() }.rootCause().hasMessageContaining(reason)
    }

    /**
     * With no tenant set a statement fails. PostgreSQL words it in two ways: on a new connection the
     * setting does not exist, and after a transaction that had a tenant it is empty.
     */
    private fun refusedForWantOfATenant(work: () -> Unit) {
        assertThatThrownBy { work() }.rootCause().hasMessageMatching("(?s).*($NO_TENANT).*")
    }

    private companion object {
        const val NO_TENANT = "unrecognized configuration parameter \"nitasi.tenant_id\"|invalid input syntax for type uuid: \"\""
    }

    private fun JdbcTemplate.newId(): UUID = queryForObject("select uuidv7()", UUID::class.java)!!

    private fun JdbcTemplate.addTenant(id: UUID, arabicName: String, englishName: String) =
        update("insert into tenant (id, legal_name_ar, legal_name_en) values (?, ?, ?)", id, arabicName, englishName)

    /** Adds a synthetic event and returns its id. Without [id], the column's default makes one. */
    private fun JdbcTemplate.addEvent(tenant: UUID, id: UUID? = null): UUID {
        val event = "'Synthetic', 'synthetic-1', 'synthetic.happened', '{}'::jsonb"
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

    /** Adds a synthetic event marked as published [ago], such as "2 hours". As the owner role, which alone may write a mark. */
    private fun JdbcTemplate.addPublishedEvent(tenant: UUID, ago: String): UUID = asTenant(tenant) {
        it.queryForObject(
            "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload, published_at) " +
                "values (?, 'Synthetic', 'synthetic-1', 'synthetic.happened', '{}'::jsonb, now() - ?::interval) returning id",
            UUID::class.java, tenant, ago,
        )!!
    }

    private fun JdbcTemplate.addNote(tenant: UUID, body: String) =
        update("insert into clinic_note (tenant_id, body) values (?, ?)", tenant, body)

    private fun JdbcTemplate.countEvent(id: UUID): Long =
        queryForObject("select count(*) from outbox_event where id = ?", Long::class.java, id)!!

    private fun JdbcTemplate.tenantsInOutbox(): List<UUID> =
        queryForList("select distinct tenant_id from outbox_event", UUID::class.java).filterNotNull()
}
