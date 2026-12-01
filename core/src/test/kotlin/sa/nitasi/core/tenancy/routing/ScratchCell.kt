package sa.nitasi.core.tenancy.routing

import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.api.MigrationVersion
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.TestDatabases
import sa.nitasi.core.asTenant
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.migrate.CatalogueMigrations
import sa.nitasi.migrate.Credential
import sa.nitasi.migrate.SchemaVersion
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A throwaway cell for the routing tests, laid out as a real one is and built by the real
 * migrations: a catalogue, a shared database with two synthetic clinics, and a dedicated database
 * with one synthetic hospital. Each database has its own owner role and its own login for the
 * core. Nothing here touches the development databases, and every name is synthetic.
 */
internal class ScratchCell(name: String) {

    val catalogue = ScratchTenantDatabase("${name}_cat", CatalogueMigrations::migrate)
    val shared = ScratchTenantDatabase("${name}_shared")
    val dedicated = ScratchTenantDatabase("${name}_ded")
    private val all = listOf(catalogue, shared, dedicated)

    private val server = URI(TestDatabases.adminUrl.removePrefix("jdbc:"))
    private val host: String = server.host
    private val port: Int = server.port.takeIf { it > 0 } ?: 5432

    lateinit var sharedId: UUID
    lateinit var dedicatedId: UUID
    lateinit var clinicA: TenantId
    lateinit var clinicB: TenantId
    lateinit var hospital: TenantId

    /** The core's logins by the name that the scratch catalogue gives them. A test may add or remove one. */
    val credentials = ConcurrentHashMap<String, Credential>()

    fun credentialName(database: ScratchTenantDatabase) = "scratch/core/${database.database}"

    /** The name that the scratch catalogue gives the owner role's login to [database]. */
    fun ownerCredentialName(database: ScratchTenantDatabase) = "scratch/owner/${database.database}"

    fun create() {
        createEmpty()
        clinicA = addTenant("clinic-a", shared, sharedId, "shared", "عيادة تجريبية أ", "Synthetic Clinic A")
        clinicB = addTenant("clinic-b", shared, sharedId, "shared", "عيادة تجريبية ب", "Synthetic Clinic B")
        hospital = addTenant("hospital-c", dedicated, dedicatedId, "dedicated", "مستشفى تجريبي ج", "Synthetic Hospital C")
    }

    /**
     * The databases and the register, with no tenant yet: for a cell whose tenants the command
     * that creates a tenant makes (`TwoTenantCell`). [clinicA], [clinicB] and [hospital] stay unset.
     */
    fun createEmpty() {
        all.forEach { it.create() }
        credentials.clear()
        listOf(shared, dedicated).forEach { credentials[credentialName(it)] = it.coreCredential }
        sharedId = register(shared, "shared")
        dedicatedId = register(dedicated, "dedicated")
    }

    fun remove() = all.forEach { it.remove() }

    private fun register(database: ScratchTenantDatabase, kind: String): UUID = registerAt(host, port, database, kind)

    /** Lists [database] in the catalogue at another address, such as a proxy in front of it. */
    fun registerAt(host: String, port: Int, database: ScratchTenantDatabase, kind: String): UUID = catalogue.asOwner {
        it.queryForObject(
            "insert into tenant_database (kind, host, port, database_name, credential_name, owner_credential_name) " +
                "values (?, ?, ?, ?, ?, ?) returning id",
            UUID::class.java,
            kind, host, port, database.database, credentialName(database), ownerCredentialName(database),
        )!!
    }

    /** Takes a database that a test listed, and its tenants, out of the catalogue again. */
    fun forget(databaseId: UUID) {
        catalogue.asOwner {
            it.update("delete from tenant where database_id = ?", databaseId)
            it.update("delete from tenant_database where id = ?", databaseId)
        }
    }

    /** The server that holds the scratch databases. */
    val serverHost: String get() = host
    val serverPort: Int get() = port

    /**
     * Adds a synthetic tenant to the catalogue, and to its database unless [inItsDatabase] is
     * false, which is how a test makes a tenant that the catalogue sends to the wrong place.
     */
    fun addTenant(
        shortName: String,
        database: ScratchTenantDatabase,
        databaseId: UUID,
        kind: String,
        arabicName: String,
        englishName: String,
        inItsDatabase: Boolean = true,
    ): TenantId {
        val id = catalogue.asOwner {
            it.queryForObject(
                "insert into tenant (short_name, status, database_id, database_kind, display_name_ar, display_name_en) " +
                    "values (?, 'active', ?, ?, ?, ?) returning id",
                UUID::class.java,
                shortName, databaseId, kind, arabicName, englishName,
            )!!
        }
        if (inItsDatabase) {
            // Forced row-level security binds the owner too: the tenant is added as itself.
            database.asOwner { owner ->
                owner.asTenant(id) { it.update("insert into tenant (id, legal_name_ar, legal_name_en) values (?, ?, ?)", id, arabicName, englishName) }
            }
        }
        return TenantId.of(id)
    }

    /** Gives [tenant] the web address [host] in the catalogue, as the command that creates a tenant will. */
    fun addAddress(host: String, tenant: TenantId) {
        catalogue.asOwner { it.update("insert into tenant_address (host, tenant_id) values (?, ?)", host, tenant.value) }
    }

    fun setStatus(tenant: TenantId, status: String) {
        catalogue.asOwner { it.update("update tenant set status = ? where id = ?", status, tenant.value) }
    }

    /** The routing over this cell, as the core builds it, with pools small enough to make tenants share connections. */
    val logins = CoreLogins { name -> credentials[name] ?: throw IllegalStateException("The credential \"$name\" is not available") }

    fun routing(
        maximumSize: Int = 4,
        logins: CoreLogins = this.logins,
        expectedVersion: MigrationVersion = SchemaVersion.expected(),
        waitForConnection: Duration = Duration.ofSeconds(10),
        checkTimeout: Duration = Duration.ofSeconds(30),
    ) = Routing(
        this, PoolSettings(maximumSize = maximumSize, connectionTimeout = waitForConnection, sslMode = "disable"), logins, expectedVersion, checkTimeout,
    )

    /** The parts of the routing, wired as `RoutingConfiguration` wires them, without the background work. */
    class Routing(
        cell: ScratchCell,
        val settings: PoolSettings,
        logins: CoreLogins,
        expectedVersion: MigrationVersion,
        checkTimeout: Duration,
    ) : AutoCloseable {

        private val cataloguePool: HikariDataSource =
            Pools.open("scratch-catalogue", cell.catalogue.jdbcUrl, cell.catalogue.coreCredential, settings, maximumSize = 2)
        val catalogue = Catalogue(cataloguePool)
        val databases = TenantDatabases(catalogue, logins, settings, expectedVersion, checkTimeout = checkTimeout)
        val dataSource = TenantRoutingDataSource(databases::connectionFor)
        val health = TenancyHealthIndicator(catalogue, databases)

        /** What module code uses: Spring's own template and transaction manager over the routing. */
        val jdbc = JdbcTemplate(dataSource)
        val transactionManager = JdbcTransactionManager(dataSource)
        val transactions = TransactionTemplate(transactionManager)

        /** One turn of the core's background work. */
        fun refresh(): Boolean = catalogue.refresh().also { databases.reconcile() }

        /** Runs [work] as a web request for [tenant] would: the tenant bound, in one transaction. */
        fun <T : Any> asTenant(tenant: TenantId, work: (JdbcTemplate) -> T): T =
            TenantBinder.bind(tenant) { transactions.execute { work(jdbc) }!! }

        override fun close() {
            databases.close()
            cataloguePool.close()
        }
    }
}
