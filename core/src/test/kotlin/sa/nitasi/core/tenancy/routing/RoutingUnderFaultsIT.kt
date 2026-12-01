package sa.nitasi.core.tenancy.routing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.health.contributor.Status
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantNotServed.Reason
import sa.nitasi.migrate.CatalogueMigrations
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLFeatureNotSupportedException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The routing when something around it goes wrong: a server that stops answering, a connection
 * left in a state that cannot be cleared, a catalogue that changes or reads as empty, a core that
 * can reach no database, and the work that the core does by itself in the background. Against a
 * scratch cell of its own, as the core's own logins.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class RoutingUnderFaultsIT {

    private val cell = ScratchCell("faults")
    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital

    @BeforeAll
    fun createCell() = cell.create()

    @AfterAll
    fun removeCell() = cell.remove()

    private fun started(
        maximumSize: Int = 4,
        logins: CoreLogins = cell.logins,
        waitForConnection: Duration = Duration.ofSeconds(10),
        checkTimeout: Duration = Duration.ofSeconds(30),
    ): ScratchCell.Routing {
        val routing = cell.routing(maximumSize, logins, waitForConnection = waitForConnection, checkTimeout = checkTimeout)
        assertThat(routing.refresh()).describedAs("the catalogue is read").isTrue()
        return routing
    }

    private fun JdbcTemplate.tenantsVisible(): List<UUID> = queryForList("select id from tenant", UUID::class.java).filterNotNull()
    private fun JdbcTemplate.backend(): Int = queryForObject("select pg_backend_pid()", Int::class.java)!!

    private fun Connection.tenants(): List<UUID> = createStatement().use { statement ->
        statement.executeQuery("select id from tenant").use { rows ->
            buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
        }
    }

    private fun refusal(work: () -> Unit): TenantNotServed {
        val failure = runCatching(work).exceptionOrNull() ?: throw AssertionError("The work was not refused")
        return generateSequence(failure) { it.cause }.filterIsInstance<TenantNotServed>().firstOrNull()
            ?: throw AssertionError("Refused, but not by the routing", failure)
    }

    /** Asks until the answer is yes, for ten seconds at most. */
    private fun eventually(condition: () -> Boolean): Boolean {
        repeat(100) { if (condition()) return true else Thread.sleep(100) }
        return condition()
    }

    /**
     * Runs [work] on a thread of its own and fails if it takes longer than [limit], so that a
     * guard that is missing shows as a failed test and not as a build that never ends. [release]
     * must let the held work go: closing the routing afterwards waits for it.
     */
    private fun <T> inTime(limit: Duration, release: () -> Unit, work: () -> T): T {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "routing-under-faults").apply { isDaemon = true } }
        try {
            val result = worker.submit(Callable { work() })
            return try {
                result.get(limit.toMillis(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                release()
                throw AssertionError("The routing held the work for more than $limit")
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun threadsOf(database: ScratchTenantDatabase): List<String> =
        Thread.getAllStackTraces().keys.map { it.name }.filter { it.startsWith("nitasi-${database.database}") }

    private fun connectionsOf(database: ScratchTenantDatabase): Int = database.asAdmin {
        it.queryForObject("select count(*) from pg_stat_activity where usename = '${database.login}'", Int::class.java)!!
    }

    // ---- The driver's own connection ----

    @Test
    fun `the driver's own connection is not handed out`(): Unit = started().use { routing ->
        val driversOwn = Class.forName("org.postgresql.jdbc.PgConnection")
        TenantBinder.bind(clinicA) {
            routing.dataSource.connection.use { connection ->
                assertThatThrownBy { connection.unwrap(Connection::class.java) }.isInstanceOf(SQLFeatureNotSupportedException::class.java)
                assertThatThrownBy { connection.unwrap(driversOwn) }.isInstanceOf(SQLFeatureNotSupportedException::class.java)
                assertThat(connection.isWrapperFor(driversOwn)).isFalse()
            }
            // Nor through Spring's template. It hands module code a wrapper of its own round the
            // routed connection, and asked for "a connection" it answers with that wrapper.
            routing.transactions.execute {
                routing.jdbc.execute(ConnectionCallback { connection ->
                    assertThatThrownBy { connection.unwrap(driversOwn) }.isInstanceOf(SQLFeatureNotSupportedException::class.java)
                    assertThat(connection.isWrapperFor(driversOwn)).isFalse()
                    assertThat(driversOwn.isInstance(connection.unwrap(Connection::class.java))).isFalse()
                })
            }
        }
    }

    @Test
    fun `known limit 11, on record - a driver connection that code reaches in two steps and keeps answers for the next tenant`(): Unit =
        started(maximumSize = 1).use { routing ->
            // What the build rule (DatabaseAccessRuleTest) refuses in the core's own code, done here
            // on purpose: the connection behind a statement, unwrapped, and kept beyond the work.
            val kept: Connection = TenantBinder.bind(clinicA) {
                routing.transactions.execute {
                    routing.jdbc.execute(ConnectionCallback { connection ->
                        connection.createStatement().use { it.connection.unwrap(Connection::class.java) }
                    })
                }!!
            }
            // Clinic A's work is over and its connection is back in the pool. The pool does not
            // follow the driver's connection behind it, which is still open.
            assertThat(kept.isClosed).isFalse()

            routing.asTenant(clinicB) { jdbc ->
                assertThat(jdbc.tenantsVisible()).containsExactly(clinicB.value)
                // The kept connection is the one that clinic B's transaction now runs on.
                assertThat(kept.tenants()).describedAs("code that kept it reads clinic B's rows").containsExactly(clinicB.value)
            }
            // With nobody's transaction on it, it finds no tenant and PostgreSQL refuses it.
            assertThatThrownBy { kept.tenants() }.hasMessageContaining("invalid input syntax for type uuid")
        }

    // ---- Clearing ----

    @Test
    fun `a connection that cannot be cleared is closed for good, and the work is given another`(): Unit = started(maximumSize = 1).use { routing ->
        var left = 0
        TenantBinder.bind(clinicA) {
            routing.dataSource.connection.use { connection ->
                // Behind the pool's back, a transaction is opened and left open. The pool believes
                // the connection is in auto-commit, so it does not roll back when it takes it back.
                val driver = connection.metaData.connection.unwrap(Connection::class.java)
                driver.autoCommit = false
                left = driver.createStatement().use { statement ->
                    statement.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) }
                }
            }
        }
        assertThat(cell.shared.asAdmin { it.queryForObject("select state from pg_stat_activity where pid = $left", String::class.java) })
            .describedAs("the connection went back to the pool inside a transaction").isEqualTo("idle in transaction")

        // `discard all` is refused inside a transaction. The connection is closed, not handed
        // out, and clinic B's work goes on with a new one.
        val used = routing.asTenant(clinicB) {
            assertThat(it.tenantsVisible()).containsExactly(clinicB.value)
            it.backend()
        }

        assertThat(used).describedAs("a new connection").isNotEqualTo(left)
        assertThat(eventually { cell.shared.asAdmin { it.queryForObject("select count(*) from pg_stat_activity where pid = $left", Int::class.java) } == 0 })
            .describedAs("the one that could not be cleared is gone").isTrue()
    }

    @Test
    fun `what code sets in the driver itself does not stay for the next tenant`(): Unit = started(maximumSize = 1).use { routing ->
        val usual = Pools.open("scratch-defaults", cell.shared.jdbcUrl, cell.shared.coreCredential, routing.settings).use { pool ->
            pool.connection.use { it.holdability to it.typeMap.orEmpty() }
        }
        val first = TenantBinder.bind(clinicA) {
            routing.dataSource.connection.use { connection ->
                connection.holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT
                connection.typeMap = mapOf("synthetic" to String::class.java)
                connection.autoCommit = false
                connection.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
            }
        }
        TenantBinder.bind(clinicB) {
            routing.dataSource.connection.use { connection ->
                connection.autoCommit = false
                val second = connection.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
                assertThat(second).describedAs("the same connection").isEqualTo(first)
                assertThat(connection.holdability).isEqualTo(ResultSet.CLOSE_CURSORS_AT_COMMIT)
                assertThat(connection.typeMap.orEmpty()).isEmpty()
                assertThat(connection.holdability to connection.typeMap.orEmpty()).describedAs("as the driver starts").isEqualTo(usual)
            }
        }
    }

    // ---- A server that stops answering ----

    @Test
    fun `a server that stops answering cannot hold a request for ever`() {
        FreezableProxy(cell.serverHost, cell.serverPort).use { proxy ->
            val behindTheProxy = cell.registerAt(proxy.host, proxy.port, cell.shared, "shared")
            try {
                val clinic = cell.addTenant("clinic-frozen-${System.nanoTime()}", cell.shared, behindTheProxy, "shared", "عيادة تجريبية متوقفة", "Synthetic Frozen Clinic")
                started(waitForConnection = Duration.ofSeconds(2)).use { routing ->
                    assertThat(routing.asTenant(clinic) { it.tenantsVisible() }).containsExactly(clinic.value)

                    // The server stops passing bytes and keeps its connections open: no error comes back.
                    proxy.frozen = true
                    val began = System.nanoTime()
                    val refused = inTime(Duration.ofSeconds(40), release = proxy::thaw) {
                        refusal { routing.asTenant(clinic) { it.tenantsVisible() } }
                    }
                    val waited = Duration.ofNanos(System.nanoTime() - began)

                    assertThat(refused.reason).isEqualTo(Reason.DATABASE_UNREACHABLE)
                    assertThat(waited).describedAs("the clearing gave up, then the wait for another connection").isLessThan(Duration.ofSeconds(20))
                    // The tenants of the other databases never waited.
                    assertThat(routing.asTenant(hospital) { it.tenantsVisible() }).containsExactly(hospital.value)

                    proxy.frozen = false
                    assertThat(eventually { runCatching { routing.asTenant(clinic) { it.tenantsVisible() } }.isSuccess })
                        .describedAs("served again once the server answers").isTrue()
                }
            } finally {
                cell.forget(behindTheProxy)
            }
        }
    }

    @Test
    fun `a check that the server stops answering in the middle of gives up, and the database is not served`() {
        FreezableProxy(cell.serverHost, cell.serverPort).use { proxy ->
            val behindTheProxy = cell.registerAt(proxy.host, proxy.port, cell.shared, "shared")
            try {
                val clinic = cell.addTenant("clinic-stalled-${System.nanoTime()}", cell.shared, behindTheProxy, "shared", "عيادة تجريبية متعثرة", "Synthetic Stalled Clinic")
                // Past the login, in the middle of the questions that the check asks.
                proxy.freezeAfterBytesToTheDatabase = 3000
                started(waitForConnection = Duration.ofSeconds(2), checkTimeout = Duration.ofSeconds(2)).use { routing ->
                    val began = System.nanoTime()
                    val refused = inTime(Duration.ofSeconds(40), release = proxy::thaw) {
                        refusal { routing.asTenant(clinic) { it.tenantsVisible() } }
                    }
                    val waited = Duration.ofNanos(System.nanoTime() - began)

                    assertThat(proxy.frozen).describedAs("the server stopped during the check").isTrue()
                    assertThat(refused.reason).isEqualTo(Reason.DATABASE_UNREACHABLE)
                    assertThat(refused.message).contains("timed out")
                    assertThat(waited).isLessThan(Duration.ofSeconds(20))
                    assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)

                    proxy.thaw()
                    routing.databases.checkDatabases()
                    assertThat(routing.asTenant(clinic) { it.tenantsVisible() }).containsExactly(clinic.value)
                }
            } finally {
                cell.forget(behindTheProxy)
            }
        }
    }

    // ---- Pools that must not be left behind ----

    @Test
    fun `the pool of a database that cannot be reached is closed after each failed check`() {
        val login = cell.dedicated.login
        cell.dedicated.asAdmin { it.execute("alter role $login nologin") }
        try {
            started(waitForConnection = Duration.ofSeconds(1)).use { routing ->
                // A pool that serves has threads of its own, so the question below can be answered both ways.
                routing.asTenant(clinicA) { it.tenantsVisible() }
                assertThat(threadsOf(cell.shared)).isNotEmpty()

                repeat(3) { routing.databases.checkDatabases() }

                assertThat(routing.databases.statuses().single { cell.dedicated.database in it.database }.serving).isFalse()
                assertThat(eventually { threadsOf(cell.dedicated).isEmpty() }).describedAs("threads left by failed checks: ${threadsOf(cell.dedicated)}").isTrue()
            }
        } finally {
            cell.dedicated.asAdmin { it.execute("alter role $login login") }
        }
    }

    @Test
    fun `once the routing is closed it opens nothing more`() {
        val routing = started()
        try {
            assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)

            routing.databases.close()

            assertThat(refusal { routing.asTenant(clinicA) { it.tenantsVisible() } }.reason).isEqualTo(Reason.DATABASE_UNREACHABLE)
            routing.databases.checkDatabases()
            assertThat(eventually { connectionsOf(cell.shared) == 0 && connectionsOf(cell.dedicated) == 0 }).describedAs("connections left open").isTrue()
            assertThat(eventually { threadsOf(cell.shared).isEmpty() && threadsOf(cell.dedicated).isEmpty() }).describedAs("pools left behind").isTrue()
        } finally {
            routing.close()
        }
    }

    // ---- The catalogue ----

    @Test
    fun `a request meets a changed catalogue row even before the background work has closed the old pool`() {
        val checks = AtomicInteger()
        val logins = CoreLogins { name ->
            checks.incrementAndGet()
            cell.credentials.getValue(name)
        }
        val renamed = "scratch/core/renamed-on-demand"
        cell.credentials[renamed] = cell.shared.coreCredential
        try {
            started(logins = logins).use { routing ->
                val before = routing.asTenant(clinicA) { it.backend() }

                cell.catalogue.asOwner { it.update("update tenant_database set credential_name = ? where id = ?", renamed, cell.sharedId) }
                // Only the reading: the request comes before the background work has done the rest.
                assertThat(routing.catalogue.refresh()).isTrue()

                val after = routing.asTenant(clinicA) { it.backend() }
                assertThat(checks.get()).describedAs("the new pool was checked as on a first connection").isEqualTo(2)
                assertThat(after).isNotEqualTo(before)
            }
        } finally {
            cell.catalogue.asOwner { it.update("update tenant_database set credential_name = ? where id = ?", cell.credentialName(cell.shared), cell.sharedId) }
            cell.credentials.remove(renamed)
        }
    }

    @Test
    fun `a reading of the catalogue that lists no database is not used once a reading has listed some`() {
        val scratch = ScratchTenantDatabase("emptycat", CatalogueMigrations::migrate)
        scratch.create()
        try {
            val add = "insert into tenant_database (kind, host, database_name, credential_name, owner_credential_name) " +
                "values ('shared', 'db.example.sa', 'synthetic_one', 'scratch/core/one', 'scratch/owner/one')"
            Pools.open("scratch-empty-catalogue", scratch.jdbcUrl, scratch.coreCredential, PoolSettings(sslMode = "disable"), maximumSize = 2).use { pool ->
                val catalogue = Catalogue(pool)

                // A new cell lists none yet, and that is read as it is.
                assertThat(catalogue.refresh()).isTrue()
                assertThat(catalogue.snapshot!!.databases).isEmpty()

                scratch.asOwner { it.update(add) }
                assertThat(catalogue.refresh()).isTrue()
                assertThat(catalogue.snapshot!!.databases).hasSize(1)

                // The wrong catalogue, or one restored empty.
                scratch.asOwner { it.update("delete from tenant_database") }
                assertThat(catalogue.refresh()).isFalse()
                assertThat(catalogue.failure!!.message).contains("lists no database")
                assertThat(catalogue.snapshot!!.databases).describedAs("the last reading stays").hasSize(1)

                scratch.asOwner { it.update(add) }
                assertThat(catalogue.refresh()).isTrue()
                assertThat(catalogue.failure).isNull()
            }
        } finally {
            scratch.remove()
        }
    }

    // ---- Ready ----

    @Test
    fun `a core for which no database passes its check is not ready`() {
        // The wrong logins everywhere, as a release with a broken setting would have.
        val none = CoreLogins { name -> throw IllegalStateException("The credential \"$name\" is not available") }
        started(logins = none).use { routing ->
            assertThat(routing.health.health().status).describedAs("before any check has run").isEqualTo(Status.OUT_OF_SERVICE)

            routing.databases.checkDatabases()

            val health = routing.health.health()
            assertThat(health.status).isEqualTo(Status.OUT_OF_SERVICE)
            assertThat(health.details["databases"]).isEqualTo("none has passed its check")
            assertThat(health.details["databasesNotServed"].toString()).contains(cell.shared.database, cell.dedicated.database)
        }
        started().use { routing ->
            assertThat(routing.health.health().status).describedAs("before any check has run").isEqualTo(Status.OUT_OF_SERVICE)
            routing.databases.checkDatabases()
            assertThat(routing.health.health().status).isEqualTo(Status.UP)
        }
    }

    // ---- What the core does by itself ----

    @Test
    fun `the core reads the catalogue again and checks its databases by itself`() {
        val settings = TenancySettings(
            catalogueUrl = cell.catalogue.jdbcUrl,
            catalogueUsername = cell.catalogue.coreCredential.user,
            catalogueRefresh = Duration.ofMillis(200),
            databaseSslMode = "disable",
            poolMaximumSize = 2,
            connectionTimeout = Duration.ofSeconds(1),
        )
        val login = cell.dedicated.login
        cell.dedicated.asAdmin { it.execute("alter role $login nologin") }
        try {
            TenantRouting(settings, cell.catalogue.coreCredential.password, cell.logins).use { routing ->
                routing.start()
                val source = TenantRoutingDataSource(routing.databases::connectionFor)
                val transactions = TransactionTemplate(JdbcTransactionManager(source))
                val jdbc = JdbcTemplate(source)
                fun visibleTo(tenant: TenantId) = TenantBinder.bind(tenant) { transactions.execute { jdbc.tenantsVisible() }!! }
                fun status(database: ScratchTenantDatabase) = routing.databases.statuses().singleOrNull { database.database in it.database }
                fun whyRefused(tenant: TenantId): Reason? = runCatching { visibleTo(tenant) }.exceptionOrNull()
                    ?.let { failure -> generateSequence(failure) { it.cause }.filterIsInstance<TenantNotServed>().firstOrNull()?.reason }

                // No request has been made: the background work alone checks both databases.
                assertThat(eventually { status(cell.shared)?.serving == true && status(cell.dedicated)?.problems?.isNotEmpty() == true })
                    .describedAs("checked in the background: ${routing.databases.statuses().map { it.database to it.problems }}").isTrue()

                // A database that is put right is served again, with nobody asking.
                cell.dedicated.asAdmin { it.execute("alter role $login login") }
                assertThat(eventually { status(cell.dedicated)?.serving == true }).describedAs("checked again in the background").isTrue()
                assertThat(visibleTo(hospital)).containsExactly(hospital.value)

                // A suspension takes effect with nobody asking the core to read the catalogue.
                cell.setStatus(clinicA, "suspended")
                assertThat(eventually { whyRefused(clinicA) == Reason.TENANT_NOT_ACTIVE })
                    .describedAs("the catalogue was read again in the background").isTrue()
                assertThat(visibleTo(clinicB)).containsExactly(clinicB.value)
            }
        } finally {
            cell.dedicated.asAdmin { it.execute("alter role $login login") }
            cell.setStatus(clinicA, "active")
        }
    }

    // ---- Encryption ----

    @Test
    fun `the SSL mode reaches the driver - a server without encryption is refused unless the setting says disable`() {
        // The scratch server has no certificate, like the pipeline's.
        val demanding = PoolSettings(connectionTimeout = Duration.ofSeconds(2), sslMode = "require")
        Pools.open("scratch-ssl", cell.shared.jdbcUrl, cell.shared.coreCredential, demanding).use { pool ->
            assertThatThrownBy { pool.connection }.rootCause().hasMessageContaining("does not support SSL")
        }
        val plain = PoolSettings(connectionTimeout = Duration.ofSeconds(2), sslMode = "disable")
        Pools.open("scratch-no-ssl", cell.shared.jdbcUrl, cell.shared.coreCredential, plain).use { pool ->
            pool.connection.use { assertThat(it.isValid(2)).isTrue() }
        }
    }
}
