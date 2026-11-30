package sa.nitasi.migrate

import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.WebApplicationType
import java.sql.DriverManager

/*
 * The migration step (docs/tenancy.md, "Changing the databases").
 *
 * The running core cannot change tables and never migrates. This step brings the catalogue and
 * each tenant database to the current version, as the owner role, before a new version of the
 * core takes traffic. It runs from the same jar and image as the core: `java -jar core.jar
 * migrate`, or `./gradlew migrate` on a developer machine.
 *
 * It lives outside sa.nitasi.core so that the core's own start-up never finds it.
 */

/** Spring Boot reads the settings and sets up logging. Nothing else is configured. */
@SpringBootConfiguration(proxyBeanMethods = false)
class MigrationStepApplication

fun runMigrationStep(args: Array<String>) {
    val application = SpringApplication(MigrationStepApplication::class.java).apply {
        setWebApplicationType(WebApplicationType.NONE)
        setBannerMode(Banner.Mode.OFF)
    }
    application.run(*args).use { context ->
        val settings = MigrationSettings.from { name -> context.environment.getProperty(name) }
        migrateEverything(settings)
    }
}

/**
 * The catalogue first, then the tenant databases. If the catalogue fails, no tenant database is
 * touched.
 */
fun migrateEverything(settings: MigrationSettings) {
    CatalogueMigrations.migrate(settings)
    TenantMigrations.migrateAll(settings)
}

/**
 * Where the step finds its databases and the owner role's login.
 *
 * - `NITASI_MIGRATE_CATALOGUE_URL`: the catalogue, as a JDBC address.
 * - `NITASI_MIGRATE_DB_URLS`: the tenant databases, as JDBC addresses separated by commas. Until
 *   step 4 of P1-01, which reads them from the catalogue.
 * - `NITASI_MIGRATE_DB_USER` and `NITASI_MIGRATE_DB_PASSWORD`: the owner role. Only this step
 *   holds them; the running core never does (rule R1).
 */
class MigrationSettings(
    val catalogueUrl: String,
    val databaseUrls: List<String>,
    val user: String,
    val password: String,
) {
    override fun toString() =
        "MigrationSettings(catalogue=${describe(catalogueUrl)}, databases=${databaseUrls.map(::describe)}, user=$user)"

    companion object {
        const val CATALOGUE_URL = "NITASI_MIGRATE_CATALOGUE_URL"
        const val URLS = "NITASI_MIGRATE_DB_URLS"
        const val USER = "NITASI_MIGRATE_DB_USER"
        const val PASSWORD = "NITASI_MIGRATE_DB_PASSWORD"

        fun from(lookup: (String) -> String?): MigrationSettings {
            fun required(name: String): String =
                lookup(name)?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("$name is not set")
            val catalogue = required(CATALOGUE_URL).trim()
            val databases = parseDatabaseUrls(required(URLS))
            requirePostgreSql(CATALOGUE_URL, catalogue)
            // The two sets of migrations must never meet in one database.
            require(databases.none { describe(it) == describe(catalogue) }) {
                "$URLS names the catalogue, ${describe(catalogue)}; it is not a tenant database"
            }
            return MigrationSettings(catalogue, databases, required(USER), required(PASSWORD))
        }

        fun parseDatabaseUrls(raw: String): List<String> {
            val urls = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            require(urls.isNotEmpty()) { "$URLS names no database" }
            urls.forEach { requirePostgreSql(URLS, it) }
            require(urls.map(::describe).toSet().size == urls.size) { "$URLS names the same database twice" }
            return urls
        }

        private fun requirePostgreSql(name: String, url: String) =
            require(url.startsWith("jdbc:postgresql://")) {
                "$name holds an address that is not a PostgreSQL one: ${describe(url)}"
            }

        /** An address fit for a log: the part after `?` can hold a password, so it is dropped. */
        fun describe(url: String): String = url.substringBefore('?')
    }
}

/** The catalogue's own migrations (docs/tenancy.md, "Where data lives"). */
object CatalogueMigrations {

    const val LOCATION = "classpath:db/catalogue"

    private val log = LoggerFactory.getLogger(CatalogueMigrations::class.java)

    fun migrate(settings: MigrationSettings) {
        val name = MigrationSettings.describe(settings.catalogueUrl)
        log.info("Migrating the catalogue: {}", name)
        val applied = try {
            migrate(settings.catalogueUrl, settings.user, settings.password)
        } catch (e: Exception) {
            throw IllegalStateException("Migrating the catalogue $name failed. No tenant database was migrated.", e)
        }
        log.info("{}: {} migration(s) applied", name, applied)
    }

    /** Migrates the catalogue as the owner role. Returns how many migrations it applied. */
    fun migrate(url: String, user: String, password: String): Int =
        OwnerMigrations.migrate(url, user, password, LOCATION)
}

object TenantMigrations {

    /** The migrations that every tenant database runs, dedicated or shared. */
    const val LOCATION = "classpath:db/migration"

    private val log = LoggerFactory.getLogger(TenantMigrations::class.java)

    /**
     * Migrates the databases one at a time, in the order given. The first failure stops the
     * step: the databases before it stay migrated and keep working, as the design requires.
     */
    fun migrateAll(settings: MigrationSettings) {
        val count = settings.databaseUrls.size
        settings.databaseUrls.forEachIndexed { index, url ->
            val name = MigrationSettings.describe(url)
            log.info("Migrating database {} of {}: {}", index + 1, count, name)
            val applied = try {
                migrate(url, settings.user, settings.password)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Migrating $name failed. The ${index} database(s) before it are migrated; " +
                        "it and the ${count - index - 1} after it are not.",
                    e,
                )
            }
            log.info("{}: {} migration(s) applied", name, applied)
        }
    }

    /** Migrates one database as the owner role. Returns how many migrations it applied. */
    fun migrate(url: String, user: String, password: String): Int =
        OwnerMigrations.migrate(url, user, password, LOCATION)
}

/**
 * Runs one set of migrations as the owner role. Both sets keep their history in Flyway's usual
 * table, so the wrong set run against a database is refused before it changes anything: the
 * history there does not match it.
 */
private object OwnerMigrations {

    fun migrate(url: String, user: String, password: String, location: String): Int {
        refuseUnlessOwnerRole(url, user, password)
        return Flyway.configure()
            .dataSource(url, user, password)
            .locations(location)
            .failOnMissingLocations(true)
            .load()
            .migrate()
            .migrationsExecuted
    }

    /**
     * Rule R1: the tables must belong to a role that is not a superuser and cannot bypass
     * row-level security, or forced row-level security would not bind their owner. Migrating as
     * any other role would hand the tables to it, so the step refuses.
     */
    private fun refuseUnlessOwnerRole(url: String, user: String, password: String) {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    """
                    select r.rolsuper, r.rolbypassrls,
                           d.datdba = r.oid as owns_database
                      from pg_roles r, pg_database d
                     where r.rolname = current_user
                       and d.datname = current_database()
                    """.trimIndent(),
                ).use { row ->
                    check(row.next()) { "Cannot read the role of $user" }
                    val problems = buildList {
                        if (row.getBoolean("rolsuper")) add("is a superuser")
                        if (row.getBoolean("rolbypassrls")) add("can bypass row-level security")
                        if (!row.getBoolean("owns_database")) add("does not own the database")
                    }
                    check(problems.isEmpty()) {
                        "Refusing to migrate ${MigrationSettings.describe(url)} as $user, which " +
                            problems.joinToString(", ") + ". Migrations run as the owner role " +
                            "only (docs/tenancy.md, rule R1)."
                    }
                }
            }
        }
    }
}
