package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import sa.nitasi.core.TestDatabases
import sa.nitasi.core.TestDatabases.use

/**
 * The migration step against the real databases. `integrationTest` has already run it once
 * (`./gradlew migrate`), which registered the two development databases in the catalogue and
 * migrated everything the catalogue lists, so every database here is at the current version.
 */
@Tag("integration")
class MigrationStepIT {

    private val settings = TestDatabases.migrationSettings()
    private val databases = TestDatabases.registeredDatabases()

    @Test
    fun `the catalogue lists the two development databases, and the step took them from there`() {
        assertThat(databases.map { it.name to it.kind })
            .contains("nitasi_shared_01" to "shared", "nitasi_dedicated_01" to "dedicated")
        // Each names the owner credential that the step used to log in.
        assertThat(databases.map { it.ownerCredentialName }).containsOnly("local/owner")
    }

    @Test
    fun `every registered database is migrated, and its tables belong to the owner role`() {
        databases.forEach { database ->
            val owner = TestDatabases.owner(database)
            TestDatabases.connect(database.url, owner.user, owner.password).use { jdbc ->
                val tableOwner = jdbc.queryForObject(
                    "select pg_get_userbyid(relowner) from pg_class where oid = to_regclass('outbox_event')",
                    String::class.java,
                )
                assertThat(tableOwner).describedAs(database.toString()).isEqualTo(owner.user)
            }
        }
    }

    @Test
    fun `every registered database is at the version of this build, and keeps the rules`() {
        databases.forEach { database ->
            val owner = TestDatabases.owner(database)
            assertThat(TenantMigrations.structureProblems(database.url, owner.user, owner.password))
                .describedAs(database.toString())
                .isEmpty()
            TestDatabases.connect(database.url, owner.user, owner.password).use {
                assertThat(SchemaVersion.problem(it)).describedAs(database.toString()).isNull()
            }
        }
    }

    @Test
    fun `the core's own login can check the version of its database`() {
        val core = TestDatabases.connect(
            TestDatabases.setting("NITASI_DB_URL"),
            TestDatabases.setting("NITASI_DB_USER"),
            TestDatabases.setting("NITASI_DB_PASSWORD"),
        )

        core.use { assertThat(SchemaVersion.problem(it)).isNull() }
    }

    @Test
    fun `the catalogue is migrated with its own migrations, and has none of a tenant database's tables`() {
        TestDatabases.connect(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword).use { owner ->
            val tables = owner.queryForList(
                "select tablename from pg_tables where schemaname = 'public' order by 1",
                String::class.java,
            )
            assertThat(tables).containsExactly("flyway_schema_history", "tenant", "tenant_address", "tenant_database")
        }
    }

    @Test
    fun `each set of migrations is refused on the other's database, and changes nothing there`() {
        val tenantDatabase = databases.first()
        val tenantOwner = TestDatabases.owner(tenantDatabase)
        fun history(url: String, user: String, password: String) = TestDatabases.connect(url, user, password).use {
            it.queryForList("select checksum::text || ' ' || script from flyway_schema_history order by installed_rank", String::class.java)
        }
        val catalogueHistory = { history(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword) }
        val tenantHistory = { history(tenantDatabase.url, tenantOwner.user, tenantOwner.password) }
        val before = catalogueHistory() to tenantHistory()

        assertThatThrownBy { TenantMigrations.migrate(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword) }
            .hasMessageContaining("Validate failed")
        assertThatThrownBy { CatalogueMigrations.migrate(tenantDatabase.url, tenantOwner.user, tenantOwner.password) }
            .hasMessageContaining("Validate failed")

        assertThat(catalogueHistory() to tenantHistory()).isEqualTo(before)
    }

    @Test
    fun `running it again changes nothing`() {
        assertThat(CatalogueMigrations.migrate(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword)).isZero()
        databases.forEach { database ->
            val owner = TestDatabases.owner(database)
            assertThat(TenantMigrations.migrateChecked(database.url, owner.user, owner.password))
                .describedAs(database.toString())
                .isZero()
        }
    }

    @Test
    fun `registering the development databases again adds nothing`() {
        val wanted = DevelopmentDatabases.from { System.getenv(it) }

        DevelopmentRegistration.register(settings, wanted)

        assertThat(TestDatabases.registeredDatabases()).isEqualTo(databases)
    }

    @Test
    fun `refuses to migrate as a superuser`() {
        assertThatThrownBy {
            TenantMigrations.migrate(
                databases.first().url,
                TestDatabases.setting("NITASI_TEST_ADMIN_DB_USER"),
                TestDatabases.setting("NITASI_TEST_ADMIN_DB_PASSWORD"),
            )
        }.hasMessageContaining("is a superuser")
    }

    @Test
    fun `refuses to migrate as the core's login role`() {
        assertThatThrownBy {
            TenantMigrations.migrate(
                TestDatabases.setting("NITASI_DB_URL"),
                TestDatabases.setting("NITASI_DB_USER"),
                TestDatabases.setting("NITASI_DB_PASSWORD"),
            )
        }.hasMessageContaining("does not own the database")
    }
}
