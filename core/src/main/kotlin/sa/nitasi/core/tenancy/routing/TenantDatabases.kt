package sa.nitasi.core.tenancy.routing

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.api.MigrationVersion
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import sa.nitasi.core.DatabaseRoleCheck
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantNotServed.Reason
import sa.nitasi.migrate.Credential
import sa.nitasi.migrate.SchemaVersion
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/*
 * Routing (docs/tenancy.md, barrier 1): the tenant chooses the database, and each database has
 * its own login and its own pool of connections.
 */

/** Where the core finds the secret behind the name of one of its own logins. Never an owner role's. */
internal fun interface CoreLogins {
    fun login(credentialName: String): Credential
}

/** How every pool is set. One instance serves the catalogue's pool and each tenant database's. */
internal class PoolSettings(
    /** The most connections that one core instance opens to one database. */
    val maximumSize: Int = 10,
    /** How long work waits for a connection, and how long a connection attempt may take. */
    val connectionTimeout: Duration = Duration.ofSeconds(5),
    /** An unused connection is closed after this long, so an idle pool shrinks to nothing. */
    val idleTimeout: Duration = Duration.ofMinutes(1),
    val maxLifetime: Duration = Duration.ofMinutes(30),
    /** PostgreSQL's `sslmode` for every connection the core opens. */
    val sslMode: String = "verify-full",
) {
    init {
        require(maximumSize >= 1) { "A pool needs at least one connection" }
        require(sslMode in SSL_MODES) {
            "The SSL mode must be one of ${SSL_MODES.joinToString(", ")}"
        }
    }

    companion object {
        /** `allow` and `prefer` are left out: both fall back to no encryption without saying so. */
        val SSL_MODES = listOf("disable", "require", "verify-ca", "verify-full")
    }
}

internal object Pools {

    /**
     * A pool that opens no connection until one is asked for, and closes the ones that are not
     * used. [url] is a plain address, without settings: every setting of the connection is made
     * here, so that none can ride along in an address.
     */
    fun open(
        name: String,
        url: String,
        login: Credential,
        settings: PoolSettings,
        maximumSize: Int = settings.maximumSize,
        socketTimeout: Duration? = null,
    ): HikariDataSource {
        val config = HikariConfig()
        config.poolName = name
        config.jdbcUrl = url
        config.username = login.user
        config.password = login.password
        config.maximumPoolSize = maximumSize
        config.minimumIdle = 0
        config.idleTimeout = settings.idleTimeout.toMillis()
        config.maxLifetime = settings.maxLifetime.toMillis()
        config.connectionTimeout = settings.connectionTimeout.toMillis()
        config.validationTimeout = (settings.connectionTimeout.toMillis() / 2).coerceIn(250, 5_000)
        // The pool is made without a connection. The first one is taken by the check, which
        // reports a database that cannot be reached in its own words.
        config.initializationFailTimeout = -1
        config.addDataSourceProperty("sslmode", settings.sslMode)
        config.addDataSourceProperty("ApplicationName", "nitasi-core")
        // With this the driver sends its own settings (number format, application name) when it
        // connects, and not as statements afterwards. `discard all` puts a connection back to
        // what it was when it connected, so the driver's settings survive the clearing.
        config.addDataSourceProperty("assumeMinServerVersion", "12")
        config.addDataSourceProperty("connectTimeout", settings.connectionTimeout.toSeconds().coerceAtLeast(1).toString())
        config.addDataSourceProperty("tcpKeepAlive", "true")
        if (socketTimeout != null) config.addDataSourceProperty("socketTimeout", socketTimeout.toSeconds().coerceAtLeast(1).toString())
        return HikariDataSource(config)
    }
}

/**
 * The tenant databases that this core serves: one pool for each, made when the database is first
 * needed.
 *
 * - **No tenant, no connection.** [connectionFor] needs a tenant that the catalogue lists as
 *   active. Anything else is refused with [TenantNotServed].
 * - **The check of each database (rule R6).** The first connection to a database checks that the
 *   core's login there keeps rules R2, R4 and R5, and that the database is at the version of
 *   this build. A database that fails is not served, and its pool is closed; the other databases
 *   are unaffected. That connection reads PostgreSQL's own tables and the migration history, and
 *   no tenant table.
 * - **Cleared before use.** Every connection is cleared with `discard all` before it is handed
 *   out, so nothing that an earlier tenant's work left in the database session is there: no
 *   cursor held open, no setting made for the session, no prepared statement, no lock. What the
 *   standard interface lets code set in the driver itself (whether cursors outlive a commit, the
 *   type map) is put back as well. A connection that cannot be cleared is closed and never used
 *   again; the work is then given one other connection, and refused if that fails too.
 * - **Never held for ever by the routing itself.** The clearing gives up after the time that
 *   work may wait for a connection, and the check after [checkTimeout], so a server that stops
 *   answering costs a refusal, not a request that hangs.
 *
 * A database that is not served is checked again by [checkDatabases], which the core runs in
 * the background about once a minute; work that arrives in between is refused at once.
 */
