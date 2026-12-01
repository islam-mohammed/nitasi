package sa.nitasi.core.tenancy.routing

import com.zaxxer.hikari.HikariDataSource
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import sa.nitasi.core.DatabaseRoleCheck
import sa.nitasi.core.tenancy.TenantId
import java.time.Clock
import java.time.Instant
import java.util.UUID

/*
 * The core's view of the catalogue (docs/tenancy.md, "Where data lives"): which tenants there
 * are, whether each is served, and which database holds each one's data. It is read into memory
 * and read again about once a minute. Nothing here is open to module code.
 */

/** A tenant database as the catalogue lists it. Names only: the secret is found by [credentialName]. */
internal data class ListedDatabase(
    val id: UUID,
    val kind: String,
    val host: String,
    val port: Int,
    val name: String,
    /** The name of the credential of the core's own login to this database. */
    val credentialName: String,
) {
    /** A JDBC address. The catalogue allows no character in the parts that could change its meaning. */
    val url: String get() = "jdbc:postgresql://$host:$port/$name"

    /** Fit for a log and for a message. */
    override fun toString() = "$host:$port/$name ($kind)"
}

/** A tenant as the catalogue lists it. */
internal data class ListedTenant(val id: TenantId, val status: String, val databaseId: UUID) {
    /** Only an active tenant is served. */
    val isActive: Boolean get() = status == "active"
}

/** The catalogue as it was at one moment. Never changed once made. */
internal class CatalogueSnapshot(
    val databases: Map<UUID, ListedDatabase>,
    val tenants: Map<TenantId, ListedTenant>,
    val readAt: Instant,
)

/**
 * Reads the catalogue as the core's own login there, which can only read it. Keeps the last
 * good reading: if the catalogue is down, the tenants already known keep working, and a
 * suspension waits until the catalogue is back. A core that has never read it serves nobody.
 *
 * [source] gives connections to the catalogue. The first one checks that the login keeps rules
 * R2, R4 and R5; until it does, nothing is read.
 */
internal class Catalogue(private val source: HikariDataSource, private val clock: Clock = Clock.systemUTC()) {

    private val log = LoggerFactory.getLogger(Catalogue::class.java)

    /** Why the latest reading failed, and when. */
    class Failure(val at: Instant, val message: String)

    /** The last good reading, or null if there has been none. */
    @Volatile
    var snapshot: CatalogueSnapshot? = null
        private set

    /** The failure of the latest reading, or null if it succeeded. */
    @Volatile
    var failure: Failure? = null
        private set

    private var loginChecked = false

    /** Reads the catalogue again. On failure the last good reading stays, and the failure is kept and logged. */
    @Synchronized
    fun refresh(): Boolean =
        try {
            val reading = read()
            // The migration step refuses a catalogue that lists no database, and for the same
            // reason: one that listed some a minute ago and lists none now is far more likely the
            // wrong catalogue, or one restored empty, than a cell that lost every customer.
            check(reading.databases.isNotEmpty() || snapshot?.databases.isNullOrEmpty()) {
                "The catalogue now lists no database at all. That reading is not used; the last one stays"
            }
            snapshot = reading
            if (failure != null) log.info("The catalogue is read again")
            failure = null
            true
        } catch (e: Exception) {
            // The next reading logs in afresh. A connection keeps what was preset for its login
            // when it logged in, so one made while a setting was wrong stays wrong after the
            // setting is put right.
            runCatching { source.hikariPoolMXBean?.softEvictConnections() }
            val message = brief(e)
            failure = Failure(clock.instant(), message)
            if (snapshot == null) {
                log.error("The catalogue cannot be read, and it has never been read: no tenant is served. {}", message)
            } else {
                log.error("The catalogue cannot be read. Tenants already known keep working; changes wait. {}", message)
            }
            false
        }

    private fun read(): CatalogueSnapshot = JdbcTemplate(source).execute(
        ConnectionCallback { connection ->
            val jdbc = JdbcTemplate(SingleConnectionDataSource(connection, true))
            if (!loginChecked) {
                val problems = DatabaseRoleCheck.findProblems(jdbc)
                check(problems.isEmpty()) {
                    "The core's login to the catalogue breaks the rules in docs/tenancy.md: " + problems.joinToString("; ")
                }
                loginChecked = true
            }
            // One statement, so that the databases and the tenants are read at the same moment.
            val databases = LinkedHashMap<UUID, ListedDatabase>()
            val tenants = LinkedHashMap<TenantId, ListedTenant>()
            jdbc.query(
                """
                select d.id as database_id, d.kind, d.host, d.port, d.database_name, d.credential_name,
                       t.id as tenant_id, t.status
                  from tenant_database d
                  left join tenant t on t.database_id = d.id
                 order by d.host, d.port, d.database_name
                """.trimIndent(),
                RowCallbackHandler { row ->
                    val database = row.getObject("database_id", UUID::class.java)
                    databases.getOrPut(database) {
                        ListedDatabase(
                            id = database,
                            kind = row.getString("kind"),
                            host = row.getString("host"),
                            port = row.getInt("port"),
                            name = row.getString("database_name"),
                            credentialName = row.getString("credential_name"),
                        )
                    }
                    row.getObject("tenant_id", UUID::class.java)?.let {
                        val tenant = TenantId.of(it)
                        tenants[tenant] = ListedTenant(tenant, row.getString("status"), database)
                    }
                },
            )
            CatalogueSnapshot(databases, tenants, clock.instant())
        },
    )!!
}

/**
 * A failure in one line, for a log and for the health details. A driver's message holds no
 * password, and the core's logins are read as they are written, without Spring's placeholders,
 * so no message quotes one (see `RawSettings`).
 */
internal fun brief(failure: Throwable): String {
    val root = generateSequence(failure) { it.cause }.last()
    val own = failure.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
    val deepest = root.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
    return when {
        root === failure || deepest.isEmpty() || deepest in own -> own.ifEmpty { failure.javaClass.simpleName }
        // Spring's own message is the SQL that failed, cut at its first line. The cause says why.
        own.isEmpty() || failure is DataAccessException -> deepest
        else -> "$own: $deepest"
    }
}
