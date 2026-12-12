package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.organisation.FacilityId
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.RoutingConfiguration
import sa.nitasi.core.tenancy.routing.ScratchCell
import sa.nitasi.core.tenancy.signin.BrowserAt
import sa.nitasi.core.tenancy.signin.CoreSignInSettings
import sa.nitasi.core.tenancy.signin.InstanceSession
import sa.nitasi.core.tenancy.signin.KeptSessions
import sa.nitasi.core.tenancy.signin.Seal
import sa.nitasi.core.tenancy.signin.Session
import sa.nitasi.core.tenancy.signin.SessionCookie
import sa.nitasi.core.tenancy.signin.SessionKeys
import sa.nitasi.core.tenancy.signin.SignInPagesInTests
import sa.nitasi.core.tenancy.signin.json
import sa.nitasi.core.tenancy.signin.sealedByHand
import sa.nitasi.core.tenancy.web.RawHttp
import sa.nitasi.core.tenancy.web.TEST_ENDPOINT_PROFILE
import java.time.Instant
import sa.nitasi.migrate.CredentialSource
import sa.nitasi.migrate.FirstAdminAccess
import sa.nitasi.migrate.OriginForm
import sa.nitasi.migrate.SignInInstance
import sa.nitasi.migrate.SignInSettings
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import sa.nitasi.migrate.EnvironmentCredentials
import sa.nitasi.migrate.FirstFacility
import sa.nitasi.migrate.MigrationSettings
import sa.nitasi.migrate.NewTenant
import sa.nitasi.migrate.TenantCreation
import sa.nitasi.migrate.TestSignIn
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/*
 * The two-tenant setup (docs/tenancy.md, "Tests that prove it"): what every module's database
 * tests run over, so that each module is tested with more than one customer in the room.
 *
 * A module's test class carries [WithTwoTenants] and asks Spring for the [TwoTenantCell]:
 *
 *     @WithTwoTenants
 *     internal class PatientsIT(@Autowired private val patients: Patients, @Autowired private val tenants: TwoTenantCell, ...) {
 *         @Test
 *         fun `a patient is seen by its own tenant only`() {
 *             val patient = tenants.clinicA.bound { patients.register(...) }
 *             tenants.assertSeenOnlyBy(tenants.clinicA) { patients.find(patient.id) != null }
 *             tenants.clinicB.bound { patients.register(...) }
 *             tenants.assertEachClinicReadsOnlyItsOwnRows("patient", jdbc, transactions)
 *         }
 *     }
 */

/**
 * A throwaway cell with the tenants that the design's tests call for: two synthetic clinics in a
 * shared database and a synthetic hospital in a dedicated one. The databases are built by the real
 * migrations, and each tenant by the real command that creates a customer, so each has its web
 * address, its first facility and its own Zitadel instance with a first administrator, as a
 * customer in production has. Every name, account and password is made up.
 *
 * Requests to the core go in with real sessions ([web], [signedIn]): each is signed in at the
 * tenant's own instance through the core's own sign-in, as a person signs in (P1-02 step 6).
 * [hospitalOwnDomain], if given, is a domain of the hospital's own besides its Nitasi address.
 */
internal class TwoTenantCell(private val name: String, private val hospitalOwnDomain: String? = null) {

    /** The catalogue and the databases underneath, for a test that plants a fault in them. */
    val scratch = ScratchCell(name)

    private val extraDatabases = CopyOnWriteArrayList<ScratchTenantDatabase>()
    private val created = CopyOnWriteArrayList<SyntheticTenant>()

    /** A clinic in the shared database. */
    lateinit var clinicA: SyntheticTenant

    /** Another clinic in the same shared database: between it and [clinicA] stands row-level security alone. */
    lateinit var clinicB: SyntheticTenant

    /** A hospital in a database of its own. */
    lateinit var hospital: SyntheticTenant

    /** Every tenant that the command has made in this cell, the three above first. */
    val tenants: List<SyntheticTenant> get() = created

    /** The tenant databases of the cell. */
    val databases: List<ScratchTenantDatabase> get() = listOf(scratch.shared, scratch.dedicated) + extraDatabases

    private val owners = CredentialSource { credential ->
        databases.firstOrNull { scratch.ownerCredentialName(it) == credential }?.ownerCredential
            ?: throw IllegalStateException("No such scratch credential: $credential")
    }

