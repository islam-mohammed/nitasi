package sa.nitasi.migrate

import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/*
 * The register: the list of tenant databases in the catalogue (docs/tenancy.md, "Where data
 * lives"). The migration step takes its databases from here, so a database that is registered
 * cannot be forgotten in a release, and one that is not registered is never touched.
 */

/** One tenant database, as the catalogue lists it. Holds names only, never a secret. */
data class RegisteredDatabase(
    val id: UUID,
    val kind: String,
    val host: String,
    val port: Int,
    val name: String,
    /** The name of the credential of this database's owner role, which runs its migrations. */
    val ownerCredentialName: String,
) {
    /** A JDBC address. The catalogue allows no character in the parts that could change its meaning. */
    val url: String get() = "jdbc:postgresql://$host:$port/$name"

    /** Fit for a log and for a message. */
    override fun toString() = "$host:$port/$name ($kind)"
}

object Register {

    /**
     * Every database in the catalogue, in a fixed order. Reads as the catalogue's owner login:
     * the running core has no right to the owner credential names (catalogue V2).
     */
    fun databases(catalogueUrl: String, user: String, password: String): List<RegisteredDatabase> =
        withConnection(catalogueUrl, user, password) { it.databases() }

    fun JdbcOperations.databases(): List<RegisteredDatabase> = query(
        """
        select id, kind, host, port, database_name, owner_credential_name
          from tenant_database
         order by host, port, database_name
        """.trimIndent(),
    ) { row, _ ->
        RegisteredDatabase(
            id = row.getObject("id", UUID::class.java),
            kind = row.getString("kind"),
            host = row.getString("host"),
            port = row.getInt("port"),
            name = row.getString("database_name"),
            ownerCredentialName = row.getString("owner_credential_name"),
        )
    }

    /**
     * One connection, closed afterwards, and [work] in one transaction on it: all of it is saved,
     * or none of it. For the command that creates a tenant, which writes as the owner role.
     */
    fun <T : Any> inTransaction(url: String, user: String, password: String, work: (JdbcTemplate) -> T): T {
        val source = SingleConnectionDataSource(url, user, password, true)
        try {
            return TransactionTemplate(DataSourceTransactionManager(source)).execute { work(JdbcTemplate(source)) }!!
        } finally {
            source.destroy()
        }
    }

    /** One connection, closed afterwards. */
    fun <T> withConnection(url: String, user: String, password: String, work: (JdbcTemplate) -> T): T {
        val source = SingleConnectionDataSource(url, user, password, true)
        try {
            return work(JdbcTemplate(source))
        } finally {
            source.destroy()
        }
    }
}

/**
 * Settings read as they are written. Spring's own lookup works out `${...}` inside a value, so a
 * password that happened to hold one would be changed without a word, or quoted in full in the
 * error that says it cannot be worked out. Every secret is read through here.
 */
object RawSettings {

    /** The value of [name] from the first place that holds it, in Spring's own order, untouched. */
    fun of(environment: ConfigurableEnvironment): (String) -> String? = { name ->
        environment.propertySources.firstNotNullOfOrNull { source -> source.getProperty(name)?.toString() }
    }
}

/** A login for a database. The password never appears in a message or a log. */
class Credential(val user: String, val password: String) {
    override fun toString() = "Credential(user=$user)"
}

/** Where the step finds the secret behind a credential name. */
fun interface CredentialSource {
    fun owner(name: String): Credential
}

/**
 * Reads credentials from environment variables, as on a developer machine and in the pipeline.
 * The name `local/owner` is read from `NITASI_CREDENTIAL_LOCAL_OWNER_USER` and
 * `NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD`. Production reads them from the secrets store (P1-30)
 * through another [CredentialSource].
 */
class EnvironmentCredentials(private val lookup: (String) -> String?) : CredentialSource {

    override fun owner(name: String): Credential = named(name)

    /**
     * The credential kept under [name], whoever it is for. The running core finds its own
     * logins this way. It is never given an owner role's variables (rule R1).
     */
    fun named(name: String): Credential {
        val base = variableBase(name)
        fun required(suffix: String) = lookup(base + suffix)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("The credential \"$name\" is not available: ${base + suffix} is not set")
        return Credential(required("_USER"), required("_PASSWORD"))
    }

    companion object {
        const val PREFIX = "NITASI_CREDENTIAL_"

        fun variableBase(name: String): String = PREFIX + name.uppercase().replace(Regex("[^A-Z0-9]"), "_")

        /**
         * Two names that read the same variables would hand one database another's login, so
         * they are refused before anything is migrated.
         */
        fun requireDistinct(names: Collection<String>) {
            val clashes = names.toSet().groupBy(::variableBase).filterValues { it.size > 1 }
            require(clashes.isEmpty()) {
                "Credential names that read the same variables: " +
                    clashes.values.joinToString("; ") { it.sorted().joinToString(" and ") }
            }
        }
    }
}
