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
        val lookup = { name: String -> context.environment.getProperty(name) }
        migrateEverything(MigrationSettings.from(lookup), EnvironmentCredentials(lookup))
    }
}

/**
 * The catalogue first, then every database that it lists. If the catalogue fails, no tenant
 * database is touched. A catalogue that lists none is refused, because it is far more likely to
 * be the wrong catalogue than a cell with no customers; a new cell says so with
 * `NITASI_MIGRATE_ALLOW_NO_DATABASES=true`.
 */
fun migrateEverything(settings: MigrationSettings, credentials: CredentialSource) {
    CatalogueMigrations.migrate(settings)
    val databases = Register.databases(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword)
    check(databases.isNotEmpty() || settings.allowNoDatabases) {
        "The catalogue ${MigrationSettings.describe(settings.catalogueUrl)} lists no tenant database, so nothing " +
            "would be migrated. If this is a new cell, set ${MigrationSettings.ALLOW_NO_DATABASES}=true."
    }
    TenantMigrations.migrateAll(databases, credentials)
}

/**
 * Where the step finds the catalogue and its owner role's login. The tenant databases are not
 * named here: the catalogue lists them, each with the name of its own owner credential.
 *
 * - `NITASI_MIGRATE_CATALOGUE_URL`: the catalogue, as a JDBC address.
 * - `NITASI_MIGRATE_CATALOGUE_USER` and `NITASI_MIGRATE_CATALOGUE_PASSWORD`: the catalogue's
 *   owner role. Only this step holds it; the running core never does (rule R1).
 * - `NITASI_MIGRATE_ALLOW_NO_DATABASES`: `true` lets a catalogue with no database pass.
 */
class MigrationSettings(
    val catalogueUrl: String,
    val catalogueUser: String,
    val cataloguePassword: String,
    val allowNoDatabases: Boolean = false,
) {
    override fun toString() = "MigrationSettings(catalogue=${describe(catalogueUrl)}, user=$catalogueUser)"

    companion object {
        const val CATALOGUE_URL = "NITASI_MIGRATE_CATALOGUE_URL"
        const val CATALOGUE_USER = "NITASI_MIGRATE_CATALOGUE_USER"
        const val CATALOGUE_PASSWORD = "NITASI_MIGRATE_CATALOGUE_PASSWORD"
        const val ALLOW_NO_DATABASES = "NITASI_MIGRATE_ALLOW_NO_DATABASES"

        fun from(lookup: (String) -> String?): MigrationSettings {
            fun required(name: String): String =
                lookup(name)?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("$name is not set")
            val url = required(CATALOGUE_URL).trim()
            require(url.startsWith("jdbc:postgresql://")) {
                "$CATALOGUE_URL holds an address that is not a PostgreSQL one: ${describe(url)}"
            }
            val allow = lookup(ALLOW_NO_DATABASES)?.trim()?.lowercase()
            require(allow == null || allow in listOf("", "true", "false")) { "$ALLOW_NO_DATABASES is neither true nor false" }
            return MigrationSettings(url, required(CATALOGUE_USER), required(CATALOGUE_PASSWORD), allow == "true")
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
            migrate(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword)
        } catch (e: Exception) {
            throw IllegalStateException("Migrating the catalogue $name failed. No tenant database was migrated.", e)
        }
        log.info("{}: {} migration(s) applied", name, applied)
    }

    /** Migrates the catalogue as the owner role. Returns how many migrations it applied. */
    fun migrate(url: String, user: String, password: String): Int =
        OwnerMigrations.migrate(url, user, password, listOf(LOCATION))
}

object TenantMigrations {

    /** The migrations that every tenant database runs, dedicated or shared. */
    const val LOCATION = "classpath:db/migration"

    /** The same files, as a pattern that finds them in the jar too. */
    const val RESOURCES = "classpath*:db/migration/V*__*.sql"

    private val log = LoggerFactory.getLogger(TenantMigrations::class.java)

    /**
     * Migrates the databases one at a time, in the order given. The first failure stops the
     * step: the databases before it stay migrated and keep working, as the design requires, and
     * the ones after it are not touched.
     *
     * Each database is inspected first, unless it is new: one that breaks the rules of
     * docs/tenancy.md, such as a lock removed by hand, is not migrated. Then it is migrated,
     * inspected again, and its version is checked (see [migrateChecked]).
     */
    fun migrateAll(databases: List<RegisteredDatabase>, credentials: CredentialSource) {
        EnvironmentCredentials.requireDistinct(databases.map { it.ownerCredentialName })
        val count = databases.size
        databases.forEachIndexed { index, database ->
            log.info("Migrating database {} of {}: {}", index + 1, count, database)
            val applied = try {
                val owner = credentials.owner(database.ownerCredentialName)
                migrateChecked(database.url, owner.user, owner.password)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Migrating $database failed. The $index database(s) before it are migrated; " +
                        "it and the ${count - index - 1} after it are not. ${e.message}",
                    e,
                )
            }
            log.info("{}: {} migration(s) applied", database, applied)
        }
    }

    /**
     * Migrates one database as the owner role, with the checks around it. Returns how many
     * migrations it applied.
     *
     * - A database that already has tables is inspected first (rules of docs/tenancy.md). If it
     *   breaks any, nothing is changed in it: someone must put it right by hand first.
     * - A new database has nothing to inspect yet, so it goes straight to the migrations.
     * - Afterwards the database is inspected again, which is what proves a new migration made no
     *   table that leaks, and its version must be the one this build brings.
     */
    fun migrateChecked(url: String, user: String, password: String, locations: List<String> = listOf(LOCATION)): Int {
        val isNew = Register.withConnection(url, user, password) {
            it.queryForObject("select to_regclass('public.flyway_schema_history') is null", Boolean::class.java)!!
        }
        if (!isNew) {
            val problems = structureProblems(url, user, password)
            check(problems.isEmpty()) {
                "It was not migrated, because it breaks the rules in docs/tenancy.md. Put it right by hand, " +
                    "then run the step again:\n" + problems.joinToString("\n") { " - $it" }
            }
        }
        val applied = migrate(url, user, password, locations)
        val after = structureProblems(url, user, password)
        check(after.isEmpty()) {
            "It was migrated, and now breaks the rules in docs/tenancy.md. Do not release until it is put right:\n" +
                after.joinToString("\n") { " - $it" }
        }
        val behind = Register.withConnection(url, user, password) { SchemaVersion.problem(it) }
        check(behind == null) { "It is not at the version of this build: $behind" }
        return applied
    }

    /**
     * Migrates one database as the owner role, with nothing around it. Returns how many migrations
     * it applied. [locations] is more than the default only in tests, which add migrations that
     * plant a fault.
     */
    fun migrate(url: String, user: String, password: String, locations: List<String> = listOf(LOCATION)): Int =
        OwnerMigrations.migrate(url, user, password, locations)

    /** Every rule of docs/tenancy.md that the database breaks, read as the owner role. */
    fun structureProblems(url: String, user: String, password: String): List<String> =
        Register.withConnection(url, user, password) { TenantDatabaseStructure.findProblems(it) }
}

/**
 * Runs one set of migrations as the owner role. Both sets keep their history in Flyway's usual
 * table, so the wrong set run against a database is refused before it changes anything: the
 * history there does not match it.
 */
private object OwnerMigrations {

    fun migrate(url: String, user: String, password: String, locations: List<String>): Int {
        refuseUnlessOwnerRole(url, user, password)
        return Flyway.configure()
            .dataSource(url, user, password)
            .locations(*locations.toTypedArray())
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
