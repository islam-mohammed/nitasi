package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.entry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.simple.JdbcClient
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.asTenant
import sa.nitasi.core.organisation.Code
import sa.nitasi.core.organisation.NewFacility
import sa.nitasi.core.organisation.OrganisationEvents
import sa.nitasi.core.organisation.Names
import sa.nitasi.core.organisation.internal.JdbcOrganisation
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.ScratchCell
import java.time.ZoneId
import java.util.UUID

/**
 * The command that creates a tenant (docs/tenancy.md, "Creating a tenant"), over a scratch cell
 * built by the real migrations: a catalogue, a shared database that already holds two synthetic
 * clinics, a dedicated one that holds a synthetic hospital, and three more dedicated databases
 * that are registered and empty. Nothing here touches the development databases.
 *
 * What is proven: what the command writes and where, that the core reads it as it reads any
 * tenant's data, and that each way it can fail leaves the cell as the design says.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class CreateTenantIT {

    private val cell = ScratchCell("create")
    private val emptyOne = ScratchTenantDatabase("create_d2")
    private val emptyTwo = ScratchTenantDatabase("create_d3")
    private val emptyThree = ScratchTenantDatabase("create_d4")
    private val domain = "nitasi.test"

    private lateinit var routing: ScratchCell.Routing
    private lateinit var creation: TenantCreation

    /** The scratch owners' logins, by the credential name the scratch register gives them. */
    private val owners = CredentialSource { name ->
        listOf(cell.shared, cell.dedicated, emptyOne, emptyTwo, emptyThree).firstOrNull { "scratch/owner/${it.database}" == name }?.ownerCredential
            ?: throw IllegalStateException("No such scratch credential: $name")
    }

    @BeforeAll
    fun start() {
        cell.create()
        listOf(emptyOne, emptyTwo, emptyThree).forEach {
            it.create()
            cell.registerAt(cell.serverHost, cell.serverPort, it, "dedicated")
        }
        val owner = cell.catalogue.ownerCredential
        creation = TenantCreation(MigrationSettings(cell.catalogue.jdbcUrl, owner.user, owner.password), owners, domain)
        routing = cell.routing()
        assertThat(routing.refresh()).isTrue()
    }

    @AfterAll
    fun stop() {
        routing.close()
        listOf(emptyOne, emptyTwo, emptyThree).forEach { it.remove() }
        cell.remove()
    }

    private val facility = FirstFacility("MAIN", "المنشأة الرئيسية", "Main facility", "Asia/Riyadh")

    private fun tenant(shortName: String, database: String = cell.shared.database, domains: List<String> = emptyList(), languages: List<String> = listOf("ar", "en")) =
        NewTenant(shortName, "عيادة $shortName", "Synthetic $shortName", database, languages, domains, firstFacility = facility)

    private fun catalogueRows(sql: String, vararg args: Any) = cell.catalogue.asOwner { it.queryForList(sql, *args) }

    private fun tenantCount() = cell.catalogue.asOwner { it.queryForObject("select count(*) from tenant", Long::class.java)!! }
    private fun addressCount() = cell.catalogue.asOwner { it.queryForObject("select count(*) from tenant_address", Long::class.java)!! }

    /** What a tenant's database holds of it, read as the owner role with the tenant set. */
    private fun inDatabase(database: ScratchTenantDatabase, id: UUID, sql: String) =
        database.asOwner { owner -> owner.asTenant(id) { it.queryForList(sql) } }

    // What it writes

    @Test
    fun `creates a tenant in a shared database, active, with its addresses and its first facility`() {
        val created = creation.create(tenant("new-clinic", domains = listOf("portal.new-clinic.example"), languages = listOf("en", "ar")))

        val row = catalogueRows("select * from tenant where id = ?", created.id).single()
        assertThat(row["status"]).isEqualTo("active")
        assertThat(row["short_name"]).isEqualTo("new-clinic")
        assertThat(row["database_kind"]).isEqualTo("shared")
        assertThat(row["display_name_en"]).isEqualTo("Synthetic new-clinic")
        assertThat(row["languages"].toString()).isEqualTo("{en,ar}")
        assertThat(row["database_id"]).isEqualTo(cell.sharedId)
        assertThat(catalogueRows("select host, sign_in_host from tenant_address where tenant_id = ? order by host", created.id).map { it["host"] to it["sign_in_host"] })
            .containsExactly("new-clinic.$domain" to "new-clinic.login.$domain", "portal.new-clinic.example" to "login.portal.new-clinic.example")
        assertThat(created.addresses).containsExactly("new-clinic.$domain", "portal.new-clinic.example")
        assertThat(created.signInAddresses).containsExactly(
            entry("new-clinic.$domain", "new-clinic.login.$domain"), entry("portal.new-clinic.example", "login.portal.new-clinic.example"),
        )

        // The core reads them with the rest of the catalogue: each address its own, and nothing for an address it does not know.
        assertThat(routing.refresh()).isTrue()
        val snapshot = routing.catalogue.snapshot!!
        assertThat(snapshot.signInAddressOf("new-clinic.$domain")).isEqualTo("new-clinic.login.$domain")
        assertThat(snapshot.signInAddressOf("portal.new-clinic.example")).isEqualTo("login.portal.new-clinic.example")
        assertThat(snapshot.signInAddressOf("new-clinic.login.$domain")).isNull()
        assertThat(snapshot.signInAddressOf("nowhere.$domain")).isNull()

        // The same ID in the tenant's own database, with its first facility and the event for it.
        assertThat(inDatabase(cell.shared, created.id, "select id, legal_name_en from tenant").single()["legal_name_en"]).isEqualTo("Synthetic new-clinic")
        val facilities = inDatabase(cell.shared, created.id, "select id, tenant_id, code, name_en, time_zone, active from facility")
        assertThat(facilities).hasSize(1)
        assertThat(facilities.single()["id"]).isEqualTo(created.facilityId)
        assertThat(facilities.single()["tenant_id"]).isEqualTo(created.id)
        assertThat(facilities.single()["code"]).isEqualTo("MAIN")
        assertThat(facilities.single()["time_zone"]).isEqualTo("Asia/Riyadh")
        assertThat(facilities.single()["active"]).isEqualTo(true)
        val event = inDatabase(cell.shared, created.id, "select event_type, aggregate_type, aggregate_id from outbox_event").single()
        assertThat(event["event_type"]).isEqualTo(OrganisationEvents.FACILITY_ADDED)
        assertThat(event["aggregate_type"]).isEqualTo(OrganisationEvents.FACILITY)
        assertThat(event["aggregate_id"]).isEqualTo(created.facilityId.toString())
    }

    @Test
    fun `the core serves the new tenant after its next reading of the catalogue, and its data stays its own`() {
        val first = creation.create(tenant("served-one"))
        val second = creation.create(tenant("served-two"))
        assertThat(routing.refresh()).isTrue()

        fun facilityIds(tenant: UUID) = routing.asTenant(TenantId.of(tenant)) { it.queryForList("select id from facility", UUID::class.java) }
        assertThat(facilityIds(first.id)).containsExactly(first.facilityId)
        assertThat(facilityIds(second.id)).containsExactly(second.facilityId)
        // The two clinics that were there before see none of it, and it sees none of theirs.
        assertThat(facilityIds(cell.clinicA.value)).doesNotContain(first.facilityId, second.facilityId)
        assertThat(routing.asTenant(TenantId.of(first.id)) { it.queryForList("select id from tenant", UUID::class.java) }).containsExactly(first.id)
    }

    @Test
    fun `the first facility's event is the one the organisation module writes, and the module carries on from it`() {
        val created = creation.create(tenant("module-clinic"))
        assertThat(routing.refresh()).isTrue()
        val organisation = JdbcOrganisation(JdbcClient.create(routing.dataSource))
        val id = TenantId.of(created.id)

        val written = routing.asTenant(id) { organisation.facilities().single() }
        assertThat(written.code.value).isEqualTo("MAIN")
        assertThat(written.timeZone).isEqualTo(ZoneId.of("Asia/Riyadh"))

        // A facility added by the module afterwards has an event of the same shape.
        TenantBinder.bind(id) {
            routing.transactions.execute { organisation.addFacility(NewFacility(Code.of("NORTH"), Names("الشمال", "North"), ZoneId.of("Asia/Riyadh"))) }
        }
        val keys = "select event_type, (select array_agg(k order by k) from jsonb_object_keys(payload) k)::text as keys, payload ->> 'schemaVersion' as version from outbox_event order by id"
        val events = routing.asTenant(id) { it.queryForList(keys) }
        assertThat(events).hasSize(2)
        assertThat(events.map { it["event_type"] }).containsOnly(OrganisationEvents.FACILITY_ADDED)
        assertThat(events[0]["keys"]).isEqualTo(events[1]["keys"])
        assertThat(events[0]["version"]).isEqualTo(events[1]["version"])
    }

    @Test
    fun `a dedicated database takes its one tenant, with its own domain as well`() {
        val created = creation.create(tenant("hospital-d", emptyOne.database, listOf("portal.hospital-d.example")))

        assertThat(catalogueRows("select database_kind, status from tenant where id = ?", created.id).single())
            .containsEntry("database_kind", "dedicated").containsEntry("status", "active")
        assertThat(inDatabase(emptyOne, created.id, "select code from facility").map { it["code"] }).containsExactly("MAIN")
        assertThat(emptyOne.asAdmin { it.queryForObject("select count(*) from tenant", Long::class.java) }).isNotZero()
    }

    // What it refuses, before it writes anything

    private fun assertNothingWritten(refused: () -> Unit, message: String) {
        val tenants = tenantCount()
        val addresses = addressCount()
        assertThatThrownBy(refused).hasMessageContaining(message)
        assertThat(tenantCount()).describedAs("tenants").isEqualTo(tenants)
        assertThat(addressCount()).describedAs("addresses").isEqualTo(addresses)
    }

    @Test
    fun `refuses a short name or an address that is taken`() {
        creation.create(tenant("taken-name", domains = listOf("portal.taken.example")))

        assertNothingWritten({ creation.create(tenant("taken-name")) }, "short name taken-name exists already (active)")
        assertNothingWritten(
            { creation.create(tenant("other-name", domains = listOf("portal.taken.example"))) },
            "the address portal.taken.example is taken already, as an address of another tenant",
        )
        // The Nitasi address of a tenant that exists is taken too, by whatever name it is asked for.
        assertNothingWritten({ creation.create(tenant("x", domains = listOf("taken-name.$domain"))) }, "taken-name.$domain is taken already, as an address")
    }

    @Test
    fun `an address and a sign-in address never stand for each other, across tenants`() {
        creation.create(tenant("sign-in-owner", domains = listOf("his.sign-in.example")))

        // Another tenant's sign-in address may not become an address.
        assertNothingWritten(
            { creation.create(tenant("sign-in-a", domains = listOf("login.his.sign-in.example"))) },
            "the address login.his.sign-in.example is taken already, as the sign-in address of his.sign-in.example",
        )
        // An address may not become another tenant's sign-in address: a tenant whose own domain is
        // her.sign-in.example would sign in at login.her.sign-in.example, an address already.
        creation.create(tenant("sign-in-b", domains = listOf("login.her.sign-in.example")))
        assertNothingWritten(
            { creation.create(tenant("sign-in-c", domains = listOf("her.sign-in.example"))) },
            "the sign-in address login.her.sign-in.example of her.sign-in.example is taken already, as an address of another tenant",
        )
    }

    @Test
    fun `refuses a second tenant in a dedicated database, and a database that is not registered`() {
        assertNothingWritten({ creation.create(tenant("second-hospital", cell.dedicated.database)) }, "is a dedicated database and holds a tenant already")
        assertNothingWritten({ creation.create(tenant("lost", "nitasi_nowhere")) }, "is not registered in the catalogue")
    }

    @Test
    fun `refuses a request that breaks a rule, naming each one, before it reads or writes anything`() {
        assertNothingWritten(
            { creation.create(tenant("Bad_Name", languages = listOf("fr"))) },
            "--short-name",
        )
        assertThatThrownBy { creation.create(tenant("Bad_Name", languages = listOf("fr"))) }.hasMessageContaining("--languages")
    }

    @Test
    fun `refuses a database that is behind this build`() {
        emptyTwo.asOwner { it.update("delete from flyway_schema_history where version = ?", SchemaVersion.expected().version) }
        try {
            assertNothingWritten({ creation.create(tenant("behind", emptyTwo.database)) }, "is not at the version of this build")
        } finally {
            // Put back what the plant removed, by migrating the scratch database again.
            emptyTwo.remove()
            emptyTwo.create()
        }
    }

    // What it leaves behind when it fails part-way

    @Test
    fun `a failure in the tenant's database takes the tenant out of the catalogue again`() {
        val tenants = tenantCount()
        val addresses = addressCount()
        emptyTwo.asOwner { it.execute("alter table facility add constraint planted_refusal check (false)") }
        try {
            assertThatThrownBy { creation.create(tenant("half-made", emptyTwo.database, listOf("portal.half-made.example"))) }
                .hasMessageContaining("Nothing was created in")
                .hasMessageContaining("was taken out of the catalogue again")
        } finally {
            emptyTwo.asOwner { it.execute("alter table facility drop constraint planted_refusal") }
        }
        assertThat(tenantCount()).isEqualTo(tenants)
        assertThat(addressCount()).isEqualTo(addresses)
        // And nothing stayed in the database: its transaction was one.
        assertThat(emptyTwo.asAdmin { it.queryForObject("select count(*) from tenant", Long::class.java) }).isZero()
        // The name is free again.
        assertThat(creation.statusOf("half-made")).isNull()
    }

    @Test
    fun `when the catalogue cannot make the tenant active, the tenant stays set up and served nowhere, and the message says so`() {
        cell.catalogue.asOwner {
            it.execute("create function refuse_active() returns trigger language plpgsql as \$\$ begin raise exception 'planted refusal'; end \$\$")
            it.execute("create trigger refuse_active before update on tenant for each row when (new.status = 'active') execute function refuse_active()")
        }
        try {
            assertThatThrownBy { creation.create(tenant("unfinished")) }
                .hasMessageContaining("is still setting_up and so served nowhere")
                .hasMessageContaining("Set its status to active")
        } finally {
            cell.catalogue.asOwner {
                it.execute("drop trigger refuse_active on tenant")
                it.execute("drop function refuse_active()")
            }
        }
        assertThat(creation.statusOf("unfinished")).isEqualTo("setting_up")
        val created = catalogueRows("select id from tenant where short_name = 'unfinished'").single()["id"] as UUID

        // The tenant is in its database, and the core refuses it all the same.
        assertThat(inDatabase(cell.shared, created, "select id from facility")).hasSize(1)
        assertThat(routing.refresh()).isTrue()
        assertThatThrownBy { routing.asTenant(TenantId.of(created)) { it.queryForList("select 1") } }
            .rootCause()
            .isInstanceOfSatisfying(TenantNotServed::class.java) { assertThat(it.reason).isEqualTo(TenantNotServed.Reason.TENANT_NOT_ACTIVE) }

        // A new run is refused by name, so nothing is made twice.
        assertThatThrownBy { creation.create(tenant("unfinished")) }.hasMessageContaining("exists already (setting_up)")
    }

    // The three synthetic tenants of a developer machine

    @Test
    fun `makes the three development tenants once, and leaves them alone the next time`() {
        val wanted = DevelopmentDatabases(
            listOf("shared" to cell.shared.database, "dedicated" to emptyThree.database), cell.serverHost, cell.serverPort, "local/owner",
        )
        val before = tenantCount()

        DevelopmentTenants.create(creation, wanted)

        assertThat(tenantCount()).isEqualTo(before + 3)
        val made = catalogueRows("select short_name, status, database_kind from tenant where short_name like 'demo-%' order by short_name")
        assertThat(made.map { it["short_name"] }).containsExactly("demo-clinic-a", "demo-clinic-b", "demo-hospital-c")
        assertThat(made.map { it["status"] }).containsOnly("active")
        assertThat(made.map { it["database_kind"] }).containsExactly("shared", "shared", "dedicated")
        val signIn = "select host, sign_in_host from tenant_address where host like 'demo-%' order by host"
        assertThat(catalogueRows(signIn).map { it["host"] to it["sign_in_host"] }).containsExactly(
            "demo-clinic-a.$domain" to "demo-clinic-a.login.$domain",
            "demo-clinic-b.$domain" to "demo-clinic-b.login.$domain",
            "demo-hospital-c.$domain" to "demo-hospital-c.login.$domain",
        )

        // A developer machine whose tenants were made before sign-in addresses were kept: the next
        // run gives them theirs, and changes nothing else.
        cell.catalogue.asOwner { it.update("update tenant_address set sign_in_host = null where host in (?, ?)", "demo-clinic-a.$domain", "demo-hospital-c.$domain") }
        DevelopmentTenants.create(creation, wanted)
        assertThat(tenantCount()).isEqualTo(before + 3)
        assertThat(catalogueRows(signIn).map { it["host"] to it["sign_in_host"] }).containsExactly(
            "demo-clinic-a.$domain" to "demo-clinic-a.login.$domain",
            "demo-clinic-b.$domain" to "demo-clinic-b.login.$domain",
            "demo-hospital-c.$domain" to "demo-hospital-c.login.$domain",
        )
        assertThat(creation.fillMissingSignInAddresses("demo-clinic-a")).isZero()
    }

    @Test
    fun `the running core cannot create a tenant, whatever it is handed`() {
        // The core's own logins can read the catalogue and nothing more: the command needs the owner's.
        assertThatThrownBy {
            Register.inTransaction(cell.catalogue.jdbcUrl, cell.catalogue.coreCredential.user, cell.catalogue.coreCredential.password) {
                it.update("insert into tenant_address (host, tenant_id) values ('forged.nitasi.test', ?)", cell.clinicA.value)
            }
        }.rootCause().hasMessageContaining("permission denied")
    }
}
