package sa.nitasi.core

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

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
