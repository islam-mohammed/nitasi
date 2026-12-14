package sa.nitasi.core.tenancy.jobs

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantAlreadyBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantNotServed.Reason
import sa.nitasi.core.tenancy.TenantTurn
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * The runner of scheduled jobs on its own (docs/events.md, "The runner, as designed"), with a
 * catalogue of the test's making and transactions that do nothing. `TenantJobRunnerIT` runs it over
 * real databases. No database, no network.
 */
@Timeout(60)
class TenantJobRunnerTest {

    private val shared = UUID.randomUUID()
    private val dedicated = UUID.randomUUID()
    private val clinicA = newTenant()
    private val clinicB = newTenant()
    private val clinicC = newTenant()
    private val hospital = newTenant()
    private val suspended = newTenant()
    private val databaseOf = mapOf(clinicA to shared, clinicB to shared, clinicC to shared, hospital to dedicated, suspended to shared)
    private val active = listOf(clinicA, clinicB, clinicC, hospital)

    private val snapshot = CatalogueSnapshot(
        databases = emptyMap(),
        tenants = databaseOf.mapValues { (tenant, database) -> ListedTenant(tenant, if (tenant == suspended) "suspended" else "active", database) },
        readAt = Instant.now(),
    )

    private val wait = Duration.ofSeconds(20)

    private fun runner(jobs: List<TenantJob<*>> = emptyList(), stopWait: Duration = Duration.ofSeconds(5)) =
        TenantJobRunner({ snapshot }, TransactionTemplate(NoTransactions()), jobs, stopWait, afterAFailedRound = Duration.ofMillis(10))

    /** A job whose turn runs [work], and whose rounds come [every] apart. */
    private class Job<T>(
        private val every: Duration = Duration.ofSeconds(1),
        private val more: (T) -> Boolean = { false },
        private val work: () -> T,
    ) : TenantJob<T> {
        override val name = "a test"
        val rounds = AtomicInteger()
        override fun forTenant(): T = work()
        override fun hasMore(result: T) = more(result)
        override fun afterRound(turns: List<TenantTurn<T>>): Duration {
            rounds.incrementAndGet()
            return every
        }
    }

