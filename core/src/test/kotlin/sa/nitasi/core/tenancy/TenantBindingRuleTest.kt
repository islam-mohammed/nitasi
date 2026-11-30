package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.BindingPlace.Place
import sa.nitasi.core.tenancy.planted.BindsDirectly
import sa.nitasi.core.tenancy.planted.BindsInsideALambda
import sa.nitasi.core.tenancy.planted.BindsInsideAnObject
import sa.nitasi.core.tenancy.planted.BindsThroughAReference
import sa.nitasi.core.tenancy.planted.OnlyReads

/**
 * The build rule on who may bind a tenant (docs/tenancy.md, "Carrying the tenant inside the
 * core"). It reads the compiled code only, so it runs on every build with no database.
 */
class TenantBindingRuleTest {

    private val core = ClassFileImporter()
        .withImportOption(ImportOption.DoNotIncludeTests())
        .importPackages("sa.nitasi")

    private val planted = ClassFileImporter().importPackages("sa.nitasi.core.tenancy.planted")

    @Test
    fun `only the listed places in the core bind a tenant`() {
        // The rule would pass on nothing at all, so first make sure it read the core.
        assertThat(core.contain(TenantBinder::class.java)).isTrue()
        assertThat(core.contain(BindsDirectly::class.java)).describedAs("tests are not part of the core").isFalse()

        assertThat(TenantBindingRule.findProblems(core, TenantBindingPlaces.listed)).isEmpty()
    }

    @Test
    fun `each listed place has a reason`() {
        assertThat(TenantBindingPlaces.listed).allSatisfy { assertThat(it.reason).isNotBlank() }
    }

    @Test
    fun `a class that binds in any way Kotlin can write it is named`() {
        val problems = TenantBindingRule.findProblems(planted, emptyList())

        listOf(
            BindsDirectly::class.java.name,
            BindsInsideALambda::class.java.name,
            BindsInsideAnObject::class.java.name,
            BindsThroughAReference::class.java.name,
            "sa.nitasi.core.tenancy.planted.PlantedBindingsKt",
        ).forEach { origin ->
            assertThat(problems).describedAs(origin).anySatisfy {
                assertThat(it).startsWith("binds a tenant but is not a listed place: $origin (")
            }
        }
        assertThat(problems).noneSatisfy { assertThat(it).contains(OnlyReads::class.java.name) }
        assertThat(problems).hasSize(5)
    }

    @Test
    fun `a listed class may bind, and only that one`() {
        val listed = listOf(BindingPlace(BindsDirectly::class.java.name, Place.WEB_REQUEST, "an example"))

        val problems = TenantBindingRule.findProblems(planted, listed)

        assertThat(problems).noneSatisfy { assertThat(it).contains(BindsDirectly::class.java.name) }
        assertThat(problems).hasSize(4)
    }

    @Test
    fun `a listed class that does not exist, or binds nothing, is named`() {
        val listed = listOf(
            BindingPlace("sa.nitasi.core.tenancy.planted.NoSuchClass", Place.EVENT_CONSUMER, "an example"),
            BindingPlace(OnlyReads::class.java.name, Place.WORKFLOW_ACTIVITY, "an example"),
        )

        val problems = TenantBindingRule.findProblems(planted, listed)

        assertThat(problems).contains(
            "listed as a place that binds a tenant, but there is no such class: sa.nitasi.core.tenancy.planted.NoSuchClass",
            "listed as a place that binds a tenant, but it binds none: ${OnlyReads::class.java.name}",
        )
    }
}
