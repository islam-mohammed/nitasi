package sa.nitasi.core.tenancy

import java.time.Duration

/**
 * A job: work that no person started, done once for each customer in turn, such as the outbox
 * relay (docs/tenancy.md, "Carrying the tenant inside the core", the scheduled job; docs/events.md,
 * "The runner, as designed").
 *
 * Such work has no tenant, so the routing gives it no connection. A module declares its job as a
 * Spring bean that implements this interface. The runner of scheduled jobs, in this module, finds
 * the jobs when the core starts and runs each in rounds, on a schedule of its own for each tenant
 * database: a round takes the tenants of one database that the catalogue lists as active, one after
 * another, and calls [forTenant] for each in a transaction of its own with that tenant bound. A
 * slow database delays only its own rounds. A job never names a tenant and never binds one, and no
 * module can ask the runner for a round.
 *
 * What a job must allow for:
 *
 * - **Every copy of the core runs the same job, for the same tenant, at the same time.** The job
 *   must keep two copies from doing the same work twice where that matters, for example by taking a
 *   row lock in the tenant's own database, as the outbox relay does.
 * - **One object serves every tenant,** and the rounds of different databases run side by side, so
 *   every method may be called from several threads at once. What the job keeps in memory between
 *   turns must never carry one tenant's data into another tenant's turn. A build rule
 *   (TenantJobsRuleTest) names every class in the core that implements this interface and is not in
 *   the list of jobs, which gives each with its reason; the review of each listed job checks this.
 * - **Each turn runs on a thread of its own,** started for that turn, so that nothing a turn leaves
 *   in a thread-local, such as a logging context, reaches the next tenant's turn. The other methods
 *   run on the thread of the database's schedule, with no tenant bound; a thread-local set there
 *   is seen by every later round of that database.
 */
interface TenantJob<T> {

    /** For the log and the list of jobs. */
    val name: String

    /** Called before each round of one database, with no tenant bound. */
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
     * Whether a turn that returned [result] found something that the rest of its database's round
     * would meet too, such as Kafka not answering. The rest of that round's tenants are then left
     * for its next round. Called with no tenant bound.
     */
    fun endsRound(result: T): Boolean = false

    /**
     * Called after each round of one database, with no tenant bound, with what happened in each of
     * its turns. [lastPause] is the pause that came before this round. Returns the pause before that
     * database's next round; the runner waits at least [TenantJob.SHORTEST_PAUSE].
     */
    fun afterRound(turns: List<TenantTurn<T>>, lastPause: Duration): Duration

    companion object {
        /** The shortest pause between two rounds of one database, whatever a job asks for. */
        val SHORTEST_PAUSE: Duration = Duration.ofMillis(20)
    }
}

/** What happened in one turn of a round: one tenant, one transaction. */
sealed interface TenantTurn<out T> {
    val tenant: TenantId

    /** The work returned [value], and its transaction committed. */
    class Done<T>(override val tenant: TenantId, val value: T) : TenantTurn<T>

    /** The routing would not give this tenant its database, so the work did not run, or stopped. */
    class NotServed(override val tenant: TenantId, val reason: TenantNotServed.Reason) : TenantTurn<Nothing>

    /** The work threw, or its transaction did not commit. It was rolled back. */
    class Failed(override val tenant: TenantId, val failure: Throwable) : TenantTurn<Nothing>

    /** An earlier turn of the round ended it ([TenantJob.endsRound]), so the work did not run. */
    class Skipped(override val tenant: TenantId) : TenantTurn<Nothing>
}