    @Test
    fun `each active tenant's work runs once, with that tenant bound, and the caller is left with none`() {
        val job = Job { CurrentTenant.get() }

        val turns = runner().round(job, wait)

        assertThat(turns.map { it.tenant }).containsExactlyInAnyOrderElementsOf(active)
        turns.forEach { assertThat((it as TenantTurn.Done<TenantId>).value).isEqualTo(it.tenant) }
        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `while a tenant is bound the runner refuses, and runs nothing for anyone`() {
        val ran = CopyOnWriteArrayList<TenantId>()
        val job = Job { ran += CurrentTenant.get() }
        val runner = runner()

        listOf(clinicA, hospital).forEach { bound ->
            assertThatThrownBy { TenantBinder.bind(bound) { runner.round(job, wait) } }.isInstanceOf(TenantAlreadyBound::class.java)
        }
        assertThat(ran).isEmpty()
    }

    @Test
    fun `a failure stays with its tenant`() {
        val job = Job { if (CurrentTenant.get() == clinicB) throw IllegalStateException("a synthetic failure") else CurrentTenant.get() }

        val turns = runner().round(job, wait).associateBy { it.tenant }

        assertThat((turns.getValue(clinicB) as TenantTurn.Failed).failure).hasMessage("a synthetic failure")
        (active - clinicB).forEach { assertThat(turns.getValue(it)).isInstanceOf(TenantTurn.Done::class.java) }
    }

    @Test
    fun `a tenant that its database cannot serve leaves the rest of that database for the round, and no other`() {
        val tried = CopyOnWriteArrayList<TenantId>()
        val job = Job {
            val tenant = CurrentTenant.get()
            tried += tenant
            if (databaseOf[tenant] == shared) throw TenantNotServed(Reason.DATABASE_UNREACHABLE, "a synthetic refusal")
            tenant
        }

        val turns = runner().round(job, wait).associateBy { it.tenant }

        // Only the first clinic tried waited for the database; the others were left at once.
        assertThat(tried.filter { databaseOf[it] == shared }).hasSize(1)
        listOf(clinicA, clinicB, clinicC).forEach { assertThat((turns.getValue(it) as TenantTurn.NotServed).reason).isEqualTo(Reason.DATABASE_UNREACHABLE) }
        assertThat(turns.getValue(hospital)).isInstanceOf(TenantTurn.Done::class.java)
    }

    @Test
    fun `a refusal of one tenant alone leaves the other tenants of its database their turns`() {
        val job = Job {
            if (CurrentTenant.get() == clinicB) throw TenantNotServed(Reason.TENANT_NOT_ACTIVE, "suspended since the catalogue was read")
            CurrentTenant.get()
        }

        val turns = runner().round(job, wait).associateBy { it.tenant }

        assertThat((turns.getValue(clinicB) as TenantTurn.NotServed).reason).isEqualTo(Reason.TENANT_NOT_ACTIVE)
        listOf(clinicA, clinicC, hospital).forEach { assertThat(turns.getValue(it)).isInstanceOf(TenantTurn.Done::class.java) }
    }

    @Test
    fun `the tenants of one database take turns, one after another, while databases go side by side`() {
        val atWork = ConcurrentHashMap<UUID, AtomicInteger>()
        val most = ConcurrentHashMap<UUID, Int>()
        val bothAtOnce = CountDownLatch(2)
        val firstTurns = ConcurrentHashMap<UUID, Boolean>()
        val job = Job {
            val database = databaseOf.getValue(CurrentTenant.get())
            most.merge(database, atWork.computeIfAbsent(database) { AtomicInteger() }.incrementAndGet(), ::maxOf)
            // Each database's first turn waits for the other's: both meet only if they run side by side.
            if (!firstTurns.containsKey(database)) {
                bothAtOnce.countDown()
                firstTurns[database] = bothAtOnce.await(3, TimeUnit.SECONDS)
            }
            Thread.sleep(50)
            atWork.getValue(database).decrementAndGet()
        }

        assertThat(runner().round(job, wait)).hasSize(4).allSatisfy { assertThat(it).isInstanceOf(TenantTurn.Done::class.java) }

        assertThat(most[shared]).isEqualTo(1)
        assertThat(firstTurns).describedAs("the two databases were worked side by side").containsOnly(
            org.assertj.core.api.Assertions.entry(shared, true), org.assertj.core.api.Assertions.entry(dedicated, true),
        )
    }

    @Test
    fun `a database still at work is left out of the next round, which does not wait for it`() {
        val held = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val job = Job {
            if (CurrentTenant.get() == hospital) {
                arrived.countDown()
                held.await(30, TimeUnit.SECONDS)
            }
            CurrentTenant.get()
        }
        val runner = runner()

        val first = runner.round(job, Duration.ofMillis(300))
        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(first.map { it.tenant }).containsExactlyInAnyOrder(clinicA, clinicB, clinicC)

        val began = System.nanoTime()
        val second = runner.round(job, wait)
        assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(5))
        assertThat(second.filterIsInstance<TenantTurn.Skipped>().map { it.tenant }).containsExactly(hospital)
        assertThat(second.filterIsInstance<TenantTurn.Done<TenantId>>().map { it.tenant }).containsExactlyInAnyOrder(clinicA, clinicB, clinicC)

        held.countDown()
        val again = (1..50).any { Thread.sleep(100); runner.round(job, wait).any { it is TenantTurn.Done && it.tenant == hospital } }
        assertThat(again).describedAs("the database is worked again once its turn has ended").isTrue()
    }

    @Test
    fun `a tenant with more to do gets more turns in the same round`() {
        val turnsOfA = AtomicInteger()
        val job = Job(more = { n: Int -> n in 1..3 }) {
            if (CurrentTenant.get() == clinicA) turnsOfA.incrementAndGet() else 0
        }

        val turns = runner().round(job, wait)

        assertThat(turns.filter { it.tenant == clinicA }).hasSize(4)
        assertThat(turns.filter { it.tenant != clinicA }).hasSize(3)
    }

