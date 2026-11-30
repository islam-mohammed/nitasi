package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Reading the migration step's settings. No database needed. */
class MigrationSettingsTest {

    private val catalogue = "jdbc:postgresql://db:5432/nitasi_catalogue"
    private val shared = "jdbc:postgresql://db:5432/nitasi_shared_01"
    private val dedicated = "jdbc:postgresql://db:5432/nitasi_dedicated_01"

    private val complete = mapOf(
        MigrationSettings.CATALOGUE_URL to catalogue,
        MigrationSettings.URLS to "$shared,$dedicated",
        MigrationSettings.USER to "nitasi_owner",
        MigrationSettings.PASSWORD to "not-a-real-password",
    )

    private fun settingsFrom(vararg changes: Pair<String, String?>) =
        MigrationSettings.from((complete + changes)::get)

    @Test
    fun `reads the catalogue and a list of databases, ignoring spaces and empty entries`() {
        val settings = settingsFrom(MigrationSettings.URLS to " $shared , ,$dedicated,")

        assertThat(settings.catalogueUrl).isEqualTo(catalogue)
        assertThat(settings.databaseUrls).containsExactly(shared, dedicated)
        assertThat(settings.user).isEqualTo("nitasi_owner")
    }

    @Test
    fun `refuses a missing setting and names it`() {
        listOf(
            MigrationSettings.CATALOGUE_URL,
            MigrationSettings.URLS,
            MigrationSettings.USER,
            MigrationSettings.PASSWORD,
        ).forEach { name ->
            assertThatThrownBy { settingsFrom(name to null) }.describedAs(name).hasMessageContaining(name)
            assertThatThrownBy { settingsFrom(name to " ") }.describedAs(name).hasMessageContaining(name)
        }
    }

    @Test
    fun `refuses an empty list, a non-PostgreSQL address and a database named twice`() {
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls(" , ") }
            .hasMessageContaining("names no database")
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls("jdbc:mysql://db/x") }
            .hasMessageContaining("not a PostgreSQL one")
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls("$shared,$shared") }
            .hasMessageContaining("twice")
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls("$shared,$shared?ssl=true") }
            .hasMessageContaining("twice")
        assertThatThrownBy { settingsFrom(MigrationSettings.CATALOGUE_URL to "jdbc:mysql://db/catalogue") }
            .hasMessageContaining(MigrationSettings.CATALOGUE_URL)
            .hasMessageContaining("not a PostgreSQL one")
    }

    @Test
    fun `refuses the catalogue as a tenant database`() {
        assertThatThrownBy { settingsFrom(MigrationSettings.URLS to "$shared,$catalogue?ssl=true") }
            .hasMessageContaining("names the catalogue")
    }

    @Test
    fun `never shows a password, in a description or in the settings`() {
        val withPassword = "$shared?password=hidden"
        val settings = settingsFrom(
            MigrationSettings.CATALOGUE_URL to "$catalogue?password=hidden",
            MigrationSettings.URLS to withPassword,
            MigrationSettings.PASSWORD to "hidden",
        )

        assertThat(MigrationSettings.describe(withPassword)).isEqualTo(shared)
        assertThat(settings.toString()).doesNotContain("hidden").contains(catalogue)
    }
}
