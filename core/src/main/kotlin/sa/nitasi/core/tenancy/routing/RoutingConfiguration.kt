package sa.nitasi.core.tenancy.routing

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import sa.nitasi.migrate.Credential
import sa.nitasi.migrate.EnvironmentCredentials
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The settings of the routing (`nitasi.tenancy.*`). The catalogue's address and the core's login
 * to it come from the environment and have no default, so a deployment with a missing setting
 * fails at start instead of connecting somewhere wrong. The tenant databases are not named here:
 * the catalogue lists them.
 */
@ConfigurationProperties("nitasi.tenancy")
internal class TenancySettings(
    /** The catalogue, as a plain JDBC address with no settings after it. */
    val catalogueUrl: String,
    val catalogueUsername: String,
    val cataloguePassword: String,
    /** How often the catalogue is read again, and the databases that are not served checked again. */
    val catalogueRefresh: Duration = Duration.ofMinutes(1),
    /** PostgreSQL's `sslmode` for every database connection. Only a developer machine and the pipeline say `disable`. */
    val databaseSslMode: String = "verify-full",
    /** The most connections that this core instance opens to one tenant database. */
    val poolMaximumSize: Int = 10,
    /** How long work waits for a connection before it is refused. */
    val connectionTimeout: Duration = Duration.ofSeconds(5),
) {
    init {
        require(catalogueUrl.startsWith("jdbc:postgresql://") && '?' !in catalogueUrl) {
            "nitasi.tenancy.catalogue-url must be a PostgreSQL address with no settings after it, such as " +
                "jdbc:postgresql://host:5432/nitasi_catalogue"
        }
        require(!catalogueRefresh.isNegative && !catalogueRefresh.isZero) { "nitasi.tenancy.catalogue-refresh must be a length of time" }
    }

    val pools: PoolSettings
        get() = PoolSettings(maximumSize = poolMaximumSize, connectionTimeout = connectionTimeout, sslMode = databaseSslMode)

    override fun toString() = "TenancySettings(catalogue=$catalogueUrl, user=$catalogueUsername)"
}

/**
 * Everything the routing keeps running: the catalogue's reader, the tenant databases' pools, and
 * the background work that reads the catalogue again and checks the databases.
 */
internal class TenantRouting(private val settings: TenancySettings, logins: CoreLogins) : AutoCloseable {

    private val log = LoggerFactory.getLogger(TenantRouting::class.java)

    // The catalogue is read a few rows at a time, so its connection may give up on a server that
    // stops answering.
    private val cataloguePool = Pools.open(
        name = "nitasi-catalogue",
        url = settings.catalogueUrl,
        login = Credential(settings.catalogueUsername, settings.cataloguePassword),
        settings = settings.pools,
        maximumSize = 2,
        socketTimeout = Duration.ofSeconds(30),
    )

    val catalogue = Catalogue(cataloguePool)
    val databases = TenantDatabases(catalogue, logins, settings.pools)

    private val background: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { work ->
        Thread(work, "nitasi-tenancy").apply { isDaemon = true }
    }

    /**
     * Reads the catalogue once before the core takes work, so that a core that starts normally is
     * ready at once. If that fails the core still starts, serves nobody, reports that it is not
     * ready, and tries again in the background.
     */
    fun start() {
        catalogue.refresh()
        val every = settings.catalogueRefresh.toMillis()
        // Two workers: a database that is slow to refuse a connection must not delay the
        // reading of the catalogue.
        background.scheduleWithFixedDelay(guarded("reading the catalogue") { refreshCatalogue() }, every, every, TimeUnit.MILLISECONDS)
        background.scheduleWithFixedDelay(guarded("checking the tenant databases") { databases.checkDatabases() }, 0, every, TimeUnit.MILLISECONDS)
    }

    /** One turn of the background work, for the tests. */
    fun refreshCatalogue() {
        catalogue.refresh()
        databases.reconcile()
    }

    /** A failure must not end the schedule: the executor drops a task that throws. */
    private fun guarded(what: String, work: () -> Unit) = Runnable {
        try {
            work()
        } catch (e: Throwable) {
            log.error("The background work of the routing failed while {}. It runs again at its next turn.", what, e)
        }
    }

    override fun close() {
        background.shutdownNow()
        databases.close()
        cataloguePool.close()
    }
}

/**
 * The health of the routing (docs/tenancy.md, "Connections that have no binding"). It reads what
 * the core already holds in memory: the last reading of the catalogue and the state of the pools.
 * It never queries a tenant database.
 *
 * - Not ready until the catalogue has been read once: such a core knows no tenant.
 * - Ready while the catalogue is down, if it was read before: the tenants already known keep
 *   working. The details say that the reading is old.
 * - Ready while one database is not served: its tenants are refused and the others are not. The
 *   details name the database and the reason.
 */
internal class TenancyHealthIndicator(private val catalogue: Catalogue, private val databases: TenantDatabases) : HealthIndicator {

    override fun health(): Health {
        val snapshot = catalogue.snapshot
        val failure = catalogue.failure
        if (snapshot == null) {
            return Health.outOfService()
                .withDetail("catalogue", failure?.let { "never read: ${it.message}" } ?: "not read yet")
                .build()
        }
        val statuses = databases.statuses()
        val details = Health.up()
            .withDetail("catalogueReadAt", snapshot.readAt.toString())
            .withDetail("tenantsListed", snapshot.tenants.size)
            .withDetail("databasesListed", snapshot.databases.size)
            .withDetail("databasesServing", statuses.count { it.serving })
        if (failure != null) details.withDetail("catalogueProblem", "not read since ${failure.at}: ${failure.message}")
        val notServed = statuses.filterNot { it.serving }
        if (notServed.isNotEmpty()) {
            details.withDetail("databasesNotServed", notServed.associate { it.database to it.problems })
        }
        return details.build()
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TenancySettings::class)
internal class RoutingConfiguration {

    /**
     * The core's own logins, found by the name that the catalogue gives. From the secrets store
     * in production (P1-30); until then, and on a developer machine and in the pipeline, from
     * `NITASI_CREDENTIAL_<NAME>_USER` and `_PASSWORD`.
     */
    @Bean
    fun coreLogins(environment: Environment): CoreLogins {
        val credentials = EnvironmentCredentials(environment::getProperty)
        return CoreLogins(credentials::named)
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    fun tenantRouting(settings: TenancySettings, logins: CoreLogins) = TenantRouting(settings, logins)

    /** The core's one `DataSource`. Every module's database work goes through it. */
    @Bean
    fun dataSource(routing: TenantRouting): DataSource = TenantRoutingDataSource(routing.databases::connectionFor)

    /** Shown as `tenancy` in the health endpoint, and part of readiness (application.yaml). */
    @Bean
    fun tenancyHealthIndicator(routing: TenantRouting): HealthIndicator = TenancyHealthIndicator(routing.catalogue, routing.databases)
}
