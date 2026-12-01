package sa.nitasi.core.tenancy.routing

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.routing.planted.AsksWhatIsBehind
import sa.nitasi.core.tenancy.routing.planted.MakesADataSourceOfItsOwn
import sa.nitasi.core.tenancy.routing.planted.OpensAConnectionOfItsOwn
import sa.nitasi.core.tenancy.routing.planted.TakesAConnectionByHand
import sa.nitasi.core.tenancy.routing.planted.TakesTheConnectionOfAStatement
import sa.nitasi.core.tenancy.routing.planted.TakesTheConnectionOfTheMetadata
import sa.nitasi.core.tenancy.routing.planted.Unwraps
import sa.nitasi.core.tenancy.routing.planted.UnwrapsADataSource
import sa.nitasi.core.tenancy.routing.planted.UnwrapsAStatement
import sa.nitasi.core.tenancy.routing.planted.UnwrapsInsideALambda
import sa.nitasi.core.tenancy.routing.planted.UnwrapsThroughAReference
import sa.nitasi.core.tenancy.routing.planted.UsesTheTemplate

/**
 * The build rule on how the core's own code reaches a database. It reads the compiled code only,
 * so it runs on every build with no database.
 */
class DatabaseAccessRuleTest {

    private val core = ClassFileImporter()
        .withImportOption(ImportOption.DoNotIncludeTests())
        .importPackages("sa.nitasi.core")

    private val planted = ClassFileImporter().importPackages("sa.nitasi.core.tenancy.routing.planted")

    @Test
    fun `the core's own code reaches the database through the routing only`() {
        // The rule would pass on nothing at all, so first make sure it read the core.
        assertThat(core.contain(TenantRoutingDataSource::class.java)).isTrue()
        assertThat(core.contain(Unwraps::class.java)).describedAs("tests are not part of the core").isFalse()

        assertThat(DatabaseAccessRule.findProblems(core)).isEmpty()
    }

    @Test
    fun `the rule sees the routing's own connections, which only the routing may open`() {
        // With nothing allowed, the one place that opens connections and pools is named. So the
        // rule reads real code, and the allowance for the routing is what lets the core pass.
        val problems = DatabaseAccessRule.findProblems(core) { false }

        assertThat(problems).anySatisfy { assertThat(it).startsWith("sa.nitasi.core.tenancy.routing.TenantDatabases calls HikariDataSource.getConnection") }
        assertThat(problems).anySatisfy { assertThat(it).contains("makes a HikariDataSource") }
        assertThat(problems).allSatisfy { assertThat(it).startsWith("${DatabaseAccessRule.ROUTING}.") }
    }

    @Test
    fun `each way round the routing is named`() {
        val problems = DatabaseAccessRule.findProblems(planted) { false }

        mapOf(
            Unwraps::class to "calls Connection.unwrap",
            AsksWhatIsBehind::class to "calls Connection.isWrapperFor",
            UnwrapsAStatement::class to "calls PreparedStatement.unwrap",
            UnwrapsADataSource::class to "calls DataSource.unwrap",
            UnwrapsThroughAReference::class to "calls Connection.unwrap",
            UnwrapsInsideALambda::class to "calls Connection.unwrap",
            TakesTheConnectionOfAStatement::class to "calls Statement.getConnection",
            TakesTheConnectionOfTheMetadata::class to "calls DatabaseMetaData.getConnection",
            TakesAConnectionByHand::class to "calls DataSource.getConnection",
            OpensAConnectionOfItsOwn::class to "calls DriverManager.getConnection",
            MakesADataSourceOfItsOwn::class to "makes a SingleConnectionDataSource",
        ).forEach { (fault, what) ->
            assertThat(problems).describedAs(fault.simpleName).anySatisfy {
                assertThat(it).startsWith("${fault.java.name} $what")
            }
        }
        assertThat(problems).describedAs("the template is the way that is allowed")
            .noneSatisfy { assertThat(it).contains(UsesTheTemplate::class.java.name) }
        assertThat(problems).hasSize(11)
    }
}