    /** The command that creates a tenant, over this cell and as its owner roles: the code that creates a real customer. */
    /**
     * The domain under which each synthetic tenant of this cell has its address. `.test` never leads
     * anywhere, and the label of the run keeps the sign-in addresses of this cell apart from every
     * other cell's in Zitadel, which keeps each domain once.
     */
    val baseDomain: String = TestSignIn.baseDomain(name)

    /**
     * The cell's own part of the secrets store: the core's key for each tenant's instance, which the
     * command puts here and the core reads from here (`NITASI_SIGN_IN_KEYS_DIR`).
     */
    val signInKeys: Path = Files.createTempDirectory("nitasi-sign-in-keys")

    /** The cell's session key (`NITASI_SESSION_KEY`), made up for this run. A test that must seal a session by hand uses it. */
    val sessionKey: ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    /** How a tenant's address is reached from a browser here (`NITASI_TENANT_ORIGIN`): the origin of a page of the address. */
    val tenantOrigin: OriginForm by lazy { TestSignIn.settings(signInKeys).tenantOrigin }

    /** The command that creates a tenant, over this cell and as its owner roles: the code that creates a real customer. */
    val creation: TenantCreation by lazy {
        val owner = scratch.catalogue.ownerCredential
        TenantCreation(MigrationSettings(scratch.catalogue.jdbcUrl, owner.user, owner.password), owners, baseDomain, TestSignIn.instances(signInKeys))
    }

    fun create() {
        scratch.createEmpty()
        clinicA = createTenant("clinic-a", scratch.shared, "عيادة تجريبية أ", "Synthetic Clinic A")
        clinicB = createTenant("clinic-b", scratch.shared, "عيادة تجريبية ب", "Synthetic Clinic B")
        hospital = createTenant("hospital-c", scratch.dedicated, "مستشفى تجريبي ج", "Synthetic Hospital C", listOfNotNull(hospitalOwnDomain))
    }

    fun remove() {
        // The tenants' instances first, while the catalogue still names them.
        runCatching { TestSignIn.removeInstances(scratch.catalogue, creation.signIn) }
        extraDatabases.forEach { it.remove() }
        scratch.remove()
        runCatching { signInKeys.toFile().deleteRecursively() }
    }

    /**
     * One more synthetic tenant, made by the command, with [ownDomains] of its own besides its
     * Nitasi address. The running core serves it from its next reading of the catalogue.
     */
    fun createTenant(shortName: String, database: ScratchTenantDatabase, nameAr: String, nameEn: String, ownDomains: List<String> = emptyList()): SyntheticTenant {
        val made = creation.create(
            NewTenant(
                shortName = shortName, nameAr = nameAr, nameEn = nameEn, database = database.database, ownDomains = ownDomains,
                firstFacility = FirstFacility(FIRST_FACILITY_CODE, "المنشأة الرئيسية", "Main facility"),
                firstAdmin = TestSignIn.admin,
                // A made-up password, so that the tests can sign in as the first administrator.
                firstAdminAccess = FirstAdminAccess.PASSWORD,
            ),
        )
        val tenant = SyntheticTenant(shortName, TenantId.of(made.id), made.addresses.first(), FacilityId(made.facilityId), database, made.signIn, made.addresses)
        created += tenant
        // Its authenticator now, while the next tenant is made, so that its first sign-in has a code it has not used.
        SignInPagesInTests.shared.prepare(tenant)
        return tenant
    }

    /**
     * One more dedicated database, registered in the cell's catalogue and empty. Add it before the
     * core is pointed at the cell: the core is told its login to each database when it starts.
     */
    fun addDedicatedDatabase(suffix: String): ScratchTenantDatabase {
        val database = ScratchTenantDatabase("${name}_$suffix")
        database.create()
        extraDatabases += database
        scratch.credentials[scratch.credentialName(database)] = database.coreCredential
        scratch.registerAt(scratch.serverHost, scratch.serverPort, database, "dedicated")
        return database
    }

