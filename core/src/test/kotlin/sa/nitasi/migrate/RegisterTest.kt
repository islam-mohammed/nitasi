package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.util.UUID

/** Credentials, the development registration's settings, and the version check. No database needed. */
class RegisterTest {

    private fun credentialsFrom(vararg values: Pair<String, String>) = EnvironmentCredentials(mapOf(*values)::get)

    // Credentials

    @Test
    fun `a credential name is read from the variables that its name spells`() {
        val credentials = credentialsFrom(
            "NITASI_CREDENTIAL_LOCAL_OWNER_USER" to "nitasi_owner",
            "NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD" to "not-a-real-password",
        )

        val owner = credentials.owner("local/owner")

        assertThat(owner.user).isEqualTo("nitasi_owner")
        assertThat(owner.password).isEqualTo("not-a-real-password")
        assertThat(EnvironmentCredentials.variableBase("nitasi/db.hospital-1")).isEqualTo("NITASI_CREDENTIAL_NITASI_DB_HOSPITAL_1")
    }

    @Test
    fun `a missing credential names the variable that is missing, and never a value`() {
        val credentials = credentialsFrom("NITASI_CREDENTIAL_LOCAL_OWNER_USER" to "nitasi_owner")

        assertThatThrownBy { credentials.owner("local/owner") }
            .hasMessageContaining("\"local/owner\"")
            .hasMessageContaining("NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD is not set")
        assertThatThrownBy { credentialsFrom("NITASI_CREDENTIAL_LOCAL_OWNER_USER" to " ").owner("local/owner") }
            .hasMessageContaining("NITASI_CREDENTIAL_LOCAL_OWNER_USER is not set")
    }

    @Test
    fun `a credential never shows its password`() {
        assertThat(Credential("nitasi_owner", "hidden").toString()).doesNotContain("hidden")
    }

    @Test
    fun `two names that read the same variables are refused, the same name twice is not`() {
        EnvironmentCredentials.requireDistinct(listOf("local/owner", "local/owner", "local/other"))

        assertThatThrownBy { EnvironmentCredentials.requireDistinct(listOf("hospital-1/owner", "hospital.1/owner")) }
            .hasMessageContaining("hospital-1/owner and hospital.1/owner")
    }

    @Test
    fun `a secret is read as it is written, even where Spring would rewrite it`() {
        // Only what the test puts in it, not this machine's own settings.
        val environment = StandardEnvironment().apply {
            propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
            propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)
        }
        environment.propertySources.addFirst(
            MapPropertySource(
                "test",
                mapOf(
                    "KNOWN" to "replaced",
                    "NITASI_CREDENTIAL_LOCAL_OWNER_USER" to "nitasi_owner",
                    "NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD" to "ab\${KNOWN}cd\${UNKNOWN}ef",
                ),
            ),
        )
        environment.propertySources.addLast(MapPropertySource("later", mapOf("NITASI_CREDENTIAL_LOCAL_OWNER_USER" to "from-a-later-place")))

        val owner = EnvironmentCredentials(RawSettings.of(environment)).owner("local/owner")

        assertThat(owner.password).isEqualTo("ab\${KNOWN}cd\${UNKNOWN}ef")
        assertThat(owner.user).describedAs("the first place that holds it wins, as in Spring").isEqualTo("nitasi_owner")
        assertThat(RawSettings.of(environment)("NITASI_NOT_SET_ANYWHERE")).isNull()
        // What Spring's own lookup does with the same value: it fails, and its message quotes the secret.
        assertThatThrownBy { environment.getProperty("NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD") }
            .hasMessageContaining("ab\${KNOWN}cd")
    }

    // The register

    @Test
    fun `a database in the register is described without a secret`() {
        val database = RegisteredDatabase(UUID.randomUUID(), "dedicated", "db.example.sa", 5433, "hospital_one", "hospital-one/owner")

        assertThat(database.url).isEqualTo("jdbc:postgresql://db.example.sa:5433/hospital_one")
        assertThat(database.toString()).isEqualTo("db.example.sa:5433/hospital_one (dedicated)")
    }

    // Registering the development databases

    private fun registrationFrom(vararg values: Pair<String, String>) = DevelopmentDatabases.from(mapOf(*values)::get)

    @Test
    fun `reads the databases to register, with their defaults`() {
        val wanted = registrationFrom(DevelopmentDatabases.DATABASES to " shared:nitasi_shared_01 , dedicated:nitasi_dedicated_01,")

        assertThat(wanted.databases).containsExactly("shared" to "nitasi_shared_01", "dedicated" to "nitasi_dedicated_01")
        assertThat(wanted.host).isEqualTo("localhost")
        assertThat(wanted.port).isEqualTo(5432)
        assertThat(wanted.ownerCredentialName).isEqualTo("local/owner")
    }

    @Test
    fun `refuses to run without being told which databases, so production never registers anything`() {
        assertThatThrownBy { registrationFrom() }.hasMessageContaining("${DevelopmentDatabases.DATABASES} is not set")
        assertThatThrownBy { registrationFrom(DevelopmentDatabases.DATABASES to " ") }.hasMessageContaining("is not set")
    }

    @Test
    fun `refuses a kind or a name that is not one`() {
        listOf(
            "private:nitasi_shared_01",
            "nitasi_shared_01",
            "shared:",
            "shared:Nitasi",
            "shared:nitasi;drop",
            "shared:a,dedicated:a",
            ",",
        ).forEach {
            assertThatThrownBy { registrationFrom(DevelopmentDatabases.DATABASES to it) }
                .describedAs(it)
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    // The version check

    private val four = MigrationVersion.fromVersion("4")

    @Test
    fun `this build brings the newest migration of the tenant databases`() {
        assertThat(SchemaVersion.expected()).isGreaterThanOrEqualTo(four)
    }

    @Test
    fun `a database at the version of this build, or ahead of it, is fine`() {
        assertThat(SchemaVersion.problem(listOf("1" to true, "2" to true, "3" to true, "4" to true), four)).isNull()
        assertThat(SchemaVersion.problem(listOf("1" to true, "2" to true, "3" to true, "4" to true, "5" to true), four)).isNull()
    }

    @Test
    fun `a database that is behind is named with both versions`() {
        assertThat(SchemaVersion.problem(listOf("1" to true, "2" to true, "3" to true), four))
            .isEqualTo("it is at version 3 and this build needs 4")
        // 10 is newer than 9: versions are numbers, not text.
        assertThat(SchemaVersion.problem(listOf("9" to true), MigrationVersion.fromVersion("10")))
            .isEqualTo("it is at version 9 and this build needs 10")
    }

    @Test
    fun `a database with a failed migration, or none, is refused even at the right version`() {
        assertThat(SchemaVersion.problem(listOf("1" to true, "2" to true, "3" to true, "4" to false), four))
            .isEqualTo("migration 4 failed there")
        assertThat(SchemaVersion.problem(emptyList(), four)).isEqualTo("no migration has run there")
    }
}
