package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Starts the whole core against a real PostgreSQL and checks that the database
 * migrations ran. The connection comes from the NITASI_DB_* environment variables.
 */
@Tag("integration")
@SpringBootTest
class ApplicationStartsIT(
    @Autowired private val jdbc: JdbcTemplate,
) {

    @Test
    fun `starts against PostgreSQL and applies the migrations`() {
        val outboxTables = jdbc.queryForObject(
            """
            select count(*)
              from information_schema.tables
             where table_schema = current_schema()
               and table_name = 'outbox_event'
            """.trimIndent(),
            Long::class.javaObjectType,
        )

        assertThat(outboxTables).isEqualTo(1L)
    }
}
