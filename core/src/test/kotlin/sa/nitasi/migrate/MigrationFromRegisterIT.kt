package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.TestDatabases
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * The migration step reads its databases from the catalogue, inspects them and checks their
 * version (docs/tenancy.md, "Changing the databases"). Everything here happens in scratch
 * databases made for the test, never in the development ones: a scratch catalogue, and up to
 * three scratch tenant databases that start empty, as a database does when it is first made.
 *
 * Each test plants one fault and requires the step to name it and to stop where the design says.
 */
@Tag("integration")
class MigrationFromRegisterIT {

    private val empty = { _: String, _: String, _: String -> 0 }
    private val one = ScratchTenantDatabase("regone", empty)
    private val two = ScratchTenantDatabase("regtwo", empty)
    private val three = ScratchTenantDatabase("regthree", empty)
    private val catalogue = ScratchTenantDatabase("regcat", CatalogueMigrations::migrate)
    private val all = listOf(one, two, three, catalogue)

    /**
     * The tenant migrations of this build, "1", "2", ..., read from the files themselves rather
     * than written here, so that a new migration does not need a change to this test.
     */
    private val versions: List<String> = File(javaClass.getResource("/db/migration")!!.toURI())
        .list { _, name -> name.matches(Regex("""V\d+__.+\.sql""")) }!!
        .map { it.removePrefix("V").substringBefore("__") }
        .sortedBy { it.toInt() }
        .also { check(it.size >= 2) { "Expected at least two tenant migrations, found $it" } }
    private val latest = versions.last()
    private val previous = versions[versions.size - 2]

    private val server = URI(TestDatabases.adminUrl.removePrefix("jdbc:"))

    /** A database as the register would list it, naming the scratch owner's credential. */
    private fun registered(database: ScratchTenantDatabase, name: String = database.database) = RegisteredDatabase(
        UUID.randomUUID(), "shared", server.host, server.port.takeIf { it > 0 } ?: 5432, name, "scratch/${database.owner}",
    )

    /** The scratch owners' logins, by the credential name that [registered] gives. */
    private val credentials = CredentialSource { name ->
        all.firstOrNull { "scratch/${it.owner}" == name }?.ownerCredential
            ?: throw IllegalStateException("No such scratch credential: $name")
    }

    @BeforeEach
    fun create() = all.forEach { it.create() }

    @AfterEach
    fun remove() = all.forEach { it.remove() }

    private fun migrateFully(database: ScratchTenantDatabase) {
        val owner = database.ownerCredential
        TenantMigrations.migrate(database.jdbcUrl, owner.user, owner.password)
    }

    private fun hasHistory(database: ScratchTenantDatabase) =
        database.asOwner { it.queryForObject("select to_regclass('public.flyway_schema_history') is not null", Boolean::class.java)!! }

    private fun historyRows(database: ScratchTenantDatabase) =
        database.asOwner { it.queryForList("select version from flyway_schema_history order by installed_rank", String::class.java) }

    private fun settingsFor(allowNone: Boolean = false) = catalogue.ownerCredential.let {
        MigrationSettings(catalogue.jdbcUrl, it.user, it.password, allowNone)
    }

    private fun register(vararg databases: ScratchTenantDatabase) = catalogue.asOwner { jdbc ->
        databases.forEach {
            jdbc.update(
                "insert into tenant_database (kind, host, port, database_name, credential_name, owner_credential_name) values ('shared', ?, ?, ?, ?, ?)",
                server.host, server.port.takeIf { p -> p > 0 } ?: 5432, it.database, "scratch/core/${it.database}", "scratch/${it.owner}",
            )
        }
    }

    // The register is the list

    @Test
    fun `migrates the databases that the catalogue lists, and only those`() {
        register(one, two)

        migrateEverything(settingsFor(), credentials)

        listOf(one, two).forEach {
            assertThat(historyRows(it)).describedAs(it.database).containsExactlyElementsOf(versions)
            assertThat(it.asCore { jdbc -> SchemaVersion.problem(jdbc) }).describedAs(it.database).isNull()
        }
        // Not in the register, so not touched, though the step could have logged in to it.
        assertThat(hasHistory(three)).isFalse()
    }

    @Test
    fun `a database that is added to the register is migrated by the next run`() {
        register(one)
        migrateEverything(settingsFor(), credentials)
        assertThat(hasHistory(two)).isFalse()

        register(two)
        migrateEverything(settingsFor(), credentials)

        assertThat(historyRows(two)).containsExactlyElementsOf(versions)
    }

