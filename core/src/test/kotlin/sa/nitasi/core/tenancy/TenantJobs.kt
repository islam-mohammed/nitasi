package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.domain.JavaClasses

/**
 * The jobs in the core's own code (docs/events.md, "The runner, as designed"): work that no person
 * started, which the runner of scheduled jobs runs once for each active tenant, with that tenant
 * bound. Each runs with every tenant's data in turn, and one object serves them all, so each is
 * listed here with what it does and why, and a change to this list is a change that the owner
 * reviews, like `TenantBindingPlaces`.
 *
 * Tests may declare jobs of their own; they are not part of the running core.
 */
object TenantJobs {

    /** Fully qualified class name to the job it is. */
    val listed: List<ListedJob> = listOf(
        // P1-07 step 4 (docs/events.md). Keeps in memory, between turns, only event IDs, times and kinds of record,
        // each keyed by tenant or the same for every tenant; never an event's content.
        ListedJob(
            "sa.nitasi.core.events.relay.OutboxRelay",
            "Publishes the bound tenant's unpublished events from its own outbox to Kafka, under that tenant, and marks " +
                "each one that Kafka confirmed; deletes its events a week after they were published",
        ),
    )
}

/** One class that implements [TenantJob], and why it may run for every tenant. */
data class ListedJob(val className: String, val reason: String) {
    init {
        require(reason.isNotBlank()) { "$className needs a reason to run for every tenant" }
    }
}

/**
 * The build rule. Finds every class in [classes] that implements [TenantJob], and names each one
 * that is not in [listed]. Also names a listed class that no longer exists or is no longer a job,
 * so the list cannot grow stale and excuse a class written later under the same name.
 *
 * An object written inside a class (`Outer$...`) is counted as the class it is written in.
 */
object TenantJobsRule {

    private val job: String = TenantJob::class.java.name

    fun findProblems(classes: JavaClasses, listed: List<ListedJob>): List<String> {
        val jobs = classes
            .filter { !it.isInterface && it.name != job && it.isAssignableTo(job) }
            .map { it.name.substringBefore('$') }
            .toSet()
        val allowed = listed.map { it.className }.toSet()
        val known = classes.map { it.name.substringBefore('$') }.toSet()

        val unlisted = (jobs - allowed).map { "runs for every tenant but is not a listed job: $it" }
        val missing = allowed.filter { it !in known }.map { "listed as a job, but there is no such class: $it" }
        val idle = allowed.filter { it in known && it !in jobs }.map { "listed as a job, but it is not one: $it" }
        return (unlisted + missing + idle).sorted()
    }
}
