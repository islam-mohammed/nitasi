package sa.nitasi.core.tenancy.routing

import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClasses
import java.sql.DatabaseMetaData
import java.sql.DriverManager
import java.sql.Statement
import java.sql.Wrapper
import javax.sql.DataSource

/**
 * The build rule on how the core's own code reaches a database (docs/tenancy.md, "The routing,
 * as built", and known limit 11).
 *
 * The routing guards the connection that it hands out. It cannot follow what code takes from
 * that connection by hand. So the core's code reaches the database through Spring's templates
 * and transactions only, and this rule names every call that goes round them:
 *
 * - `unwrap` and `isWrapperFor`, on anything: they hand out the driver's own connection or
 *   statement. The pool does not close the driver's connection when the work ends, so one that
 *   is kept goes on working for whichever tenant uses it next.
 * - The connection of a statement or of the metadata: one step away from the same.
 * - A connection taken from a `DataSource` or the driver by hand, and a `DataSource` or pool
 *   made by hand: nothing closes the first with its transaction, and the second is not routed.
 *
 * What it cannot see: reflection, and a library that does one of these itself. Both are left to
 * review.
 *
 * It holds for the running core, `sa.nitasi.core`. The routing itself is the one place that
 * opens connections. The migration step, `sa.nitasi.migrate`, is another program with the owner
 * role's own connections.
 */
object DatabaseAccessRule {

    /** The one package that may open connections and pools: the routing. */
    const val ROUTING = "sa.nitasi.core.tenancy.routing"

    private class Refused(val on: Class<*>, val names: Set<String>, val why: String)

    private val refused = listOf(
        Refused(Wrapper::class.java, setOf("unwrap", "isWrapperFor"), "hands out the driver's own object, which the routing does not follow"),
        Refused(Statement::class.java, setOf("getConnection"), "reaches the connection behind the routing"),
        Refused(DatabaseMetaData::class.java, setOf("getConnection"), "reaches the connection behind the routing"),
        Refused(DataSource::class.java, setOf("getConnection"), "takes a connection by hand; use JdbcTemplate, JdbcClient or @Transactional"),
        Refused(DriverManager::class.java, setOf("getConnection"), "opens a connection that is not routed"),
    )

    /**
     * Every call in [classes] that goes round the routing, except in classes for which
     * [allowed] says yes. A lambda or an object written inside a class is counted as that class.
     */
    fun findProblems(classes: JavaClasses, allowed: (String) -> Boolean = { it.startsWith("$ROUTING.") }): List<String> {
        val origins = classes.filterNot { allowed(it.name) }
        val calls: List<JavaAccess<*>> = origins.flatMap { it.methodCallsFromSelf + it.methodReferencesFromSelf }
        val byHand = calls.mapNotNull { call ->
            val target = call.target
            refused.firstOrNull { target.name in it.names && target.owner.isAssignableTo(it.on) }
                ?.let { "${call.originOwner.name.substringBefore('$')} calls ${target.owner.simpleName}.${target.name}: ${it.why}" }
        }
        val made = origins.flatMap { it.constructorCallsFromSelf + it.constructorReferencesFromSelf }
            .filter { it.target.owner.isAssignableTo(DataSource::class.java) }
            .map { "${it.originOwner.name.substringBefore('$')} makes a ${it.target.owner.simpleName}: a DataSource or pool of its own is not routed" }
        return (byHand + made).distinct().sorted()
    }
}
