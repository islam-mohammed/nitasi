package sa.nitasi.core

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * The Nitasi core: one deployable service made of modules.
 *
 * Every direct sub-package of this package is a module. A module may use another
 * module's top-level package only; anything in a deeper package is private to its
 * module. `ModularityTests` enforces this on every build.
 */
@SpringBootApplication
class NitasiCoreApplication

fun main(args: Array<String>) {
    runApplication<NitasiCoreApplication>(*args)
}
