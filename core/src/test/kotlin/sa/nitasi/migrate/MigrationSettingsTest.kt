package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Reading the migration step's settings. No database needed. */
class MigrationSettingsTest {

    private val shared = "jdbc:postgresql://db:5432/nitasi_shared_01"
    private val dedicated = "jdbc:postgresql://db:5432/nitasi_dedicated_01"

    private fun settingsFrom(vararg values: Pair<String, String>) =
        MigrationSettings.from(mapOf(*values)::get)

    @Test
    fun `reads a list of databases, ignoring spaces and empty entries`() {
        val settings = settingsFrom(
            MigrationSettings.URLS to " $shared , ,$dedicated,",
            MigrationSettings.USER to "nitasi_owner",
            MigrationSettings.PASSWORD to "not-a-real-password",
        )

        assertThat(settings.databaseUrls).containsExactly(shared, dedicated)
        assertThat(settings.user).isEqualTo("nitasi_owner")
    }

    @Test
    fun `refuses a missing setting and names it`() {
        assertThatThrownBy {
            settingsFrom(MigrationSettings.URLS to shared, MigrationSettings.USER to "nitasi_owner")
        }.hasMessageContaining(MigrationSettings.PASSWORD)
    }

    @Test
    fun `refuses an empty list, a non-PostgreSQL address and a database named twice`() {
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls(" , ") }
            .hasMessageContaining("names no database")
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls("jdbc:mysql://db/x") }
            .hasMessageContaining("not a PostgreSQL one")
        assertThatThrownBy { MigrationSettings.parseDatabaseUrls("$shared,$shared") }
            .hasMessageContaining("twice")
    }

    @Test
    fun `never shows a password, in a description or in the settings`() {
        val withPassword = "$shared?password=hidden"
        val settings = settingsFrom(
            MigrationSettings.URLS to withPassword,
            MigrationSettings.USER to "nitasi_owner",
            MigrationSettings.PASSWORD to "hidden",
        )

        assertThat(MigrationSettings.describe(withPassword)).isEqualTo(shared)
        assertThat(settings.toString()).doesNotContain("hidden")
    }
}
