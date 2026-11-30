package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import sa.nitasi.core.TestDatabases.use
import java.util.Properties
import java.util.UUID

/**
 * Proves that the core's role check can fail: each fault that rules R2, R4 and R5 forbid is
 * planted in turn on a scratch role in a scratch database, and the check must name it.
 *
 * The scratch role belongs to a scratch group that stands in for the core's group, so that no
 * fault touches the real one. Everything here is removed afterwards.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseRoleCheckIT {

    private val database = "nitasi_role_check_scratch"
    private val otherDatabase = "nitasi_role_check_other"
    private val owner = "nitasi_role_check_owner"
    private val group = "nitasi_role_check_group"
    private val core = "nitasi_role_check_core"
    private val powerful = "nitasi_role_check_powerful"
    private val password = UUID.randomUUID().toString()
    private val tenant = "aaaaaaaa-0000-0000-0000-000000000001"

    /** A fault: statements that plant it, statements that remove it, and what the check says. */
    private class Fault(
        val name: String,
        val plant: List<String>,
        val remove: List<String>,
        val expected: String,
        val connectionOptions: String? = null,
    )

    private val notInTheGroupAlone = "a member of a role other than the core's group, or the group has powers of its own"
    private val beyondTheFour = "a right beyond select, insert, update and delete, or may pass a right on, on: guarded"
    private val notGivenByANewServer =
        "a right on a table, function or schema of the server or of an extension, beyond what a new installation gives"
    private val changesMeaning = "that changes what a statement means or who runs it"

    /** Grants a right on the table that keeps the long values of `guarded_long`, or takes it away. */
    private fun onLongValues(change: String) =
        "do \$do\$ begin execute format('$change', " +
            "(select reltoastrelid::regclass from pg_class where oid = 'guarded_long'::regclass)); end \$do\$"

    private val faults = listOf(
        // ---- R2: powers ----
        Fault("the role is a superuser", listOf("alter role $core superuser"),
            listOf("alter role $core nosuperuser"), "superuser"),
        Fault("the role bypasses row-level security", listOf("alter role $core bypassrls"),
            listOf("alter role $core nobypassrls"), "bypasses row-level security"),
        Fault("the role creates roles", listOf("alter role $core createrole"),
            listOf("alter role $core nocreaterole"), "creates roles"),
        Fault("the role creates databases", listOf("alter role $core createdb"),
            listOf("alter role $core nocreatedb"), "creates databases"),
        Fault("the role reads the replication stream", listOf("alter role $core replication"),
            listOf("alter role $core noreplication"), "reads the replication stream"),

        // ---- R2: membership ----
        Fault("the role belongs to a superuser role", listOf("grant $powerful to $core"),
            listOf("revoke $powerful from $core"), "$notInTheGroupAlone: $powerful"),
        Fault("the role belongs to a built-in role that reads files on the server",
            listOf("grant pg_read_server_files to $core"), listOf("revoke pg_read_server_files from $core"),
            "$notInTheGroupAlone: pg_read_server_files"),
        Fault("the core's group has a power of its own", listOf("alter role $group createdb"),
            listOf("alter role $group nocreatedb"), "$notInTheGroupAlone: $group"),
        Fault("the role may hand its membership of the group on",
            listOf("grant $group to $core with admin option"), listOf("revoke admin option for $group from $core"),
            "may hand its membership of a role on to other roles: $group"),
        Fault("the role is not in the core's group", listOf("revoke $group from $core"),
            listOf("grant $group to $core"), "not a direct member of the core's group: $group"),

        // ---- R2: owning and creating ----
        Fault("the role owns a table",
            listOf("create table owned_by_core (id int)", "alter table owned_by_core owner to $core"),
            listOf("drop table owned_by_core"), "owns objects in this database, itself or through a role it belongs to: $core"),
        Fault("the role belongs to the owner role", listOf("grant $owner to $core"),
            listOf("revoke $owner from $core"), "owns objects in this database, itself or through a role it belongs to: $owner"),
        Fault("the role can create in the database", listOf("grant create on database $database to $core"),
            listOf("revoke create on database $database from $core"), "can create objects: in the database"),
        Fault("the role can create temporary tables", listOf("grant temporary on database $database to $core"),
            listOf("revoke temporary on database $database from $core"), "can create objects: temporary tables"),
        Fault("the role can create in the public schema", listOf("grant create on schema public to $core"),
            listOf("revoke create on schema public from $core"), "can create objects: in schema public"),
        Fault("the role can create large objects",
            listOf("grant execute on function lo_create(oid) to $core"),
            listOf("revoke execute on function lo_create(oid) from $core"),
            "the role can create large objects: lo_create(oid)"),

        // ---- R2: rights on our own tables ----
        Fault("the role can truncate a table", listOf("grant truncate on guarded to $core"),
            listOf("revoke truncate on guarded from $core"), beyondTheFour),
        Fault("the role can add triggers to a table", listOf("grant trigger on guarded to $core"),
            listOf("revoke trigger on guarded from $core"), beyondTheFour),
        Fault("the role can refer to a table from a new one", listOf("grant references on guarded to $core"),
            listOf("revoke references on guarded from $core"), beyondTheFour),
        Fault("the role can lock and maintain a table", listOf("grant maintain on guarded to $core"),
            listOf("revoke maintain on guarded from $core"), beyondTheFour),
        Fault("the role may pass a right on to other roles",
            listOf("grant select on guarded to $core with grant option"), listOf("revoke select on guarded from $core"),
            beyondTheFour),

        // ---- R2: rights on the server's own objects ----
        // Statistics keep sample values of every tenant's rows.
        Fault("the role may read a system table kept from ordinary roles",
            listOf("grant select on pg_statistic to $core"), listOf("revoke select on pg_statistic from $core"),
            "$notGivenByANewServer: pg_statistic"),
        Fault("the role may read one column of such a system table",
            listOf("grant select (stavalues1) on pg_statistic to $core"),
            listOf("revoke select (stavalues1) on pg_statistic from $core"),
            "$notGivenByANewServer: pg_statistic (stavalues1)"),
        // Given to everyone, a right makes this role look ordinary. It is no less a way round.
        Fault("every role may read that system table",
            listOf("grant select on pg_statistic to public"), listOf("revoke select on pg_statistic from public"),
            "$notGivenByANewServer: pg_statistic"),
        Fault("every role may read any file on the server",
            listOf("grant execute on function pg_read_binary_file(text) to public"),
            listOf("revoke execute on function pg_read_binary_file(text) from public"),
            "$notGivenByANewServer: pg_read_binary_file(text)"),
        // Long values are kept in a table of their own, which no policy guards.
        Fault("the role may enter the schema that keeps long values",
            listOf("grant usage on schema pg_toast to $core"), listOf("revoke usage on schema pg_toast from $core"),
            "$notGivenByANewServer: schema pg_toast"),
        Fault("the role may read the table that keeps a table's long values",
            listOf(onLongValues("grant select on %s to $core")), listOf(onLongValues("revoke select on %s from $core")),
            "$notGivenByANewServer: pg_toast.pg_toast_"),
        Fault("the role may run a function kept from ordinary roles",
            listOf("grant execute on function pg_read_file(text) to $core"),
            listOf("revoke execute on function pg_read_file(text) from $core"),
            "$notGivenByANewServer: pg_read_file(text)"),
        // An extension can bring functions that read what the policy hides. This one reads the
        // write-ahead log of the whole server, and the extension keeps it from ordinary roles.
        Fault("every role may run a function that an extension keeps from ordinary roles",
            listOf("create extension pg_walinspect",
                "grant execute on function pg_get_wal_block_info(pg_lsn, pg_lsn, boolean) to public"),
            listOf("drop extension pg_walinspect"),
            "$notGivenByANewServer: pg_get_wal_block_info("),
        Fault("the role may change a server setting kept from ordinary roles",
            listOf("grant set on parameter session_replication_role to $core"),
            listOf("revoke set on parameter session_replication_role from $core"),
            "may change a server setting that ordinary roles may not: session_replication_role"),

        // ---- R4: who may connect ----
        Fault("every role may connect to the database", listOf("grant connect on database $database to public"),
            listOf("revoke connect on database $database from public"), "every role (PUBLIC) may connect"),
        Fault("every role may make temporary tables", listOf("grant temporary on database $database to public"),
            listOf("revoke temporary on database $database from public"), "every role (PUBLIC) may connect"),
        Fault("the role may connect to another database", listOf("create database $otherDatabase"),
            listOf("drop database $otherDatabase with (force)"), "may connect to other databases: $otherDatabase"),

        // ---- R5: presets ----
        Fault("a tenant is preset on the role in this database",
            listOf("alter role $core in database $database set nitasi.tenant_id = '$tenant'"),
            listOf("alter role $core in database $database reset nitasi.tenant_id"), "$changesMeaning: nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the role everywhere",
            listOf("alter role $core set nitasi.tenant_id = '$tenant'"),
            listOf("alter role $core reset nitasi.tenant_id"), "$changesMeaning: nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the database",
            listOf("alter database $database set nitasi.tenant_id = '$tenant'"),
            listOf("alter database $database reset nitasi.tenant_id"), "$changesMeaning: nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the connection", emptyList(), emptyList(),
            "this connection carries a tenant, or has foreign keys and triggers switched off: nitasi.tenant_id=$tenant",
            connectionOptions = "-c nitasi.tenant_id=$tenant"),
        Fault("the search path is preset",
            listOf("alter role $core in database $database set search_path = 'public'"),
            listOf("alter role $core in database $database reset search_path"), "$changesMeaning: search_path=public"),
        // Replica mode switches off every foreign key and trigger for the login.
        Fault("replica mode is preset",
            listOf("alter role $core in database $database set session_replication_role = 'replica'"),
            listOf("alter role $core in database $database reset session_replication_role"),
            "$changesMeaning: session_replication_role=replica"),
    )

    @BeforeAll
    fun createScratch() {
        removeScratch()
        TestDatabases.admin().use { admin ->
            admin.execute("create role $owner nologin")
            admin.execute("create role $group nologin")
            admin.execute("create role $core login password '$password'")
            admin.execute("grant $group to $core")
            admin.execute("create role $powerful nologin superuser")
            admin.execute("create database $database owner $owner")
            admin.execute("revoke connect, temporary on database $database from public")
            admin.execute("grant connect on database $database to $core")
        }
        inScratch(
            "create table guarded (id int)",
            "alter table guarded owner to $owner",
            "grant select on guarded to $group",
            // A text column gives the table a second one for long values, in the pg_toast schema.
            "create table guarded_long (id int, body text)",
            "alter table guarded_long owner to $owner",
            "grant select on guarded_long to $group",
        )
    }

    @AfterAll
    fun removeScratch() {
        TestDatabases.admin().use { admin ->
            admin.execute("drop database if exists $database with (force)")
            admin.execute("drop database if exists $otherDatabase with (force)")
            admin.execute("drop role if exists $core, $group, $owner, $powerful")
        }
    }

    @Test
    fun `a role that keeps every rule passes`() {
        assertThat(problemsOfCore()).isEmpty()
        assertThat(problemsSeenFromOutside()).isEmpty()
    }

    @Test
    fun `a role that does not exist is reported, not passed`() {
        val problems = TestDatabases.admin(database).use { DatabaseRoleCheck.findProblems(it, "nitasi_no_such_role") }

        assertThat(problems).anySatisfy { assertThat(it).contains("there is no such role: nitasi_no_such_role") }
    }

    /** Refusing these would turn an operator's tuning into an outage. */
    @Test
    fun `settings that tune or log may be preset`() {
        inScratch(
            "alter role $core in database $database set statement_timeout = '30s'",
            "alter role $core set application_name = 'nitasi-core'",
            "alter database $database set work_mem = '64MB'",
            "alter database $database set default_text_search_config = 'pg_catalog.arabic'",
            "alter database $database set log_min_duration_statement = '500ms'",
        )
        try {
            assertThat(problemsOfCore()).isEmpty()
            assertThat(problemsSeenFromOutside()).isEmpty()
        } finally {
            inScratch(
                "alter role $core in database $database reset all",
                "alter role $core reset all",
                "alter database $database reset all",
            )
        }
    }

    @Test
    fun `replica mode is also found on the connection that carries it`() {
        inScratch("alter role $core in database $database set session_replication_role = 'replica'")
        try {
            assertThat(problemsOfCore()).anySatisfy {
                assertThat(it).contains(
                    "this connection carries a tenant, or has foreign keys and triggers switched off: " +
                        "session_replication_role=replica",
                )
            }
        } finally {
            inScratch("alter role $core in database $database reset session_replication_role")
        }
    }

    @Test
    fun `an extension that keeps its functions to itself is accepted`() {
        inScratch("create extension pg_walinspect")
        try {
            assertThat(problemsOfCore()).isEmpty()
            assertThat(problemsSeenFromOutside()).isEmpty()
        } finally {
            inScratch("drop extension pg_walinspect")
        }
    }

    @Test
    fun `a function of our own that only the group may run is accepted`() {
        inScratch(
            "create function only_for_the_core() returns int language sql as 'select 1'",
            "alter function only_for_the_core() owner to $owner",
            "revoke execute on function only_for_the_core() from public",
            "grant execute on function only_for_the_core() to $group",
        )
        try {
            assertThat(problemsOfCore()).isEmpty()
            assertThat(problemsSeenFromOutside()).isEmpty()
        } finally {
            inScratch("drop function only_for_the_core()")
        }
    }

    /** A login for another job, such as taking backups, is held to the same rules but stands alone. */
    @Test
    fun `a login for another job must not be in the core's group`() {
        val seenAsAnotherJob = {
            TestDatabases.admin(database).use {
                DatabaseRoleCheck.findProblems(it, core, DatabaseRoleCheck.Login.OTHER_JOB, group)
            }
        }
        assertThat(seenAsAnotherJob()).anySatisfy {
            assertThat(it).contains("a login for another job stands alone: $group")
        }

        inScratch("revoke $group from $core")
        try {
            assertThat(seenAsAnotherJob()).isEmpty()
        } finally {
            inScratch("grant $group to $core")
        }
    }

    /**
     * Each fault must be named twice: by the role itself, as the core checks before it starts,
     * and by another role looking at it, as the structure test checks every login.
     */
    @TestFactory
    fun `each planted fault is named`(): List<DynamicTest> = faults.map { fault ->
        DynamicTest.dynamicTest(fault.name) {
            inScratch(*fault.plant.toTypedArray())
            try {
                assertThat(problemsOfCore(fault.connectionOptions))
                    .anySatisfy { assertThat(it).contains(fault.expected) }
                // What is set on one connection can be seen only from that connection.
                if (fault.connectionOptions == null) {
                    assertThat(problemsSeenFromOutside()).describedAs("seen by another role")
                        .anySatisfy { assertThat(it).contains(fault.expected) }
                }
            } finally {
                inScratch(*fault.remove.toTypedArray())
            }
            assertThat(problemsOfCore()).describedAs("after removing the fault").isEmpty()
            assertThat(problemsSeenFromOutside()).describedAs("after removing the fault, seen by another role").isEmpty()
        }
    }

    private fun problemsSeenFromOutside(): List<String> =
        TestDatabases.admin(database).use { DatabaseRoleCheck.findProblems(it, core, group = group) }

    private fun inScratch(vararg statements: String) {
        if (statements.isEmpty()) return
        TestDatabases.admin(database).use { admin -> statements.forEach(admin::execute) }
    }

    private fun problemsOfCore(connectionOptions: String? = null): List<String> {
        val url = TestDatabases.urlFor(TestDatabases.adminUrl, database)
        val dataSource = TestDatabases.connect(url, core, password)
        if (connectionOptions != null) {
            dataSource.setConnectionProperties(Properties().apply { setProperty("options", connectionOptions) })
        }
        return dataSource.use { DatabaseRoleCheck.findProblems(it, group = group) }
    }
}