    /**
     * The settings that point the core at this cell: its catalogue, and the core's own login to
     * each tenant database under the name that the cell's catalogue gives it.
     */
    fun coreSettings(): Map<String, String> = buildMap {
        put("nitasi.tenancy.catalogue-url", scratch.catalogue.jdbcUrl)
        put("nitasi.tenancy.catalogue-username", scratch.catalogue.coreCredential.user)
        put(RoutingConfiguration.CATALOGUE_PASSWORD, scratch.catalogue.coreCredential.password)
        // Sign-in: the core reads its key for each tenant's instance where the command put it, and
        // seals sessions with the cell's own session key. The rest comes from the machine or the pipeline.
        put(SignInSettings.KEYS_DIRECTORY, signInKeys.toString())
        put(CoreSignInSettings.SESSION_KEY, Base64.getEncoder().encodeToString(sessionKey))
        databases.forEach { database ->
            val base = EnvironmentCredentials.variableBase(scratch.credentialName(database))
            put("${base}_USER", database.coreCredential.user)
            put("${base}_PASSWORD", database.coreCredential.password)
        }
    }

    /** For a test class that builds a cell of its own, in its `@DynamicPropertySource`. */
    fun pointTheCoreAt(registry: DynamicPropertyRegistry) = coreSettings().forEach { (setting, value) -> registry.add(setting) { value } }

    /**
     * What every module's tests show of a record they made, through the module's own lookup:
     * [finds] finds it as [owner], as neither of the other two tenants, and not at all with no
     * tenant bound.
     *
     * [owner] must be one of the clinics. Only the other clinic shares its database, so only then
     * does this try what no routing helps with. A record of the hospital is alone in its database,
     * and the same check would pass there with every protection of the table gone.
     *
     * This goes through the module, so it passes while either barrier holds: the module's own
     * filter or the table's policy. To see the policy by itself, also call
     * [assertEachClinicReadsOnlyItsOwnRows] for each table that the module adds.
     */
    fun assertSeenOnlyBy(owner: SyntheticTenant, finds: () -> Boolean) {
        val others = listOf(clinicA, clinicB, hospital).filter { it !== owner }
        require(others.any { it.database === owner.database }) {
            "Write the record as a clinic. $owner is alone in its database, so no other tenant could find its record whatever the table's protection."
        }
        assertThat(owner.bound(finds)).describedAs("%s finds its own record", owner).isTrue()
        others.forEach { other ->
            assertThat(other.bound(finds)).describedAs("%s finds a record of %s", other, owner).isFalse()
        }
        val unbound = runCatching(finds)
        assertThat(generateSequence(unbound.exceptionOrNull()) { it.cause }.any { it is NoTenantBound })
            .describedAs("with no tenant bound the lookup must be refused for want of one, but: %s", unbound)
            .isTrue()
    }

    /**
     * What the policy of [table] does by itself, with the module's own filter out of the way. Each
     * clinic reads the whole table with no filter at all, through the template and the
     * transactions that every module gets ([jdbc] and [transactions] are the core's own beans), and
     * must be shown its own rows and no other's.
     *
     * Both clinics must hold a row in the table first: with nothing of the other clinic there to
     * hide, the check would show nothing, so it fails instead of passing.
     */
    fun assertEachClinicReadsOnlyItsOwnRows(table: String, jdbc: JdbcTemplate, transactions: TransactionTemplate) {
        require(Regex("[a-z][a-z0-9_]*").matches(table)) { "Not a table name: $table" }
        listOf(clinicA, clinicB).forEach { clinic ->
            val tenantsOfTheRows = clinic.bound { transactions.execute { jdbc.queryForList("select distinct tenant_id from $table", UUID::class.java) }!! }
            assertThat(tenantsOfTheRows)
                .describedAs("%s reads %s with no filter. It must be shown rows of its own, so give each clinic a row first, and of nobody else", clinic, table)
                .containsExactly(clinic.id.value)
        }
    }

    /** The real sessions of this cell's addresses, kept for the run (see [KeptSessions]). */
    private val kept = KeptSessions { address -> tenantOrigin.of(address) }

    /** The name of the session cookie at this cell's addresses. */
    val sessionCookie: String get() = SessionCookie(tenantOrigin.secure).name

    /**
     * Requests to the core that listens on [port], each at a tenant's own address, as the cell's
     * gateway passes them on, with the real session of that address: signed in at the tenant's own
     * instance when first needed, and kept for the run.
     */
    fun web(port: Int) = Web(port, this)

    class Web(private val port: Int, private val cell: TwoTenantCell) {

        /**
         * A GET at the address of [at], with the session of that address unless [signedInAs] says
         * otherwise: then the session of [signedInAs]'s address, carried by hand to [at]'s address,
         * which no browser does. What the core answers to a carried cookie is not kept. Null is no
         * session.
         */
        fun get(at: SyntheticTenant, path: String, signedInAs: SyntheticTenant? = at): RawHttp.Response = when (signedInAs) {
            null -> RawHttp.get(port, at.address, path)
            at -> cell.kept.at(port, at).get(path)
            else -> RawHttp.get(port, at.address, path, *cell.kept.at(port, signedInAs).cookieLine())
        }

