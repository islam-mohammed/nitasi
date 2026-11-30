package sa.nitasi.migrate

import org.flywaydb.core.api.MigrationVersion
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.jdbc.core.JdbcOperations

/**
 * The version check (docs/tenancy.md, "Changing the databases"). A database that is behind the
 * code must not be served: new code on an old structure shows wrong screens or saves wrong data.
 *
 * The migration step uses it to confirm that each database reached the version of this build.
 * The core uses it when it first connects to a database (step 5 of P1-01), and refuses only that
 * tenant; the others are unaffected.
 *
 * A database that is ahead is fine: each migration must work with the previous version of the
 * core (P1-25), so a release can stop part-way.
 */
object SchemaVersion {

    /** The newest migration that this build brings for tenant databases. */
    fun expected(resources: String = TenantMigrations.RESOURCES): MigrationVersion {
        val files = PathMatchingResourcePatternResolver().getResources(resources).mapNotNull { it.filename }
        check(files.isNotEmpty()) { "No migrations found at $resources" }
        return files.map { MigrationVersion.fromVersion(it.removePrefix("V").substringBefore("__").replace('_', '.')) }.max()
    }

    /** What is wrong with the database [jdbc] is connected to, or null if it is at least at [expected]. */
    fun problem(jdbc: JdbcOperations, expected: MigrationVersion = expected()): String? {
        val rows = jdbc.query(
            "select version, success from flyway_schema_history where version is not null order by installed_rank",
        ) { row, _ -> row.getString("version") to row.getBoolean("success") }
        return problem(rows, expected)
    }

    /** The same, from the rows of Flyway's record: version and whether it succeeded. */
    fun problem(rows: List<Pair<String, Boolean>>, expected: MigrationVersion): String? {
        val failed = rows.filterNot { it.second }.map { it.first }
        if (failed.isNotEmpty()) return "migration ${failed.joinToString(", ")} failed there"
        val current = rows.map { MigrationVersion.fromVersion(it.first) }.maxOrNull()
            ?: return "no migration has run there"
        return if (current < expected) "it is at version $current and this build needs $expected" else null
    }
}
