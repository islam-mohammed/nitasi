package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.core.importer.Location
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * No test gives the core a sign-in of its own making ([NoPretendSignInRule]). It reads the
 * compiled tests only, so it runs on every build with no database.
 */
class NoPretendSignInRuleTest {

    private val tests = ClassFileImporter()
        .withImportOption(ImportOption.OnlyIncludeTests())
        .withImportOption { location: Location -> !location.contains("/sa/nitasi/planted/") }
        .importPackages("sa.nitasi")

    private val planted = ClassFileImporter().importPackages("sa.nitasi.planted.signin")

    @Test
    fun `no test gives the core a sign-in check of its own making`() {
        // The rule would pass on nothing at all, so first make sure it read the tests, and the ones that start the core.
        assertThat(tests.contain("sa.nitasi.core.TwoTenantCell")).isTrue()
        assertThat(tests.contain("sa.nitasi.core.tenancy.web.WhoAmIController")).isTrue()
        assertThat(tests.containPackage("sa.nitasi.planted.signin")).describedAs("the planted ones are not among them").isFalse()

        assertThat(NoPretendSignInRule.findProblems(tests)).isEmpty()
    }

    @Test
    fun `each way a test could give Spring a sign-in check is named, and a check made without Spring is not`() {
        val problems = NoPretendSignInRule.findProblems(planted)
        val base = "sa.nitasi.planted.signin"

        assertThat(problems).containsExactlyInAnyOrder(
            "gives Spring a sign-in check of its own making: $base.PretendSignInConfiguration (a Spring component)",
            "gives Spring a sign-in check of its own making: $base.PretendSignInComponent (a Spring component)",
            "gives Spring a sign-in check of its own making: $base.PretendSignInBeanMethod (a @Bean method)",
            "gives Spring a sign-in check of its own making: $base.PretendSignInInitializer (a hook into the making of a Spring context)",
            "replaces the core's sign-in check with a bean of its own: $base.PretendSignInByMock (field check)",
        )
    }
}
