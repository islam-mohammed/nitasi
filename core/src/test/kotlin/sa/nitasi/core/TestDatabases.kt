package sa.nitasi.core

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import sa.nitasi.migrate.Credential
import sa.nitasi.migrate.CredentialSource
import sa.nitasi.migrate.EnvironmentCredentials
import sa.nitasi.migrate.MigrationSettings
import sa.nitasi.migrate.Register
import sa.nitasi.migrate.RegisteredDatabase

/**
 * Connections for the integration tests. Every setting comes from the environment, as in the
 * pipeline; `./gradlew integrationTest -Plocal` fills them in for a developer machine.
 *
 * The admin login is a superuser. Tests use it only to plant and remove faults; the code under
 * test always runs as its own role.
 */
object TestDatabases {

    fun setting(name: String): String =
        System.getenv(name)?.takeIf { it.isNotBlank() }
            ?: error("$name is not set. Run with -Plocal on a developer machine.")

    val adminUrl: String get() = setting("NITASI_TEST_ADMIN_DB_URL")

    /** The migration step's settings, as the pipeline gives them. */
    fun migrationSettings(): MigrationSettings = MigrationSettings.from { System.getenv(it) }

    /** Where the step finds the owner credential that the register names. */
    val ownerCredentials: CredentialSource = EnvironmentCredentials { System.getenv(it) }

    /** The databases that the real catalogue lists, as the migration step reads them. */
    fun registeredDatabases(): List<RegisteredDatabase> =
        migrationSettings().let { Register.databases(it.catalogueUrl, it.catalogueUser, it.cataloguePassword) }

    /** The owner role's login for a database that the real catalogue lists. */
    fun owner(database: RegisteredDatabase): Credential = ownerCredentials.owner(database.ownerCredentialName)

    /**
     * The core's own login for a database that the real catalogue lists, found as the routing
     * finds it: by the credential name that the catalogue gives.
     */
    fun core(database: RegisteredDatabase): Credential {
        val settings = migrationSettings()
        val name = Register.withConnection(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword) {
            it.queryForObject("select credential_name from tenant_database where id = ?", String::class.java, database.id)!!
        }
        return EnvironmentCredentials { variable -> System.getenv(variable) }.named(name)
    }

    /** The same server as [url], another database on it. */
    fun urlFor(url: String, database: String): String {
        val query = url.substringAfter('?', "")
        val base = url.substringBefore('?').substringBeforeLast('/')
        return "$base/$database" + if (query.isEmpty()) "" else "?$query"
    }

    /** One connection, closed by the caller; enough for a test and free of pooling effects. */
    fun connect(url: String, user: String, password: String): SingleConnectionDataSource =
        SingleConnectionDataSource(url, user, password, true)

    fun admin(database: String? = null): SingleConnectionDataSource =
        connect(
            if (database == null) adminUrl else urlFor(adminUrl, database),
            setting("NITASI_TEST_ADMIN_DB_USER"),
            setting("NITASI_TEST_ADMIN_DB_PASSWORD"),
        )

    /** Runs [block] with a JDBC template on a fresh connection, then closes it. */
    fun <T> SingleConnectionDataSource.use(block: (JdbcTemplate) -> T): T =
        try {
            block(JdbcTemplate(this))
        } finally {
            destroy()
        }
}
