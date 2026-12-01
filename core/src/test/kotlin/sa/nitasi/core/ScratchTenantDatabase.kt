package sa.nitasi.core

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.TestDatabases.use
import sa.nitasi.migrate.TenantMigrations
import java.util.UUID

/**
 * A throwaway tenant database for one test class. It is laid out as a real one is: its own
 * owner role, which the real migration step uses to build the tables, and its own login for the
 * core, a member of nitasi_core and the only role besides the owner that may connect.
 *
 * Tests plant faults and synthetic tenants here, never in the development databases.
 *
 * [migrate] builds the tables; given the catalogue's migrations, this is a scratch catalogue.
 */
class ScratchTenantDatabase(
    name: String,
    private val migrate: (url: String, user: String, password: String) -> Int = TenantMigrations::migrate,
) {

    val database = "nitasi_${name}_scratch"
    val owner = "nitasi_${name}_owner"
    val login = "nitasi_${name}_core"

    // Made up for each run and never written down: it protects only this database.
    private val password = UUID.randomUUID().toString()
    val jdbcUrl get() = TestDatabases.urlFor(TestDatabases.adminUrl, database)
    private val url get() = jdbcUrl

    /** The owner role's login, which the migration step uses. */
    val ownerCredential get() = sa.nitasi.migrate.Credential(owner, password)

    /** The core's own login, which the routing uses. */
    val coreCredential get() = sa.nitasi.migrate.Credential(login, password)

    fun create() {
        remove()
        TestDatabases.admin().use { admin ->
            admin.execute("create role $owner login password '$password'")
            admin.execute("create role $login login password '$password'")
            admin.execute("grant nitasi_core to $login")
            admin.execute("create database $database owner $owner")
            admin.execute("revoke connect, temporary on database $database from public")
            admin.execute("grant connect on database $database to $login")
        }
        migrate(url, owner, password)
    }

    fun remove() {
        TestDatabases.admin().use { admin ->
            admin.execute("drop database if exists $database with (force)")
            admin.execute("drop role if exists $login, $owner")
        }
    }

    /** As the role that owns the tables and runs migrations. */
    fun <T> asOwner(work: (JdbcTemplate) -> T): T = TestDatabases.connect(url, owner, password).use(work)

    /** As the core's own login: the only way module code will ever reach the tables. */
    fun <T> asCore(work: (JdbcTemplate) -> T): T = TestDatabases.connect(url, login, password).use(work)

    /** As the superuser, for the faults that only a superuser can plant. */
    fun <T> asAdmin(work: (JdbcTemplate) -> T): T = TestDatabases.admin(database).use(work)
}

/**
 * Runs [work] in one transaction with the tenant set for that transaction only, as its first
 * statement (docs/tenancy.md, rule R7). The routing does the same for the core; tests that go
 * past the routing, straight to a database, use this.
 */
fun <T : Any> JdbcTemplate.asTenant(tenant: UUID, work: (JdbcTemplate) -> T): T =
    TransactionTemplate(DataSourceTransactionManager(dataSource!!)).execute {
        queryForObject("select set_config('nitasi.tenant_id', ?, true)", String::class.java, tenant.toString())
        work(this)
    }!!
