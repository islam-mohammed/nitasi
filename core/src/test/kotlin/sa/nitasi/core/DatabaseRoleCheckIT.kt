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
 * Everything here is removed afterwards.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseRoleCheckIT {

    private val database = "nitasi_role_check_scratch"
    private val otherDatabase = "nitasi_role_check_other"
    private val owner = "nitasi_role_check_owner"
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

    private val faults = listOf(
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
        Fault("the role belongs to a superuser role", listOf("grant $powerful to $core"),
            listOf("revoke $powerful from $core"), "a member of a role other than nitasi_core, or nitasi_core has powers of its own: $powerful"),
        Fault("the role belongs to a built-in role that reads files on the server",
            listOf("grant pg_read_server_files to $core"), listOf("revoke pg_read_server_files from $core"),
            "a member of a role other than nitasi_core, or nitasi_core has powers of its own: pg_read_server_files"),
        // This one touches the real group for a moment. If the run dies in between,
        // database/dev-setup.sql puts it back.
        Fault("the core group has a power of its own", listOf("alter role nitasi_core createdb"),
            listOf("alter role nitasi_core nocreatedb"), "nitasi_core has powers of its own: nitasi_core"),
        Fault("the role may run a function kept from ordinary roles",
            listOf("grant execute on function pg_read_file(text) to $core"),
            listOf("revoke execute on function pg_read_file(text) from $core"),
            "may run a function that ordinary roles may not: pg_read_file(text)"),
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
        Fault("the role can truncate a table", listOf("grant truncate on guarded to $core"),
            listOf("revoke truncate on guarded from $core"), "a right beyond select, insert, update and delete on: guarded"),
        Fault("the role can add triggers to a table", listOf("grant trigger on guarded to $core"),
            listOf("revoke trigger on guarded from $core"), "a right beyond select, insert, update and delete on: guarded"),
        Fault("the role can refer to a table from a new one", listOf("grant references on guarded to $core"),
            listOf("revoke references on guarded from $core"), "a right beyond select, insert, update and delete on: guarded"),
        Fault("the role can lock and maintain a table", listOf("grant maintain on guarded to $core"),
            listOf("revoke maintain on guarded from $core"), "a right beyond select, insert, update and delete on: guarded"),
        Fault("the role is not in the core group", listOf("revoke nitasi_core from $core"),
            listOf("grant nitasi_core to $core"), "not a direct member of nitasi_core"),
        Fault("every role may connect to the database", listOf("grant connect on database $database to public"),
            listOf("revoke connect on database $database from public"), "every role (PUBLIC) may connect"),
        Fault("the role may connect to another database", listOf("create database $otherDatabase"),
            listOf("drop database $otherDatabase with (force)"), "may connect to other databases: $otherDatabase"),
        Fault("a tenant is preset on the role in this database",
            listOf("alter role $core in database $database set nitasi.tenant_id = '$tenant'"),
            listOf("alter role $core in database $database reset nitasi.tenant_id"), "nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the role everywhere",
            listOf("alter role $core set nitasi.tenant_id = '$tenant'"),
            listOf("alter role $core reset nitasi.tenant_id"), "nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the database",
            listOf("alter database $database set nitasi.tenant_id = '$tenant'"),
            listOf("alter database $database reset nitasi.tenant_id"), "nitasi.tenant_id=$tenant"),
        Fault("a tenant is preset on the connection", emptyList(), emptyList(),
            "on this connection: nitasi.tenant_id=$tenant", connectionOptions = "-c nitasi.tenant_id=$tenant"),
    )

    @BeforeAll
    fun createScratch() {
        removeScratch()
        TestDatabases.admin().use { admin ->
            admin.execute("create role $owner nologin")
            admin.execute("create role $core login password '$password'")
            admin.execute("grant nitasi_core to $core")
            admin.execute("create role $powerful nologin superuser")
            admin.execute("create database $database owner $owner")
            admin.execute("revoke connect, temporary on database $database from public")
            admin.execute("grant connect on database $database to $core")
        }
        inScratch(
            "create table guarded (id int)",
            "alter table guarded owner to $owner",
            "grant select on guarded to nitasi_core",
        )
    }

    @AfterAll
    fun removeScratch() {
        TestDatabases.admin().use { admin ->
            admin.execute("drop database if exists $database with (force)")
            admin.execute("drop database if exists $otherDatabase with (force)")
            admin.execute("drop role if exists $core, $owner, $powerful")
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
        TestDatabases.admin(database).use { DatabaseRoleCheck.findProblems(it, core) }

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
        return dataSource.use { DatabaseRoleCheck.findProblems(it) }
    }
}