    @Test
    fun `a catalogue that lists no database is refused, unless a new cell says it has none`() {
        assertThatThrownBy { migrateEverything(settingsFor(), credentials) }
            .hasMessageContaining("lists no tenant database")
            .hasMessageContaining(MigrationSettings.ALLOW_NO_DATABASES)

        migrateEverything(settingsFor(allowNone = true), credentials)
    }

    // Faults, each named, and the step stops where the design says

    @Test
    fun `a database that breaks the rules is not migrated, and the step stops there`() {
        migrateFully(two)
        // Someone removes a lock by hand, and the release has a migration waiting for this database.
        two.asOwner {
            it.execute("alter table outbox_event no force row level security")
            it.execute("delete from flyway_schema_history where version = '$latest'")
        }
        val before = historyRows(two)

        assertThatThrownBy {
            TenantMigrations.migrateAll(listOf(registered(one), registered(two), registered(three)), credentials)
        }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Migrating ${registered(two).toString().substringBefore(" (")}")
            .hasMessageContaining("The 1 database(s) before it are migrated; it and the 1 after it are not")
            .hasMessageContaining("It was not migrated, because it breaks the rules in docs/tenancy.md")
            .hasMessageContaining("T6")
            .hasMessageContaining("public.outbox_event")

        assertThat(historyRows(one)).describedAs("before it").containsExactlyElementsOf(versions)
        assertThat(historyRows(two)).describedAs("it, refused before the migration ran").isEqualTo(before)
        assertThat(hasHistory(three)).describedAs("after it").isFalse()
    }

    @Test
    fun `a migration that makes a table without isolation is named after it ran, and the release stops`() {
        val owner = one.ownerCredential

        assertThatThrownBy {
            TenantMigrations.migrateChecked(
                one.jdbcUrl, owner.user, owner.password,
                listOf(TenantMigrations.LOCATION, "classpath:db/planted"),
            )
        }
            .hasMessageContaining("It was migrated, and now breaks the rules in docs/tenancy.md")
            .hasMessageContaining("Do not release")
            .hasMessageContaining("public.planted_leak")
    }

    @Test
    fun `a database that is behind is named by the version check, as the core's own login sees it`() {
        migrateFully(one)
        assertThat(one.asCore { SchemaVersion.problem(it) }).isNull()

        one.asOwner { it.execute("delete from flyway_schema_history where version = '$latest'") }

        assertThat(one.asCore { SchemaVersion.problem(it) }).isEqualTo("it is at version $previous and this build needs $latest")
    }

    @Test
    fun `a database that cannot be reached is named, and the ones before it stay migrated`() {
        val missing = registered(two, name = "nitasi_regmissing_scratch")

        assertThatThrownBy { TenantMigrations.migrateAll(listOf(registered(one), missing, registered(three)), credentials) }
            .hasMessageContaining("nitasi_regmissing_scratch")
            .hasMessageContaining("The 1 database(s) before it are migrated; it and the 1 after it are not")

        assertThat(historyRows(one)).containsExactlyElementsOf(versions)
        assertThat(hasHistory(three)).isFalse()
    }

    @Test
    fun `a credential that is not available is named by its variable, before anything is changed in that database`() {
        val none = EnvironmentCredentials { null }

        assertThatThrownBy { TenantMigrations.migrateAll(listOf(registered(one)), none) }
            .hasMessageContaining("\"scratch/${one.owner}\" is not available")
            .hasMessageContaining("NITASI_CREDENTIAL_SCRATCH_${one.owner.uppercase()}_USER is not set")

        assertThat(hasHistory(one)).isFalse()
    }

    @Test
    fun `two credential names that read the same variables are refused before any database is migrated`() {
        val a = registered(one).copy(ownerCredentialName = "scratch/a-b")
        val b = registered(three).copy(ownerCredentialName = "scratch/a.b")

        assertThatThrownBy { TenantMigrations.migrateAll(listOf(a, b), credentials) }
            .hasMessageContaining("scratch/a-b and scratch/a.b")

        assertThat(hasHistory(one)).isFalse()
        assertThat(hasHistory(three)).isFalse()
    }

    @Test
    fun `a new database is migrated, inspected afterwards and brought to the version of this build`() {
        val owner = one.ownerCredential

        val applied = TenantMigrations.migrateChecked(one.jdbcUrl, owner.user, owner.password)

        assertThat(applied).isEqualTo(versions.size)
        assertThat(TenantMigrations.structureProblems(one.jdbcUrl, owner.user, owner.password)).isEmpty()
        assertThat(one.asOwner { SchemaVersion.problem(it) }).isNull()
    }
}
