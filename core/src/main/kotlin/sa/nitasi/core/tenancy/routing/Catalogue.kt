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

/**
 * A tenant as the catalogue lists it, with the web addresses that lead to it and what its sign-in
 * page shows. The logo is not read here: at up to 256 KiB for each tenant, reading every logo
 * once a minute would cost more than it is worth.
 */
internal data class ListedTenant(
    val id: TenantId,
    val status: String,
    val databaseId: UUID,
    val addresses: List<String> = emptyList(),
    val signInPage: SignInPage = SignInPage("", "", emptyList()),
    /**
     * For each of [addresses] that has one, the address of the tenant's sign-in pages that belongs
     * to it (docs/sign-in.md). A sign-in for an address is accepted only from this one.
     */
    val signInAddresses: Map<String, String> = emptyMap(),
    /** The core's application in the tenant's instance, or null if the tenant has none and so cannot be signed in to. */
    val signInClient: SignInClient? = null,
) {
    /** Only an active tenant is served. */
    val isActive: Boolean get() = status == "active"
}

/**
 * The core's application in a tenant's Zitadel instance (docs/sign-in.md, "Setting up a tenant"):
 * its client ID, and the name under which the secrets store keeps its key. Never the key itself.
 */
internal data class SignInClient(val clientId: String, val keyName: String)

/** What the sign-in page of a tenant shows, read before anyone signs in (docs/tenancy.md, "Finding the tenant"). */
internal data class SignInPage(val displayNameAr: String, val displayNameEn: String, val languages: List<String>)

/** The catalogue as it was at one moment. Never changed once made. */
internal class CatalogueSnapshot(
    val databases: Map<UUID, ListedDatabase>,
    val tenants: Map<TenantId, ListedTenant>,
    val readAt: Instant,
) {
    /** Each web address, in lower case, and the tenant it leads to. The catalogue keeps each address once. */
    val byAddress: Map<String, ListedTenant> = tenants.values.flatMap { tenant -> tenant.addresses.map { it to tenant } }.toMap()

    /**
     * The sign-in address that belongs to a web address, or null if the address is unknown or has
     * none, and so cannot be signed in to. It comes from the address, never from a token.
     */
    fun signInAddressOf(address: String): String? = byAddress[address]?.signInAddresses?.get(address)
}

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
            // One statement, so that the databases, the tenants and their addresses are read at
            // the same moment.
            val databases = LinkedHashMap<UUID, ListedDatabase>()
            val tenants = LinkedHashMap<TenantId, ListedTenant>()
            jdbc.query(
                """
                select d.id as database_id, d.kind, d.host, d.port, d.database_name, d.credential_name,
                       t.id as tenant_id, t.status, t.display_name_ar, t.display_name_en, t.languages,
                       t.sign_in_client_id, t.sign_in_key_name,
                       coalesce((select array_agg(a.host order by a.host) from tenant_address a where a.tenant_id = t.id),
                                '{}') as addresses,
                       -- In the same order as the addresses, with null where an address has none.
                       coalesce((select array_agg(a.sign_in_host order by a.host) from tenant_address a where a.tenant_id = t.id),
                                '{}') as sign_in_addresses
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
                        val addresses = textArray(row.getArray("addresses"))
                        val signIn = nullableTextArray(row.getArray("sign_in_addresses"))
                        check(signIn.size == addresses.size) { "The catalogue gave ${addresses.size} addresses and ${signIn.size} sign-in addresses for tenant $tenant" }
                        tenants[tenant] = ListedTenant(
                            id = tenant,
                            status = row.getString("status"),
                            databaseId = database,
                            addresses = addresses,
                            signInAddresses = addresses.zip(signIn).mapNotNull { (address, signInAt) -> signInAt?.let { address to it } }.toMap(),
                            // The catalogue holds both or neither (tenant_sign_in_complete).
                            signInClient = row.getString("sign_in_client_id")?.let { client -> SignInClient(client, row.getString("sign_in_key_name")) },
                            signInPage = SignInPage(
                                displayNameAr = row.getString("display_name_ar"),
                                displayNameEn = row.getString("display_name_en"),
                                languages = textArray(row.getArray("languages")),
                            ),
                        )
                    }
                },
            )
            CatalogueSnapshot(databases, tenants, clock.instant())
        },
    )!!
}

/** A PostgreSQL text array as a list. The array is read in full here and freed, so nothing stays on the connection. */
private fun textArray(array: java.sql.Array): List<String> =
    try {
        (array.array as Array<*>).map { it as String }
    } finally {
        array.free()
    }

/** As [textArray], keeping each null where it is. */
private fun nullableTextArray(array: java.sql.Array): List<String?> =
    try {
        (array.array as Array<*>).map { it as String? }
    } finally {
        array.free()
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
