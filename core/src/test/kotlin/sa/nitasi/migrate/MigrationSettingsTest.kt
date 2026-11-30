package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Reading the migration step's settings. No database needed. */
class MigrationSettingsTest {

    private val catalogue = "jdbc:postgresql://db:5432/nitasi_catalogue"

    private val complete = mapOf(
        MigrationSettings.CATALOGUE_URL to catalogue,
        MigrationSettings.CATALOGUE_USER to "nitasi_owner",
        MigrationSettings.CATALOGUE_PASSWORD to "not-a-real-password",
    )

    private fun settingsFrom(vararg changes: Pair<String, String?>) =
        MigrationSettings.from((complete + changes)::get)

    @Test
    fun `reads the catalogue and its owner login`() {
        val settings = settingsFrom(MigrationSettings.CATALOGUE_URL to " $catalogue ")

        assertThat(settings.catalogueUrl).isEqualTo(catalogue)
        assertThat(settings.catalogueUser).isEqualTo("nitasi_owner")
        assertThat(settings.allowNoDatabases).isFalse()
    }

    @Test
    fun `refuses a missing setting and names it`() {
        listOf(
            MigrationSettings.CATALOGUE_URL,
            MigrationSettings.CATALOGUE_USER,
            MigrationSettings.CATALOGUE_PASSWORD,
        ).forEach { name ->
            assertThatThrownBy { settingsFrom(name to null) }.describedAs(name).hasMessageContaining(name)
            assertThatThrownBy { settingsFrom(name to " ") }.describedAs(name).hasMessageContaining(name)
        }
    }

    @Test
    fun `refuses a catalogue address that is not a PostgreSQL one`() {
        assertThatThrownBy { settingsFrom(MigrationSettings.CATALOGUE_URL to "jdbc:mysql://db/catalogue") }
            .hasMessageContaining(MigrationSettings.CATALOGUE_URL)
            .hasMessageContaining("not a PostgreSQL one")
    }

    @Test
    fun `an empty register is allowed only when it is said so, and only by true`() {
        assertThat(settingsFrom(MigrationSettings.ALLOW_NO_DATABASES to "true").allowNoDatabases).isTrue()
        assertThat(settingsFrom(MigrationSettings.ALLOW_NO_DATABASES to " TRUE ").allowNoDatabases).isTrue()
        assertThat(settingsFrom(MigrationSettings.ALLOW_NO_DATABASES to "false").allowNoDatabases).isFalse()
        assertThat(settingsFrom(MigrationSettings.ALLOW_NO_DATABASES to "").allowNoDatabases).isFalse()
        listOf("yes", "1", "ture").forEach {
            assertThatThrownBy { settingsFrom(MigrationSettings.ALLOW_NO_DATABASES to it) }
                .describedAs(it)
                .hasMessageContaining("neither true nor false")
        }
    }

    @Test
    fun `never shows a password, in a description or in the settings`() {
        val settings = settingsFrom(
            MigrationSettings.CATALOGUE_URL to "$catalogue?password=hidden",
            MigrationSettings.CATALOGUE_PASSWORD to "hidden",
        )

        assertThat(MigrationSettings.describe("$catalogue?password=hidden")).isEqualTo(catalogue)
        assertThat(settings.toString()).doesNotContain("hidden").contains(catalogue)
    }
}