        /** A POST at the address of [at], sent as a page of that address sends it: with its origin. [signedInAs] as for [get]. */
        fun post(at: SyntheticTenant, path: String, body: String = "", signedInAs: SyntheticTenant? = at): RawHttp.Response = when (signedInAs) {
            null -> RawHttp.request(port, "POST", at.address, path, body, "Origin: ${cell.tenantOrigin.of(at.address)}")
            at -> cell.kept.at(port, at).post(path, body = body)
            else -> RawHttp.request(port, "POST", at.address, path, body, "Origin: ${cell.tenantOrigin.of(at.address)}", *cell.kept.at(port, signedInAs).cookieLine())
        }

        /** The browser that holds the kept session of [tenant]'s [address], signed in if it is not. */
        fun browser(tenant: SyntheticTenant, address: String = tenant.address): BrowserAt = cell.kept.at(port, tenant, address)
    }

    /** A new browser at [address] of [tenant], for the core on [port], holding nothing yet. */
    fun browserAt(port: Int, tenant: SyntheticTenant, address: String = tenant.address): BrowserAt = BrowserAt(port, address, tenantOrigin.of(address))

    /**
     * A new browser at [address] of [tenant], signed in for real as its first administrator, with a
     * session of its own. [session] of the instance, by default one that checked the person just
     * now, may sign in several browsers within a minute of its check.
     */
    fun signedIn(port: Int, tenant: SyntheticTenant, address: String = tenant.address, session: InstanceSession? = null): BrowserAt {
        val browser = browserAt(port, tenant, address)
        return if (session == null) SignInPagesInTests.shared.signedIn(browser, tenant) else SignInPagesInTests.shared.signedIn(browser, tenant, session)
    }

    /** The session that [browser] holds, opened with the cell's session key. */
    fun sessionIn(browser: BrowserAt): Session {
        val opened = Seal(SessionKeys.of(sessionKey)).open(Seal.Purpose.SESSION, browser.address, browser.sessionCookie ?: error("$browser holds no session"))
        return Session.read(opened!!)!!
    }

    /**
     * [session] as it would be if it had been made [made] seconds ago and last re-checked
     * [rechecked] seconds ago, sealed with the cell's session key into [browser]'s cookie. The
     * session is a real one, with the instance's real refresh token, so that the instance is asked
     * as it would be then; only its times are moved, which no test could wait for.
     */
    fun asIfEarlier(browser: BrowserAt, session: Session, made: Long, rechecked: Long) {
        val now = Instant.now().epochSecond
        @Suppress("UNCHECKED_CAST")
        val written = json.readValue(session.write(), LinkedHashMap::class.java) as LinkedHashMap<String, Any>
        written["made"] = now - made
        written["rechecked"] = now - rechecked
        written["ends"] = now - made + Session.LONGEST.seconds
        browser.cookies[sessionCookie] = sealedByHand(sessionKey, "session", browser.address, json.writeValueAsBytes(written))
    }

    /**
     * What only a holder of the session key could make (known limit 3): [session], a real session of
     * its own tenant, sealed for [address], another tenant's, as last re-checked just now, so that
     * the core takes it without asking an instance. A cookie line for a request there.
     */
    fun sealedForAnotherAddress(session: Session, address: String): String {
        @Suppress("UNCHECKED_CAST")
        val written = json.readValue(session.write(), LinkedHashMap::class.java) as LinkedHashMap<String, Any>
        written["rechecked"] = Instant.now().epochSecond
        return "Cookie: $sessionCookie=" + sealedByHand(sessionKey, "session", address, json.writeValueAsBytes(written))
    }

    companion object {
        /** The code of the first facility that the command gives each tenant here. */
        const val FIRST_FACILITY_CODE = "MAIN"
    }
}

