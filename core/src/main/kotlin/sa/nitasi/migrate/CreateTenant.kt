package sa.nitasi.migrate

import org.slf4j.LoggerFactory
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

/*
 * The command that creates a tenant (docs/tenancy.md, "Creating a tenant"), step 8 of P1-01.
 * `java -jar core.jar create-tenant --short-name=demo-clinic ...`, from the same image as the
 * core and the migration step, as the owner role. The running core never creates a tenant.
 *
 * It lives outside sa.nitasi.core, like the migration step, so that the core's own start-up never
 * finds it, and so that nothing in the core can call it.
 */

fun runCreateTenant(args: Array<String>) {
    val options = CommandOptions.parse(args, CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED)
    withSettings(args) { lookup ->
        val creation = TenantCreation.from(lookup)
        creation.create(CreateTenantOptions.request(options))
    }
}

/**
 * `java -jar core.jar create-development-tenants`: three synthetic tenants for a developer
 * machine and the pipeline, as the design lists them: two clinics in a shared database and one
 * hospital in a dedicated one. Like the registration of the development databases it refuses to
 * run unless `NITASI_REGISTER_DATABASES` names the databases, which production never sets, and it
 * skips a tenant that already exists.
 */
fun runCreateDevelopmentTenants(args: Array<String>) {
    withSettings(args) { lookup ->
        DevelopmentTenants.create(TenantCreation.from(lookup), DevelopmentDatabases.from(lookup))
    }
}

private fun withSettings(args: Array<String>, work: (lookup: (String) -> String?) -> Unit) {
    val application = SpringApplication(MigrationStepApplication::class.java).apply {
        setWebApplicationType(WebApplicationType.NONE)
        setBannerMode(Banner.Mode.OFF)
    }
    application.run(*args).use { context -> work(RawSettings.of(context.environment)) }
}

/** `--name=value` options. A word that is not an option, or one given twice, is an error: this command writes to the catalogue. */
object CommandOptions {

    fun parse(args: Array<String>, single: Set<String>, repeated: Set<String>): Map<String, List<String>> {
        val found = LinkedHashMap<String, MutableList<String>>()
        args.forEach { arg ->
            require(arg.startsWith("--") && '=' in arg) { "\"$arg\" is not an option. Options are written --name=value" }
            val name = arg.removePrefix("--").substringBefore('=')
            val value = arg.substringAfter('=')
            require(name in single || name in repeated) {
                "Unknown option --$name. The options are: " + (single + repeated).sorted().joinToString(", ") { "--$it" }
            }
            val values = found.getOrPut(name) { mutableListOf() }
            require(values.isEmpty() || name in repeated) { "--$name is given twice" }
            values += value
        }
        return found
    }
}

object CreateTenantOptions {
    val SINGLE = setOf(
        "short-name", "name-ar", "name-en", "database", "languages", "legal-name-ar", "legal-name-en",
        "facility-code", "facility-name-ar", "facility-name-en", "time-zone",
    )
    val REPEATED = setOf("domain")

    fun request(options: Map<String, List<String>>): NewTenant {
        fun one(name: String): String? = options[name]?.single()
        fun required(name: String): String = one(name) ?: throw IllegalArgumentException("--$name is required")
        val nameAr = required("name-ar")
        val nameEn = required("name-en")
        return NewTenant(
            shortName = required("short-name"),
            nameAr = nameAr,
            nameEn = nameEn,
            database = required("database"),
            languages = one("languages")?.split(',')?.map { it.trim() } ?: listOf("ar", "en"),
            ownDomains = options["domain"].orEmpty(),
            legalNameAr = one("legal-name-ar") ?: nameAr,
            legalNameEn = one("legal-name-en") ?: nameEn,
            firstFacility = FirstFacility(
                code = required("facility-code"),
                nameAr = required("facility-name-ar"),
                nameEn = required("facility-name-en"),
                timeZone = one("time-zone") ?: "Asia/Riyadh",
            ),
        )
    }
}

/**
 * What the customer chooses at setup (docs/tenancy.md, "What is fixed and what each customer
 * chooses") and the facts the tenant needs to exist. The database is one that is already
 * registered in the catalogue: making a database and its logins belongs to the hosting (P1-29),
 * and decides whether the tenant is dedicated or shared, and on which server.
 */
