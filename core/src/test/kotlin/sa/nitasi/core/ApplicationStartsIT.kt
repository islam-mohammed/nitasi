package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Starts the whole core against a real PostgreSQL, as the core's own login role. The connection
 * comes from the NITASI_DB_* environment variables. The databases were migrated beforehand by
 * the separate migration step, which `integrationTest` runs first.
 */
@Tag("integration")
@SpringBootTest
class ApplicationStartsIT(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val context: ApplicationContext,
) {

    @Test
    fun `starts against a database that the migration step has migrated`() {
        val outbox = jdbc.queryForObject("select to_regclass('outbox_event')::text", String::class.java)

        assertThat(outbox).isEqualTo("outbox_event")
    }

    @Test
    fun `does not migrate at start`() {
        assertThat(context.getBeanProvider(Flyway::class.java).ifAvailable).isNull()
    }

    @Test
    fun `its database role keeps the rules, which the core also checked before starting`() {
        assertThat(DatabaseRoleCheck.findProblems(jdbc)).isEmpty()
        assertThat(context.getBeanNamesForType(DatabaseRoleCheck::class.java)).hasSize(1)
    }

    @Test
    fun `cannot create a table, a temporary table or change the outbox`() {
        listOf(
            "create table not_allowed (id int)",
            "create temporary table not_allowed (id int)",
            "alter table outbox_event add column not_allowed int",
            "truncate outbox_event",
        ).forEach { statement ->
            assertThatThrownBy { jdbc.execute(statement) }
                .describedAs(statement)
                .rootCause()
                .hasMessageMatching("(?s).*(permission denied|must be owner).*")
        }
    }
}
