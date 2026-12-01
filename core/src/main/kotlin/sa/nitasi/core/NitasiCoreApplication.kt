package sa.nitasi.core

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import sa.nitasi.migrate.runCreateDevelopmentTenants
import sa.nitasi.migrate.runCreateTenant
import sa.nitasi.migrate.runDevelopmentRegistration
import sa.nitasi.migrate.runMigrationStep

/**
 * The Nitasi core: one deployable service made of modules.
 *
 * Every direct sub-package of this package is a module. A module may use another
 * module's top-level package only; anything in a deeper package is private to its
 * module. `ModularityTests` enforces this on every build.
 */
@SpringBootApplication
class NitasiCoreApplication

/**
 * Starts the core, or with `migrate` as the first argument runs the migration step instead
 * (see [runMigrationStep]). The same image does both, so what was tested is what migrates.
 */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "migrate" -> runMigrationStep(args.drop(1).toTypedArray())
        "register-development-databases" -> runDevelopmentRegistration(args.drop(1).toTypedArray())
        "create-tenant" -> runCreateTenant(args.drop(1).toTypedArray())
        "create-development-tenants" -> runCreateDevelopmentTenants(args.drop(1).toTypedArray())
        else -> runApplication<NitasiCoreApplication>(*args)
    }
}