class NewTenant(
    /** The part of the Nitasi address before the domain, such as `demo-clinic`. */
    val shortName: String,
    val nameAr: String,
    val nameEn: String,
    /** The name of a registered database, such as `nitasi_shared_01`. */
    val database: String,
    /** The languages of the sign-in page; the first is its default. */
    val languages: List<String> = listOf("ar", "en"),
    /** The customer's own domains, besides the Nitasi address. */
    val ownDomains: List<String> = emptyList(),
    val legalNameAr: String = nameAr,
    val legalNameEn: String = nameEn,
    /** Every tenant has at least one facility, and this is it. */
    val firstFacility: FirstFacility,
)

class FirstFacility(val code: String, val nameAr: String, val nameEn: String, val timeZone: String = "Asia/Riyadh")

class CreatedTenant(
    val id: UUID,
    val addresses: List<String>,
    val database: String,
    val facilityId: UUID,
    /** Each of [addresses] and the address of the tenant's sign-in pages that belongs to it. */
    val signInAddresses: Map<String, String> = emptyMap(),
)

/**
 * Where the staff of each web address sign in (docs/sign-in.md, "The sign-in address"). Each tenant
 * has its own Zitadel instance, and each of its addresses its own sign-in address, in the same site:
 *
 * - the Nitasi address `demo-clinic.nitasi.sa` signs in at `demo-clinic.login.nitasi.sa`;
 * - a customer's own domain `his-hospital.example` signs in at `login.his-hospital.example`.
 *
 * `login.nitasi.sa` itself is the instance of Nitasi's own staff, so no tenant may take `login` as
 * its short name, and no own domain may be, or end in, `login.nitasi.sa`.
 */
internal object SignInAddresses {

    const val RESERVED_SHORT_NAME = "login"

    /** The sign-in address of [address], which is the Nitasi address [shortName].[baseDomain] or an own domain. */
    fun of(address: String, shortName: String, baseDomain: String): String =
        if (address == "$shortName.$baseDomain") "$shortName.login.$baseDomain" else "login.$address"

    /** Nitasi's own sign-in address, and the domain under which every tenant's Nitasi sign-in address lives. */
    fun nitasiOwn(baseDomain: String) = "login.$baseDomain"
}

/** The rules the tables hold, checked first so that a mistake is named before anything is written. */
internal object TenantRules {

    private val shortName = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
    private val address = Regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$")
    private val facilityCode = Regex("^[A-Z0-9]([A-Z0-9-]{0,18}[A-Z0-9])?$")
    private val zone = Regex("^[A-Za-z]+(/[A-Za-z0-9_+-]+)+$")
    private val languageSets = listOf(listOf("ar"), listOf("en"), listOf("ar", "en"), listOf("en", "ar"))

    fun isAddress(host: String) = host.length <= 253 && address.matches(host)

    fun problems(request: NewTenant, baseDomain: String): List<String> = buildList {
        if (!shortName.matches(request.shortName)) {
            add("--short-name \"${request.shortName}\" is not lower-case letters, digits and hyphens, starting and ending with a letter or digit")
        }
        if (request.shortName == SignInAddresses.RESERVED_SHORT_NAME) {
            add("--short-name \"${request.shortName}\" is kept for Nitasi's own sign-in address, ${SignInAddresses.nitasiOwn(baseDomain)}")
        }
        val nitasiAddress = "${request.shortName}.$baseDomain"
        if (!isAddress(nitasiAddress)) add("\"$nitasiAddress\" is not a web address")
        val nitasiSignIn = SignInAddresses.nitasiOwn(baseDomain)
        request.ownDomains.forEach { domain ->
            if (!isAddress(domain)) add("--domain \"$domain\" is not a web address in lower case, with no scheme, port or path")
            if (domain == nitasiAddress) add("--domain \"$domain\" is the Nitasi address, which every tenant has already")
            if (domain == nitasiSignIn || domain.endsWith(".$nitasiSignIn")) {
                add("--domain \"$domain\" is under $nitasiSignIn, where the sign-in addresses of Nitasi and its tenants are")
            }
        }
        if (request.ownDomains.toSet().size != request.ownDomains.size) add("--domain names an address twice")
        val addresses = listOf(nitasiAddress) + request.ownDomains
        addresses.forEach { address ->
            val signIn = SignInAddresses.of(address, request.shortName, baseDomain)
            if (isAddress(address) && !isAddress(signIn)) add("\"$address\" has no room for its sign-in address \"$signIn\": it is too long")
            if (signIn in addresses) add("\"$signIn\" is the sign-in address of \"$address\", so it cannot be one of the tenant's addresses as well")
        }
        if (request.languages !in languageSets) add("--languages must be ar, en, ar,en or en,ar")
        listOf(
            "--name-ar" to request.nameAr, "--name-en" to request.nameEn,
            "--legal-name-ar" to request.legalNameAr, "--legal-name-en" to request.legalNameEn,
            "--facility-name-ar" to request.firstFacility.nameAr, "--facility-name-en" to request.firstFacility.nameEn,
        ).forEach { (option, name) ->
            // The same rule as the facility table's: no white space at either end, no control character.
            if (name.isEmpty() || name.length > 200 || name != name.trim() || name.any { it.isISOControl() }) {
                add("$option is empty, longer than 200 characters, or has white space at an end or a control character")
            }
        }
        if (!facilityCode.matches(request.firstFacility.code)) {
            add("--facility-code \"${request.firstFacility.code}\" is not capital letters, digits and hyphens, at most 20 long")
        }
        val timeZone = request.firstFacility.timeZone
        if (!zone.matches(timeZone) || timeZone !in ZoneId.getAvailableZoneIds()) {
            add("--time-zone \"$timeZone\" is not a time zone that Java knows, such as Asia/Riyadh")
        }
    }
}

