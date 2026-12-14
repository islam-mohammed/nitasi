package sa.nitasi.core.tenancy.jobs

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantAlreadyBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantTurn
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.TenantRouting
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The runner of scheduled jobs (docs/tenancy.md, "Carrying the tenant inside the core";
 * docs/events.md, "The runner, as designed"). It is a place that binds a tenant, listed in
 * `TenantBindingPlaces` and agreed by the owner on 14 December 2026.
 *
 * - **Jobs are declared, never called.** It runs the [jobs] that modules declare, each on a thread of
 *   its own, in rounds. It offers module code no way to ask for a round.
 * - **Tenants come from the catalogue** ([catalogue], the core's latest reading), and only those
 *   listed as active. A job names no tenant.
 * - **One transaction for each turn,** with the tenant bound for that transaction only.
 * - **Databases side by side, tenants of one database one after another,** in a new random order each
 *   round: a job holds at most one connection to each database from this copy of the core.
 * - **A busy tenant gets more turns,** for up to [SLICE], when the job says it has more to do.
 * - **One database's trouble stays there.** When a tenant's database cannot be reached, the rest of
 *   that database's tenants are left for the round. A database still at work from an earlier round
 *   is left out. A round waits a limited time for its databases.
 * - **Stopping** starts no more turns and waits a bounded time for those under way.
 */
internal class TenantJobRunner(
    private val catalogue: () -> CatalogueSnapshot?,
    private val transactions: TransactionTemplate,
    private val jobs: List<TenantJob<*>> = emptyList(),
    private val stopWait: Duration = STOP_WAIT,
    private val afterAFailedRound: Duration = AFTER_A_FAILED_ROUND,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(TenantJobRunner::class.java)

    /** For each job, the databases whose turns of an earlier round are still under way. */
    private val busy = ConcurrentHashMap<TenantJob<*>, MutableSet<UUID>>()

    /** The threads of every database's turns that are under way, for stopping. */
    private val underWay: MutableSet<Thread> = ConcurrentHashMap.newKeySet()

    private val loops = ArrayList<Thread>()

    @Volatile
    private var stopping = false

    /** Starts each job's rounds on a thread of its own. The first round comes after [FIRST_ROUND_AFTER]. */
    @Synchronized
    fun start() {
        check(!stopping) { "The runner of scheduled jobs has stopped" }
        jobs.forEach { job ->
            loops += Thread.ofPlatform().daemon().name("nitasi-job-${job.name}").start { loop(job) }
            log.info("The job \"{}\" runs once for each active tenant, in rounds", job.name)
        }
    }

    private fun <T> loop(job: TenantJob<T>) {
        var pause = FIRST_ROUND_AFTER
        while (!stopping) {
            try {
                Thread.sleep(pause)
            } catch (_: InterruptedException) {
                return
            }
            if (stopping) return
            pause = try {
                job.beforeRound()
                job.afterRound(round(job, ROUND_WAIT)).takeUnless { it.isNegative } ?: Duration.ZERO
            } catch (e: Exception) {
                // A round that throws must not end the rounds: the job would never run again, and nothing would say so.
                if (stopping) return
                log.error("A round of the job \"{}\" failed; the next one comes after {}", job.name, afterAFailedRound, e)
                afterAFailedRound
            }
        }
    }

    /**
     * One round of [job]: its work once for each active tenant, with that tenant bound, each turn in a
     * transaction of its own. Returns what happened in each turn that ended within [wait]; a database
     * still at work finishes in the background, and is left out of this job's rounds until it has.
     *
     * Refuses while a tenant is bound. The runner's own threads start with no binding, so the binder
     * itself could not refuse a round asked for from inside a request.
     */
    internal fun <T> round(job: TenantJob<T>, wait: Duration): List<TenantTurn<T>> {
        if (CurrentTenant.isBound) throw TenantAlreadyBound()
        if (stopping) return emptyList()
        val snapshot = catalogue() ?: return emptyList()
        val busyDatabases = busy.computeIfAbsent(job) { ConcurrentHashMap.newKeySet() }
        val turns = ConcurrentLinkedQueue<TenantTurn<T>>()
        val started = snapshot.tenants.values
            .filter { it.isActive }
            .groupBy({ it.databaseId }, { it.id })
            .mapNotNull { (database, tenants) ->
                if (!busyDatabases.add(database)) {
                    tenants.forEach { turns += TenantTurn.Skipped(it) }
                    return@mapNotNull null
                }
                try {
                    Thread.ofVirtual().name("nitasi-job-${job.name}-turns").start {
                        try {
                            workDatabase(job, tenants.shuffled(), turns)
                        } finally {
                            busyDatabases.remove(database)
                            underWay.remove(Thread.currentThread())
                        }
                    }.also { underWay += it }
                } catch (e: Throwable) {
                    busyDatabases.remove(database)
                    throw e
                }
            }
        val deadline = System.nanoTime() + wait.toNanos()
        for (thread in started) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            try {
                thread.join(Duration.ofNanos(left))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return turns.toList()
    }

    /** The turns of one database's tenants, one after another. */
    private fun <T> workDatabase(job: TenantJob<T>, tenants: List<TenantId>, turns: MutableCollection<TenantTurn<T>>) {
        for ((i, tenant) in tenants.withIndex()) {
            if (stopping) return
            val sliceEnds = System.nanoTime() + SLICE.toNanos()
            var turn: TenantTurn<T>
            do {
                turn = turnOf(job, tenant)
                turns += turn
            } while (!stopping && turn is TenantTurn.Done && job.hasMore(turn.value) && System.nanoTime() < sliceEnds)
            if (turn is TenantTurn.NotServed && turn.reason in WHOLE_DATABASE) {
                // Each of the others would wait as long for the same database.
                tenants.drop(i + 1).forEach { turns += TenantTurn.NotServed(it, turn.reason) }
                return
            }
        }
    }

    /** One turn: [tenant] bound, one transaction, the binding ending with it. */
    private fun <T> turnOf(job: TenantJob<T>, tenant: TenantId): TenantTurn<T> =
        try {
            @Suppress("UNCHECKED_CAST")
            TenantTurn.Done(tenant, TenantBinder.bind(tenant) { transactions.execute { job.forTenant() } as T })
        } catch (e: Exception) {
            val notServed = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<TenantNotServed>().firstOrNull()
            if (notServed != null) TenantTurn.NotServed(tenant, notServed.reason) else TenantTurn.Failed(tenant, e)
        }

    /**
     * Starts no more rounds or turns, and waits up to [stopWait] for the turns under way. A turn that
     * is cut short commits nothing; the job meets its work again in the next copy of the core.
     */
    override fun close() {
        stopping = true
        synchronized(this) { loops.toList() }.forEach { it.interrupt() }
        val deadline = System.nanoTime() + stopWait.toNanos()
        (loops + underWay).forEach { thread ->
            val left = deadline - System.nanoTime()
            if (left > 0) runCatching { thread.join(Duration.ofNanos(left)) }
        }
        val left = underWay.size
        if (left > 0) log.warn("{} database(s) still had a job's turn under way when the runner stopped; those turns end with their transactions", left)
    }

    companion object {
        /** How long a round waits for its databases before it reports what has ended. */
        val ROUND_WAIT: Duration = Duration.ofSeconds(30)

        /** How long a busy tenant keeps its database's thread before the next tenant's turn. */
        val SLICE: Duration = Duration.ofMillis(500)

        /** How long stopping waits for the turns under way: inside the platform's 30 seconds of grace. */
        val STOP_WAIT: Duration = Duration.ofSeconds(10)

        val FIRST_ROUND_AFTER: Duration = Duration.ofSeconds(1)
        val AFTER_A_FAILED_ROUND: Duration = Duration.ofSeconds(5)

        /** Refusals that every tenant of the same database would meet. */
        private val WHOLE_DATABASE = setOf(TenantNotServed.Reason.DATABASE_UNREACHABLE, TenantNotServed.Reason.DATABASE_REFUSED)
    }
}

@Configuration(proxyBeanMethods = false)
internal class JobsConfiguration {

    /**
     * Started after the routing, which it depends on, and stopped before it. The jobs are the beans
     * that implement [TenantJob]; none is required.
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    fun tenantJobRunner(routing: TenantRouting, transactionManager: PlatformTransactionManager, jobs: ObjectProvider<TenantJob<*>>) =
        TenantJobRunner(routing.catalogue::snapshot, TransactionTemplate(transactionManager), jobs.orderedStream().toList())
}
