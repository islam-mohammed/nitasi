package sa.nitasi.core.tenancy.routing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.health.contributor.Status
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.NoTransaction
import sa.nitasi.core.tenancy.NotThisTenantsConnection
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantNotServed.Reason
import sa.nitasi.migrate.SchemaVersion
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The routing (docs/tenancy.md, step 5 of the build order), against a scratch cell: a catalogue,
 * a shared database with two synthetic clinics and a dedicated database with one synthetic
 * hospital. Every test runs as the core's own logins, through the same `DataSource`, template
 * and transaction manager that module code will use.
 *
 * Each guard is shown at work, and each is shown to fail when the fault it guards against is
 * planted: a connection that is not cleared, a login that breaks the rules, a database that is
 * behind, a tenant that is suspended.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class RoutingIT {

    private val cell = ScratchCell("routing")
    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital

    @BeforeAll
    fun createCell() = cell.create()

    @AfterAll
    fun removeCell() = cell.remove()

    /** A routing that has read the catalogue, as a core that has started. */
    private fun started(
        maximumSize: Int = 4,
        logins: CoreLogins = cell.logins,
        expected: MigrationVersion = SchemaVersion.expected(),
        waitForConnection: Duration = Duration.ofSeconds(10),
    ): ScratchCell.Routing {
        val routing = cell.routing(maximumSize, logins, expected, waitForConnection)
        assertThat(routing.refresh()).describedAs("the catalogue is read").isTrue()
        return routing
    }

    private fun JdbcTemplate.tenantsVisible(): List<UUID> = queryForList("select id from tenant", UUID::class.java).filterNotNull()
    private fun JdbcTemplate.database(): String = queryForObject("select current_database()", String::class.java)!!
    private fun JdbcTemplate.backend(): Int = queryForObject("select pg_backend_pid()", Int::class.java)!!
    private fun JdbcTemplate.setting(name: String): String = queryForObject("select current_setting(?, true)", String::class.java, name).orEmpty()

    /** What PostgreSQL says when a tenant table is read with no tenant set: the setting was never made, or is empty again. */
    private val noTenantSet = "(?s).*(unrecognized configuration parameter \"nitasi.tenant_id\"|invalid input syntax for type uuid: \"\").*"

    private fun rootOf(failure: Throwable): Throwable = generateSequence(failure) { it.cause }.last()

    private fun refusal(work: () -> Unit): TenantNotServed {
        val failure = runCatching(work).exceptionOrNull() ?: throw AssertionError("The work was not refused")
        return generateSequence(failure) { it.cause }.filterIsInstance<TenantNotServed>().firstOrNull()
            ?: throw AssertionError("Refused, but not by the routing", failure)
    }

    // ---- The tenant chooses the database, and sees its own rows only ----

    @Test
    fun `each tenant reaches the database that holds it, and sees its own rows only`(): Unit = started().use { routing ->
        routing.asTenant(clinicA) {
            assertThat(it.database()).isEqualTo(cell.shared.database)
            assertThat(it.tenantsVisible()).containsExactly(clinicA.value)
        }
        routing.asTenant(clinicB) {
            assertThat(it.database()).isEqualTo(cell.shared.database)
            assertThat(it.tenantsVisible()).containsExactly(clinicB.value)
        }
        routing.asTenant(hospital) {
            assertThat(it.database()).isEqualTo(cell.dedicated.database)
            assertThat(it.tenantsVisible()).containsExactly(hospital.value)
        }
        // Each database is reached as its own login, never as another's.
        assertThat(routing.asTenant(clinicA) { it.queryForObject("select current_user::text", String::class.java)!! }).isEqualTo(cell.shared.login)
        assertThat(routing.asTenant(hospital) { it.queryForObject("select current_user::text", String::class.java)!! }).isEqualTo(cell.dedicated.login)
    }

    @Test
    fun `the tenant is set as the first statement of each transaction, for that transaction only`(): Unit = started(maximumSize = 1).use { routing ->
        val first = routing.asTenant(clinicA) {
            assertThat(it.setting("nitasi.tenant_id")).isEqualTo(clinicA.toString())
            it.backend()
        }
        // The same connection, now for the other clinic: it carries the new tenant, not the old.
        val second = routing.asTenant(clinicB) {
            assertThat(it.setting("nitasi.tenant_id")).isEqualTo(clinicB.toString())
            assertThat(it.tenantsVisible()).containsExactly(clinicB.value)
            it.backend()
        }
        assertThat(second).describedAs("one connection served both clinics").isEqualTo(first)
    }

    @Test
    fun `a second transaction on one connection sets the tenant again, and a savepoint keeps it`(): Unit = started().use { routing ->
        TenantBinder.bind(clinicA) {
            routing.dataSource.connection.use { connection ->
                connection.autoCommit = false
                assertThat(connection.tenants()).containsExactly(clinicA.value)
                connection.commit()
                // PostgreSQL forgot the tenant with the transaction (rule R7). Asked past the
                // routing, which would set it again, the connection carries none.
                val carried = connection.metaData.connection.createStatement().use { statement ->
                    statement.executeQuery("select coalesce(current_setting('nitasi.tenant_id', true), '')").use {
                        it.next()
                        it.getString(1)
                    }
                }
                assertThat(carried).describedAs("the tenant after the transaction ended").isEmpty()
                connection.rollback()
                // The next statement through the routing sets it again.
                assertThat(connection.tenants()).containsExactly(clinicA.value)
                val savepoint = connection.setSavepoint()
                connection.createStatement().use { it.execute("select set_config('nitasi.tenant_id', '', true)") }
                connection.rollback(savepoint)
                assertThat(connection.tenants()).containsExactly(clinicA.value)
                connection.rollback()
            }
        }
    }

    @Test
    fun `a read-only transaction and a stricter isolation level work, and do not stay on the connection`(): Unit = started(maximumSize = 1).use { routing ->
        val careful = TransactionTemplate(routing.transactionManager).apply {
            isReadOnly = true
            isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE
        }
        TenantBinder.bind(clinicA) {
            careful.execute {
                assertThat(routing.jdbc.tenantsVisible()).containsExactly(clinicA.value)
                assertThat(routing.jdbc.queryForObject("show transaction_isolation", String::class.java)).isEqualTo("serializable")
                assertThat(routing.jdbc.queryForObject("show transaction_read_only", String::class.java)).isEqualTo("on")
            }
            assertThatThrownBy { careful.execute { routing.jdbc.addEvent(clinicA, "read-only") } }
                .rootCause().hasMessageContaining("read-only transaction")
        }
        // The same connection, for the other clinic: an ordinary transaction again.
        routing.asTenant(clinicB) {
            assertThat(it.queryForObject("show transaction_isolation", String::class.java)).isEqualTo("read committed")
            assertThat(it.queryForObject("show transaction_read_only", String::class.java)).isEqualTo("off")
            assertThat(it.addEvent(clinicB, "after-read-only")).isEqualTo(1)
        }
    }

    @Test
    fun `a transaction inside another takes a second connection, for the same tenant`(): Unit = started().use { routing ->
        val inner = TransactionTemplate(routing.transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
        routing.asTenant(clinicA) { jdbc ->
            val outer = jdbc.backend()
            val (second, seen) = inner.execute { jdbc.backend() to jdbc.tenantsVisible() }!!

            assertThat(second).describedAs("a connection of its own").isNotEqualTo(outer)
            assertThat(seen).containsExactly(clinicA.value)
            // The outer transaction goes on, on its own connection, with its tenant.
            assertThat(jdbc.backend()).isEqualTo(outer)
            assertThat(jdbc.tenantsVisible()).containsExactly(clinicA.value)
        }
    }

    private fun Connection.tenants(): List<UUID> = createStatement().use { statement ->
        statement.executeQuery("select id from tenant").use { rows ->
            buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
        }
    }

    // ---- No tenant, no connection ----

    @Test
    fun `with no tenant bound there is no connection`(): Unit = started().use { routing ->
        assertThatThrownBy { routing.transactions.execute { routing.jdbc.tenantsVisible() } }
            .rootCause().isInstanceOf(NoTenantBound::class.java)
        assertThatThrownBy { routing.jdbc.tenantsVisible() }.rootCause().isInstanceOf(NoTenantBound::class.java)
        assertThatThrownBy { routing.dataSource.connection }.isInstanceOf(NoTenantBound::class.java)
        // Refused before any database was touched: no pool was even made.
        assertThat(routing.databases.statuses()).isEmpty()
    }

    @Test
    fun `work handed to another thread has no tenant, so no connection`(): Unit = started().use { routing ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            TenantBinder.bind(clinicA) {
                var onThread: Throwable? = null
                Thread { onThread = runCatching { routing.transactions.execute { routing.jdbc.tenantsVisible() } }.exceptionOrNull() }
                    .apply { start(); join() }
                val onPool = runCatching { pool.submit(Callable { routing.transactions.execute { routing.jdbc.tenantsVisible() } }).get() }.exceptionOrNull()

                assertThat(rootOf(onThread!!)).isInstanceOf(NoTenantBound::class.java)
                assertThat(rootOf(onPool!!)).isInstanceOf(NoTenantBound::class.java)
                // The thread that holds the binding still works.
                assertThat(routing.transactions.execute { routing.jdbc.tenantsVisible() }).containsExactly(clinicA.value)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `outside a transaction there is no statement, and PostgreSQL refuses whoever passes by`(): Unit = started().use { routing ->
        TenantBinder.bind(clinicA) {
            assertThatThrownBy { routing.jdbc.tenantsVisible() }.isInstanceOf(NoTransaction::class.java)
            // Code that reaches past the routing to the driver's own connection finds no tenant
            // there, so row-level security refuses it.
            routing.dataSource.connection.use { connection ->
                assertThatThrownBy { connection.metaData.connection.createStatement().use { it.executeQuery("select id from tenant") } }
                    .hasMessageMatching(noTenantSet)
            }
        }
    }

    @Test
    fun `a connection serves only while its own tenant is bound`(): Unit = started().use { routing ->
        val kept = TenantBinder.bind(clinicA) { routing.dataSource.connection.also { it.autoCommit = false } }
        try {
            // Its work has ended: nothing is bound.
            assertThatThrownBy { kept.createStatement() }.isInstanceOf(NotThisTenantsConnection::class.java)
            // Another clinic's work must not use it.
            TenantBinder.bind(clinicB) {
                assertThatThrownBy { kept.prepareStatement("select id from tenant") }.isInstanceOf(NotThisTenantsConnection::class.java)
            }
            // Nor another thread.
            var onThread: Throwable? = null
            Thread { onThread = runCatching { kept.createStatement() }.exceptionOrNull() }.apply { start(); join() }
            assertThat(onThread).isInstanceOf(NotThisTenantsConnection::class.java)
        } finally {
            kept.close()
        }
    }

    @Test
    fun `a transaction left open by one tenant's work cannot be used by another's`(): Unit = started().use { routing ->
        // A fault in the calling code: the transaction outlives the binding it began under.
        val left = TenantBinder.bind(clinicA) { routing.transactionManager.getTransaction(DefaultTransactionDefinition()) }
        try {
            TenantBinder.bind(clinicB) {
                assertThatThrownBy { routing.jdbc.tenantsVisible() }.isInstanceOf(NotThisTenantsConnection::class.java)
            }
        } finally {
            routing.transactionManager.rollback(left)
        }
    }

    // ---- Each connection is cleared before another tenant uses it ----

    /** What one tenant's work can leave on a connection after its transaction ended. */
    private val leftBehind = listOf(
        "declare kept_cursor cursor with hold for select id from tenant",
        "prepare kept_statement as select id from tenant",
        "select pg_advisory_lock(4242)",
        "set search_path = pg_catalog",
    )

    @Test
    fun `without clearing, a connection gives one tenant's rows to the next`() {
        // What PostgreSQL does when nothing clears the connection: the fault that the routing guards against.
        val settings = PoolSettings(maximumSize = 1, sslMode = "disable")
        Pools.open("scratch-uncleared", cell.shared.jdbcUrl, cell.shared.coreCredential, settings).use { pool ->
            pool.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use {
                    it.execute("select set_config('nitasi.tenant_id', '$clinicA', true)")
                    it.execute("declare kept_cursor cursor with hold for select id from tenant")
                    // Set for the session, which rule R7 forbids.
                    it.execute("select set_config('nitasi.tenant_id', '$clinicA', false)")
                }
                connection.commit()
            }
            pool.connection.use { connection ->
                // No transaction and no tenant: the setting left behind answers.
                assertThat(connection.tenants()).describedAs("with no tenant set at all").containsExactly(clinicA.value)
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.execute("select set_config('nitasi.tenant_id', '$clinicB', true)")
                    val leaked = statement.executeQuery("fetch all from kept_cursor").use { rows ->
                        buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
                    }
                    assertThat(leaked).describedAs("clinic B reads clinic A's rows from the cursor").containsExactly(clinicA.value)
                }
                connection.rollback()
            }
        }
    }

    @Test
    fun `a connection is cleared before another tenant uses it`(): Unit = started(maximumSize = 1).use { routing ->
        val first = routing.asTenant(clinicA) { jdbc ->
            leftBehind.forEach { jdbc.execute(it) }
            jdbc.queryForObject("select set_config('nitasi.tenant_id', ?, false)", String::class.java, clinicA.toString())
            jdbc.backend()
        }

        // Each question in a transaction of its own, because a refused statement ends its transaction.
        assertThat(routing.asTenant(clinicB) { it.backend() }).describedAs("the same connection").isEqualTo(first)
        assertThatThrownBy { routing.asTenant(clinicB) { it.queryForList("fetch all from kept_cursor") } }
            .rootCause().hasMessageContaining("cursor \"kept_cursor\" does not exist")
        assertThatThrownBy { routing.asTenant(clinicB) { it.queryForList("execute kept_statement") } }
            .rootCause().hasMessageContaining("prepared statement \"kept_statement\" does not exist")
        routing.asTenant(clinicB) {
            assertThat(it.queryForObject("select count(*) from pg_locks where locktype = 'advisory' and pid = pg_backend_pid()", Int::class.java)).isZero()
            assertThat(it.queryForObject("show search_path", String::class.java)).isEqualTo("\"\$user\", public")
            assertThat(it.setting("nitasi.tenant_id")).isEqualTo(clinicB.toString())
            assertThat(it.tenantsVisible()).containsExactly(clinicB.value)
        }
        // And the session setting is gone for whoever passes by the routing.
        TenantBinder.bind(clinicB) {
            routing.dataSource.connection.use { connection ->
                assertThatThrownBy { connection.metaData.connection.createStatement().use { it.executeQuery("select id from tenant") } }
                    .hasMessageMatching(noTenantSet)
            }
        }
    }

    @Test
    fun `the driver keeps working on a connection that is cleared again and again`(): Unit = started(maximumSize = 1).use { routing ->
        // The driver prepares a statement on the server once it has run a few times, and
        // clearing removes it there. It must notice, and must keep its own settings.
        val names = (1..12).map {
            routing.asTenant(clinicA) { jdbc ->
                assertThat(jdbc.queryForObject("show application_name", String::class.java)).isEqualTo("nitasi-core")
                jdbc.queryForObject("select legal_name_en from tenant where id = ?", String::class.java, clinicA.value)!!
            }
        }
        assertThat(names).containsOnly("Synthetic Clinic A")

        val uncleared = Pools.open("scratch-settings", cell.shared.jdbcUrl, cell.shared.coreCredential, routing.settings).use { pool ->
            JdbcTemplate(pool).queryForObject("show extra_float_digits", String::class.java)
        }
        assertThat(routing.asTenant(clinicA) { it.queryForObject("show extra_float_digits", String::class.java)!! })
            .describedAs("the driver's number format survives the clearing").isEqualTo(uncleared)
    }

    // ---- Only a tenant that the catalogue lists as active is served ----

    @Test
    fun `an unknown tenant gets no connection`(): Unit = started().use { routing ->
        val stranger = TenantId.of(cell.catalogue.asOwner { it.queryForObject("select uuidv7()", UUID::class.java)!! })

        assertThat(refusal { routing.asTenant(stranger) { it.tenantsVisible() } }.reason).isEqualTo(Reason.UNKNOWN_TENANT)
        assertThat(routing.databases.statuses()).describedAs("no database was touched").isEmpty()
    }

    @Test
    fun `a tenant that is not active gets no connection, from the next reading of the catalogue on`(): Unit = started().use { routing ->
        try {
            listOf("suspended", "closed", "setting_up").forEach { status ->
                cell.setStatus(clinicA, status)
                routing.refresh()

                val refused = refusal { routing.asTenant(clinicA) { it.tenantsVisible() } }
                assertThat(refused.reason).describedAs(status).isEqualTo(Reason.TENANT_NOT_ACTIVE)
                // The other clinic in the same database is unaffected.
                assertThat(routing.asTenant(clinicB) { it.tenantsVisible() }).containsExactly(clinicB.value)
            }

            cell.setStatus(clinicA, "active")
            // Until the catalogue is read again, the core acts on what it last read.
            assertThat(refusal { routing.asTenant(clinicA) { it.tenantsVisible() } }.reason).isEqualTo(Reason.TENANT_NOT_ACTIVE)
            routing.refresh()
            assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)
        } finally {
            cell.setStatus(clinicA, "active")
        }
    }

    @Test
    fun `a new tenant is served after the next reading of the catalogue`(): Unit = started().use { routing ->
        val name = "clinic-new-${System.nanoTime()}"
        val added = cell.addTenant(name, cell.shared, cell.sharedId, "shared", "عيادة تجريبية جديدة", "Synthetic New Clinic")

        assertThat(refusal { routing.asTenant(added) { it.tenantsVisible() } }.reason).isEqualTo(Reason.UNKNOWN_TENANT)
        routing.refresh()
        assertThat(routing.asTenant(added) { it.tenantsVisible() }).containsExactly(added.value)
    }

    @Test
    fun `a tenant that the catalogue sends to a database that does not hold it reads nothing and writes nothing`(): Unit = started().use { routing ->
        // A routing mistake, planted: the catalogue says this tenant lives in the shared database, which has no row for it.
        val stray = cell.addTenant("stray-${System.nanoTime()}", cell.shared, cell.sharedId, "shared", "ضال تجريبي", "Synthetic Stray", inItsDatabase = false)
        routing.refresh()

        routing.asTenant(stray) {
            assertThat(it.tenantsVisible()).isEmpty()
            assertThat(it.queryForObject("select count(*) from outbox_event", Int::class.java)).isZero()
        }
        assertThatThrownBy { routing.asTenant(stray) { it.addEvent(stray, "stray") } }
            .rootCause().hasMessageContaining("violates foreign key constraint")
    }

    private fun JdbcTemplate.addEvent(tenant: TenantId, aggregate: String): Int = update(
        "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) " +
            "values (?, 'synthetic', ?, 'synthetic.happened', '{}'::jsonb)",
        tenant.value, aggregate,
    )

    // ---- The catalogue ----

    @Test
    fun `a core that has not read the catalogue serves nobody and is not ready`(): Unit = cell.routing().use { routing ->
        assertThat(refusal { routing.asTenant(clinicA) { it.tenantsVisible() } }.reason).isEqualTo(Reason.CATALOGUE_NOT_READ)
        assertThat(routing.health.health().status).isEqualTo(Status.OUT_OF_SERVICE)

        routing.refresh()

        assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)
        assertThat(routing.health.health().status).isEqualTo(Status.UP)
    }

    @Test
    fun `while the catalogue is down, the tenants already known keep working`(): Unit = started().use { routing ->
        val login = cell.catalogue.login
        try {
            cell.catalogue.asAdmin {
                it.execute("alter role $login nologin")
                it.queryForList("select pg_terminate_backend(pid) from pg_stat_activity where usename = '$login'")
            }

            assertThat(routing.refresh()).describedAs("the catalogue cannot be read").isFalse()

            assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)
            assertThat(routing.asTenant(hospital) { it.tenantsVisible() }).containsExactly(hospital.value)
            val health = routing.health.health()
            assertThat(health.status).describedAs("still ready").isEqualTo(Status.UP)
            assertThat(health.details["catalogueProblem"].toString()).contains("not read since")

            // A core that starts now has nothing to go on.
            cell.routing().use { late ->
                assertThat(late.refresh()).isFalse()
                assertThat(refusal { late.asTenant(clinicA) { it.tenantsVisible() } }.reason).isEqualTo(Reason.CATALOGUE_NOT_READ)
                assertThat(late.health.health().status).isEqualTo(Status.OUT_OF_SERVICE)
                assertThat(late.health.health().details["catalogue"].toString()).startsWith("never read")
            }
        } finally {
            cell.catalogue.asAdmin { it.execute("alter role $login login") }
        }
        assertThat(routing.refresh()).describedAs("the catalogue is back").isTrue()
        assertThat(routing.health.health().details).doesNotContainKey("catalogueProblem")
    }

    @Test
    fun `the core's login to the catalogue is held to the role rules before anything is read`() {
        val login = cell.catalogue.login
        try {
            cell.catalogue.asAdmin { it.execute("alter role $login set search_path = pg_catalog") }
            cell.routing().use { routing ->
                assertThat(routing.refresh()).isFalse()
                assertThat(routing.catalogue.snapshot).isNull()
                assertThat(routing.catalogue.failure!!.message).contains("breaks the rules in docs/tenancy.md").contains("R5").contains("search_path")

                cell.catalogue.asAdmin { it.execute("alter role $login reset search_path") }
                assertThat(routing.refresh()).describedAs("after the fault is removed").isTrue()
                assertThat(routing.catalogue.snapshot!!.tenants).containsKeys(clinicA, clinicB, hospital)
            }
        } finally {
            cell.catalogue.asAdmin { it.execute("alter role $login reset search_path") }
        }
    }

    @Test
    fun `a database that the catalogue lists under another credential gets a new pool and a new check`() {
        val checks = AtomicInteger()
        val logins = CoreLogins { name -> checks.incrementAndGet(); cell.credentials.getValue(name) }
        val renamed = "scratch/core/renamed"
        cell.credentials[renamed] = cell.shared.coreCredential
        try {
            started(logins = logins).use { routing ->
                val before = routing.asTenant(clinicA) { it.backend() }
                assertThat(checks.get()).isEqualTo(1)

                cell.catalogue.asOwner { it.update("update tenant_database set credential_name = ? where id = ?", renamed, cell.sharedId) }
                routing.refresh()

                val after = routing.asTenant(clinicA) { it.backend() }
                assertThat(checks.get()).describedAs("checked again as on a first connection").isEqualTo(2)
                assertThat(after).describedAs("the old pool's connection is gone").isNotEqualTo(before)
                assertThat(eventually { cell.shared.asAdmin { it.queryForObject("select count(*) from pg_stat_activity where pid = $before", Int::class.java) } == 0 }).isTrue()
            }
        } finally {
            cell.catalogue.asOwner { it.update("update tenant_database set credential_name = ? where id = ?", cell.credentialName(cell.shared), cell.sharedId) }
            cell.credentials.remove(renamed)
        }
    }

    // ---- The check of each database when the core first connects (rule R6) ----

    private class Fault(val name: String, val plant: String, val remove: String, val expected: String)

    private fun loginFaults(database: ScratchTenantDatabase): List<Fault> {
        val login = database.login
        return listOf(
            Fault("a tenant is preset on the login", "alter role $login set nitasi.tenant_id = '$clinicA'", "alter role $login reset nitasi.tenant_id", "R5"),
            Fault("the login is a superuser", "alter role $login superuser", "alter role $login nosuperuser", "superuser"),
            Fault("the login bypasses row-level security", "alter role $login bypassrls", "alter role $login nobypassrls", "bypasses row-level security"),
            Fault("the login is a member of the owner role", "grant ${database.owner} to $login", "revoke ${database.owner} from $login", "a member of a role other than the core's group"),
            Fault(
                "the login may connect to another database",
                "grant connect on database ${cell.dedicated.database} to $login",
                "revoke connect on database ${cell.dedicated.database} from $login",
                "R4: the role may connect to other databases",
            ),
            Fault(
                "foreign keys are switched off for the database",
                "alter database ${database.database} set session_replication_role = replica",
                "alter database ${database.database} reset session_replication_role",
                "R5",
            ),
        )
    }

    @TestFactory
    fun `a database whose login breaks the rules is not served, and the others are`(): List<DynamicTest> =
        loginFaults(cell.shared).map { fault ->
            DynamicTest.dynamicTest(fault.name) {
                cell.shared.asAdmin { it.execute(fault.plant) }
                try {
                    started().use { routing ->
                        listOf(clinicA, clinicB).forEach { clinic ->
                            val refused = refusal { routing.asTenant(clinic) { it.tenantsVisible() } }
                            assertThat(refused.reason).isEqualTo(Reason.DATABASE_REFUSED)
                            assertThat(refused.message).contains(cell.shared.database).contains(fault.expected)
                        }
                        // The hospital in its own database is unaffected.
                        assertThat(routing.asTenant(hospital) { it.tenantsVisible() }).containsExactly(hospital.value)
                        // No connection to the refused database stays open.
                        assertThat(eventually { connectionsOf(cell.shared) == 0 }).describedAs("connections left open").isTrue()
                        val status = routing.databases.statuses().single { cell.shared.database in it.database }
                        assertThat(status.serving).isFalse()
                        assertThat(routing.health.health().status).describedAs("one database does not make the core unready").isEqualTo(Status.UP)
                        assertThat(routing.health.health().details["databasesNotServed"].toString()).contains(cell.shared.database)

                        // Put right, it is served again at the next background check, with no restart.
                        cell.shared.asAdmin { it.execute(fault.remove) }
                        assertThat(refusal { routing.asTenant(clinicA) { it.tenantsVisible() } }.reason)
                            .describedAs("until it is checked again").isEqualTo(Reason.DATABASE_REFUSED)
                        routing.databases.checkDatabases()
                        assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)
                        assertThat(routing.health.health().details).doesNotContainKey("databasesNotServed")
                    }
                } finally {
                    cell.shared.asAdmin { it.execute(fault.remove) }
                }
            }
        }

    /** Asks until the answer is yes, for five seconds at most. */
    private fun eventually(condition: () -> Boolean): Boolean {
        repeat(50) { if (condition()) return true else Thread.sleep(100) }
        return condition()
    }

    private fun connectionsOf(database: ScratchTenantDatabase): Int = database.asAdmin {
        it.queryForObject("select count(*) from pg_stat_activity where usename = '${database.login}'", Int::class.java)!!
    }

    @Test
    fun `a database that is behind this build is not served, and the others are`() {
        // As if this build brought a migration that no database has yet.
        started(expected = MigrationVersion.fromVersion("9999")).use { routing ->
            val refused = refusal { routing.asTenant(hospital) { it.tenantsVisible() } }
            assertThat(refused.reason).isEqualTo(Reason.DATABASE_REFUSED)
            assertThat(refused.message).contains("version: it is at version").contains("this build needs 9999")
        }

        val newest = "installed_rank = (select max(installed_rank) from flyway_schema_history)"
        cell.dedicated.asOwner { it.update("update flyway_schema_history set success = false where $newest") }
        try {
            started().use { routing ->
                val refused = refusal { routing.asTenant(hospital) { it.tenantsVisible() } }
                assertThat(refused.reason).isEqualTo(Reason.DATABASE_REFUSED)
                assertThat(refused.message).contains("failed there")
                assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)

                cell.dedicated.asOwner { it.update("update flyway_schema_history set success = true where $newest") }
                routing.databases.checkDatabases()
                assertThat(routing.asTenant(hospital) { it.tenantsVisible() }).containsExactly(hospital.value)
            }
        } finally {
            cell.dedicated.asOwner { it.update("update flyway_schema_history set success = true where $newest") }
        }
    }

    @Test
    fun `a database that cannot be reached is not served, the others are, and it is served again once it is back`() {
        val login = cell.dedicated.login
        cell.dedicated.asAdmin { it.execute("alter role $login nologin") }
        try {
            started(waitForConnection = Duration.ofSeconds(2)).use { routing ->
                val refused = refusal { routing.asTenant(hospital) { it.tenantsVisible() } }
                assertThat(refused.reason).isEqualTo(Reason.DATABASE_UNREACHABLE)
                assertThat(refused.message).contains(cell.dedicated.database).contains("not permitted to log in")
                assertThat(routing.asTenant(clinicA) { it.tenantsVisible() }).containsExactly(clinicA.value)

                cell.dedicated.asAdmin { it.execute("alter role $login login") }
                routing.databases.checkDatabases()
                assertThat(routing.asTenant(hospital) { it.tenantsVisible() }).containsExactly(hospital.value)
            }
        } finally {
            cell.dedicated.asAdmin { it.execute("alter role $login login") }
        }
    }

    @Test
    fun `a database whose credential the core was not given is not served, and no password is shown`() {
        val missing = cell.credentialName(cell.dedicated)
        val kept = cell.credentials.remove(missing)!!
        try {
            started().use { routing ->
                val refused = refusal { routing.asTenant(hospital) { it.tenantsVisible() } }
                assertThat(refused.reason).isEqualTo(Reason.DATABASE_UNREACHABLE)
                assertThat(refused.message).contains("The credential \"$missing\" is not available")
                assertThat(routing.asTenant(clinicB) { it.tenantsVisible() }).containsExactly(clinicB.value)
                assertThat(routing.health.health().toString()).doesNotContain(kept.password)
            }
        } finally {
            cell.credentials[missing] = kept
        }
    }

    @Test
    fun `the background check finds a fault before any tenant's work meets it`() {
        cell.shared.asAdmin { it.execute("alter role ${cell.shared.login} bypassrls") }
        try {
            started().use { routing ->
                routing.databases.checkDatabases()

                val statuses = routing.databases.statuses()
                assertThat(statuses).hasSize(2)
                assertThat(statuses.single { cell.shared.database in it.database }.problems).anySatisfy { assertThat(it).contains("bypasses row-level security") }
                assertThat(statuses.single { cell.dedicated.database in it.database }.serving).isTrue()
            }
        } finally {
            cell.shared.asAdmin { it.execute("alter role ${cell.shared.login} nobypassrls") }
        }
    }

    @Test
    fun `many requests that arrive together for a new database run its check once`() {
        val checks = AtomicInteger()
        val logins = CoreLogins { name -> checks.incrementAndGet(); cell.credentials.getValue(name) }
        started(maximumSize = 8, logins = logins).use { routing ->
            val together = CountDownLatch(1)
            val workers = Executors.newFixedThreadPool(16)
            try {
                val results = (1..16).map {
                    workers.submit(Callable { together.await(); routing.asTenant(clinicA) { jdbc -> jdbc.tenantsVisible() } })
                }
                together.countDown()
                results.forEach { assertThat(it.get(30, TimeUnit.SECONDS)).containsExactly(clinicA.value) }
            } finally {
                workers.shutdownNow()
            }
            assertThat(checks.get()).isEqualTo(1)
        }
    }

    // ---- Many tenants at once ----

    @Test
    fun `many requests at once for different tenants each see only their own rows`(): Unit = started(maximumSize = 3).use { routing ->
        val tenants = listOf(clinicA, clinicB, hospital)
        val databaseOf = mapOf(clinicA to cell.shared.database, clinicB to cell.shared.database, hospital to cell.dedicated.database)
        val run = "many-${System.nanoTime()}"
        val rounds = 40
        // Virtual threads, as the core's web requests run on.
        val requests = Executors.newVirtualThreadPerTaskExecutor()
        try {
            val results = (0 until 24).map { worker ->
                requests.submit(Callable {
                    (0 until rounds).map { round ->
                        val tenant = tenants[(worker + round) % tenants.size]
                        routing.asTenant(tenant) { jdbc ->
                            jdbc.addEvent(tenant, run)
                            val seen = jdbc.tenantsVisible() + jdbc.queryForList("select distinct tenant_id from outbox_event", UUID::class.java) +
                                UUID.fromString(jdbc.setting("nitasi.tenant_id"))
                            Triple(tenant, seen.toSet(), jdbc.database())
                        }
                    }
                })
            }
            results.flatMap { it.get(120, TimeUnit.SECONDS) }.forEach { (tenant, seen, database) ->
                assertThat(seen).describedAs("what a request for $tenant saw").containsExactly(tenant.value)
                assertThat(database).isEqualTo(databaseOf[tenant])
            }
        } finally {
            requests.shutdownNow()
        }
        // Every event went to its own tenant and to nobody else: 24 workers, 40 rounds, three tenants in turn.
        tenants.forEach { tenant ->
            val own = routing.asTenant(tenant) { it.queryForObject("select count(*) from outbox_event where aggregate_id = ?", Int::class.java, run)!! }
            assertThat(own).describedAs("events of $tenant").isEqualTo(24 * rounds / tenants.size)
        }
    }
}
