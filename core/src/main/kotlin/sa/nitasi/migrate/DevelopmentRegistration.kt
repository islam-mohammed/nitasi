package sa.nitasi.migrate

import org.slf4j.LoggerFactory
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType

/*
 * Registers the local databases in the catalogue, for a developer machine, the pipeline and the
 * image check, which have no operator to do it. `java -jar core.jar register-development-databases`.
 *
 * It exists only until step 8 of P1-01, the command that creates a tenant and registers its
 * database. Production never sets NITASI_REGISTER_DATABASES, and the command refuses to run
 * without it. It adds rows and never changes or removes one.
 */

fun runDevelopmentRegistration(args: Array<String>) {
    val application = SpringApplication(MigrationStepApplication::class.java).apply {
        setWebApplicationType(WebApplicationType.NONE)
        setBannerMode(Banner.Mode.OFF)
    }
    application.run(*args).use { context ->
        val lookup = { name: String -> context.environment.getProperty(name) }
        DevelopmentRegistration.register(MigrationSettings.from(lookup), DevelopmentDatabases.from(lookup))
    }
}

/**
 * - `NITASI_REGISTER_DATABASES`: `kind:name` pairs separated by commas, such as
 *   `shared:nitasi_shared_01,dedicated:nitasi_dedicated_01`. Kind is `shared` or `dedicated`.
 * - `NITASI_REGISTER_DB_HOST` (default `localhost`) and `NITASI_REGISTER_DB_PORT` (default 5432).
 * - `NITASI_REGISTER_OWNER_CREDENTIAL` (default `local/owner`): the name of the owner role's
 *   credential. The core's own credential for a database is named `local/core/<name>`.
 */
class DevelopmentDatabases(
    val databases: List<Pair<String, String>>,
    val host: String,
    val port: Int,
    val ownerCredentialName: String,
) {
    companion object {
        const val DATABASES = "NITASI_REGISTER_DATABASES"

        fun from(lookup: (String) -> String?): DevelopmentDatabases {
            val raw = lookup(DATABASES)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(
                    "$DATABASES is not set. This command is for developer machines and the pipeline only.",
                )
            val databases = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
                val (kind, name) = entry.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                require(kind in listOf("shared", "dedicated")) { "$DATABASES: the kind of \"$entry\" is not shared or dedicated" }
                require(Regex("[a-z][a-z0-9_]{0,62}").matches(name)) { "$DATABASES: \"$name\" is not a database name" }
                kind to name
            }
            require(databases.isNotEmpty()) { "$DATABASES names no database" }
            require(databases.map { it.second }.toSet().size == databases.size) { "$DATABASES names a database twice" }
            return DevelopmentDatabases(
                databases,
                lookup("NITASI_REGISTER_DB_HOST")?.takeIf { it.isNotBlank() } ?: "localhost",
                lookup("NITASI_REGISTER_DB_PORT")?.takeIf { it.isNotBlank() }?.toInt() ?: 5432,
                lookup("NITASI_REGISTER_OWNER_CREDENTIAL")?.takeIf { it.isNotBlank() } ?: "local/owner",
            )
        }
    }
}

object DevelopmentRegistration {

    private val log = LoggerFactory.getLogger(DevelopmentRegistration::class.java)

    /** Migrates the catalogue, which the rows need, then adds the databases that are not there yet. */
    fun register(settings: MigrationSettings, wanted: DevelopmentDatabases) {
        CatalogueMigrations.migrate(settings)
        Register.withConnection(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword) { jdbc ->
            wanted.databases.forEach { (kind, name) ->
                val added = jdbc.update(
                    """
                    insert into tenant_database (kind, host, port, database_name, credential_name, owner_credential_name)
                    values (?, ?, ?, ?, ?, ?)
                    on conflict (host, port, database_name) do nothing
                    """.trimIndent(),
                    kind, wanted.host, wanted.port, name, "local/core/$name", wanted.ownerCredentialName,
                )
                log.info("{}:{}/{} ({}): {}", wanted.host, wanted.port, name, kind, if (added == 1) "registered" else "already registered")
            }
        }
    }
}
