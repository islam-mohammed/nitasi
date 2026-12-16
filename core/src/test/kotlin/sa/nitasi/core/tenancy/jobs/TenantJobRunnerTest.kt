package sa.nitasi.core.tenancy.jobs

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.tngtech.archunit.core.domain.JavaConstructor
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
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

    private fun snapshotOf(tenants: Map<TenantId, UUID>) = CatalogueSnapshot(
        databases = emptyMap(),
        tenants = tenants.mapValues { (tenant, database) -> ListedTenant(tenant, if (tenant == suspended) "suspended" else "active", database) },
        readAt = Instant.now(),
    )

    @Volatile
    private var snapshot: CatalogueSnapshot? = snapshotOf(databaseOf)

    private fun runner(jobs: List<TenantJob<*>> = emptyList(), stopWait: Duration = Duration.ofSeconds(5)) =
        TenantJobRunner({ snapshot }, TransactionTemplate(NoTransactions()), jobs, stopWait, afterAFailedRound = Duration.ofMillis(10), lookEvery = Duration.ofMillis(50))

    /** A job whose turn runs [work], and whose rounds come [every] apart. */
    private class Job<T>(
        private val every: Duration = Duration.ofSeconds(1),
        private val more: (T) -> Boolean = { false },
        private val ends: (T) -> Boolean = { false },
        private val work: () -> T,
    ) : TenantJob<T> {
        override val name = "a test"
        val rounds = AtomicInteger()
        val turns = CopyOnWriteArrayList<TenantTurn<T>>()
        override fun forTenant(): T = work()
        override fun hasMore(result: T) = more(result)
        override fun endsRound(result: T) = ends(result)
        override fun afterRound(turns: List<TenantTurn<T>>, lastPause: Duration): Duration {
            this.turns += turns
            rounds.incrementAndGet()
            return every
        }
    }

    private fun <T> TenantJobRunner.oneRound(job: TenantJob<T>): List<TenantTurn<T>> = roundOfEachDatabase(job).values.flatten()

    private fun eventually(condition: () -> Boolean): Boolean = (1..200).any { if (condition()) true else { Thread.sleep(50); false } }

    // ---- One round ----

    @Test
    fun `each active tenant's work runs once, with that tenant bound, and the caller is left with none`() {
        val job = Job { CurrentTenant.get() }

        val turns = runner().oneRound(job)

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
            assertThatThrownBy { TenantBinder.bind(bound) { runner.roundOfEachDatabase(job) } }.isInstanceOf(TenantAlreadyBound::class.java)
        }
        assertThat(ran).isEmpty()
    }

    @Test
    fun `no caller can name the tenants of a round - the runner takes them from the catalogue alone`() {
        // Read from the compiled runner: every method that code outside it may call (Kotlin's
        // internal is public in the compiled class) takes neither a tenant nor a collection of
        // anything, so no caller can hand it the tenants to bind. Its own lambdas are private.
        val runner = ClassFileImporter().importClasses(TenantJobRunner::class.java).get(TenantJobRunner::class.java)
        val open = runner.methods.filter { JavaModifier.PRIVATE !in it.modifiers && JavaModifier.SYNTHETIC !in it.modifiers }
        assertThat(open.map { it.name }).describedAs("the methods that callers may reach").anySatisfy { assertThat(it).startsWith("roundOfEachDatabase") }

        val namesTenants = open.filter { method ->
            method.rawParameterTypes.any { type ->
                type.isArray || listOf(TenantId::class.java, Iterable::class.java, Map::class.java, Sequence::class.java).any { type.isAssignableTo(it) }
            }
        }
        assertThat(namesTenants.map { it.fullName }).describedAs("methods through which a caller could name the tenants of a round").isEmpty()
    }

    @Test
    fun `the runner is made only by Spring, with the catalogue the core reads - no code makes one of its own`() {
        // The tenants of a round come from the catalogue that the runner was made with. So, outside the
        // tests, only JobsConfiguration makes a runner, from the routing's own catalogue, and Spring
        // starts it at once: no code can make one with a catalogue of its own, and run a round by hand
        // before it starts. Read from the compiled core.
        val core = ClassFileImporter().withImportOption(ImportOption.DoNotIncludeTests()).importPackages("sa.nitasi")
        val runner = core.get(TenantJobRunner::class.java)
        val configuration = core.get(JobsConfiguration::class.java)

        val makers = (runner.constructorCallsToSelf + runner.constructorReferencesToSelf)
            // The runner's constructor for default arguments calls its main one.
            .filterNot { it.originOwner == runner && it.origin is JavaConstructor }
            .map { it.originOwner.name }
            .toSet()
        assertThat(makers).describedAs("classes in the core that make a TenantJobRunner").containsExactly(configuration.name)

        // Nor does any other code name the runner's class at all: not to make one, and not to have
        // Spring make one from the class (registerBean, createBean), which a class literal, a type in a
        // signature or a cast would show.
        val namers = runner.directDependenciesToSelf
            .map { it.originClass.name.substringBefore('$') }
            .filterNot { it == runner.name }
            .toSet()
        assertThat(namers).describedAs("classes in the core that name TenantJobRunner").containsExactly(configuration.name)

        // No code calls the configuration's bean method, or makes a configuration: Spring does both.
        val beanMethod = configuration.methods.single { it.name == "tenantJobRunner" }
        assertThat(beanMethod.accessesToSelf).describedAs("calls of JobsConfiguration.tenantJobRunner in the core").isEmpty()
        assertThat(configuration.constructorCallsToSelf + configuration.constructorReferencesToSelf).describedAs("code that makes a JobsConfiguration").isEmpty()

        // Nor does any code name the configuration at all, as an @Import or a Spring context of its own
        // would: either gives a second, started runner over whatever routing that context holds. Spring
        // finds the configuration by scanning, which names nothing.
        val configurationNamers = configuration.directDependenciesToSelf
            .map { it.originClass.name.substringBefore('$') }
            .filterNot { it == configuration.name }
            .toSet()
        assertThat(configurationNamers).describedAs("classes in the core that name JobsConfiguration").isEmpty()

        // No subclass can take the runner's place, and its catalogue cannot be changed once it is made.
        assertThat(runner.modifiers).contains(JavaModifier.FINAL)
        assertThat(runner.getField("catalogue").modifiers).contains(JavaModifier.PRIVATE, JavaModifier.FINAL)
    }

    @Test
    fun `a round by hand is refused once the schedules run, so a job never has two rounds of one database at once`() {
        val job = Job(every = Duration.ofMillis(20)) { CurrentTenant.get() }
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThatThrownBy { runner.roundOfEachDatabase(job) }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("before the runner starts")
        } finally {
            runner.close()
        }
    }

    @Test
    fun `a failure stays with its tenant, an error as much as an exception`() {
        listOf<Throwable>(IllegalStateException("a synthetic failure"), NotImplementedError("a synthetic error")).forEach { thrown ->
            val job = Job { if (CurrentTenant.get() == clinicB) throw thrown else CurrentTenant.get() }

            val turns = runner().oneRound(job).associateBy { it.tenant }

            assertThat((turns.getValue(clinicB) as TenantTurn.Failed).failure).describedAs("%s", thrown).isSameAs(thrown)
            (active - clinicB).forEach { assertThat(turns.getValue(it)).describedAs("%s after %s", it, thrown).isInstanceOf(TenantTurn.Done::class.java) }
        }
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

        val turns = runner().oneRound(job).associateBy { it.tenant }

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

        val turns = runner().oneRound(job).associateBy { it.tenant }

        assertThat((turns.getValue(clinicB) as TenantTurn.NotServed).reason).isEqualTo(Reason.TENANT_NOT_ACTIVE)
        listOf(clinicA, clinicC, hospital).forEach { assertThat(turns.getValue(it)).isInstanceOf(TenantTurn.Done::class.java) }
    }

    @Test
    fun `a turn that the job says ends the round leaves the rest of that database's tenants for its next round, and no other database's`() {
        val job = Job(ends = { tenant: TenantId -> databaseOf[tenant] == shared }) { CurrentTenant.get() }

        val rounds = runner().roundOfEachDatabase(job)

        val ofTheClinics = rounds.getValue(shared)
        assertThat(ofTheClinics.filterIsInstance<TenantTurn.Done<TenantId>>()).hasSize(1)
        assertThat(ofTheClinics.filterIsInstance<TenantTurn.Skipped>()).hasSize(2)
        assertThat(rounds.getValue(dedicated).single()).isInstanceOf(TenantTurn.Done::class.java)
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

        assertThat(runner().oneRound(job)).hasSize(4).allSatisfy { assertThat(it).isInstanceOf(TenantTurn.Done::class.java) }

        assertThat(most[shared]).isEqualTo(1)
        assertThat(firstTurns).describedAs("the two databases were worked side by side").containsOnly(
            org.assertj.core.api.Assertions.entry(shared, true), org.assertj.core.api.Assertions.entry(dedicated, true),
        )
    }

    @Test
    fun `nothing a turn leaves in a thread-local reaches the next tenant's turn`() {
        val left = ThreadLocal<TenantId?>()
        val job = Job {
            val found = left.get()
            left.set(CurrentTenant.get())
            found
        }

        val turns = runner().oneRound(job)

        assertThat(turns).hasSize(4)
        turns.forEach { assertThat((it as TenantTurn.Done<TenantId?>).value).describedAs("what %s's turn found", it.tenant).isNull() }
    }

    @Test
    fun `a tenant with more to do gets more turns in the same round`() {
        val turnsOfA = AtomicInteger()
        val job = Job(more = { n: Int -> n in 1..3 }) {
            if (CurrentTenant.get() == clinicA) turnsOfA.incrementAndGet() else 0
        }

        val turns = runner().oneRound(job)

        assertThat(turns.filter { it.tenant == clinicA }).hasSize(4)
        assertThat(turns.filter { it.tenant != clinicA }).hasSize(3)
    }

    @Test
    fun `a tenant with more to do for ever keeps its database for half a second, then the next tenant has its turn`() {
        val job = Job(more = { tenant: TenantId -> tenant == clinicA }) {
            Thread.sleep(20)
            CurrentTenant.get()
        }

        val turns = runner().oneRound(job)

        val ofA = turns.count { it.tenant == clinicA }
        assertThat(ofA).isBetween(2, (TenantJobRunner.SLICE.toMillis() / 20 + 2).toInt())
        assertThat(turns.map { it.tenant }).contains(clinicB, clinicC, hospital)
    }

    @Test
    fun `a job that cannot answer after a turn is taken to say no, and the round goes on`() {
        val job = Job(more = { _: TenantId -> throw NotImplementedError("a synthetic error") }, ends = { _: TenantId -> throw IllegalStateException("another") }) {
            CurrentTenant.get()
        }

        val turns = runner().oneRound(job)

        assertThat(turns.map { it.tenant }).containsExactlyInAnyOrderElementsOf(active)
    }

    // ---- The schedules ----

    @Test
    fun `each database has a schedule of its own - a slow database delays only its own rounds`() {
        val held = CountDownLatch(1)
        val turnsOf = ConcurrentHashMap<TenantId, AtomicInteger>()
        val job = Job(every = Duration.ofMillis(20)) {
            val tenant = CurrentTenant.get()
            turnsOf.computeIfAbsent(tenant) { AtomicInteger() }.incrementAndGet()
            if (databaseOf[tenant] == shared) held.await(30, TimeUnit.SECONDS)
            tenant
        }
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThat(eventually { turnsOf.keys.any { databaseOf[it] == shared } && (turnsOf[hospital]?.get() ?: 0) >= 1 }).isTrue()
            val hospitalBefore = turnsOf.getValue(hospital).get()

            Thread.sleep(1_000)

            // The clinics' database is held in one turn; the hospital's database has gone on with its rounds.
            assertThat(turnsOf.getValue(hospital).get() - hospitalBefore).describedAs("rounds of the hospital's database while the clinics' was held").isGreaterThanOrEqualTo(5)
            assertThat(turnsOf.filterKeys { databaseOf[it] == shared }.values.sumOf { it.get() }).isEqualTo(1)
        } finally {
            held.countDown()
            runner.close()
        }
    }

    @Test
    fun `the hooks of a round run with no tenant bound`() {
        val bound = CopyOnWriteArrayList<String>()
        val job = object : TenantJob<Unit> {
            override val name = "a test"
            val rounds = AtomicInteger()
            override fun beforeRound() { if (CurrentTenant.isBound) bound += "beforeRound" }
            override fun forTenant() {}
            override fun hasMore(result: Unit): Boolean { if (CurrentTenant.isBound) bound += "hasMore"; return false }
            override fun endsRound(result: Unit): Boolean { if (CurrentTenant.isBound) bound += "endsRound"; return false }
            override fun afterRound(turns: List<TenantTurn<Unit>>, lastPause: Duration): Duration {
                if (CurrentTenant.isBound) bound += "afterRound"
                rounds.incrementAndGet()
                return Duration.ofMillis(20)
            }
        }
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThat(eventually { job.rounds.get() >= 4 }).isTrue()
        } finally {
            runner.close()
        }
        assertThat(bound).isEmpty()
    }

    @Test
    fun `nothing a job throws ends its rounds, an error included, and the runner says each`() {
        val thrown = AtomicInteger()
        val job = object : TenantJob<Unit> {
            override val name = "a test"
            val rounds = AtomicInteger()
            override fun beforeRound() {
                // The first round to begin after the error below throws one of its own.
                if (thrown.compareAndSet(1, 2)) throw OutOfMemoryError("a synthetic error before a round")
            }
            override fun forTenant() {}
            override fun afterRound(turns: List<TenantTurn<Unit>>, lastPause: Duration): Duration {
                if (rounds.incrementAndGet() == 1 && thrown.compareAndSet(0, 1)) throw NotImplementedError("a synthetic error after a round")
                return Duration.ofMillis(20)
            }
        }
        val logger = LoggerFactory.getLogger(TenantJobRunner::class.java) as Logger
        val logged = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logged)
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThat(eventually { job.rounds.get() >= 6 }).describedAs("rounds after two errors").isTrue()
        } finally {
            runner.close()
            logger.detachAppender(logged)
        }
        assertThat(thrown.get()).isEqualTo(2)
        // The runner says each error itself, and the schedule goes on; neither is left to a thread's end and the console.
        assertThat(logged.list.filter { it.level == Level.ERROR && it.formattedMessage.startsWith("A round of the job") }.map { it.throwableProxy?.className })
            .containsExactlyInAnyOrder(NotImplementedError::class.java.name, OutOfMemoryError::class.java.name)
    }

    @Test
    fun `a pause is never shorter than the shortest, whatever the job asks for`() {
        val job = Job(every = Duration.ZERO) { CurrentTenant.get() }
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThat(eventually { job.rounds.get() >= 2 }).isTrue()
            val before = job.rounds.get()
            Thread.sleep(600)
            // Two databases, each at most one round each 20 ms: some 60 at most, not thousands.
            assertThat(job.rounds.get() - before).isLessThanOrEqualTo(80)
        } finally {
            runner.close()
        }
    }

    @Test
    fun `a database that gets an active tenant gets a schedule`() {
        snapshot = snapshotOf(mapOf(hospital to dedicated))
        val ran = ConcurrentHashMap.newKeySet<TenantId>()
        val job = Job(every = Duration.ofMillis(20)) { ran += CurrentTenant.get() }
        val runner = runner(listOf(job))
        try {
            runner.start()
            assertThat(eventually { hospital in ran }).isTrue()
            assertThat(ran).containsOnly(hospital)

            snapshot = snapshotOf(databaseOf)

            assertThat(eventually { ran.containsAll(active) }).describedAs("the clinics' database is worked once it has active tenants").isTrue()
            assertThat(ran).doesNotContain(suspended)
        } finally {
            runner.close()
        }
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
        snapshot = null
        val ran = CopyOnWriteArrayList<TenantId>()
        assertThat(runner().roundOfEachDatabase(Job { ran += CurrentTenant.get() })).isEmpty()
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
