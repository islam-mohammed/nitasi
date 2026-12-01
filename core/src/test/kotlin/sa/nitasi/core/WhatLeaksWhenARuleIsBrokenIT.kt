package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import sa.nitasi.core.TestDatabases.use
import sa.nitasi.migrate.TenantDatabaseStructure
import java.util.UUID

/**
 * Why each rule is a rule (docs/tenancy.md, "Tried on PostgreSQL 18.7", "What leaks when a rule
 * is broken"). Each test breaks one rule in a scratch tenant database, shows what then gets from
 * one synthetic clinic to the other, and shows that the check which guards the rule names the
 * break: the structure rules, which fail the build and stop a migration, or the check of the
 * core's login, which stops the core serving the database.
 *
 * Everything is done as the core's own login unless a test says otherwise. These tests keep the
 * design honest in both directions: if PostgreSQL ever stops leaking in one of these ways, the
 * test says so and the rule can be looked at again; if a check stops naming a break, the leak
 * beside it shows what that would cost.
 *
 * The line for rule R7, a tenant set for the session, is in `RoutingIT` ("without clearing, a
 * connection gives one tenant's rows to the next"), and the line about indexes in `TablePatternIT`.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WhatLeaksWhenARuleIsBrokenIT {

    private val scratch = ScratchTenantDatabase("leaks")
    private val isThisTenant = "tenant_id = current_setting('nitasi.tenant_id')::uuid"

    private lateinit var clinicA: UUID
    private lateinit var clinicB: UUID

    /** A tenant that this database does not hold. */
    private lateinit var stranger: UUID

    private val noteOfA = "synthetic note of clinic A"
    private val noteOfB = "synthetic note of clinic B"

    @BeforeAll
    fun createScratch() {
        scratch.create()
        scratch.asOwner { owner ->
            clinicA = owner.queryForObject("select uuidv7()", UUID::class.java)!!
            clinicB = owner.queryForObject("select uuidv7()", UUID::class.java)!!
            stranger = owner.queryForObject("select uuidv7()", UUID::class.java)!!
            listOf(clinicA to "Synthetic Clinic A", clinicB to "Synthetic Clinic B").forEach { (clinic, name) ->
                owner.asTenant(clinic) { it.update("insert into tenant (id, legal_name_ar, legal_name_en) values (?, 'عيادة تجريبية', ?)", clinic, name) }
            }
            // A table that keeps every rule, with a note of each clinic: what a broken rule lets out.
            patternTable("guarded_note", "body text not null").forEach(owner::execute)
        }
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.update("insert into guarded_note (tenant_id, body) values (?, ?)", clinicA, noteOfA) }
            core.asTenant(clinicB) { it.update("insert into guarded_note (tenant_id, body) values (?, ?)", clinicB, noteOfB) }
        }
        `the scratch database keeps every rule again`()
    }

    @AfterAll
    fun removeScratch() = scratch.remove()

    // ---- Helpers ----

    private fun guarded(table: String) = listOf(
        "alter table $table enable row level security",
        "alter table $table force row level security",
        "create policy tenant_isolation on $table using ($isThisTenant) with check ($isThisTenant)",
    )

    /** The statements that make [table] as the pattern has it, with [columns] besides the tenant and the ID. */
    private fun patternTable(table: String, columns: String, rights: String = "select, insert") = listOf(
        "create table $table (tenant_id uuid not null references tenant (id), id uuid not null default uuidv7(), $columns, primary key (tenant_id, id))",
    ) + guarded(table) + "grant $rights on $table to nitasi_core"

    /** Plants a broken rule as the owner role, or as the superuser, shows what follows, and removes it whatever happened. */
    private fun broken(plant: List<String>, remove: List<String>, asSuperuser: Boolean = false, shown: () -> Unit) {
        fun run(statements: List<String>) =
            if (asSuperuser) scratch.asAdmin { admin -> statements.forEach(admin::execute) } else scratch.asOwner { owner -> statements.forEach(owner::execute) }
        var failure: Throwable? = null
        try {
            run(plant)
            shown()
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            try {
                run(remove)
            } catch (thrown: Throwable) {
                // What went wrong first is what matters; do not let the clean-up hide it.
                failure?.addSuppressed(thrown) ?: throw thrown
            }
        }
    }

    private fun structureProblems(): List<String> = scratch.asOwner { TenantDatabaseStructure.findProblems(it) }

    private fun assertTheStructureRulesName(rule: String, about: String) {
        assertThat(structureProblems()).anySatisfy { assertThat(it).startsWith(rule).contains(about) }
    }

    /** What the check of the core's login finds, looking at the login from outside. */
    private fun loginProblems(): List<String> = scratch.asAdmin { DatabaseRoleCheck.findProblems(it, scratch.login) }

    private fun assertTheLoginCheckNames(problem: String) {
        assertThat(loginProblems()).anySatisfy { assertThat(it).contains(problem) }
    }

    private fun refused(reason: String, work: () -> Unit) {
        assertThatThrownBy { work() }.rootCause().hasMessageContaining(reason)
    }

    /**
     * With no tenant set a statement fails. PostgreSQL words it in two ways: on a new connection the
     * setting does not exist, and after a transaction that had a tenant it is empty.
     */
    private fun refusedForWantOfATenant(work: () -> Unit) {
        assertThatThrownBy { work() }.rootCause()
            .hasMessageMatching("(?s).*(unrecognized configuration parameter \"nitasi.tenant_id\"|invalid input syntax for type uuid: \"\").*")
    }

    /** The clinics whose rows [table] shows to the core's login with no tenant set and no transaction. */
    private fun JdbcTemplate.clinicsSeenWithNoTenant(table: String): List<UUID> =
        queryForList("select distinct tenant_id from $table", UUID::class.java).filterNotNull()

    private fun JdbcTemplate.addTo(table: String, clinic: UUID) = asTenant(clinic) { it.update("insert into $table (tenant_id) values (?)", clinic) }

    /**
     * Before the first test and after each one the database keeps every rule: what a test shows is
     * then the doing of the one rule it broke, and no test leaves its break behind for the next.
     */
    @AfterEach
    fun `the scratch database keeps every rule again`() {
        assertThat(structureProblems()).isEmpty()
        assertThat(loginProblems()).isEmpty()
        scratch.asCore { core -> refusedForWantOfATenant { core.clinicsSeenWithNoTenant("guarded_note") } }
    }

    // ---- T4: unique and exclusion constraints without the tenant ----

    @Test
    fun `T4 - a unique constraint without the tenant tells one clinic that the other holds the same value`() = broken(
        plant = patternTable("broken_patient", "national_id text not null, unique (national_id)"),
        remove = listOf("drop table broken_patient"),
    ) {
        scratch.asCore { core ->
            val add = "insert into broken_patient (tenant_id, national_id) values (?, 'SYNTHETIC-0001')"
            core.asTenant(clinicB) { it.update(add, clinicB) }

            // Clinic A finds no such patient, and is told all the same that somebody holds one.
            assertThat(core.asTenant(clinicA) { it.queryForObject("select count(*) from broken_patient", Long::class.java)!! }).isZero()
            refused("duplicate key value violates unique constraint") { core.asTenant(clinicA) { it.update(add, clinicA) } }
        }
        assertTheStructureRulesName("T4: a unique index or exclusion constraint", "public.broken_patient")
    }

    @Test
    fun `T4 - an exclusion constraint without the tenant tells one clinic when the other is booked`() = broken(
        plant = patternTable("broken_booking", "during tstzrange not null, exclude using gist (during with &&)"),
        remove = listOf("drop table broken_booking"),
    ) {
        scratch.asCore { core ->
            val book = "insert into broken_booking (tenant_id, during) values (?, tstzrange(?::timestamptz, ?::timestamptz))"
            core.asTenant(clinicB) { it.update(book, clinicB, "2026-12-01 10:00+03", "2026-12-01 11:00+03") }

            refused("conflicting key value violates exclusion constraint") {
                core.asTenant(clinicA) { it.update(book, clinicA, "2026-12-01 10:30+03", "2026-12-01 11:30+03") }
            }
        }
        assertTheStructureRulesName("T4: a unique index or exclusion constraint", "public.broken_booking")
    }

    // ---- T5: foreign keys ----

    @Test
    fun `T5 - a foreign key on the ID alone lets one clinic link its row to the other's record`() = broken(
        plant = patternTable("broken_person", "unique (id)") + patternTable("broken_visit", "person_id uuid not null references broken_person (id)"),
        remove = listOf("drop table broken_visit, broken_person"),
    ) {
        scratch.asCore { core ->
            val personOfB = core.asTenant(clinicB) { it.queryForObject("insert into broken_person (tenant_id) values (?) returning id", UUID::class.java, clinicB)!! }
            val visit = "insert into broken_visit (tenant_id, person_id) values (?, ?)"

            // Clinic A cannot read the person, and its visit is accepted as that person's.
            assertThat(core.asTenant(clinicA) { it.queryForObject("select count(*) from broken_person", Long::class.java)!! }).isZero()
            core.asTenant(clinicA) { it.update(visit, clinicA, personOfB) }
            assertThat(core.asTenant(clinicA) { it.queryForList("select person_id from broken_visit", UUID::class.java) }).containsExactly(personOfB)
            // An ID that nobody holds is refused, so the key also answers "does this ID exist anywhere?".
            refused("violates foreign key constraint") { core.asTenant(clinicA) { it.update(visit, clinicA, stranger) } }
        }
        assertTheStructureRulesName("T5: a foreign key to a tenant table", "public.broken_visit")
    }

    @Test
    fun `T5 - a foreign key that is not enforced accepts rows for a tenant that the database does not hold`() = broken(
        plant = listOf("create table broken_claim (tenant_id uuid not null references tenant (id) not enforced, id uuid not null default uuidv7(), primary key (tenant_id, id))") +
            guarded("broken_claim") + "grant select, insert on broken_claim to nitasi_core",
        remove = listOf("drop table broken_claim"),
    ) {
        scratch.asCore { core ->
            // A request routed to the wrong database writes here, where the enforced key refuses it.
            core.addTo("broken_claim", stranger)
            assertThat(core.asTenant(stranger) { it.queryForObject("select count(*) from broken_claim", Long::class.java)!! }).isEqualTo(1)
            refused("violates foreign key constraint") {
                core.asTenant(stranger) { it.update("insert into guarded_note (tenant_id, body) values (?, 'astray')", stranger) }
            }
        }
        assertTheStructureRulesName("T2: tenant_id does not refer to the tenant table", "public.broken_claim")
    }

    @Test
    fun `T5 - a foreign key that deletes by itself runs a trigger as the owner with the policy off, and one clinic changes the other's rows`() = broken(
        plant = patternTable("broken_record", "body text", rights = "select, insert, delete") +
            patternTable("broken_line", "record_id uuid not null, foreign key (tenant_id, record_id) references broken_record (tenant_id, id) on delete cascade") +
            patternTable("broken_tally", "counted_before int not null default 0, counted_after int not null default 0", rights = "select, insert, update") +
            listOf(
                // Two triggers that leave the tenant to the policy, as code that trusts the policy would:
                // one runs before each row is deleted, the other after the delete.
                "create function broken_count_before() returns trigger language plpgsql as 'begin update broken_tally set counted_before = counted_before + 1; return old; end'",
                "create function broken_count_after() returns trigger language plpgsql as 'begin update broken_tally set counted_after = counted_after + 1; return old; end'",
                "create trigger broken_count_before before delete on broken_line for each row execute function broken_count_before()",
                "create trigger broken_count_after after delete on broken_line for each row execute function broken_count_after()",
            ),
        remove = listOf("drop table broken_line, broken_record, broken_tally", "drop function broken_count_before(), broken_count_after()"),
    ) {
        scratch.asCore { core ->
            core.addTo("broken_tally", clinicA)
            core.addTo("broken_tally", clinicB)
            val record = core.asTenant(clinicA) { it.queryForObject("insert into broken_record (tenant_id) values (?) returning id", UUID::class.java, clinicA)!! }
            core.asTenant(clinicA) { it.update("insert into broken_line (tenant_id, record_id) values (?, ?)", clinicA, record) }

            core.asTenant(clinicA) { it.update("delete from broken_record where id = ?", record) }

            fun counted(clinic: UUID) = core.asTenant(clinic) { it.queryForMap("select counted_before, counted_after from broken_tally") }

            // Clinic A removed a record of its own. The trigger that runs before the delete ran as the
            // owner with the policy off, and clinic B's count went up with clinic A's. The one that runs
            // after it ran under the policy, as clinic A, and counted for clinic A alone.
            assertThat(counted(clinicA)).isEqualTo(mapOf("counted_before" to 1, "counted_after" to 1))
            assertThat(counted(clinicB)).isEqualTo(mapOf("counted_before" to 1, "counted_after" to 0))
        }
        assertTheStructureRulesName("T5: a foreign key that deletes or changes rows by itself", "public.broken_line")
    }

    // ---- T6, T7, T8, T10: the policy ----

    @Test
    fun `T6 - row-level security that is not forced shows the table's owner every tenant`() = broken(
        plant = listOf(
            "create table broken_unforced (tenant_id uuid not null references tenant (id), id uuid not null default uuidv7(), primary key (tenant_id, id))",
            "alter table broken_unforced enable row level security",
            "create policy tenant_isolation on broken_unforced using ($isThisTenant) with check ($isThisTenant)",
            "grant select, insert on broken_unforced to nitasi_core",
        ),
        remove = listOf("drop table broken_unforced"),
    ) {
        scratch.asCore { core ->
            core.addTo("broken_unforced", clinicA)
            core.addTo("broken_unforced", clinicB)
        }
        scratch.asOwner { owner ->
            assertThat(owner.clinicsSeenWithNoTenant("broken_unforced")).containsExactlyInAnyOrder(clinicA, clinicB)
            // Forced, the same owner is refused.
            refusedForWantOfATenant { owner.clinicsSeenWithNoTenant("guarded_note") }
        }
        assertTheStructureRulesName("T6: row-level security is not both enabled and forced", "public.broken_unforced")
    }

    @Test
    fun `T7 - a second policy written for everyone opens the table to the core with no tenant set`() = broken(
        plant = patternTable("broken_open", "body text") + "create policy also_everyone on broken_open for select using (true)",
        remove = listOf("drop table broken_open"),
    ) {
        scratch.asCore { core ->
            core.addTo("broken_open", clinicA)
            core.addTo("broken_open", clinicB)
            assertThat(core.clinicsSeenWithNoTenant("broken_open")).containsExactlyInAnyOrder(clinicA, clinicB)
        }
        assertTheStructureRulesName("T7: a policy besides tenant_isolation", "also_everyone on public.broken_open")
    }

    @Test
    fun `T8 - a partition that the core is granted is read directly, with no policy and no tenant`() = broken(
        plant = listOf(
            "create table broken_log (tenant_id uuid not null references tenant (id), id uuid not null default uuidv7(), at date not null, primary key (tenant_id, id, at)) partition by range (at)",
        ) + guarded("broken_log") + listOf(
            "grant select, insert on broken_log to nitasi_core",
            // A new partition starts with no protection at all: it does not take over its parent's.
            "create table broken_log_2026 partition of broken_log for values from ('2026-01-01') to ('2027-01-01')",
            "grant select on broken_log_2026 to nitasi_core",
        ),
        remove = listOf("drop table broken_log"),
    ) {
        scratch.asCore { core ->
            listOf(clinicA, clinicB).forEach { clinic ->
                core.asTenant(clinic) { it.update("insert into broken_log (tenant_id, at) values (?, date '2026-06-01')", clinic) }
            }
            refusedForWantOfATenant { core.clinicsSeenWithNoTenant("broken_log") }
            assertThat(core.clinicsSeenWithNoTenant("broken_log_2026")).containsExactlyInAnyOrder(clinicA, clinicB)
        }
        assertTheStructureRulesName("T8: a partition that a role other than the owner holds rights on", "public.broken_log_2026")
        assertTheStructureRulesName("T6: row-level security is not both enabled and forced", "public.broken_log_2026")
    }

    @Test
    fun `T10 - a tenant table that inherits from a shared table is read through it, with no policy and no tenant`() = broken(
        plant = listOf(
            "create table broken_codes (code text not null)",
            "grant select on broken_codes to nitasi_core",
            "create table broken_tenant_codes (tenant_id uuid not null references tenant (id)) inherits (broken_codes)",
        ) + guarded("broken_tenant_codes") + "grant select, insert on broken_tenant_codes to nitasi_core",
        remove = listOf("drop table broken_tenant_codes, broken_codes"),
    ) {
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.update("insert into broken_tenant_codes (tenant_id, code) values (?, 'code of clinic A')", clinicA) }
            core.asTenant(clinicB) { it.update("insert into broken_tenant_codes (tenant_id, code) values (?, 'code of clinic B')", clinicB) }

            refusedForWantOfATenant { core.queryForList("select code from broken_tenant_codes", String::class.java) }
            assertThat(core.queryForList("select code from broken_codes", String::class.java)).containsExactlyInAnyOrder("code of clinic A", "code of clinic B")
        }
        assertTheStructureRulesName("Not allowed: a table that inherits from another", "public.broken_tenant_codes")
    }

    // ---- R2: what the core's login may be and do ----

    @Test
    fun `R2 - a login that belongs to the owner role lifts the force and reads every tenant`() = broken(
        plant = listOf("grant ${scratch.owner} to ${scratch.login}"),
        remove = listOf("revoke ${scratch.owner} from ${scratch.login}", "drop table if exists broken_owned"),
        asSuperuser = true,
    ) {
        scratch.asOwner { owner -> patternTable("broken_owned", "body text").forEach(owner::execute) }
        scratch.asCore { core ->
            core.addTo("broken_owned", clinicA)
            core.addTo("broken_owned", clinicB)
            refusedForWantOfATenant { core.clinicsSeenWithNoTenant("broken_owned") }

            core.execute("alter table broken_owned no force row level security")
            assertThat(core.clinicsSeenWithNoTenant("broken_owned")).containsExactlyInAnyOrder(clinicA, clinicB)
        }
        assertTheLoginCheckNames(scratch.owner)
    }

    @Test
    fun `R2 - a temporary table made for one clinic is read by the next on the same connection`() = broken(
        plant = listOf("grant temporary on database ${scratch.database} to ${scratch.login}"),
        remove = listOf("revoke temporary on database ${scratch.database} from ${scratch.login}"),
        asSuperuser = true,
    ) {
        scratch.asCore { core ->
            core.asTenant(clinicA) { it.execute("create temporary table carried as select body from guarded_note") }
            assertThat(core.asTenant(clinicB) { it.queryForList("select body from carried", String::class.java) }).containsExactly(noteOfA)
        }
        assertTheLoginCheckNames("temporary tables")
    }

    @Test
    fun `R2 - a large object made for one clinic is read by the other through the same login`() = broken(
        plant = listOf("grant execute on function lo_from_bytea(oid, bytea) to ${scratch.login}"),
        remove = listOf(
            "revoke execute on function lo_from_bytea(oid, bytea) from ${scratch.login}",
            "select lo_unlink(oid) from pg_largeobject_metadata",
        ),
        asSuperuser = true,
    ) {
        scratch.asCore { core ->
            val made = core.asTenant(clinicB) { it.queryForObject("select lo_from_bytea(0, convert_to(?, 'UTF8'))", Long::class.java, noteOfB)!! }
            assertThat(core.asTenant(clinicA) { it.queryForObject("select convert_from(lo_get(?::oid), 'UTF8')", String::class.java, made)!! }).isEqualTo(noteOfB)
        }
        assertTheLoginCheckNames("large objects")
    }

    // ---- R5: a tenant that nobody bound ----

    @Test
    fun `R5 - a tenant preset on the login makes reads succeed with no transaction and no binding`() = broken(
        plant = listOf("alter role ${scratch.login} in database ${scratch.database} set nitasi.tenant_id = '$clinicA'"),
        remove = listOf("alter role ${scratch.login} in database ${scratch.database} reset nitasi.tenant_id"),
        asSuperuser = true,
    ) {
        scratch.asCore { core -> assertThat(core.queryForList("select body from guarded_note", String::class.java)).containsExactly(noteOfA) }
        assertTheLoginCheckNames("nitasi.tenant_id=$clinicA")
    }

    @Test
    fun `R5 - a tenant passed as a connection option does the same, and the check finds it on that connection`() {
        val login = scratch.coreCredential
        val url = scratch.jdbcUrl + (if ('?' in scratch.jdbcUrl) "&" else "?") + "options=-c%20nitasi.tenant_id=$clinicB"
        TestDatabases.connect(url, login.user, login.password).use { carrying ->
            assertThat(carrying.queryForList("select body from guarded_note", String::class.java)).containsExactly(noteOfB)
            assertThat(DatabaseRoleCheck.findProblems(carrying)).anySatisfy { assertThat(it).contains("this connection carries a tenant").contains("nitasi.tenant_id=$clinicB") }
        }
    }

    // ---- Not allowed: what acts as its owner, and what keeps a copy ----

    @Test
    fun `not allowed - a view and a security definer function that a superuser owns show every tenant`() = broken(
        plant = listOf(
            "create view broken_view as select tenant_id, body from guarded_note",
            "grant select on broken_view to nitasi_core",
            "create function broken_every_tenant() returns bigint language sql security definer as 'select count(distinct tenant_id) from guarded_note'",
        ),
        remove = listOf("drop view broken_view", "drop function broken_every_tenant()"),
        asSuperuser = true,
    ) {
        scratch.asCore { core ->
            assertThat(core.clinicsSeenWithNoTenant("broken_view")).containsExactlyInAnyOrder(clinicA, clinicB)
            assertThat(core.queryForObject("select broken_every_tenant()", Long::class.java)).isEqualTo(2)
        }
        assertTheStructureRulesName("Not allowed: a view without security_invoker", "public.broken_view")
        assertTheStructureRulesName("Not allowed: a security definer function", "broken_every_tenant()")
    }

    @Test
    fun `not allowed - a materialized view built for one clinic is read by the other`() = broken(
        plant = emptyList(),
        remove = listOf("drop materialized view if exists broken_snapshot"),
    ) {
        scratch.asOwner { owner ->
            owner.asTenant(clinicA) { it.execute("create materialized view broken_snapshot as select tenant_id, body from guarded_note") }
            owner.execute("grant select on broken_snapshot to nitasi_core")
        }
        scratch.asCore { core ->
            assertThat(core.asTenant(clinicB) { it.queryForList("select body from broken_snapshot", String::class.java) }).containsExactly(noteOfA)
        }
        assertTheStructureRulesName("Not allowed: a materialized view or a foreign table", "public.broken_snapshot")
    }
}
