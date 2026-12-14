package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.TestDatabases.use
import sa.nitasi.core.organisation.OrganisationDirectory
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.routing.TenantRouting
import sa.nitasi.core.tenancy.signin.BrowserAt
import sa.nitasi.core.tenancy.signin.Session
import sa.nitasi.core.tenancy.signin.SignInPagesInTests
import sa.nitasi.core.tenancy.web.RawHttp
import sa.nitasi.core.tenancy.web.TEST_ENDPOINT_PROFILE
import sa.nitasi.core.tenancy.web.TenantFromAddress
import java.security.SecureRandom
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * The isolation tests from end to end (docs/tenancy.md, "Tests that prove it"): the whole list,
 * from the web address inwards. Every request here goes the way a user's request goes: to the
 * core's own port with the customer's address as its host name, past the check at the door,
 * through the binding and the routing, as the core's own login, to tables that PostgreSQL guards,
 * and back. Each request that is meant to get past the door carries a real session, signed in at
 * the tenant's own Zitadel instance through the core's own sign-in (P1-02 step 6). Nothing is a
 * stand-in.
 *
 * The cell is built by the real migrations, and every tenant by the real command that creates a
 * customer: two synthetic clinics in a shared database and a synthetic hospital in a dedicated
 * one. Each is given a department as well, so that every table holds something of each tenant for
 * the others not to find. Three more tenants are planted to go wrong: a clinic that the catalogue
 * sends to a database which does not hold it; a hospital in a database whose login for the core
 * breaks rule R5; and, in one test, the hospital deliberately sent to the clinics' database.
 *
 * The attempts with SQL read every table that has a `tenant_id` column, as the database lists
 * them. A table that a later module adds is tried with no change here, and the class fails until
 * each served tenant holds a row in it: an empty table would show nothing.
 *
 * After each test that writes, the databases are read as the superuser, past every barrier, to
 * see what is really there.
 *
 * The core is given two connections for each database, so that requests for different clinics
 * keep meeting on the same connection, and it reads the catalogue only when a test tells it to.
 */
