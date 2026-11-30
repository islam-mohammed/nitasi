package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import sa.nitasi.core.TestDatabases.use
import sa.nitasi.migrate.ExtraPolicy
import sa.nitasi.migrate.TenantDatabaseExceptions
import sa.nitasi.migrate.TenantDatabaseStructure
import java.io.File

/**
 * The structure test (docs/tenancy.md, "Tests that prove it").
 *
 * It holds every migrated tenant database to rules T1 to T10, R1 to R5 and the "Not allowed"
 * list. A table that does not keep tenants apart fails the build here.
 *
 * It also proves that each rule can fail. In a scratch database built by the real migrations,
 * it first shows that tables, partitions, views and constraints which follow the pattern pass.
 * Then it plants one fault at a time, requires the rules to name it, removes it, and requires
 * the database to pass again.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantDatabaseStructureIT {

    private val scratch = ScratchTenantDatabase("structure")
    private val login = scratch.login
    private val secondLogin = "nitasi_structure_second_login"
    private val tenant = "aaaaaaaa-0000-0000-0000-000000000001"

    private val tenantId = "tenant_id uuid not null references tenant (id)"
    private val id = "id uuid not null default uuidv7()"
    private val key = "primary key (tenant_id, id)"
    private val isThisTenant = "tenant_id = current_setting('nitasi.tenant_id')::uuid"

    private fun policy(table: String) =
        "create policy tenant_isolation on $table using ($isThisTenant) with check ($isThisTenant)"

    /** The three statements that put a table under row-level security, as the pattern has them. */
    private fun isolate(table: String) = listOf(
        "alter table $table enable row level security",
        "alter table $table force row level security",
        policy(table),
    )

    /** Objects that follow the pattern. The rules must find nothing wrong with any of them. */
    private val wellMade = listOf(
        // Needed to compare tenant_id inside an exclusion constraint. A trusted extension, which
        // the owner role may add.
        "create extension btree_gist",
        """
        create table good (
            $tenantId,
            $id,
            code text not null,
            during tstzrange,
            parent_id uuid,
            $key,
            unique (tenant_id, code),
            foreign key (tenant_id, parent_id) references good (tenant_id, id),
            exclude using gist (tenant_id with =, during with &&)
        )
        """,
        *isolate("good").toTypedArray(),
        "grant select, insert, update, delete on good to nitasi_core",
        // A partitioned table: each partition carries the pattern, and only the parent is granted.
        "create table good_log ($tenantId, $id, at date not null, primary key (tenant_id, id, at)) partition by range (at)",
        *isolate("good_log").toTypedArray(),
        "grant select, insert on good_log to nitasi_core",
        "create table good_log_2026 partition of good_log for values from ('2026-01-01') to ('2027-01-01')",
        *isolate("good_log_2026").toTypedArray(),
        // A key that also forbids overlapping periods (PostgreSQL 18).
        "create table good_period ($tenantId, $id, valid tstzrange not null, primary key (tenant_id, id, valid without overlaps))",
        *isolate("good_period").toTypedArray(),
        "grant select, insert on good_period to nitasi_core",
        // A view that reads as whoever asks, and an ordinary function.
        "create view good_view with (security_invoker = true) as select tenant_id, id, code from good",
        "grant select on good_view to nitasi_core",
        "create function good_function() returns int language sql as 'select 1'",
    )

    /**
     * One fault: the statements that plant and remove it, and what the rules must say. [rule] is
     * the start of the rule's message and [about] the object it must name.
     */
    private class Fault(
        val name: String,
        val plant: List<String>,
        val remove: List<String>,
        val rule: String,
        val about: String,
        val asSuperuser: Boolean = false,
    )

    private fun badTable(name: String, rule: String, vararg plant: String) =
        Fault(name, plant.toList(), listOf("drop table fault"), rule, "public.fault")

    private fun onGood(name: String, rule: String, about: String, plant: String, remove: String) =
        Fault(name, listOf(plant), listOf(remove), rule, about)

    private fun right(name: String, rule: String, about: String, right: String, on: String, to: String) =
        Fault(name, listOf("grant $right on $on to $to"), listOf("revoke $right on $on from $to"), rule, about)

    private val t1 = "T1: no tenant column"
    private val t2 = "T2: tenant_id does not refer to the tenant table"
    private val t3Key = "T3: no primary key that starts with the tenant column"
    private val t4 = "T4: a unique index or exclusion constraint"
    private val t5 = "T5: a foreign key to a tenant table"
    private val t5Action = "T5: a foreign key that deletes or changes rows by itself"
    private val idInDefinition = "T8: an ID written into a definition or comment that every role can read"
    private val t6Dressed = "T6: a policy that uses a function, operator, type or table that is not the server's own"
    private val r1Powers = "R1: the database's owner is a superuser, can bypass row-level security or reads the replication stream"
    private val t6Security = "T6: row-level security is not both enabled and forced"
    private val t6Policy = "T6: the tenant_isolation policy is missing or is not the pattern's"
    private val t7 = "T7: a policy besides tenant_isolation"
    private val readOnly = "T2 and T10: a role other than the owner can do more than read"
    private val r2Right = "R2: a right beyond select, insert, update and delete"
    private val r3Right = "R3: a right given to a role other than nitasi_core"
    private val r4Open = "R4: the database is open to more than its owner"

    private val faults = listOf(
        // ---- T1: the tenant column ----
        badTable("a table without a tenant column", t1, "create table fault (id uuid primary key)"),
        badTable("a tenant column that may be empty", t1,
            "create table fault (tenant_id uuid references tenant (id), $id, unique (tenant_id, id))", *isolate("fault").toTypedArray()),
        badTable("a tenant column whose not-null was never checked", t1,
            "create table fault (tenant_id uuid references tenant (id), $id, unique (tenant_id, id))",
            "alter table fault add constraint fault_tenant_not_null not null tenant_id not valid", *isolate("fault").toTypedArray()),
        badTable("a tenant column that is not a uuid", t1,
            "create table fault (tenant_id text not null, $id, $key)"),

        // ---- T2: the reference to the tenant table ----
        badTable("no foreign key to the tenant table", t2,
            "create table fault (tenant_id uuid not null, $id, $key)", *isolate("fault").toTypedArray()),
        badTable("a foreign key to the tenant table that is not enforced", t2,
            "create table fault (tenant_id uuid not null references tenant (id) not enforced, $id, $key)", *isolate("fault").toTypedArray()),
        badTable("a foreign key to the tenant table that was never validated", t2,
            "create table fault (tenant_id uuid not null, $id, $key)",
            "alter table fault add constraint fault_tenant foreign key (tenant_id) references tenant (id) not valid",
            *isolate("fault").toTypedArray()),

        // ---- T3: the primary key ----
        badTable("a primary key on id alone", t3Key,
            "create table fault ($tenantId, id uuid primary key)", *isolate("fault").toTypedArray()),
        badTable("no primary key", t3Key,
            "create table fault ($tenantId, $id)", *isolate("fault").toTypedArray()),
        badTable("a primary key that starts with id", t3Key,
            "create table fault ($tenantId, $id, primary key (id, tenant_id))", *isolate("fault").toTypedArray()),
        badTable("an id that is a number", "T3: an id column that is not a uuid",
            "create table fault ($tenantId, id bigint not null, $key)", *isolate("fault").toTypedArray()),
        badTable("an id that the database fills with a random value", "T3: an id column whose default is not uuidv7()",
            "create table fault ($tenantId, id uuid not null default gen_random_uuid(), $key)", *isolate("fault").toTypedArray()),

        // ---- T4: unique and exclusion constraints ----
        onGood("a unique constraint without the tenant", t4, "fault on public.good",
            "alter table good add constraint fault unique (code)", "alter table good drop constraint fault"),
        onGood("a unique index without the tenant", t4, "fault on public.good",
            "create unique index fault on good (code)", "drop index fault"),
        onGood("a unique index that only carries the tenant along", t4, "fault on public.good",
            "create unique index fault on good (code) include (tenant_id)", "drop index fault"),
        onGood("an exclusion constraint without the tenant", t4, "fault on public.good",
            "alter table good add constraint fault exclude using gist (during with &&)", "alter table good drop constraint fault"),
        onGood("an exclusion constraint that compares the tenant with <>", t4, "fault on public.good",
            "alter table good add constraint fault exclude using gist (tenant_id with <>, during with &&)",
            "alter table good drop constraint fault"),

        // ---- T5: foreign keys between tenant tables ----
        // The keys are made with their table. Added later, PostgreSQL would check the rows through
        // the policy, and refuse with no tenant set (docs/tenancy.md, "What module code has to
        // live with").
        badTable("a foreign key that deletes rows in cascade", t5Action,
            "create table fault ($tenantId, $id, parent_id uuid, $key, " +
                "foreign key (tenant_id, parent_id) references good (tenant_id, id) on delete cascade)",
            *isolate("fault").toTypedArray()),
        badTable("a foreign key that empties a column when its target goes", t5Action,
            "create table fault ($tenantId, $id, parent_id uuid, $key, " +
                "foreign key (tenant_id, parent_id) references good (tenant_id, id) on delete set null (parent_id))",
            *isolate("fault").toTypedArray()),
        badTable("a foreign key that follows a changed key in cascade", t5Action,
            "create table fault ($tenantId, $id, parent_id uuid, $key, " +
                "foreign key (tenant_id, parent_id) references good (tenant_id, id) on update cascade)",
            *isolate("fault").toTypedArray()),
        Fault("foreign keys switched off on a table",
            listOf("alter table good disable trigger all"), listOf("alter table good enable trigger all"),
            "T2 and T5: a foreign key whose check is switched off", "on public.good", asSuperuser = true),
        Fault("a foreign key that leaves out the tenant",
            listOf("create table fault ($tenantId, $id, parent_id uuid, $key, unique (id), " +
                "constraint fault_parent foreign key (parent_id) references fault (id))", *isolate("fault").toTypedArray()),
            listOf("drop table fault"), t5, "fault_parent on public.fault"),
        onGood("a foreign key that is not enforced", t5, "fault on public.good",
            "alter table good add constraint fault foreign key (tenant_id, parent_id) references good (tenant_id, id) not enforced",
            "alter table good drop constraint fault"),
        onGood("a foreign key that was never validated", t5, "fault on public.good",
            "alter table good add constraint fault foreign key (tenant_id, parent_id) references good (tenant_id, id) not valid",
            "alter table good drop constraint fault"),
        Fault("a foreign key that carries another column in the tenant's place",
            listOf("create table fault ($tenantId, $id, other_tenant uuid, parent_id uuid, $key, " +
                "constraint fault_parent foreign key (other_tenant, parent_id) references good (tenant_id, id))",
                *isolate("fault").toTypedArray()),
            listOf("drop table fault"), t5, "fault_parent on public.fault"),
        Fault("a shared table that refers to a tenant table",
            listOf("alter table flyway_schema_history add column fault uuid references tenant (id)"),
            listOf("alter table flyway_schema_history drop column fault"),
            t5, "on public.flyway_schema_history"),

        // ---- T6: row-level security and the one policy ----
        onGood("row-level security switched off", t6Security, "public.good",
            "alter table good disable row level security", "alter table good enable row level security"),
        onGood("row-level security not forced", t6Security, "public.good",
            "alter table good no force row level security", "alter table good force row level security"),
        onGood("no policy", t6Policy, "public.good",
            "drop policy tenant_isolation on good", policy("good")),
        onGood("a policy that lets every row be read", t6Policy, "public.good",
            "alter policy tenant_isolation on good using (true)", "alter policy tenant_isolation on good using ($isThisTenant)"),
        onGood("a policy that lets any row be written", t6Policy, "public.good",
            "alter policy tenant_isolation on good with check (true)", "alter policy tenant_isolation on good with check ($isThisTenant)"),
        onGood("a policy that accepts a missing tenant", t6Policy, "public.good",
            "alter policy tenant_isolation on good using (tenant_id = current_setting('nitasi.tenant_id', true)::uuid)",
            "alter policy tenant_isolation on good using ($isThisTenant)"),
        Fault("a policy for reading only",
            listOf("drop policy tenant_isolation on good", "create policy tenant_isolation on good for select using ($isThisTenant)"),
            listOf("drop policy tenant_isolation on good", policy("good")), t6Policy, "public.good"),
        onGood("a policy for one role only", t6Policy, "public.good",
            "alter policy tenant_isolation on good to nitasi_core", "alter policy tenant_isolation on good to public"),
        Fault("a policy that only narrows what other policies allow",
            listOf("drop policy tenant_isolation on good",
                "create policy tenant_isolation on good as restrictive using ($isThisTenant) with check ($isThisTenant)"),
            listOf("drop policy tenant_isolation on good", policy("good")), t6Policy, "public.good"),
        Fault("the tenant table's own policy changed",
            listOf("alter policy tenant_isolation on tenant using (true)"),
            listOf("alter policy tenant_isolation on tenant using (id = current_setting('nitasi.tenant_id')::uuid)"),
            t6Policy, "public.tenant"),

        Fault("a policy that calls a function of our own",
            listOf("create function fault_is_mine(uuid) returns boolean language sql stable as 'select true'",
                "alter policy tenant_isolation on good using (fault_is_mine(tenant_id))"),
            listOf("alter policy tenant_isolation on good using ($isThisTenant)", "drop function fault_is_mine(uuid)"),
            t6Dressed, "tenant_isolation on public.good"),
        // The policy is written exactly as the pattern has it, in a session where "=" means an
        // operator of our own that is always true. Printed back in such a session it reads as the
        // pattern does; what it depends on gives it away.
        Fault("a policy that reads like the pattern but compares with an operator of our own",
            listOf("create function fault_same(uuid, uuid) returns boolean language sql immutable as 'select true'",
                "create operator public.= (leftarg = uuid, rightarg = uuid, function = fault_same)",
                "set search_path = public, pg_catalog",
                "drop policy tenant_isolation on good", policy("good")),
            listOf("drop policy tenant_isolation on good", policy("good"),
                "drop operator public.= (uuid, uuid)", "drop function fault_same(uuid, uuid)"),
            t6Dressed, "tenant_isolation on public.good"),

        // ---- T7: other policies ----
        onGood("a second policy, for everyone", t7, "fault on public.good to PUBLIC",
            "create policy fault on good for select using (true)", "drop policy fault on good"),
        onGood("a second policy for the core's group", "T7: a policy besides tenant_isolation for the core's group or one of its logins",
            "fault on public.good to nitasi_core",
            "create policy fault on good for select to nitasi_core using (true)", "drop policy fault on good"),
        onGood("a second policy for one role, which nobody listed", t7, "fault on public.good to $login",
            "create policy fault on good for select to $login using (true)", "drop policy fault on good"),

        // ---- T8: partitions ----
        Fault("a new partition, which starts with no protection at all",
            listOf("create table good_log_2027 partition of good_log for values from ('2027-01-01') to ('2028-01-01')"),
            listOf("drop table good_log_2027"), t6Security, "public.good_log_2027"),
        onGood("a partition with row-level security switched off", t6Security, "public.good_log_2026",
            "alter table good_log_2026 disable row level security", "alter table good_log_2026 enable row level security"),
        onGood("a partition without the policy", t6Policy, "public.good_log_2026",
            "drop policy tenant_isolation on good_log_2026", policy("good_log_2026")),
        right("a right on a partition", "T8: a partition that a role other than the owner holds rights on",
            "public.good_log_2026 to nitasi_core", "select", "good_log_2026", "nitasi_core"),
        badTable("a table split into one partition for each tenant", "T8: a table partitioned by list or range on the tenant column",
            "create table fault ($tenantId, $id, $key) partition by list (tenant_id)", *isolate("fault").toTypedArray()),
        badTable("a table split into ranges of tenants", "T8: a table partitioned by list or range on the tenant column",
            "create table fault ($tenantId, $id, $key) partition by range (tenant_id, id)", *isolate("fault").toTypedArray()),
        // Every role can read a table's definition, so a tenant's ID in one tells who is here.
        onGood("an index kept for one tenant, named by its ID", idInDefinition, "index fault on public.good",
            "create index fault on good (tenant_id, code) where tenant_id = '$tenant'", "drop index fault"),
        onGood("a check that names a tenant by its ID", idInDefinition, "check fault on public.good",
            "alter table good add constraint fault check (tenant_id <> '$tenant')", "alter table good drop constraint fault"),
        onGood("a comment that names a tenant by its ID", idInDefinition, "comment on table good",
            "comment on table good is 'the largest tenant here is $tenant'", "comment on table good is null"),
        Fault("a trigger condition that names a tenant by its ID",
            listOf("create function fault_touch() returns trigger language plpgsql as 'begin return new; end'",
                "create trigger fault before update on good for each row when (new.tenant_id <> '$tenant') " +
                    "execute function fault_touch()"),
            listOf("drop trigger fault on good", "drop function fault_touch()"),
            idInDefinition, "trigger fault on public.good"),
        onGood("a function body that names a tenant by its ID", idInDefinition, "function fault()",
            "create function fault() returns uuid language sql as \$f\$ select '$tenant'::uuid \$f\$",
            "drop function fault()"),
        onGood("a view that names a tenant by its ID", idInDefinition, "view public.fault",
            "create view fault with (security_invoker = true) as select id from good where tenant_id = '$tenant'",
            "drop view fault"),

        // ---- T2 and T10: tables the core may only read ----
        right("the core may add to the tenant table", readOnly, "INSERT on public.tenant to nitasi_core",
            "insert", "tenant", "nitasi_core"),
        right("the core may change a shared table", readOnly, "UPDATE on public.flyway_schema_history to nitasi_core",
            "update", "flyway_schema_history", "nitasi_core"),

        // ---- R1: the owner ----
        Fault("a table that another role made", listOf("create table fault (id int)"), listOf("drop table fault"),
            "R1: does not belong to the database's owner", "public.fault", asSuperuser = true),
        Fault("a schema that another role made", listOf("create schema fault"), listOf("drop schema fault"),
            "R1: does not belong to the database's owner", "schema fault", asSuperuser = true),
        Fault("an owner that can bypass row-level security",
            listOf("alter role ${scratch.owner} bypassrls"), listOf("alter role ${scratch.owner} nobypassrls"),
            r1Powers, scratch.owner, asSuperuser = true),
        Fault("an owner that reads the replication stream",
            listOf("alter role ${scratch.owner} replication"), listOf("alter role ${scratch.owner} noreplication"),
            r1Powers, scratch.owner, asSuperuser = true),
        Fault("an owner that belongs to a role which reads every table",
            listOf("grant pg_read_all_data to ${scratch.owner}"), listOf("revoke pg_read_all_data from ${scratch.owner}"),
            "R1: the database's owner is a member of another role", "is a member of pg_read_all_data", asSuperuser = true),
        Fault("a setting preset for the owner",
            listOf("alter role ${scratch.owner} set search_path = 'public'"), listOf("alter role ${scratch.owner} reset search_path"),
            "R5: a setting is preset for the owner or the database", "search_path=public", asSuperuser = true),

        // ---- R2 and R3: rights ----
        right("a right given to a login directly", r3Right, "SELECT on public.good to $login", "select", "good", login),
        right("a right given to everyone", r3Right, "SELECT on public.good to PUBLIC", "select", "good", "public"),
        right("a right on one column given to a login", r3Right, "SELECT on public.good (code) to $login",
            "select (code)", "good", login),
        Fault("a right the core may pass on to other roles",
            listOf("grant select on good to nitasi_core with grant option"),
            listOf("revoke grant option for select on good from nitasi_core"),
            "R3: a right given together with the right to pass it on", "SELECT on public.good to nitasi_core"),
        Fault("rights given by default to tables made later",
            listOf("alter default privileges in schema public grant select on tables to nitasi_core"),
            listOf("alter default privileges in schema public revoke select on tables from nitasi_core"),
            "R3: default rights are set", "objects of kind r in schema public"),
        right("the core may truncate a table", r2Right, "TRUNCATE on public.good to nitasi_core", "truncate", "good", "nitasi_core"),
        right("the core may refer to a table from a new one", r2Right, "REFERENCES on public.good to nitasi_core",
            "references", "good", "nitasi_core"),
        right("the core may add triggers to a table", r2Right, "TRIGGER on public.good to nitasi_core", "trigger", "good", "nitasi_core"),
        right("the core may lock and maintain a table", r2Right, "MAINTAIN on public.good to nitasi_core", "maintain", "good", "nitasi_core"),
        right("the core may create objects in a schema", "R2: a role other than the owner may create objects in a schema",
            "public to nitasi_core", "create", "schema public", "nitasi_core"),

        // ---- R4: who may connect ----
        right("every role may connect", r4Open, "CONNECT to PUBLIC", "connect", "database ${scratch.database}", "public"),
        right("the core may make temporary tables", r4Open, "TEMPORARY to nitasi_core",
            "temporary", "database ${scratch.database}", "nitasi_core"),
        // Given to the group, the right to connect reaches the login of every other tenant database.
        right("the logins of other tenant databases may connect",
            "R4: the right to connect is held by a group", "nitasi_core",
            "connect", "database ${scratch.database}", "nitasi_core"),

        // ---- R2, R4 and R5 for each login that may connect ----
        Fault("a login that can bypass row-level security",
            listOf("alter role $login bypassrls"), listOf("alter role $login nobypassrls"),
            "login $login: R2: the role has powers", "bypasses row-level security", asSuperuser = true),
        Fault("a second login that is not in the core's group",
            listOf("create role $secondLogin login", "grant connect on database ${scratch.database} to $secondLogin"),
            listOf("revoke connect on database ${scratch.database} from $secondLogin", "drop role $secondLogin"),
            "login $secondLogin: R4: the role is not a direct member of the core's group", "nitasi_core", asSuperuser = true),
        Fault("a tenant preset on the database",
            listOf("alter database ${scratch.database} set nitasi.tenant_id = '$tenant'"),
            listOf("alter database ${scratch.database} reset nitasi.tenant_id"),
            "login $login: R5: a setting is preset for the role or the database", "nitasi.tenant_id=$tenant", asSuperuser = true),
        Fault("a login that can create large objects",
            listOf("grant execute on function lo_create(oid) to nitasi_core"),
            listOf("revoke execute on function lo_create(oid) from nitasi_core"),
            "login $login: R2: the role can create large objects", "lo_create(oid)", asSuperuser = true),

        // ---- Not allowed ----
        Fault("an extension that nobody listed", listOf("create extension pg_walinspect"), listOf("drop extension pg_walinspect"),
            "Not allowed: an extension that is not listed", "pg_walinspect", asSuperuser = true),
        badTable("a table that inherits from a shared table", "Not allowed: a table that inherits from another",
            "create table fault ($tenantId, $id, $key) inherits (flyway_schema_history)", *isolate("fault").toTypedArray()),
        onGood("a view that reads as its owner", "Not allowed: a view without security_invoker", "public.fault",
            "create view fault as select * from good", "drop view fault"),
        onGood("a view with security_invoker switched off", "Not allowed: a view without security_invoker", "public.fault",
            "create view fault with (security_invoker = false) as select * from good", "drop view fault"),
        onGood("a function that runs as its owner", "Not allowed: a security definer function", "fault()",
            "create function fault() returns bigint language sql security definer as 'select count(*) from good'",
            "drop function fault()"),
        onGood("a materialized view", "Not allowed: a materialized view or a foreign table", "public.fault",
            "create materialized view fault as select 1 as kept", "drop materialized view fault"),
        Fault("a foreign table",
            listOf("create extension file_fdw", "create server fault_server foreign data wrapper file_fdw",
                "create foreign table fault (line text) server fault_server options (filename '/dev/null')"),
            listOf("drop extension file_fdw cascade"),
            "Not allowed: a materialized view or a foreign table", "public.fault", asSuperuser = true),
        Fault("a sequence that the core can use",
            listOf("create sequence fault", "grant usage on sequence fault to nitasi_core"), listOf("drop sequence fault"),
            "Not allowed: a sequence that a role other than the owner can use", "public.fault to nitasi_core"),
        onGood("a column that numbers rows across tenants", "Not allowed: an identity column on a tenant table", "public.good (fault)",
            "alter table good add column fault bigint generated always as identity", "alter table good drop column fault"),
        // Only a superuser can make one now: the right is withdrawn from every other role.
        Fault("a large object", listOf("select lo_create(4242)"), listOf("select lo_unlink(4242)"),
            "Not allowed: a large object", "large object 4242", asSuperuser = true),
        onGood("a rule on a table", "Not allowed: a rule on a table", "fault on public.good",
            "create rule fault as on insert to good do also select 1", "drop rule fault on good"),
    )

    @BeforeAll
    fun createScratch() {
        removeScratch()
        scratch.create()
        scratch.asOwner { owner -> wellMade.forEach(owner::execute) }
    }

    @AfterAll
    fun removeScratch() {
        scratch.remove()
        TestDatabases.admin().use { it.execute("drop role if exists $secondLogin, nitasi_structure_relay") }
    }

    @Test
    fun `every migrated tenant database keeps the rules`() {
        TestDatabases.registeredDatabases().forEach { database ->
            val owner = TestDatabases.owner(database)
            val problems = TestDatabases.connect(database.url, owner.user, owner.password)
                .use { TenantDatabaseStructure.findProblems(it) }

            assertThat(problems).describedAs(database.toString()).isEmpty()
        }
    }

    @Test
    fun `tables, partitions, keys and views that follow the pattern pass`() {
        assertThat(problems()).isEmpty()
    }

    @TestFactory
    fun `each planted fault is named`(): List<DynamicTest> = faults.map { fault ->
        DynamicTest.dynamicTest(fault.name) {
            // A fault left behind by an earlier test would be blamed on this one.
            assertThat(problems()).describedAs("before planting the fault").isEmpty()
            var failure: Throwable? = null
            try {
                run(fault.plant, fault.asSuperuser)
                assertThat(problems()).anySatisfy { problem ->
                    assertThat(problem).startsWith(fault.rule).contains(fault.about)
                }
            } catch (thrown: Throwable) {
                failure = thrown
                throw thrown
            } finally {
                try {
                    run(fault.remove, fault.asSuperuser)
                } catch (thrown: Throwable) {
                    // What went wrong first is what matters; do not let the clean-up hide it.
                    failure?.addSuppressed(thrown) ?: throw thrown
                }
            }
            assertThat(problems()).describedAs("after removing the fault").isEmpty()
        }
    }


    /**
     * The route for an exception that the design foresees: a role with one job that reads every
     * tenant in one table, such as a relay that publishes events (docs/tenancy.md, T7 and known
     * limit 5). It gets its own login, its own policy and its own grant, each listed with a reason.
     */
    @Test
    fun `a listed exception is accepted for its own role and table, and never for the core`() {
        val relay = "nitasi_structure_relay"
        val listedPolicy = ExtraPolicy("public.good", "relay_reads", relay, "an example of a listed exception")
        val listed = { policy: ExtraPolicy -> problems(extraPolicies = listOf(policy), otherLogins = setOf(relay)) }
        scratch.asAdmin { admin ->
            admin.execute("drop role if exists $relay")
            admin.execute("create role $relay login")
            admin.execute("grant connect on database ${scratch.database} to $relay")
        }
        scratch.asOwner { owner ->
            owner.execute("create policy relay_reads on good for select to $relay using (true)")
            owner.execute("grant select on good to $relay")
        }
        try {
            // Not listed: the policy, the grant and the login are each named.
            val unlisted = problems()
            assertThat(unlisted).anySatisfy { assertThat(it).startsWith(t7).contains("relay_reads on public.good to $relay") }
            assertThat(unlisted).anySatisfy { assertThat(it).startsWith(r3Right).contains("SELECT on public.good to $relay") }
            assertThat(unlisted).anySatisfy { assertThat(it).startsWith("login $relay: R4: the role is not a direct member") }

            assertThat(listed(listedPolicy)).isEmpty()

            // Listed for another table, it excuses nothing here.
            assertThat(listed(listedPolicy.copy(table = "public.good_log"))).anySatisfy { assertThat(it).startsWith(t7) }

            // Put into the core's group, the role would bring its read-everything policy to
            // every request. No listing excuses that.
            scratch.asAdmin { it.execute("grant nitasi_core to $relay") }
            val inTheGroup = listed(listedPolicy)
            assertThat(inTheGroup).anySatisfy {
                assertThat(it).startsWith("T7: a policy besides tenant_isolation for the core's group or one of its logins")
            }
            assertThat(inTheGroup).anySatisfy { assertThat(it).contains("a login for another job stands alone: nitasi_core") }
        } finally {
            scratch.asOwner { owner ->
                owner.execute("drop policy relay_reads on good")
                owner.execute("revoke select on good from $relay")
            }
            scratch.asAdmin { admin ->
                admin.execute("revoke connect on database ${scratch.database} from $relay")
                admin.execute("drop role $relay")
            }
        }
        assertThat(problems()).describedAs("after removing the exception").isEmpty()
    }

    @Test
    fun `an exception cannot name the core's group or everyone`() {
        listOf("nitasi_core", "public", "PUBLIC", "").forEach { role ->
            assertThatThrownBy { ExtraPolicy("public.good", "relay_reads", role, "a reason") }
                .describedAs("role '%s'", role)
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { ExtraPolicy("public.good", "relay_reads", "nitasi_relay", " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a table that is not listed as shared must follow the pattern, and a listed one must exist`() {
        val unlisted = problems(sharedTables = emptySet())
        val stale = problems(sharedTables = TenantDatabaseExceptions.sharedTables.keys + "public.no_such_table")

        assertThat(unlisted).anySatisfy { assertThat(it).startsWith(t1).contains("public.flyway_schema_history") }
        assertThat(stale).anySatisfy {
            assertThat(it).startsWith("T10: listed as a shared table but not in the database").contains("public.no_such_table")
        }
    }

    @Test
    fun `a shared table and its partitions are listed together`() {
        val shared = TenantDatabaseExceptions.sharedTables.keys
        scratch.asOwner { owner ->
            owner.execute("create table code_set (code text not null) partition by list (code)")
            owner.execute("create table code_set_a partition of code_set for values in ('a')")
        }
        try {
            // Only the parent is listed: its partition would be read through it, with no policy.
            assertThat(problems(sharedTables = shared + "public.code_set")).anySatisfy {
                assertThat(it).startsWith("T10: a partition and its parent of which only one is a shared table")
                    .contains("public.code_set_a is a partition of public.code_set")
            }
            assertThat(problems(sharedTables = shared + "public.code_set" + "public.code_set_a")).isEmpty()
        } finally {
            scratch.asOwner { it.execute("drop table code_set") }
        }
    }

    @Test
    fun `a database with no tenant table, open to every role and owned by a superuser, is named for each`() {
        val empty = "nitasi_structure_empty"
        TestDatabases.admin().use { admin ->
            admin.execute("drop database if exists $empty with (force)")
            admin.execute("create database $empty")
        }
        try {
            val problems = TestDatabases.admin(empty).use { TenantDatabaseStructure.findProblems(it) }

            assertThat(problems).anySatisfy { assertThat(it).startsWith("T9: there is no tenant table") }
            assertThat(problems).anySatisfy { assertThat(it).startsWith(r4Open).contains("every role, by default") }
            assertThat(problems).anySatisfy { assertThat(it).startsWith(r1Powers) }
        } finally {
            TestDatabases.admin().use { it.execute("drop database if exists $empty with (force)") }
        }
    }

    /** The example that every new table is copied from must itself pass, or the rules and the guide have drifted apart. */
    @Test
    fun `the table that CLAUDE_md tells developers to copy passes`() {
        val guide = File("../CLAUDE.md").readText()
        val example = guide.substringAfter("## Tables").substringAfter("```sql").substringBefore("```")
        assertThat(example).contains("create table example").contains("tenant_isolation")

        scratch.asOwner { owner -> example.split(";").map(String::trim).filter(String::isNotEmpty).forEach(owner::execute) }
        try {
            assertThat(problems()).isEmpty()
        } finally {
            scratch.asOwner { it.execute("drop table example") }
        }
    }

    @Test
    fun `an extension must be listed, with a reason`() {
        // The well-made tables above use btree_gist, which this test lists for its own database.
        assertThat(problems(extensions = TenantDatabaseExceptions.extensions.keys)).anySatisfy {
            assertThat(it).startsWith("Not allowed: an extension that is not listed").contains("btree_gist")
        }
    }

    /** A preset that only changes how names are printed must not make every table look wrong. */
    @Test
    fun `a setting that only changes how names are printed does not disturb the rules`() {
        scratch.asAdmin { it.execute("alter database ${scratch.database} set quote_all_identifiers = on") }
        try {
            assertThat(scratch.asOwner { it.queryForObject("show quote_all_identifiers", String::class.java) }).isEqualTo("on")
            assertThat(problems()).isEmpty()
        } finally {
            scratch.asAdmin { it.execute("alter database ${scratch.database} reset quote_all_identifiers") }
        }
    }

    @Test
    fun `every exception carries a reason`() {
        val reasons = with(TenantDatabaseExceptions) {
            sharedTables.values + otherLogins.values + extensions.values + extraPolicies.map { it.reason }
        }
        assertThat(reasons).allSatisfy { assertThat(it).isNotBlank() }
    }

    private fun run(statements: List<String>, asSuperuser: Boolean) {
        if (asSuperuser) scratch.asAdmin { admin -> statements.forEach(admin::execute) }
        else scratch.asOwner { owner -> statements.forEach(owner::execute) }
    }

    private fun problems(
        sharedTables: Set<String> = TenantDatabaseExceptions.sharedTables.keys,
        extraPolicies: List<ExtraPolicy> = TenantDatabaseExceptions.extraPolicies,
        otherLogins: Set<String> = TenantDatabaseExceptions.otherLogins.keys,
        extensions: Set<String> = TenantDatabaseExceptions.extensions.keys + "btree_gist",
    ): List<String> = scratch.asOwner {
        TenantDatabaseStructure.findProblems(it, sharedTables, extraPolicies, otherLogins, extensions)
    }
}