/** One synthetic tenant of a [TwoTenantCell]. */
internal class SyntheticTenant(
    val shortName: String,
    val id: TenantId,
    /** Its web address: the host name that a request for it carries. */
    val address: String,
    /** The first facility that the command gave it, for a module's test to hang its own records on. */
    val facility: FacilityId,
    /** The database that holds it. */
    val database: ScratchTenantDatabase,
    /** Its instance in Zitadel, the core's application there, and its first administrator, with a made-up password. */
    val signIn: SignInInstance? = null,
    /** Every web address it has: [address] first, then its own domains. */
    val addresses: List<String> = listOf(address),
) {

    /**
     * Runs [work] with this tenant bound, inside the test's own process, as the module code of a
     * request for it runs once the tenant is bound. No person is bound with it: module code that
     * needs the account that signed in ([sa.nitasi.core.tenancy.CurrentAccount]) is reached through
     * the address with a real session ([TwoTenantCell.web]).
     */
    fun <T> bound(work: () -> T): T = TenantBinder.bind(id, work)

    override fun toString() = shortName
}

/**
 * Marks a database test of a module. It starts the whole core, on a port of its own, over one
 * [TwoTenantCell] that all such tests of a run share. The core is the core as it is built, with a
 * test endpoint and no stand-in for sign-in: a request reaches a tenant's data only with a session
 * that the core sealed after a real sign-in at the tenant's instance ([TwoTenantCell.web]). The
 * cell, its sessions and the core are made once for the run, so a test class costs no setup of its own.
 *
 * Because the cell is shared, a test here:
 * - gives what it writes a code or name of its own, and expects other tests' rows beside its own;
 * - never changes the cell itself: no tenant suspended, no fault planted, no database added, no
 *   account of a tenant's instance deactivated or locked, no kept session signed out, and the
 *   first facility of each tenant left as it is, switched on, because every other class hangs its
 *   records on it. A test that needs any of that builds a [TwoTenantCell] of its own and points
 *   the core at it ([TwoTenantCell.pointTheCoreAt]), as `EndToEndIsolationIT` does. A session of
 *   its own to sign out is [TwoTenantCell.signedIn].
 *
 * Put nothing else on the class that Spring reads:
 * - `@ActiveProfiles` of the class's own replaces the one here, and the test endpoint is gone;
 * - `@TestPropertySource`, `@DynamicPropertySource`, a mocked bean or a nested configuration make
 *   Spring start a second core over the same cell, which works and costs the run that start.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Tag("integration")
@ExtendWith(SharedTwoTenants.RemovedAfterTheRun::class)
@ActiveProfiles(TEST_ENDPOINT_PROFILE)
@ContextConfiguration(initializers = [SharedTwoTenants.PointTheCoreAtIt::class])
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
internal annotation class WithTwoTenants

/**
 * The one cell that every [WithTwoTenants] test of a run shares, made when the first of them needs
 * it. Its databases have fixed names, so the tests must stay in one process at a time, as they are
 * (Gradle's `maxParallelForks` is 1).
 */
internal object SharedTwoTenants {

    private var made: TwoTenantCell? = null
    private val cores = CopyOnWriteArrayList<ConfigurableApplicationContext>()

    /** How many cores were started over the shared cell in this run. One, unless a class brought settings of its own. */
    val coresStarted: Int get() = cores.size

    @Synchronized
    private fun cell(): TwoTenantCell = made ?: TwoTenantCell("two").also { cell ->
        try {
            cell.create()
        } catch (failure: Throwable) {
            // Half a cell is of no use and would be left on the server: take away what was made.
            try {
                cell.remove()
            } catch (alsoFailed: Throwable) {
                failure.addSuppressed(alsoFailed)
            }
            throw failure
        }
        made = cell
    }

    /** Stops the cores that were started over the cell, then removes its databases and roles. */
    @Synchronized
    private fun remove() {
        cores.forEach { core -> runCatching { core.close() } }
        cores.clear()
        made?.remove()
        made = null
    }

    /** Points a core at the shared cell before it starts, and hands the cell to the tests as a bean. */
    class PointTheCoreAtIt : ApplicationContextInitializer<ConfigurableApplicationContext> {
        override fun initialize(context: ConfigurableApplicationContext) {
            val cell = cell()
            TestPropertyValues.of(cell.coreSettings()).applyTo(context)
            context.beanFactory.registerSingleton("twoTenantCell", cell)
            cores += context
        }
    }

    /** Removes the shared cell once, after the last test class of the run. */
    class RemovedAfterTheRun : BeforeAllCallback {
        override fun beforeAll(context: ExtensionContext) {
            context.root.getStore(ExtensionContext.Namespace.GLOBAL).computeIfAbsent(RemovedAfterTheRun::class.java) { AutoCloseable { remove() } }
        }
    }
}