    @Test
    fun `a tenant with more to do for ever keeps its database for half a second, then the next tenant has its turn`() {
        val job = Job(more = { tenant: TenantId -> tenant == clinicA }) {
            Thread.sleep(20)
            CurrentTenant.get()
        }

        val turns = runner().round(job, wait)

        val ofA = turns.count { it.tenant == clinicA }
        assertThat(ofA).isBetween(2, (TenantJobRunner.SLICE.toMillis() / 20 + 2).toInt())
        assertThat(turns.map { it.tenant }).contains(clinicB, clinicC, hospital)
    }

    @Test
    fun `the rounds run by themselves once started, and stop when the runner is closed`() {
        val job = Job(every = Duration.ofMillis(10)) { CurrentTenant.get() }
        val runner = runner(listOf(job))

        runner.start()
        val ran = (1..100).any { Thread.sleep(50); job.rounds.get() >= 3 }
        runner.close()
        val after = job.rounds.get()
        Thread.sleep(300)

        assertThat(ran).isTrue()
        assertThat(job.rounds.get()).isEqualTo(after)
    }

    @Test
    fun `a round that fails does not end the rounds`() {
        val failures = AtomicInteger()
        val job = object : TenantJob<Unit> {
            override val name = "a test"
            val rounds = AtomicInteger()
            override fun forTenant() {}
            override fun afterRound(turns: List<TenantTurn<Unit>>): Duration {
                if (rounds.incrementAndGet() == 1) {
                    failures.incrementAndGet()
                    throw IllegalStateException("a synthetic failure")
                }
                return Duration.ofMillis(10)
            }
        }
        val runner = runner(listOf(job))

        runner.start()
        val again = (1..100).any { Thread.sleep(50); job.rounds.get() >= 3 }
        runner.close()

        assertThat(failures.get()).isEqualTo(1)
        assertThat(again).isTrue()
    }

    @Test
    fun `stopping waits a bounded time for a turn under way, and starts no more`() {
        val held = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val ran = CopyOnWriteArrayList<TenantId>()
        val job = Job(every = Duration.ofMillis(10)) {
            ran += CurrentTenant.get()
            arrived.countDown()
            held.await(30, TimeUnit.SECONDS)
        }
        val runner = runner(listOf(job), stopWait = Duration.ofMillis(500))
        try {
            runner.start()
            assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue()

            val began = System.nanoTime()
            runner.close()
            assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(3))

            val seen = ran.size
            assertThat(runner.round(job, wait)).describedAs("a closed runner runs no round").isEmpty()
            held.countDown()
            Thread.sleep(300)
            // The turns that were under way end; no tenant after them is started.
            assertThat(ran.size).isEqualTo(seen)
        } finally {
            held.countDown()
        }
    }

    @Test
    fun `with no reading of the catalogue there is no tenant to run`() {
        val ran = CopyOnWriteArrayList<TenantId>()
        val runner = TenantJobRunner({ null }, TransactionTemplate(NoTransactions()))
        assertThat(runner.round(Job { ran += CurrentTenant.get() }, wait)).isEmpty()
        assertThat(ran).isEmpty()
    }

    private companion object {
        /** A version 7 UUID, as the catalogue gives every tenant. */
        fun newTenant(): TenantId =
            TenantId.of(UUID((System.currentTimeMillis() shl 16) or 0x7000L or Random.nextLong(0x1000), (Random.nextLong() ushr 2) or Long.MIN_VALUE))
    }

    /** Transactions that begin, commit and roll back nothing: the runner's own logic, without a database. */
    private class NoTransactions : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()
        override fun doBegin(transaction: Any, definition: TransactionDefinition) {}
        override fun doCommit(status: DefaultTransactionStatus) {}
        override fun doRollback(status: DefaultTransactionStatus) {}
    }
}
