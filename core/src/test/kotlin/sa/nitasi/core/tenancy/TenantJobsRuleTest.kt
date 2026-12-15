package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.planted.AJobAsAnObject
import sa.nitasi.core.tenancy.planted.AJobOfItsOwn
import sa.nitasi.core.tenancy.planted.AJobToExtend
import sa.nitasi.core.tenancy.planted.ExtendsAJob
import sa.nitasi.core.tenancy.planted.MakesAJobInside
import sa.nitasi.core.tenancy.planted.OnlyReadsTurns

/**
 * The build rule on jobs (docs/events.md, "The runner, as designed"): every class in the core that
 * runs for every tenant is listed in `TenantJobs` with its reason. It reads the compiled code only,
 * so it runs on every build with no database.
 */
class TenantJobsRuleTest {

    private val core = ClassFileImporter()
        .withImportOption(ImportOption.DoNotIncludeTests())
        .importPackages("sa.nitasi")

    private val planted = ClassFileImporter().importPackages("sa.nitasi.core.tenancy.planted")

    @Test
    fun `only the listed jobs in the core run for every tenant`() {
        // The rule would pass on nothing at all, so first make sure it read the core.
        assertThat(core.contain(TenantJob::class.java)).isTrue()
        assertThat(core.contain(AJobOfItsOwn::class.java)).describedAs("tests are not part of the core").isFalse()

        assertThat(TenantJobsRule.findProblems(core, TenantJobs.listed)).isEmpty()
    }

    @Test
    fun `each listed job has a reason`() {
        assertThat(TenantJobs.listed).allSatisfy { assertThat(it.reason).isNotBlank() }
    }

    @Test
    fun `a job written in any way Kotlin can write one is named`() {
        val problems = TenantJobsRule.findProblems(planted, emptyList())

        listOf(AJobOfItsOwn::class.java, AJobAsAnObject::class.java, MakesAJobInside::class.java, AJobToExtend::class.java, ExtendsAJob::class.java)
            .forEach { job -> assertThat(problems).contains("runs for every tenant but is not a listed job: ${job.name}") }
        assertThat(problems).noneSatisfy { assertThat(it).contains(OnlyReadsTurns::class.java.name) }
        assertThat(problems).hasSize(5)
    }

    @Test
    fun `a listed job may run, and only that one`() {
        val problems = TenantJobsRule.findProblems(planted, listOf(ListedJob(AJobOfItsOwn::class.java.name, "an example")))

        assertThat(problems).doesNotContain("runs for every tenant but is not a listed job: ${AJobOfItsOwn::class.java.name}")
        assertThat(problems).hasSize(4)
    }

    @Test
    fun `a listed class that does not exist, or is no job, is named`() {
        val problems = TenantJobsRule.findProblems(
            planted,
            listOf(
                ListedJob("sa.nitasi.core.tenancy.planted.NoSuchJob", "an example"),
                ListedJob(OnlyReadsTurns::class.java.name, "an example"),
            ),
        )

        assertThat(problems).contains(
            "listed as a job, but there is no such class: sa.nitasi.core.tenancy.planted.NoSuchJob",
            "listed as a job, but it is not one: ${OnlyReadsTurns::class.java.name}",
        )
    }
}
