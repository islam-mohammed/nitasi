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
import java.util.concurrent.atomic.AtomicReference

/**
 * The runner of scheduled jobs (docs/tenancy.md, "Carrying the tenant inside the core";
 * docs/events.md, "The runner, as designed"). It is a place that binds a tenant, listed in
 * `TenantBindingPlaces` and agreed by the owner on 14 December 2026.
 *
 * - **Jobs are declared, never called.** It runs the [jobs] that modules declare. It offers module
 *   code no way to ask for a round.
 * - **A schedule of its own for each database.** For each job, a watcher starts a schedule for each
 *   tenant database that has active tenants, and each schedule runs that database's rounds, one
 *   after another, with the pause that the job asks for. A database that is slow, or stops
 *   answering, delays only its own rounds.
 * - **Tenants come from the catalogue** ([catalogue], the core's latest reading, read again for each
 *   round), and only those listed as active. A job names no tenant, and no other code can: outside
 *   the tests only [JobsConfiguration] makes a runner, from the routing's own catalogue, and Spring
 *   starts it at once; no method that code outside the runner may call takes a tenant or a
 *   collection. A build rule in TenantJobRunnerTest holds both.
 * - **One transaction for each turn,** with the tenant bound for that transaction only, on a thread
 *   started for that turn, so that nothing a turn leaves in a thread-local reaches the next tenant.
 * - **The tenants of one database one after another,** in a new random order each round: a job holds
 *   at most one connection to each database from this copy of the core.
 * - **A busy tenant gets more turns,** for up to [SLICE], when the job says it has more to do. A turn
 *   that meets something every tenant would meet ends the round, when the job says so.
 * - **When a tenant's database cannot be reached,** the rest of that database's tenants are left for
 *   the round.
 * - **Nothing ends the rounds but stopping.** Whatever a job throws, an error included, is logged
 *   and the next round comes as usual.
 * - **Stopping** starts no more rounds or turns and waits a bounded time for those under way.
 */