/**
 * Creates a tenant in the order that leaves nothing half-served at any point:
 *
 * 1. In the catalogue, in one transaction: the tenant as `setting_up`, and its addresses, each with
 *    its sign-in address ([SignInAddresses]). A tenant
 *    that is being set up is served nowhere; its addresses answer 404.
 * 2. In the tenant's database, in one transaction as the owner role: its `tenant` row, its first
 *    facility, and the facility's event, with the tenant set for the transaction as forced
 *    row-level security demands even of the owner.
 * 3. In the catalogue: the tenant becomes `active`.
 *
 * Two databases cannot share a transaction. If step 2 fails, nothing was written there, and the
 * rows of step 1 are removed again. If step 3 fails, the tenant exists in both places and is
 * still `setting_up`: the message says so, and what to do.
 */
class TenantCreation(
    private val settings: MigrationSettings,
    private val credentials: CredentialSource,
    /** The domain under which every tenant has an address: `demo-clinic.` plus this. */
    private val baseDomain: String,
) {

    private val log = LoggerFactory.getLogger(TenantCreation::class.java)

    fun create(request: NewTenant): CreatedTenant {
        val problems = TenantRules.problems(request, baseDomain)
        require(problems.isEmpty()) { "Nothing was created:\n" + problems.joinToString("\n") { " - $it" } }
        val addresses = listOf("${request.shortName}.$baseDomain") + request.ownDomains
        val signInAddresses = addresses.associateWith { SignInAddresses.of(it, request.shortName, baseDomain) }

        // Everything that can be known before anything is written.
        val database = findDatabase(request.database)
        val owner = credentials.owner(database.ownerCredentialName)
        Register.withConnection(database.url, owner.user, owner.password) { jdbc ->
            SchemaVersion.problem(jdbc)?.let { throw IllegalStateException("Nothing was created: $database is not at the version of this build: $it") }
        }

        val id = inCatalogue { jdbc ->
            refuseIfTaken(jdbc, request, signInAddresses, database)
            val id = jdbc.queryForObject(
                """
                insert into tenant (short_name, status, database_id, database_kind, display_name_ar, display_name_en, languages)
                values (?, 'setting_up', ?, ?, ?, ?, ?::text[]) returning id
                """.trimIndent(),
                UUID::class.java,
                request.shortName, database.id, database.kind, request.nameAr, request.nameEn,
                request.languages.joinToString(",", "{", "}"),
            )!!
            signInAddresses.forEach { (host, signIn) ->
                jdbc.update("insert into tenant_address (host, tenant_id, sign_in_host) values (?, ?, ?)", host, id, signIn)
            }
            id
        }
        log.info("Tenant {} ({}): in the catalogue as setting_up, with {} address(es) and their sign-in addresses", id, request.shortName, addresses.size)

        val facility = try {
            Register.inTransaction(database.url, owner.user, owner.password) { jdbc -> writeToDatabase(jdbc, id, request) }
        } catch (e: Exception) {
            val removed = runCatching { inCatalogue { removeUnfinished(it, id) } }
            throw IllegalStateException(
                "Nothing was created in $database, so the tenant was " +
                    (if (removed.isSuccess) "taken out of the catalogue again." else "left in the catalogue as setting_up, which is served nowhere; " +
                        "remove tenant $id and its addresses there by hand before trying again.") + " ${e.message}",
                e,
            )
        }
        log.info("Tenant {}: in {} with its first facility {}", id, database, facility)

        try {
            inCatalogue { jdbc ->
                val changed = jdbc.update("update tenant set status = 'active' where id = ? and status = 'setting_up'", id)
                check(changed == 1) { "the tenant was not setting_up any more" }
            }
        } catch (e: Exception) {
            throw IllegalStateException(
                "Tenant $id exists in the catalogue and in $database, but is still setting_up and so served nowhere: " +
                    "the catalogue could not make it active. Set its status to active there once the catalogue is reachable. ${e.message}",
                e,
            )
        }
        log.info("Tenant {} ({}): active, at {}", id, request.shortName, signInAddresses.entries.joinToString(", ") { "${it.key} (sign-in at ${it.value})" })
        return CreatedTenant(id, addresses, request.database, facility, signInAddresses)
    }

    /**
     * Gives each address of the tenant [shortName] that has no sign-in address the one that belongs
     * to it, and returns how many it gave. For tenants made before sign-in addresses were kept,
     * which only developer machines have; an address that has one keeps it.
     */
    fun fillMissingSignInAddresses(shortName: String): Int = inCatalogue { jdbc ->
        val missing = jdbc.query(
            "select a.host from tenant_address a join tenant t on t.id = a.tenant_id where t.short_name = ? and a.sign_in_host is null order by a.host",
            { row, _ -> row.getString(1)!! }, shortName,
        )
        missing.forEach { host ->
            val signIn = SignInAddresses.of(host, shortName, baseDomain)
            check(TenantRules.isAddress(signIn)) { "\"$host\" has no room for its sign-in address \"$signIn\": it is too long" }
            jdbc.query("select host from tenant_address where host = ? or sign_in_host = ?", { row, _ -> row.getString(1) }, signIn, signIn)
                .firstOrNull()?.let { throw IllegalStateException("The sign-in address $signIn of $host is taken already, by $it") }
            jdbc.update("update tenant_address set sign_in_host = ? where host = ? and sign_in_host is null", signIn, host)
        }
        missing.size
    }

    /** The status of the tenant with this short name, or null if there is none. */
    fun statusOf(shortName: String): String? = inCatalogue { jdbc ->
        jdbc.query("select status from tenant where short_name = ?", { row, _ -> row.getString(1) }, shortName)
    }.firstOrNull()

    private fun findDatabase(name: String): RegisteredDatabase {
        val all = Register.databases(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword)
        val named = all.filter { it.name == name }
        require(named.isNotEmpty()) {
            "Nothing was created: --database $name is not registered in the catalogue. Registered: " +
                all.joinToString(", ") { it.name }.ifEmpty { "none" }
        }
        require(named.size == 1) { "Nothing was created: --database $name is registered on ${named.size} servers" }
        return named.single()
    }

    /**
     * [signInAddresses] maps each new address to its sign-in address. A name is taken if it is an
     * address or a sign-in address already, either way round: a sign-in address that leads to a
     * tenant, or an address where another tenant signs in, would let one customer's sign-in stand
     * for another's.
     */
    private fun refuseIfTaken(jdbc: JdbcOperations, request: NewTenant, signInAddresses: Map<String, String>, database: RegisteredDatabase) {
        jdbc.query("select status from tenant where short_name = ?", { row, _ -> row.getString(1) }, request.shortName).firstOrNull()?.let {
            throw IllegalStateException("Nothing was created: a tenant with the short name ${request.shortName} exists already ($it)")
        }
        /** How [name] is taken already, or null if it is free. */
        fun takenAs(name: String): String? =
            jdbc.query(
                "select case when host = ? then 'an address of another tenant' else 'the sign-in address of ' || host end from tenant_address where host = ? or sign_in_host = ?",
                { row, _ -> row.getString(1) }, name, name, name,
            ).firstOrNull()
        signInAddresses.forEach { (host, signIn) ->
            takenAs(host)?.let { throw IllegalStateException("Nothing was created: the address $host is taken already, as $it") }
            takenAs(signIn)?.let { throw IllegalStateException("Nothing was created: the sign-in address $signIn of $host is taken already, as $it") }
        }
        if (database.kind == "dedicated") {
            val held = jdbc.queryForObject("select count(*) from tenant where database_id = ?", Long::class.java, database.id)!!
            check(held == 0L) { "Nothing was created: ${database.name} is a dedicated database and holds a tenant already" }
        }
    }

    /** Written as the owner role with the tenant set, as the table pattern requires of every role. */
    private fun writeToDatabase(jdbc: JdbcOperations, id: UUID, request: NewTenant): UUID {
        jdbc.queryForObject("select set_config('nitasi.tenant_id', ?, true)", String::class.java, id.toString())
        jdbc.update("insert into tenant (id, legal_name_ar, legal_name_en) values (?, ?, ?)", id, request.legalNameAr, request.legalNameEn)
        val facility = request.firstFacility
        val facilityId = jdbc.queryForObject(
            "insert into facility (tenant_id, code, name_ar, name_en, time_zone) values (?, ?, ?, ?, ?) returning id",
            UUID::class.java,
            id, facility.code, facility.nameAr, facility.nameEn, facility.timeZone,
        )!!
        // The same event that the organisation module writes for a facility added, in the same
        // shape (OrganisationEvents, and the payload of JdbcOrganisation.recordFacility).
        val written = jdbc.update(
            """
            insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload)
            select tenant_id, 'Facility', id::text, 'FacilityAdded', jsonb_build_object(
                'schemaVersion', 1, 'facilityId', id, 'code', code, 'nameAr', name_ar, 'nameEn', name_en,
                'timeZone', time_zone, 'active', active)
            from facility where tenant_id = ? and id = ?
            """.trimIndent(),
            id, facilityId,
        )
        check(written == 1) { "the event for the first facility was not written" }
        return facilityId
    }

    /** Takes back what step 1 wrote, and only while the tenant is still being set up. */
    private fun removeUnfinished(jdbc: JdbcOperations, id: UUID) {
        jdbc.update("delete from tenant_address where tenant_id = ?", id)
        jdbc.update("delete from tenant where id = ? and status = 'setting_up'", id)
    }

    /** One transaction in the catalogue, as its owner role. A tenant or address that is taken at the same moment is reported plainly. */
    private fun <T : Any> inCatalogue(work: (JdbcOperations) -> T): T =
        try {
            Register.inTransaction(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword, work)
        } catch (e: DuplicateKeyException) {
            throw IllegalStateException("Nothing was created: another command took the same short name, address or sign-in address at the same moment", e)
        }

    companion object {
        const val BASE_DOMAIN = "NITASI_TENANT_BASE_DOMAIN"

        fun from(lookup: (String) -> String?): TenantCreation {
            val domain = lookup(BASE_DOMAIN)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("$BASE_DOMAIN is not set. It is the domain under which every tenant has an address, such as nitasi.sa")
            require(TenantRules.isAddress(domain) && TenantRules.isAddress("x.$domain")) { "$BASE_DOMAIN \"$domain\" is not a domain with a name and an ending, such as nitasi.sa" }
            return TenantCreation(MigrationSettings.from(lookup), EnvironmentCredentials(lookup), domain)
        }
    }
}

