package sa.nitasi.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules

/**
 * Guards the module boundaries of the core.
 *
 * These tests read the compiled code only. They need no database and no network,
 * so they run on every build.
 */
class ModularityTests {

    private val modules = ApplicationModules.of(NitasiCoreApplication::class.java)

    @Test
    fun `modules respect their boundaries`() {
        // Fails on a dependency cycle between modules, or on any use of
        // another module's internal packages.
        modules.verify()
    }

    @Test
    fun `every core module named in the architecture exists`() {
        val expected = listOf(
            "tenancy",
            "organisation",
            "events",
            "patients",
            "scheduling",
            "clinical",
            "orders",
            "pharmacy",
            "laboratory",
            "dental",
            "billing",
        )

        expected.forEach { name ->
            assertThat(modules.getModuleByName(name))
                .describedAs("module '%s'", name)
                .isPresent()
        }
    }
}
