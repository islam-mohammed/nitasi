package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import sa.nitasi.core.TestDatabases
import sa.nitasi.core.TestDatabases.use

/**
 * The migration step against the real databases. `integrationTest` has already run it once
 * (`./gradlew migrate`), so every database here is at the current version.
 */
@Tag("integration")
class MigrationStepIT {

    private val settings = MigrationSettings.from(TestDatabases::setting)

    @Test
    fun `every tenant database is migrated, and its tables belong to the owner role`() {
        assertThat(settings.databaseUrls).hasSizeGreaterThanOrEqualTo(2)
        settings.databaseUrls.forEach { url ->
            TestDatabases.connect(url, settings.user, settings.password).use { owner ->
                val tableOwner = owner.queryForObject(
                    "select pg_get_userbyid(relowner) from pg_class where oid = to_regclass('outbox_event')",
                    String::class.java,
                )
                assertThat(tableOwner).describedAs(url).isEqualTo(settings.user)
            }
        }
    }

    @Test
    fun `the catalogue is migrated with its own migrations, and has none of a tenant database's tables`() {
        TestDatabases.connect(settings.catalogueUrl, settings.user, settings.password).use { owner ->
            val tables = owner.queryForList(
                "select tablename from pg_tables where schemaname = 'public' order by 1",
                String::class.java,
            )
            assertThat(tables).containsExactly("flyway_schema_history", "tenant", "tenant_address", "tenant_database")
        }
    }

    @Test
    fun `each set of migrations is refused on the other's database, and changes nothing there`() {
        val tenantDatabase = settings.databaseUrls.first()
        fun history(url: String) = TestDatabases.connect(url, settings.user, settings.password).use {
            it.queryForList("select checksum::text || ' ' || script from flyway_schema_history order by installed_rank", String::class.java)
        }
        val before = history(settings.catalogueUrl) to history(tenantDatabase)

        assertThatThrownBy { TenantMigrations.migrate(settings.catalogueUrl, settings.user, settings.password) }
            .hasMessageContaining("Validate failed")
        assertThatThrownBy { CatalogueMigrations.migrate(tenantDatabase, settings.user, settings.password) }
            .hasMessageContaining("Validate failed")

        assertThat(history(settings.catalogueUrl) to history(tenantDatabase)).isEqualTo(before)
    }

    @Test
    fun `running it again changes nothing`() {
        assertThat(CatalogueMigrations.migrate(settings.catalogueUrl, settings.user, settings.password)).isZero()
        settings.databaseUrls.forEach { url ->
            assertThat(TenantMigrations.migrate(url, settings.user, settings.password))
                .describedAs(url)
                .isZero()
        }
    }

    @Test
    fun `refuses to migrate as a superuser`() {
        val url = settings.databaseUrls.first()

        assertThatThrownBy {
            TenantMigrations.migrate(
                url,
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