/** The synthetic tenants of a developer machine: all names are made up, and no real person or organisation is meant. */
object DevelopmentTenants {

    private val log = LoggerFactory.getLogger(DevelopmentTenants::class.java)

    private class Spec(val shortName: String, val nameAr: String, val nameEn: String, val kind: String)

    private val specs = listOf(
        Spec("demo-clinic-a", "عيادة تجريبية أ", "Synthetic Clinic A", "shared"),
        Spec("demo-clinic-b", "عيادة تجريبية ب", "Synthetic Clinic B", "shared"),
        Spec("demo-hospital-c", "مستشفى تجريبي ج", "Synthetic Hospital C", "dedicated"),
    )

    /** Creates the ones that are not there yet; one that is being set up is a half-made tenant and stops the command. */
    fun create(creation: TenantCreation, wanted: DevelopmentDatabases) {
        specs.forEach { spec ->
            val database = wanted.databases.firstOrNull { it.first == spec.kind }?.second
                ?: throw IllegalArgumentException("${DevelopmentDatabases.DATABASES} names no ${spec.kind} database, which ${spec.shortName} needs")
            when (val status = creation.statusOf(spec.shortName)) {
                null -> creation.create(
                    NewTenant(
                        shortName = spec.shortName, nameAr = spec.nameAr, nameEn = spec.nameEn, database = database,
                        firstFacility = FirstFacility("MAIN", "المنشأة الرئيسية", "Main facility"),
                    ),
                )
                "setting_up" -> throw IllegalStateException("${spec.shortName} is still setting_up, which means an earlier run stopped part-way. Look at it by hand first.")
                else -> {
                    log.info("{}: exists already ({})", spec.shortName, status)
                    // Made before the catalogue kept sign-in addresses (P1-02 step 2).
                    val filled = creation.fillMissingSignInAddresses(spec.shortName)
                    if (filled > 0) log.info("{}: gave {} address(es) their sign-in address", spec.shortName, filled)
                }
            }
        }
    }
}
