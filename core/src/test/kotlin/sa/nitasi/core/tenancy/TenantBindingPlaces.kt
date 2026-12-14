package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.domain.JavaClasses

/**
 * The places in the core's own code that may bind a tenant (docs/tenancy.md, "Carrying the
 * tenant inside the core"). A wrong binding defeats both barriers between customers (known limit
 * 2), so each place is listed here with what it binds from, and a change to this list is a
 * change that the owner reviews.
 *
 * Tests may bind a tenant anywhere; they are not part of the running core.
 */
object TenantBindingPlaces {

    /** Fully qualified class name to the place it is. */
    val listed: List<BindingPlace> = listOf(
        // Agreed by the owner on 1 December 2026, when step 7 of P1-01 started.
        BindingPlace(
            "sa.nitasi.core.tenancy.web.TenantFromAddress",
            BindingPlace.Place.WEB_REQUEST,
            "Binds the tenant that the request's address leads to, and only when the sign-in names that same tenant; " +
                "for the rest of that request only",
        ),
        // Agreed by the owner on 12 December 2026, to close known limit 14 of sign-in (option A: the tenant's own database).
        BindingPlace(
            "sa.nitasi.core.tenancy.signin.TenantSignedOutSessions",
            BindingPlace.Place.WEB_REQUEST,
            "Binds the tenant of a session that the core sealed, at an address of that same tenant, at sign-out and at the " +
                "session's re-check, to record or find a sign-out that the instance could not be told of; for one transaction only",
        ),
        // Agreed by the owner on 14 December 2026, for P1-07 (docs/events.md, "How it reaches each customer's rows", option A).
        BindingPlace(
            "sa.nitasi.core.tenancy.jobs.TenantJobRunner",
            BindingPlace.Place.SCHEDULED_JOB_RUNNER,
            "Runs each declared job (TenantJobs) in rounds for each tenant that the catalogue lists as active, once a round, " +
                "or a few times more within half a second when the job says the tenant has more to do; each turn in a transaction " +
                "of its own with that tenant bound; no job names a tenant, and no module can ask for a round",
        ),
    )
}

/** One class that may bind a tenant, which of the design's places it is, and why. */
data class BindingPlace(val className: String, val place: Place, val reason: String) {
    init {
        require(reason.isNotBlank()) { "$className needs a reason to bind a tenant" }
    }

    /** The places that the design allows, with where each takes the tenant from. */
    enum class Place(val tenantFrom: String) {
        WEB_REQUEST("the sign-in token, checked against the web address"),
        EVENT_CONSUMER("the event's envelope"),
        WORKFLOW_ACTIVITY("the workflow's input"),
        SCHEDULED_JOB_RUNNER("the catalogue: the job runs once for each tenant, each in its own transaction"),
    }
}

/**
 * The build rule. Finds every class that uses [TenantBinder] in [classes], and names each one
 * that is not in [listed]. Also names a listed class that no longer exists or no longer binds, so
 * the list cannot grow stale and excuse a class written later under the same name.
 *
 * Any use counts, not only a call: a reference to the function or to the object would let the
 * class hand the binder to code that is not listed. A lambda or an object written inside a class
 * is compiled to a class of its own (`Outer$...`); it is counted as the class it is written in.
 */
object TenantBindingRule {

    private val binder: String = TenantBinder::class.java.name

    /** The file in the tenancy module that holds the binding itself. */
    private val own: Set<String> = setOf(binder, "sa.nitasi.core.tenancy.TenantBindingKt")

    fun findProblems(classes: JavaClasses, listed: List<BindingPlace>): List<String> {
        val binders: Map<String, List<String>> = classes
            .flatMap { it.directDependenciesFromSelf }
            .filter { it.targetClass.name == binder }
            .map { it.originClass.name.substringBefore('$') to it.description }
            .filter { (origin, _) -> origin !in own }
            .groupBy({ it.first }, { it.second })
        val allowed = listed.map { it.className }.toSet()
        val known = classes.map { it.name.substringBefore('$') }.toSet()

        val unlisted = binders.filterKeys { it !in allowed }.map { (origin, uses) ->
            "binds a tenant but is not a listed place: $origin (${uses.first()})"
        }
        val missing = allowed.filter { it !in known }.map { "listed as a place that binds a tenant, but there is no such class: $it" }
        val idle = allowed.filter { it in known && it !in binders }.map { "listed as a place that binds a tenant, but it binds none: $it" }
        return (unlisted + missing + idle).sorted()
    }
}