internal class TenantJobRunner(
    private val catalogue: () -> CatalogueSnapshot?,
    private val transactions: TransactionTemplate,
    private val jobs: List<TenantJob<*>> = emptyList(),
    private val stopWait: Duration = STOP_WAIT,
    private val afterAFailedRound: Duration = AFTER_A_FAILED_ROUND,
    /** How often each job's watcher looks for databases that have active tenants and no schedule. */
    private val lookEvery: Duration = LOOK_EVERY,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(TenantJobRunner::class.java)

    /** Each job's watcher. */
    private val watchers = ArrayList<Thread>()

    /** The schedule of each job for each database, while it runs. */
    private val schedules = ConcurrentHashMap<Pair<TenantJob<*>, UUID>, Thread>()

    @Volatile
    private var stopping = false

    @Volatile
    private var started = false

    /** Starts each job's watcher, which starts the schedules. The first round of a schedule comes after [FIRST_ROUND_AFTER]. */
    @Synchronized
    fun start() {
        check(!stopping) { "The runner of scheduled jobs has stopped" }
        started = true
        jobs.forEach { job ->
            val watcher = Thread.ofPlatform().daemon().name("nitasi-job-${job.name}").unstarted { watch(job) }
            watchers += watcher
            watcher.start()
            log.info("The job \"{}\" runs for each active tenant, in rounds for each database", job.name)
        }
    }

    private fun watch(job: TenantJob<*>) {
        while (!stopping) {
            try {
                startSchedules(job)
            } catch (e: Throwable) {
                log.error("The runner of scheduled jobs could not look for databases for the job \"{}\"; it looks again soon", job.name, e)
            }
            if (!pause(lookEvery)) return
        }
    }

    /** Starts a schedule of [job] for each database that has active tenants and none yet. */
    private fun startSchedules(job: TenantJob<*>) {
        databasesWithActiveTenants().forEach { database ->
            val key = job to database
            if (stopping || schedules.containsKey(key)) return@forEach
            // Made unstarted and known before it starts, so a schedule that ends at once is never left in the map.
            val schedule = Thread.ofVirtual().name("nitasi-job-${job.name}-schedule").unstarted {
                try {
                    schedule(job, database)
                } finally {
                    schedules.remove(key)
                }
            }
            if (schedules.putIfAbsent(key, schedule) == null) schedule.start()
        }
    }

    /** One database's rounds of [job], until stopping or until the database has no active tenant. */
    private fun <T> schedule(job: TenantJob<T>, database: UUID) {
        var pause = FIRST_ROUND_AFTER
        while (pause(pause)) {
            if (activeTenantsOf(database).isEmpty()) return
            pause = try {
                job.beforeRound()
                maxOf(job.afterRound(roundOf(job, database), pause), TenantJob.SHORTEST_PAUSE)
            } catch (e: Throwable) {
                // Whatever is thrown, the rounds go on: a job that stopped would never run again, and nothing would say so.
                if (stopping) return
                log.error("A round of the job \"{}\" failed; the next one comes after {}", job.name, afterAFailedRound, e)
                afterAFailedRound
            }
        }
    }

    /**
     * The databases that have active tenants, and the active tenants of one database, from the latest
     * reading of the catalogue. Each reads the whole reading, which costs little next to a round's
     * transactions while a cell holds hundreds of tenants (docs/events.md, "How far it scales").
     */
    private fun databasesWithActiveTenants(): Set<UUID> =
        catalogue()?.tenants?.values?.filter { it.isActive }?.map { it.databaseId }?.toSet() ?: emptySet()

    private fun activeTenantsOf(database: UUID): List<TenantId> =
        catalogue()?.tenants?.values?.filter { it.isActive && it.databaseId == database }?.map { it.id } ?: emptyList()

    /**
     * One round of [job] over the active tenants of [database], which it reads from the catalogue
     * itself: no caller names a tenant (TenantJobRunnerTest reads the compiled core to keep it so).
     * Each tenant's turn in turn, in a new random order. Refuses while a tenant is bound: the
     * turns run on threads of their own, which start with no binding, so the binder itself could not
     * refuse a round asked for from inside a request.
     */
    private fun <T> roundOf(job: TenantJob<T>, database: UUID): List<TenantTurn<T>> {
        if (CurrentTenant.isBound) throw TenantAlreadyBound()
        val turns = ArrayList<TenantTurn<T>>()
        val order = activeTenantsOf(database).shuffled()
        for ((i, tenant) in order.withIndex()) {
            if (stopping) break
            val sliceEnds = System.nanoTime() + SLICE.toNanos()
            var last: TenantTurn<T>? = null
            while (last == null) {
                val one = turnOnAThreadOfItsOwn(job, tenant)
                turns += one
                val again = !stopping && one is TenantTurn.Done && asks(job) { job.hasMore(one.value) } && System.nanoTime() < sliceEnds
                if (!again) last = one
            }
            val turn: TenantTurn<T> = last
            val rest = order.drop(i + 1)
            if (turn is TenantTurn.NotServed && turn.reason in WHOLE_DATABASE) {
                // Each of the others would wait as long for the same database.
                rest.forEach { turns += TenantTurn.NotServed(it, turn.reason) }
                break
            }
            if (turn is TenantTurn.Done && asks(job) { job.endsRound(turn.value) }) {
                rest.forEach { turns += TenantTurn.Skipped(it) }
                break
            }
        }
        return turns
    }

    /**
     * One round of [job] for each database, side by side, and waits for all of them: for the tests,
     * which look at one round at a time. The tenants come from the catalogue, as for a schedule.
     * Refused once the runner has started, so that a job never has two rounds of one database at
     * once. In the core only [JobsConfiguration] makes a runner, and Spring starts it at once, so no
     * code there can call this before the start: only the tests, with a runner of their own.
     */
    internal fun <T> roundOfEachDatabase(job: TenantJob<T>): Map<UUID, List<TenantTurn<T>>> {
        check(!started) { "A round by hand is for the tests, before the runner starts its schedules" }
        if (CurrentTenant.isBound) throw TenantAlreadyBound()
        val rounds = ConcurrentHashMap<UUID, List<TenantTurn<T>>>()
        databasesWithActiveTenants().map { database ->
            Thread.ofVirtual().name("nitasi-job-${job.name}-schedule").start { rounds[database] = roundOf(job, database) }
        }.forEach { it.join() }
        return rounds
    }

    /** Asks [job] one of its questions after a turn. A job that throws here is taken to say no. */
    private fun <T> asks(job: TenantJob<T>, question: () -> Boolean): Boolean =
        try {
            question()
        } catch (e: Throwable) {
            log.error("The job \"{}\" failed to answer after a turn; the runner goes on as if it had said no", job.name, e)
            false
        }

    /**
     * One turn on a thread started for it, so that nothing it leaves in a thread-local reaches the
     * next tenant. It is waited for without a limit: a turn whose database stops answering holds up
     * its own database's rounds only (docs/events.md, known limit 8).
     */
    private fun <T> turnOnAThreadOfItsOwn(job: TenantJob<T>, tenant: TenantId): TenantTurn<T> {
        val answer = AtomicReference<TenantTurn<T>>()
        Thread.ofVirtual().name("nitasi-job-${job.name}-turn").start { answer.set(turnOf(job, tenant)) }.join()
        return answer.get() ?: TenantTurn.Failed(tenant, IllegalStateException("The turn of tenant $tenant ended with no answer"))
    }

    /** One turn: [tenant] bound, one transaction, the binding ending with it. Whatever is thrown is the turn's answer. */
    private fun <T> turnOf(job: TenantJob<T>, tenant: TenantId): TenantTurn<T> =
        try {
            @Suppress("UNCHECKED_CAST")
            TenantTurn.Done(tenant, TenantBinder.bind(tenant) { transactions.execute { job.forTenant() } as T })
        } catch (e: Throwable) {
            val notServed = generateSequence(e) { it.cause }.filterIsInstance<TenantNotServed>().firstOrNull()
            if (notServed != null) TenantTurn.NotServed(tenant, notServed.reason) else TenantTurn.Failed(tenant, e)
        }

    /** Waits [length], a little at a time, and says false if the runner is stopping or the thread is interrupted. */
    private fun pause(length: Duration): Boolean {
        val until = System.nanoTime() + length.toNanos()
        while (!stopping) {
            val left = until - System.nanoTime()
            if (left <= 0) return true
            try {
                Thread.sleep(Duration.ofNanos(minOf(left, STEP.toNanos())))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    /**
     * Starts no more rounds or turns, and waits up to [stopWait] for the turns under way. A turn that
     * is cut short commits nothing; the job meets its work again in the next copy of the core.
     */
    override fun close() {
        stopping = true
        val deadline = System.nanoTime() + stopWait.toNanos()
        (synchronized(this) { watchers.toList() } + schedules.values).forEach { thread ->
            val left = deadline - System.nanoTime()
            if (left > 0) runCatching { thread.join(Duration.ofNanos(left)) }
        }
        val left = schedules.size
        if (left > 0) log.warn("{} schedule(s) still had a job's turn under way when the runner stopped; those turns end with their transactions", left)
    }

    companion object {
        /** How long a busy tenant keeps its database's schedule before the next tenant's turn. */
        val SLICE: Duration = Duration.ofMillis(500)

        /** How long stopping waits for the turns under way: inside the platform's 30 seconds of grace. */
        val STOP_WAIT: Duration = Duration.ofSeconds(10)

        val FIRST_ROUND_AFTER: Duration = Duration.ofSeconds(1)
        val AFTER_A_FAILED_ROUND: Duration = Duration.ofSeconds(5)
        val LOOK_EVERY: Duration = Duration.ofSeconds(1)

        /** How often a pause looks whether the runner is stopping. */
        private val STEP: Duration = Duration.ofMillis(100)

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