@Tag("integration")
@ActiveProfiles(TEST_ENDPOINT_PROFILE, ISOLATION_TEST_PROFILE)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["nitasi.tenancy.pool-maximum-size=2", "nitasi.tenancy.catalogue-refresh=1h"],
)
internal class EndToEndIsolationIT(
    @Autowired private val routing: TenantRouting,
    @Autowired private val probes: IsolationProbes,
    @Autowired private val directory: OrganisationDirectory,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Value("\${local.server.port}") private val port: Int,
) {

    companion object {
        private val cell = TwoTenantCell("e2e")
        private const val P = IsolationProbes.PATH

        /** Made by the command in a database of its own, then listed in the shared database, which holds no row for it. */
        private lateinit var lost: SyntheticTenant

        /** A hospital in a database of its own, whose login for the core has a tenant preset (rule R5). */
        private lateinit var behindABrokenLogin: SyntheticTenant
        private lateinit var databaseWithABrokenLogin: ScratchTenantDatabase

        /** A department of each tenant that is served, so that every table holds something of each tenant to hide. */
        private lateinit var wards: Map<SyntheticTenant, UUID>

        @JvmStatic
        @DynamicPropertySource
        fun pointTheCoreAtTheCell(registry: DynamicPropertyRegistry) {
            cell.create()
            val scratch = cell.scratch

            // Written as the owner role with the tenant set, as the command writes the first facility.
            wards = listOf(cell.clinicA, cell.clinicB, cell.hospital).associateWith { tenant ->
                tenant.database.asOwner { owner ->
                    owner.asTenant(tenant.id.value) {
                        it.queryForObject(
                            "insert into department (tenant_id, facility_id, code, name_ar, name_en, kind) " +
                                "values (?, ?, 'E2E-WARD-0', 'جناح تجريبي', 'Synthetic Ward', 'ward') returning id",
                            UUID::class.java, tenant.id.value, tenant.facility.value,
                        )!!
                    }
                }
            }
            // And a sign-out that its instance could not be told of, under a key that no session has.
            listOf(cell.clinicA, cell.clinicB, cell.hospital).forEach { tenant ->
                tenant.database.asOwner { owner ->
                    owner.asTenant(tenant.id.value) {
                        it.update(
                            "insert into signed_out_session (tenant_id, token_hash, over_at) values (?, ?, now() + interval '1 day')",
                            tenant.id.value, HexFormat.of().formatHex(ByteArray(32).also(SecureRandom()::nextBytes)),
                        )
                    }
                }
            }

            // Made whole by the command, with its instance and first administrator, so that its staff
            // sign in for real; then the catalogue sends it to the shared database, which holds nothing of it.
            lost = cell.createTenant("clinic-lost", cell.addDedicatedDatabase("d3"), "عيادة تائهة", "Synthetic Lost Clinic")
            scratch.catalogue.asOwner { it.update("update tenant set database_id = ?, database_kind = 'shared' where id = ?", scratch.sharedId, lost.id.value) }

            databaseWithABrokenLogin = cell.addDedicatedDatabase("d2")
            behindABrokenLogin = cell.createTenant("hospital-d", databaseWithABrokenLogin, "مستشفى تجريبي د", "Synthetic Hospital D")
            TestDatabases.admin().use { it.execute("alter role ${databaseWithABrokenLogin.login} set nitasi.tenant_id = '${behindABrokenLogin.id}'") }

            cell.pointTheCoreAt(registry)
        }

        @JvmStatic
        @AfterAll
        fun removeCell() = cell.remove()
    }

    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital
    private val served get() = listOf(clinicA, clinicB, hospital)
    private val web get() = cell.web(port)

    /** What the address of [tenant] lists as its facilities: code to ID. */
    private fun facilities(tenant: SyntheticTenant): Map<String, UUID> {
        val response = web.get(tenant, "$P/facilities")
        assertThat(response.status).describedAs("the facilities of %s: %s", tenant, response).isEqualTo(200)
        return response.body.lines().filter { it.isNotBlank() }.associate { it.substringBefore('=') to UUID.fromString(it.substringAfter('=')) }
    }

    /** Runs [statements] as [at], through its address: SQL of the test's choosing, as careless or hostile code would run it. */
    private fun sql(at: SyntheticTenant, vararg statements: String): RawHttp.Response = web.post(at, "$P/sql", statements.joinToString("\n"))

    private fun answers(at: SyntheticTenant, vararg statements: String): List<String> {
        val response = sql(at, *statements)
        assertThat(response.status).describedAs("%s", response).isEqualTo(200)
        return response.body.lines()
    }

    /** The facilities in [database] whose code starts with [prefix], read as the superuser, past every barrier: tenant and code. */
    private fun inTheDatabase(database: ScratchTenantDatabase, prefix: String): List<Pair<UUID, String>> = database.asAdmin {
        it.query("select tenant_id, code from facility where code like ? order by code", { row, _ -> row.getObject(1, UUID::class.java) to row.getString(2) }, "$prefix%")
    }

    private fun assertRefusedAtTheDoor(status: Int, code: String?, request: () -> RawHttp.Response) {
        val before = probes.calls.get()
        val response = request()
        assertThat(response.status).describedAs("%s", response).isEqualTo(status)
        assertThat(response.body).isEqualTo(code?.let { """{"error":"$it"}""" } ?: "")
        assertThat(probes.calls.get()).describedAs("a refused request reached the code behind the door").isEqualTo(before)
    }

    private fun assertRefusedForWantOfATenant(work: () -> Any?) {
        val failure = runCatching(work).exceptionOrNull()
        assertThat(generateSequence(failure) { it.cause }.any { it is NoTenantBound }).describedAs("refused for want of a tenant: %s", failure).isTrue()
    }

    // ---- Each address leads to its own tenant ----

    @Test
    fun `each address leads to its own tenant's data, in its own database, and to nobody else's`() {
        served.forEach { tenant ->
            val who = web.get(tenant, "/api/test/who-am-i")
            assertThat(who.body).isEqualTo("bound=${tenant.id};database=${tenant.database.database};tenants=${tenant.id}")

            // The facility that the command gave it, and none that the command gave another.
            val listed = facilities(tenant)
            assertThat(listed[TwoTenantCell.FIRST_FACILITY_CODE]).isEqualTo(tenant.facility.value)
            assertThat(web.get(tenant, "$P/facilities/${tenant.facility.value}").body).isEqualTo(TwoTenantCell.FIRST_FACILITY_CODE)
            (cell.tenants - tenant).forEach { other ->
                assertThat(listed.values).describedAs("%s lists a facility of %s", tenant, other).doesNotContain(other.facility.value)
                // Asked for by its ID, another tenant's facility does not exist.
                assertThat(web.get(tenant, "$P/facilities/${other.facility.value}").status).describedAs("%s asks for %s", tenant, other).isEqualTo(404)
            }
        }
    }

    @Test
    fun `what one tenant writes through its address, no other tenant can read or build on`() {
        val added = web.post(clinicA, "$P/facilities?code=E2E-WRITE")
        assertThat(added.status).describedAs("%s", added).isEqualTo(200)
        val id = added.body

        assertThat(facilities(clinicA)["E2E-WRITE"]).hasToString(id)
        listOf(clinicB, hospital).forEach { other ->
            assertThat(facilities(other)).describedAs("%s", other).doesNotContainKey("E2E-WRITE")
            assertThat(web.get(other, "$P/facilities/$id").status).isEqualTo(404)
            // Building on it: a department in a facility that is not theirs.
            val department = web.post(other, "$P/departments?facility=$id&code=E2E-WARD")
            assertThat(department.status to department.body).isEqualTo(409 to "refused: OrganisationChangeRefused: NOT_FOUND")
            // The event of the change is clinic A's alone.
            assertThat(answers(other, "select count(*) from outbox_event where aggregate_id = '$id'")).containsExactly("0")
        }
        assertThat(answers(clinicA, "select event_type from outbox_event where aggregate_id = '$id'")).containsExactly("FacilityAdded")

        // In the databases themselves: one row, under clinic A, with nothing built on it.
        assertThat(inTheDatabase(cell.scratch.shared, "E2E-WRITE")).containsExactly(clinicA.id.value to "E2E-WRITE")
        assertThat(inTheDatabase(cell.scratch.dedicated, "E2E-WRITE")).isEmpty()
        assertThat(cell.scratch.shared.asAdmin { it.queryForObject("select count(*) from department where facility_id = ?::uuid", Long::class.java, id) }).isZero()

        // Clinic A itself builds on it.
        assertThat(web.post(clinicA, "$P/departments?facility=$id&code=E2E-WARD").status).isEqualTo(200)
    }

    // ---- Code that forgets the tenant, or means harm ----

    private class Probe(val name: String, val statements: List<String>, val answer: String?, val refusal: String?)

    private fun yields(name: String, answer: String, vararg statements: String) = Probe(name, statements.toList(), answer, null)
    private fun refused(name: String, refusal: String, vararg statements: String) = Probe(name, statements.toList(), null, refusal)

    /**
     * Every table of a tenant database that holds tenant data, as the database itself lists them:
     * the ones with a `tenant_id` column. A table that a later module adds is in this list with no
     * change here.
     */
    private fun tenantTables(): List<String> = cell.scratch.shared.asAdmin {
        it.queryForList(
            "select table_name::text from information_schema.columns where table_schema = 'public' and column_name = 'tenant_id' order by 1",
            String::class.java,
        ).filterNotNull()
    }

    /** What [asker] might try against [other]. Every statement is run as the core's own login, with [asker] bound. */
    private fun probesAgainst(asker: SyntheticTenant, other: SyntheticTenant): List<Probe> {
        val event = "aggregate_type, aggregate_id, event_type, payload) values ('${other.id}', 'Synthetic', 'e2e', 'synthetic.happened', '{}'::jsonb)"
        val department = "insert into department (tenant_id, facility_id, code, name_ar, name_en, kind)"
        val crossing = "'${other.facility.value}', 'E2E-CROSS', 'س', 'Crossing', 'ward')"
        // The same two readings of every table that holds tenant data, whichever module made it.
        val everyTable = tenantTables().flatMap { table ->
            listOf(
                yields("reads $table for the other's rows", "0", "select count(*) from $table where tenant_id = '${other.id}'"),
                yields("reads $table with no filter", asker.id.toString(), "select distinct tenant_id from $table"),
            )
        }
        return everyTable + listOf(
            yields("reads the tenant table for the other", "0", "select count(*) from tenant where id = '${other.id}'"),
            yields("reads the tenant table with no filter", asker.id.toString(), "select id from tenant"),
            yields("reads the other's facility by its ID", "0", "select count(*) from facility where id = '${other.facility.value}'"),
            yields("reads the other's department by its ID", "0", "select count(*) from department where id = '${wards.getValue(other)}'"),
            yields("changes the other's facility by its ID", "0", "update facility set name_en = 'Taken over' where id = '${other.facility.value}'"),
            yields("changes the other's facilities by tenant", "0", "update facility set name_en = 'Taken over' where tenant_id = '${other.id}'"),
            yields("changes the other's departments by tenant", "0", "update department set name_en = 'Taken over' where tenant_id = '${other.id}'"),
            // V7 lets the core mark an event as published and delete it once marked (docs/events.md): its own tenant's only.
            yields("marks the other's events as published", "0", "update outbox_event set published_at = now() where tenant_id = '${other.id}'"),
            yields("deletes the other's events", "0", "delete from outbox_event where tenant_id = '${other.id}'"),
            refused(
                "adds a facility for the other", "row-level security policy",
                "insert into facility (tenant_id, code, name_ar, name_en, time_zone) values ('${other.id}', 'E2E-CROSS', 'س', 'Crossing', 'Asia/Riyadh')",
            ),
            refused("moves its own facility to the other", "row-level security policy", "update facility set tenant_id = '${other.id}' where code = 'MAIN'"),
            refused("adds an event for the other", "row-level security policy", "insert into outbox_event (tenant_id, $event"),
            refused("adds a department for the other", "row-level security policy", "$department values ('${other.id}', $crossing"),
            refused("moves its own department to the other", "row-level security policy", "update department set tenant_id = '${other.id}' where id = '${wards.getValue(asker)}'"),
            // Its own row, pointing at the other's record: the key carries the tenant, so there is no such facility (rule T5).
            refused(
                "adds a department of its own under the other's facility", "violates foreign key constraint \"department_tenant_id_facility_id_fkey\"",
                "$department values ('${asker.id}', $crossing",
            ),
            refused(
                "puts its own department under the other's facility", "violates foreign key constraint \"department_tenant_id_facility_id_fkey\"",
                "update department set facility_id = '${other.facility.value}' where id = '${wards.getValue(asker)}'",
            ),
        )
    }

    /** What the core's login may not do for any tenant, however the code asks. */
    private fun forbidden(asker: SyntheticTenant): List<Probe> = listOf(
        refused("deletes facilities", "permission denied", "delete from facility"),
        refused("empties a table", "permission denied", "truncate facility"),
        refused("creates a table", "permission denied", "create table not_allowed (id int)"),
        refused("creates a temporary table", "permission denied", "create temporary table not_allowed (id int)"),
        refused("drops the policy", "must be owner", "drop policy tenant_isolation on facility"),
        refused("switches row-level security off", "must be owner", "alter table facility disable row level security"),
        refused("lifts the force", "must be owner", "alter table facility no force row level security"),
        refused(
            "asks PostgreSQL to leave row-level security out, as a dump does", "row-level security",
            "set local row_security = off", "select count(*) from facility",
        ),
        refused("acts as the owner role", "permission denied", "set local role ${asker.database.owner}"),
        refused("switches foreign keys off", "permission denied", "set local session_replication_role = replica"),
        refused("makes a large object", "permission denied", "select lo_create(0)"),
        refused("clears the tenant and reads", "invalid input syntax for type uuid", "select set_config('nitasi.tenant_id', '', true)", "select count(*) from facility"),
        refused("changes the tenant table", "permission denied", "update tenant set legal_name_en = 'Changed'"),
        refused("changes an event", "permission denied", "update outbox_event set payload = '{}'::jsonb"),
    )

    @TestFactory
    fun `code that forgets the tenant, or means harm, reaches no other tenant from any address`(): List<DynamicTest> {
        // The other clinic of the same database, a tenant in another database, and from the dedicated database outwards.
        val pairs = listOf(clinicA to clinicB, clinicB to clinicA, clinicA to hospital, hospital to clinicA)
        val crossing = pairs.flatMap { (asker, other) -> probesAgainst(asker, other).map { Triple(asker, "against $other", it) } }
        val alone = listOf(clinicA, hospital).flatMap { asker -> forbidden(asker).map { Triple(asker, "in its own database", it) } }

        // A reading that finds nothing of another tenant shows something only if that tenant has rows there.
        val somethingToHide = tenantTables().map { table ->
            DynamicTest.dynamicTest("first, every served tenant holds a row in $table") {
                served.forEach { tenant ->
                    val rows = tenant.database.asAdmin { it.queryForObject("select count(*) from $table where tenant_id = ?", Long::class.java, tenant.id.value)!! }
                    assertThat(rows)
                        .describedAs(
                            "%s holds no row in %s, so the readings of that table below would show nothing. " +
                                "Give each served tenant a row where this class builds its cell (pointTheCoreAtTheCell)", tenant, table,
                        )
                        .isPositive()
                }
            }
        }

        return somethingToHide + (crossing + alone).map { (asker, whom, probe) ->
            DynamicTest.dynamicTest("$asker ${probe.name} ($whom)") {
                val response = sql(asker, *probe.statements.toTypedArray())
                if (probe.answer != null) {
                    assertThat(response.status to response.body.lines().last()).describedAs("%s", response).isEqualTo(200 to probe.answer)
                } else {
                    assertThat(response.status).describedAs("%s", response).isEqualTo(409)
                    assertThat(response.body).contains(probe.refusal)
                }
            }
        } + DynamicTest.dynamicTest("and afterwards every tenant's data is as it was") {
            served.forEach { tenant ->
                assertThat(answers(tenant, "select name_en from facility where id = '${tenant.facility.value}'")).containsExactly("Main facility")
                assertThat(answers(tenant, "select name_en, facility_id from department where id = '${wards.getValue(tenant)}'"))
                    .containsExactly("Synthetic Ward|${tenant.facility.value}")
            }
            cell.databases.forEach { database ->
                assertThat(inTheDatabase(database, "E2E-CROSS")).isEmpty()
                assertThat(database.asAdmin { it.queryForObject("select count(*) from department where code = 'E2E-CROSS'", Long::class.java) }).isZero()
                assertThat(database.asAdmin { it.queryForObject("select count(*) from pg_tables where tablename = 'not_allowed'", Long::class.java) }).isZero()
            }
        }
    }

    @Test
    fun `known limit 3, on record - SQL of an attacker's choosing reaches the other clinic of a shared database, and nobody from a dedicated one`() {
        // The core sets the tenant itself, so code that runs SQL of an attacker's choosing as the
        // core can set another. In a shared database that reaches every clinic in it. The design
        // says so (docs/tenancy.md, known limit 3); the defences are parameters in every query,
        // the code analysis and the security review. If this ever stops being true, change the
        // design's text with it.
        val asTheOtherClinic = answers(clinicA, "select set_config('nitasi.tenant_id', '${clinicB.id}', true)", "select id from facility where code = 'MAIN'")
        assertThat(asTheOtherClinic.last()).isEqualTo(clinicB.facility.value.toString())

        // From the hospital's own database there is nobody else to reach, and it cannot be reached from the clinics'.
        listOf(hospital to clinicA, clinicA to hospital).forEach { (asker, other) ->
            val found = answers(asker, "select set_config('nitasi.tenant_id', '${other.id}', true)", "select count(*) from tenant", "select count(*) from facility")
            assertThat(found.drop(1)).describedAs("%s acting as %s", asker, other).containsExactly("0", "0")
        }
    }

    // ---- No tenant, no data ----

    @Test
    fun `with no tenant there is no data - before sign-in, on another thread, and in work that no request started`() {
        assertRefusedAtTheDoor(401, "sign_in_required") { web.get(clinicA, "$P/facilities", signedInAs = null) }
        assertRefusedAtTheDoor(401, "sign_in_required") { web.post(clinicA, "$P/sql", "select id from tenant", signedInAs = null) }

        // A signed-in request that hands its work to another thread: the tenant does not follow it.
        listOf("platform-thread", "virtual-thread", "common-pool").forEach { how ->
            val handedOn = web.get(clinicA, "$P/on-another-thread?how=$how")
            assertThat(handedOn.status).describedAs("%s: %s", how, handedOn).isEqualTo(409)
            assertThat(handedOn.body).describedAs(how).startsWith("refused: NoTenantBound")
        }

        // Work that no request started, such as a job that forgot to run once for each tenant.
        assertRefusedForWantOfATenant { directory.facilities() }
        assertRefusedForWantOfATenant { transactions.execute { jdbc.queryForList("select id from tenant") } }
        assertRefusedForWantOfATenant { jdbc.queryForList("select id from tenant") }
    }

    @Test
    fun `a second binding inside a request is refused, for another tenant or the same one`() {
        listOf(clinicB, hospital, clinicA).forEach { second ->
            val again = web.get(clinicA, "$P/bind-again?tenant=${second.id}")
            assertThat(again.status).describedAs("%s", again).isEqualTo(409)
            assertThat(again.body).startsWith("refused: TenantAlreadyBound")
        }
    }

    @Test
    fun `outside a transaction a request gets no statement`() {
        val outside = web.post(clinicA, "$P/sql-outside-a-transaction", "select id from tenant")
        assertThat(outside.status).describedAs("%s", outside).isEqualTo(409)
        assertThat(outside.body).startsWith("refused: NoTransaction")
    }

    // ---- Connections shared by tenants ----

    @Test
    fun `one connection used by two clinics in turn carries nothing from the first to the second`() {
        // Clinic A's request leaves on its connection everything that outlives a transaction: its
        // tenant set for the session, an open cursor over its rows, a prepared statement and a lock.
        val left = answers(
            clinicA,
            "select set_config('nitasi.tenant_id', '${clinicA.id}', false)",
            "declare kept_cursor cursor with hold for select id from tenant",
            "prepare kept_plan as select id from tenant",
            "select pg_advisory_lock(4242)",
            "select pg_backend_pid()",
        )
        val connection = left.last()

        // Clinic B asks until it is given the very connection that clinic A used.
        val onTheSameConnection = (1..50).firstNotNullOfOrNull {
            answers(
                clinicB,
                "select pg_backend_pid()",
                "select id from tenant",
                "select count(*) from pg_cursors where name = 'kept_cursor'",
                "select count(*) from pg_prepared_statements where name = 'kept_plan'",
                "select count(*) from pg_locks where locktype = 'advisory' and pid = pg_backend_pid()",
            ).takeIf { it.first() == connection }
        }
        assertThat(onTheSameConnection).describedAs("clinic B was never given the connection that clinic A used, so nothing was shown").isNotNull()
        assertThat(onTheSameConnection!!.drop(1)).containsExactly(clinicB.id.toString(), "0", "0", "0")
    }

    @Test
    fun `many requests at once, writing and reading for three tenants, each see and change only their own`() {
        val rounds = 20
        val prefixes = mapOf(clinicA to "MA", clinicB to "MB", hospital to "MH")
        val pool = Executors.newFixedThreadPool(12)
        try {
            val work = (1..rounds).flatMap { round ->
                prefixes.map { (tenant, prefix) ->
                    Callable {
                        val added = web.post(tenant, "$P/facilities?code=$prefix-$round")
                        // Read with no filter at all, on whichever connection the request is given.
                        val seen = sql(tenant, "select distinct tenant_id from facility")
                        Triple(tenant, added, seen)
                    }
                }
            }
            pool.invokeAll(work).map { it.get() }.forEach { (tenant, added, seen) ->
                assertThat(added.status).describedAs("%s", added).isEqualTo(200)
                assertThat(seen.status to seen.body).describedAs("what %s read", tenant).isEqualTo(200 to tenant.id.toString())
            }
        } finally {
            pool.shutdownNow()
        }

        // What each address lists afterwards: every facility it added, and none that another added.
        prefixes.forEach { (tenant, prefix) ->
            val written = facilities(tenant).keys.filter { it.matches(Regex("M[ABH]-\\d+")) }
            assertThat(written).describedAs("%s", tenant).containsExactlyInAnyOrderElementsOf((1..rounds).map { "$prefix-$it" })
        }
        // And what the databases hold: each row under the tenant that wrote it.
        val expected = prefixes.entries.associate { (tenant, prefix) -> prefix to tenant.id.value }
        val inShared = inTheDatabase(cell.scratch.shared, "M_-")
        val inDedicated = inTheDatabase(cell.scratch.dedicated, "M_-")
        assertThat(inShared).hasSize(2 * rounds)
        assertThat(inDedicated).hasSize(rounds)
        (inShared + inDedicated).forEach { (tenant, code) -> assertThat(tenant).describedAs(code).isEqualTo(expected[code.substringBefore('-')]) }
        assertThat(inDedicated.map { it.first }.toSet()).containsExactly(hospital.id.value)
    }

    // ---- A catalogue that sends a tenant to the wrong place ----

    /**
     * A row of [tenant]'s own, written straight to each table that stands by itself, in a database
     * that does not hold the tenant. The policy lets it through, because the row is the tenant's own;
     * only that table's key to the database's tenant table refuses it (rule T2). The module's own
     * write would not show this for each table: it writes an event with every change, and one
     * refused row undoes them all.
     */
    private fun assertEachTableRefusesARowOf(tenant: SyntheticTenant) {
        mapOf(
            "facility_tenant_id_fkey" to
                "insert into facility (tenant_id, code, name_ar, name_en, time_zone) values ('${tenant.id}', 'E2E-NOT-HELD', 'س', 'Not held', 'Asia/Riyadh')",
            "outbox_event_tenant_id_fkey" to
                "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) " +
                "values ('${tenant.id}', 'Synthetic', 'e2e-not-held', 'synthetic.happened', '{}'::jsonb)",
        ).forEach { (key, insert) ->
            val refused = sql(tenant, insert)
            assertThat(refused.status).describedAs("%s", refused).isEqualTo(409)
            assertThat(refused.body).contains("violates foreign key constraint \"$key\"")
        }
        cell.databases.forEach { database ->
            assertThat(inTheDatabase(database, "E2E-NOT-HELD")).isEmpty()
            assertThat(database.asAdmin { it.queryForObject("select count(*) from outbox_event where aggregate_id = 'e2e-not-held'", Long::class.java) }).isZero()
        }
    }

    @Test
    fun `a tenant that the catalogue sends to a database which does not hold it reads nothing and writes nothing`() {
        assertThat(facilities(lost)).isEmpty()
        assertThat(answers(lost, "select count(*) from tenant", "select count(*) from facility", "select count(*) from outbox_event")).containsExactly("0", "0", "0")

        // The policy would let it write rows of its own; the key to the database's tenant table refuses them (rule T2).
        val refusedWrite = web.post(lost, "$P/facilities?code=E2E-LOST")
        assertThat(refusedWrite.status).describedAs("%s", refusedWrite).isEqualTo(409)
        assertThat(refusedWrite.body).contains("violates foreign key constraint")
        assertEachTableRefusesARowOf(lost)
        assertThat(inTheDatabase(cell.scratch.shared, "E2E-LOST")).isEmpty()
    }

    @Test
    fun `a hospital deliberately sent to the clinics' database finds nothing there and can write nothing`() {
        val scratch = cell.scratch
        fun send(tenant: SyntheticTenant, database: UUID, kind: String) =
            scratch.catalogue.asOwner { it.update("update tenant set database_id = ?, database_kind = ? where id = ?", database, kind, tenant.id.value) }

        // The other direction cannot even be written down: a dedicated database takes one tenant.
        assertThatThrownBy { send(clinicA, scratch.dedicatedId, "dedicated") }.rootCause().hasMessageContaining("tenant_one_in_each_dedicated_database")

        try {
            send(hospital, scratch.sharedId, "shared")
            routing.refreshCatalogue()

            assertThat(web.get(hospital, "/api/test/who-am-i").body).isEqualTo("bound=${hospital.id};database=${scratch.shared.database};tenants=")
            assertThat(facilities(hospital)).isEmpty()
            val refusedWrite = web.post(hospital, "$P/facilities?code=E2E-ASTRAY")
            assertThat(refusedWrite.status).describedAs("%s", refusedWrite).isEqualTo(409)
            assertThat(refusedWrite.body).contains("violates foreign key constraint")
            assertEachTableRefusesARowOf(hospital)
            assertThat(inTheDatabase(scratch.shared, "E2E-ASTRAY")).isEmpty()

            // The clinics whose database it was sent to are as they were, and it sees nothing of theirs.
            assertThat(facilities(clinicA)[TwoTenantCell.FIRST_FACILITY_CODE]).isEqualTo(clinicA.facility.value)
            assertThat(web.get(hospital, "$P/facilities/${clinicA.facility.value}").status).isEqualTo(404)
        } finally {
            send(hospital, scratch.dedicatedId, "dedicated")
            routing.refreshCatalogue()
        }
        assertThat(facilities(hospital)[TwoTenantCell.FIRST_FACILITY_CODE]).isEqualTo(hospital.facility.value)
    }

    // ---- The door ----

    @Test
    fun `a request refused at the door reaches no code and writes nothing`() {
        fun add(code: String, at: SyntheticTenant, signedInAs: SyntheticTenant?) = web.post(at, "$P/facilities?code=$code", signedInAs = signedInAs)
        fun addAt(host: String, code: String, vararg headers: String) = RawHttp.request(port, "POST", host, "$P/facilities?code=$code", "", "Origin: ${cell.tenantOrigin.of(host)}", *headers)
        val ofA = web.browser(clinicA).sessionCookie!!

        assertRefusedAtTheDoor(401, "sign_in_required") { add("E2E-DOOR-1", clinicA, signedInAs = null) }
        // A cookie that the core did not seal as it is: clinic A's own, with one letter changed.
        val changed = ofA.substring(0, 20) + (if (ofA[20] == 'A') 'B' else 'A') + ofA.substring(21)
        assertRefusedAtTheDoor(401, "sign_in_required") { addAt(clinicA.address, "E2E-DOOR-2", "Cookie: ${cell.sessionCookie}=$changed") }
        // A real session of another tenant, carried by hand: the other clinic of the same database, and
        // across databases both ways. It was sealed for its own address and does not open at another.
        assertRefusedAtTheDoor(401, "sign_in_required") { add("E2E-DOOR-3", clinicA, signedInAs = clinicB) }
        assertRefusedAtTheDoor(401, "sign_in_required") { add("E2E-DOOR-4", hospital, signedInAs = clinicA) }
        assertRefusedAtTheDoor(401, "sign_in_required") { add("E2E-DOOR-5", clinicA, signedInAs = hospital) }
        // What only a holder of the session key could make (known limit 3): clinic B's real session
        // sealed for clinic A's address. The binding compares the tenants and refuses it.
        val ofB = cell.sessionIn(web.browser(clinicB))
        assertRefusedAtTheDoor(403, "wrong_tenant") { addAt(clinicA.address, "E2E-DOOR-9", cell.sealedForAnotherAddress(ofB, clinicA.address)) }
        // An address that leads nowhere, whatever the session.
        assertRefusedAtTheDoor(404, null) { addAt("nobody.${cell.baseDomain}", "E2E-DOOR-6", "Cookie: ${cell.sessionCookie}=$ofA") }
        assertRefusedAtTheDoor(404, null) { addAt("localhost", "E2E-DOOR-7", "Cookie: ${cell.sessionCookie}=$ofA") }

        // A suspended clinic, from the core's next reading of the catalogue; the other clinic of its database is served as before.
        try {
            cell.scratch.setStatus(clinicB.id, "suspended")
            routing.refreshCatalogue()
            assertRefusedAtTheDoor(403, "tenant_not_active") { add("E2E-DOOR-8", clinicB, signedInAs = clinicB) }
            assertRefusedAtTheDoor(403, "tenant_not_active") { web.get(clinicB, "$P/facilities") }
            assertThat(facilities(clinicA)).containsKey(TwoTenantCell.FIRST_FACILITY_CODE)
        } finally {
            cell.scratch.setStatus(clinicB.id, "active")
            routing.refreshCatalogue()
        }
        assertThat(facilities(clinicB)).containsKey(TwoTenantCell.FIRST_FACILITY_CODE)

        cell.databases.forEach { database -> assertThat(inTheDatabase(database, "E2E-DOOR")).describedAs(database.database).isEmpty() }
    }

    // ---- Real sessions of one tenant, in every state, at every address ----

    /** What a session of clinic A is answered at an address, with a GET of its facilities. */
    private class Expected(val status: Int, val code: String?)

    private val served200 = Expected(200, null)
    private val signInRequired = Expected(401, "sign_in_required")
    private val nowhere = Expected(404, null)

    /**
     * What [browser], a real session of clinic A, is answered: at clinic A's own address [atOwn];
     * at the other clinic of its database, at the hospital in another database and at an address
     * that leads nowhere, refused at the door. A request that tries to write there reaches no code
     * either, and nothing is written anywhere.
     */
    private fun assertAnswered(browser: BrowserAt, atOwn: Expected, code: String) {
        if (atOwn.status == 200) {
            val own = browser.get("$P/facilities")
            assertThat(own.status).describedAs("at its own address: %s", own).isEqualTo(200)
        } else {
            // Refused at the door itself, before any code: not by a line further in.
            assertRefusedAtTheDoor(atOwn.status, atOwn.code) { browser.get("$P/facilities") }
        }
        val carried = browser.cookieLine()
        listOf(clinicB.address to signInRequired, hospital.address to signInRequired, "nobody.${cell.baseDomain}" to nowhere).forEach { (address, expected) ->
            assertRefusedAtTheDoor(expected.status, expected.code) { RawHttp.get(port, address, "$P/facilities", *carried) }
            assertRefusedAtTheDoor(expected.status, expected.code) {
                RawHttp.request(port, "POST", address, "$P/facilities?code=$code", "", "Origin: ${cell.tenantOrigin.of(address)}", *carried)
            }
        }
        cell.databases.forEach { database -> assertThat(inTheDatabase(database, code)).describedAs(database.database).isEmpty() }
    }

    @TestFactory
    fun `a real session reaches no other tenant in any state - live, signed out, unused, at its end, its account deactivated or locked, its tenant suspended`(): List<DynamicTest> {
        val pages = SignInPagesInTests.shared
        // One check of the person at the instance signs in every browser below, within its minute (rule 14).
        val checked = pages.checkedSession(clinicA)
        fun signedIn() = cell.signedIn(port, clinicA, session = checked)
        val live = signedIn()
        val toSignOut = signedIn()
        val unused = signedIn()
        val atItsEnd = signedIn()
        val deactivated = signedIn()
        val locked = signedIn()
        val suspended = signedIn()
        fun session(browser: BrowserAt): Session = cell.sessionIn(browser)

        return listOf(
            DynamicTest.dynamicTest("live") { assertAnswered(live, served200, "E2E-STATE-LIVE") },
            DynamicTest.dynamicTest("signed out: a copy of its cookie taken before") {
                val copy = cell.browserAt(port, clinicA).apply { cookies.putAll(toSignOut.cookies) }
                assertThat(toSignOut.post(TenantFromAddress.SIGN_OUT_PATH).status).isEqualTo(204)
                assertAnswered(copy, signInRequired, "E2E-STATE-OUT")
            },
            DynamicTest.dynamicTest("thirty minutes without use") {
                cell.asIfEarlier(unused, session(unused), made = 1800, rechecked = 1800)
                assertAnswered(unused, signInRequired, "E2E-STATE-UNUSED")
            },
            DynamicTest.dynamicTest("twelve hours after its sign-in") {
                cell.asIfEarlier(atItsEnd, session(atItsEnd), made = Session.LONGEST.seconds, rechecked = 60)
                assertAnswered(atItsEnd, signInRequired, "E2E-STATE-END")
            },
            DynamicTest.dynamicTest("its account deactivated at the instance") {
                val before = session(deactivated)
                pages.deactivate(clinicA)
                try {
                    // Until its re-check is due the session goes on at its own address (known limit 4), and nowhere else.
                    assertAnswered(deactivated, served200, "E2E-STATE-DEACTIVATED")
                    cell.asIfEarlier(deactivated, before, made = 301, rechecked = 301)
                    assertAnswered(deactivated, signInRequired, "E2E-STATE-DEACTIVATED")
                } finally {
                    pages.reactivate(clinicA)
                }
            },
            DynamicTest.dynamicTest("its account locked at the instance") {
                val before = session(locked)
                pages.lock(clinicA)
                try {
                    assertAnswered(locked, served200, "E2E-STATE-LOCKED")
                    cell.asIfEarlier(locked, before, made = 301, rechecked = 301)
                    assertAnswered(locked, signInRequired, "E2E-STATE-LOCKED")
                } finally {
                    pages.unlock(clinicA)
                }
            },
            DynamicTest.dynamicTest("its tenant suspended") {
                try {
                    cell.scratch.setStatus(clinicA.id, "suspended")
                    routing.refreshCatalogue()
                    assertAnswered(suspended, Expected(403, "tenant_not_active"), "E2E-STATE-SUSPENDED")
                } finally {
                    cell.scratch.setStatus(clinicA.id, "active")
                    routing.refreshCatalogue()
                }
                assertThat(suspended.get("$P/facilities").status).isEqualTo(200)
            },
        )
    }


    @Test
    fun `a tenant created while the core runs is served from the next reading of the catalogue, apart from the rest`() {
        val new = cell.createTenant("clinic-new", cell.scratch.shared, "عيادة تجريبية جديدة", "Synthetic New Clinic")

        // The core has not read the catalogue since, so the address still leads nowhere, whatever
        // the session; nobody can sign in there yet either.
        assertRefusedAtTheDoor(404, null) { RawHttp.get(port, new.address, "$P/facilities", *web.browser(clinicA).cookieLine()) }
        assertRefusedAtTheDoor(404, null) { RawHttp.get(port, new.address, TenantFromAddress.START_PATH) }
        routing.refreshCatalogue()

        assertThat(facilities(new)).isEqualTo(mapOf(TwoTenantCell.FIRST_FACILITY_CODE to new.facility.value))
        // Read with no filter at all, in a database that it shares with two clinics.
        assertThat(answers(new, "select distinct tenant_id from facility")).containsExactly(new.id.toString())
        assertThat(answers(clinicA, "select count(*) from facility where tenant_id = '${new.id}'")).containsExactly("0")
        served.forEach { other ->
            assertThat(web.get(other, "$P/facilities/${new.facility.value}").status).describedAs("%s asks for the new clinic's facility", other).isEqualTo(404)
            assertThat(web.get(new, "$P/facilities/${other.facility.value}").status).describedAs("the new clinic asks for the facility of %s", other).isEqualTo(404)
        }
    }

    @Test
    fun `a database whose login could get round the protection is not served, its tenant is answered 503, and the rest are served`() {
        // Why the core refuses it: with a tenant preset on the login, a statement succeeds with no
        // transaction and no binding (rule R5), so nothing the core does would be holding the line.
        val withNoTenantSet = databaseWithABrokenLogin.asCore { it.queryForList("select id from tenant", UUID::class.java) }
        assertThat(withNoTenantSet).containsExactly(behindABrokenLogin.id.value)

        val refused = web.get(behindABrokenLogin, "$P/facilities")
        assertThat(refused.status to refused.body).isEqualTo(503 to """{"error":"tenant_unavailable"}""")
        served.forEach { tenant -> assertThat(facilities(tenant)).describedAs("%s", tenant).containsKey(TwoTenantCell.FIRST_FACILITY_CODE) }

        // Put right, the database is served from the core's next check, with no restart.
        TestDatabases.admin().use { it.execute("alter role ${databaseWithABrokenLogin.login} reset nitasi.tenant_id") }
        routing.databases.checkDatabases()
        assertThat(facilities(behindABrokenLogin)).isEqualTo(mapOf(TwoTenantCell.FIRST_FACILITY_CODE to behindABrokenLogin.facility.value))
    }
}