internal class TenantDatabases(
    private val catalogue: Catalogue,
    private val logins: CoreLogins,
    private val settings: PoolSettings,
    private val expectedVersion: MigrationVersion = SchemaVersion.expected(),
    private val clock: Clock = Clock.systemUTC(),
    /** How long the check of one database may wait for the server to answer. */
    private val checkTimeout: Duration = Duration.ofSeconds(30),
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(TenantDatabases::class.java)
    private val entries = ConcurrentHashMap<UUID, Entry>()

    @Volatile
    private var closed = false

    /**
     * Whether any database has passed its check since this core started. A core for which none
     * ever has can serve nobody: it holds the wrong logins, or is ahead of every database.
     */
    @Volatile
    var hasServed = false
        private set

    /**
     * A cleared connection to the database that holds [tenant]'s data. It sets the tenant at the
     * start of each transaction (see [RoutedConnection]).
     */
    fun connectionFor(tenant: TenantId): Connection {
        val snapshot = catalogue.snapshot
            ?: throw TenantNotServed(Reason.CATALOGUE_NOT_READ, "The catalogue has not been read, so no tenant is served")
        val listed = snapshot.tenants[tenant]
            ?: throw TenantNotServed(Reason.UNKNOWN_TENANT, "The catalogue lists no tenant $tenant")
        if (!listed.isActive) {
            throw TenantNotServed(Reason.TENANT_NOT_ACTIVE, "Tenant $tenant is ${listed.status}; only an active tenant is served")
        }
        val database = snapshot.databases.getValue(listed.databaseId)
        val pool = entryFor(database).pool()
        var notCleared: SQLException? = null
        // A connection that cannot be cleared is usually one that the server has just dropped, or
        // that earlier work left in a state the pool could not see. The second try gets another.
        repeat(2) {
            val connection = try {
                pool.connection
            } catch (e: SQLException) {
                throw TenantNotServed(Reason.DATABASE_UNREACHABLE, "No connection to $database: ${brief(e)}", e)
            }
            try {
                clear(connection)
                return RoutedConnection(connection, tenant)
            } catch (e: SQLException) {
                // Not cleared, so not safe for anyone: close it for good.
                pool.evictConnection(connection)
                runCatching { connection.close() }
                notCleared = e
            }
        }
        throw TenantNotServed(Reason.DATABASE_UNREACHABLE, "No connection to $database could be cleared: ${brief(notCleared!!)}", notCleared)
    }

    /** Puts a connection back to what it was when it connected. Gives up if the server does not answer. */
    private fun clear(connection: Connection) {
        val usual = connection.networkTimeout
        connection.setNetworkTimeout(SAME_THREAD, settings.connectionTimeout.toMillis().toInt())
        connection.createStatement().use { it.execute("discard all") }
        // What `discard all` cannot reach, because the driver keeps it and not the server.
        connection.holdability = ResultSet.CLOSE_CURSORS_AT_COMMIT
        connection.typeMap = HashMap()
        connection.setNetworkTimeout(SAME_THREAD, usual)
    }

    /**
     * Closes the pool of every database that the catalogue no longer lists, or lists with another
     * address or credential. The new address gets a new pool, and with it a new check.
     */
    fun reconcile() {
        val listed = catalogue.snapshot?.databases ?: return
        entries.values.toList().forEach { entry ->
            if (listed[entry.database.id] != entry.database && entries.remove(entry.database.id, entry)) {
                log.info("{} is no longer listed in the catalogue as it was; its connections are closed", entry.database)
                entry.close()
            }
        }
    }

    /**
     * Checks every listed database that has not been checked or is not served. The core runs
     * this in the background, so a fault is found and reported before a tenant's work meets it,
     * and a database that was put right is served again without a restart.
     */
    fun checkDatabases() {
        val listed = catalogue.snapshot?.databases?.values ?: return
        listed.forEach { database -> if (!closed) entryFor(database).checkUnlessServing() }
    }

    /** One line for each database this core has met, for the health details and the tests. */
    fun statuses(): List<DatabaseStatus> = entries.values.map { it.status() }.sortedBy { it.database }

    override fun close() {
        closed = true
        entries.values.toList().forEach { it.close() }
        entries.clear()
    }

    private fun entryFor(database: ListedDatabase): Entry {
        val entry = entries.computeIfAbsent(database.id) { Entry(database) }
        if (entry.database == database) return entry
        // The catalogue lists this database differently from when its pool was made.
        reconcile()
        return entries.computeIfAbsent(database.id) { Entry(database) }
    }

    /** What the health details show of one database. No tenant is named. */
    class DatabaseStatus(val database: String, val serving: Boolean, val problems: List<String>)

    private sealed interface State {
        data object Unchecked : State
        class Serving(val pool: HikariDataSource) : State
        class NotServed(val reason: Reason, val problems: List<String>, val at: Instant) : State
        data object Closed : State
    }

    private inner class Entry(val database: ListedDatabase) {

        private val lock = ReentrantLock()

        @Volatile
        private var state: State = State.Unchecked

        /** The pool, if the database passed its check. The first caller runs the check; the others wait for it. */
        fun pool(): HikariDataSource {
            answer(state)?.let { return it }
            lock.withLock {
                if (state === State.Unchecked) check()
                return answer(state) ?: throw notServed(Reason.DATABASE_UNREACHABLE, listOf("it has not been checked"))
            }
        }

        fun checkUnlessServing() = lock.withLock {
            if (state === State.Unchecked || state is State.NotServed) check()
        }

        fun close() = lock.withLock {
            (state as? State.Serving)?.pool?.close()
            state = State.Closed
        }

        fun status(): DatabaseStatus = when (val now = state) {
            is State.Serving -> DatabaseStatus(database.toString(), true, emptyList())
            is State.NotServed -> DatabaseStatus(database.toString(), false, now.problems)
            else -> DatabaseStatus(database.toString(), false, listOf("not checked yet"))
        }

        /** The pool if serving, a refusal if not, and null if the check has not run yet. */
        private fun answer(now: State): HikariDataSource? = when (now) {
            is State.Serving -> now.pool
            is State.NotServed -> throw notServed(now.reason, now.problems)
            State.Closed -> throw notServed(Reason.DATABASE_UNREACHABLE, listOf("its connections were closed, because the catalogue changed or the core is stopping"))
            State.Unchecked -> null
        }

        private fun notServed(reason: Reason, problems: List<String>) =
            TenantNotServed(reason, "$database is not served: ${problems.joinToString("; ")}")

        /** Called with the lock held. While it runs, a database that was not served stays refused. */
        private fun check() {
            if (closed) {
                state = State.Closed
                return
            }
            val before = state
            val after: State = try {
                val pool = Pools.open("nitasi-${database.name}", database.url, logins.login(database.credentialName), settings)
                try {
                    val problems = pool.connection.use { inspect(it) }
                    if (problems.isEmpty()) {
                        State.Serving(pool)
                    } else {
                        pool.close()
                        State.NotServed(Reason.DATABASE_REFUSED, problems, clock.instant())
                    }
                } catch (e: Exception) {
                    pool.close()
                    throw e
                }
            } catch (e: Exception) {
                State.NotServed(Reason.DATABASE_UNREACHABLE, listOf(brief(e)), clock.instant())
            }
            state = after
            when (after) {
                is State.Serving -> {
                    hasServed = true
                    log.info("{} passed its check and is served", database)
                }
                is State.NotServed -> {
                    // Said once when it starts, and not again each minute while it lasts. Numbers
                    // are left out of the comparison: a driver's message counts milliseconds.
                    val known = before is State.NotServed && before.reason == after.reason &&
                        before.problems.map(::withoutNumbers) == after.problems.map(::withoutNumbers)
                    if (!known) {
                        log.error(
                            "{} is not served ({}). Its tenants are refused; the others are unaffected. It is checked again about once a minute.\n{}",
                            database, after.reason, after.problems.joinToString("\n") { " - $it" },
                        )
                    }
                }
                else -> Unit
            }
        }

        /** Rule R6: the core's own login in this database, and the database's version. */
        private fun inspect(connection: Connection): List<String> {
            // A server that stops answering must not hold the check for ever.
            connection.setNetworkTimeout(SAME_THREAD, checkTimeout.toMillis().toInt())
            val jdbc = JdbcTemplate(SingleConnectionDataSource(connection, true))
            val role = DatabaseRoleCheck.findProblems(jdbc)
            val version = try {
                SchemaVersion.problem(jdbc, expectedVersion)
            } catch (e: DataAccessException) {
                "its record of migrations cannot be read: ${brief(e)}"
            }
            return role + listOfNotNull(version?.let { "version: $it" })
        }
    }

    private companion object {
        val SAME_THREAD = Executor { it.run() }
        val NUMBERS = Regex("\\d+")

        fun withoutNumbers(text: String) = text.replace(NUMBERS, "#")
    }
}
