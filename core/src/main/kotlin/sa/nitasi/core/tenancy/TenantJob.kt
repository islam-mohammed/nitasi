package sa.nitasi.core.tenancy

import java.time.Duration

/**
 * A job: work that no person started, done once for each customer in turn, such as the outbox
 * relay (docs/tenancy.md, "Carrying the tenant inside the core", the scheduled job; docs/events.md,
 * "The runner, as designed").
 *
 * Such work has no tenant, so the routing gives it no connection. A module declares its job as a
 * Spring bean that implements this interface. The runner of scheduled jobs, in this module, finds
 * the jobs when the core starts and runs each in rounds: for each round it takes the tenants that
 * the catalogue lists as active and calls [forTenant] once for each, in a transaction of its own
 * with that tenant bound. A job never names a tenant and never binds one, and no module can ask the
 * runner for a round.
 *
 * A build rule (TenantJobsRuleTest) names every class in the core that implements this interface
 * and is not in the list of jobs, which gives each with its reason. One object serves every tenant,
 * so what a job keeps in memory between turns must never carry one tenant's data into another's
 * turn; the review of each listed job checks that.
 */
interface TenantJob<T> {

    /** For the log and the list of jobs. */
    val name: String

    /** Called before each round, with no tenant bound. */
    fun beforeRound() {}

    /**
     * The work for the bound tenant, called with that tenant bound and inside a transaction of its
     * own, which commits when this returns and is rolled back when it throws. Read the tenant with
     * [CurrentTenant].
     */
    fun forTenant(): T

    /**
     * Whether the tenant whose turn returned [result] has more to do now. The runner then gives it
     * another turn at once, a new transaction, for up to half a second, before the next tenant of
     * its database. Called with no tenant bound.
     */
    fun hasMore(result: T): Boolean = false

    /**
     * Called after each round, with no tenant bound, with what happened in each turn that ended
     * within the round's wait. Returns the pause before the next round.
     */
    fun afterRound(turns: List<TenantTurn<T>>): Duration
}

/** What happened in one turn of a round: one tenant, one transaction. */
sealed interface TenantTurn<out T> {
    val tenant: TenantId

    /** The work returned [value], and its transaction committed. */
    class Done<T>(override val tenant: TenantId, val value: T) : TenantTurn<T>

    /** The routing would not give this tenant its database, so the work did not run, or stopped. */
    class NotServed(override val tenant: TenantId, val reason: TenantNotServed.Reason) : TenantTurn<Nothing>

    /** The work threw, or its transaction did not commit. It was rolled back. */
    class Failed(override val tenant: TenantId, val failure: Exception) : TenantTurn<Nothing>

    /** The tenant's database was still at work from an earlier round of this job, so the work did not run. */
    class Skipped(override val tenant: TenantId) : TenantTurn<Nothing>
}
