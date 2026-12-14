package sa.nitasi.core.tenancy.jobs

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.springframework.transaction.support.TransactionSynchronizationManager
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.TenantTurn
import sa.nitasi.core.tenancy.routing.FreezableProxy
import sa.nitasi.core.tenancy.routing.ScratchCell
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The runner of scheduled jobs over real databases (docs/events.md, "The runner, as designed"):
 * each turn binds its own tenant, in a transaction of its own, through the routing as the core
 * wires it, as the core's own logins. Against a scratch cell of its own. `TenantJobRunnerTest`
 * covers the rest of the runner's rules without a database.
 */
@Tag("integration")
@Timeout(300)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class TenantJobRunnerIT {

    private val cell = ScratchCell("jobs")
    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital

    @BeforeAll
    fun createCell() = cell.create()

    @AfterAll
    fun removeCell() = cell.remove()

    private fun started(waitForConnection: Duration = Duration.ofSeconds(10)): ScratchCell.Routing {
        val routing = cell.routing(waitForConnection = waitForConnection)
        assertThat(routing.refresh()).describedAs("the catalogue is read").isTrue()
        return routing
    }

    private fun runner(routing: ScratchCell.Routing, jobs: List<TenantJob<*>> = emptyList()) =
        TenantJobRunner(routing.catalogue::snapshot, routing.transactions, jobs, lookEvery = Duration.ofMillis(100))

    private fun <T> job(every: Duration = Duration.ofSeconds(1), work: () -> T) = object : TenantJob<T> {
        override val name = "a test"
        override fun forTenant(): T = work()
        override fun afterRound(turns: List<TenantTurn<T>>, lastPause: Duration): Duration = every
    }

    private fun <T> TenantJobRunner.oneRound(job: TenantJob<T>): List<TenantTurn<T>> = roundOfEachDatabase(job).values.flatten()

    /** What one turn found: the tenant bound, the tenant the database was told, the transaction, and whose rows it could read. */
    private class Seen(val bound: TenantId, val toldTheDatabase: String, val inATransaction: Boolean, val transaction: Long, val tenantsVisible: List<UUID>)

    @Test
    fun `each active tenant's work runs once, with that tenant bound, in a transaction of its own`(): Unit = started().use { routing ->
        val job = job {
            Seen(
                bound = CurrentTenant.get(),
                toldTheDatabase = routing.jdbc.queryForObject("select current_setting('nitasi.tenant_id')", String::class.java)!!,
                inATransaction = TransactionSynchronizationManager.isActualTransactionActive(),
                transaction = routing.jdbc.queryForObject("select txid_current()", Long::class.java)!!,
                tenantsVisible = routing.jdbc.queryForList("select id from tenant", UUID::class.java).filterNotNull(),
            )
        }

        val turns = runner(routing).oneRound(job)

        assertThat(turns.map { it.tenant }).containsExactlyInAnyOrder(clinicA, clinicB, hospital)
        val seen = turns.map { turn ->
            assertThat(turn).describedAs("%s", turn.tenant).isInstanceOf(TenantTurn.Done::class.java)
            (turn as TenantTurn.Done<Seen>).value.also {
                assertThat(it.bound).isEqualTo(turn.tenant)
                assertThat(it.toldTheDatabase).isEqualTo(turn.tenant.toString())
                assertThat(it.inATransaction).isTrue()
                assertThat(it.tenantsVisible).containsExactly(turn.tenant.value)
            }
        }
        // The two clinics share a database, and each had a transaction of its own there.
        assertThat(seen.filter { it.bound != hospital }.map { it.transaction }.distinct()).hasSize(2)
        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `a tenant that is not active is not run`(): Unit = started().use { routing ->
        cell.setStatus(clinicB, "suspended")
        try {
            assertThat(routing.refresh()).isTrue()

            val turns = runner(routing).oneRound(job { CurrentTenant.get() })

            assertThat(turns.map { it.tenant }).containsExactlyInAnyOrder(clinicA, hospital)
        } finally {
            cell.setStatus(clinicB, "active")
        }
    }

    @Test
    fun `a failure stays with its tenant - its transaction is rolled back, and the others' work commits`(): Unit = started().use { routing ->
        val record = "jobs-${System.nanoTime()}"
        val job = job {
            routing.jdbc.update(
                "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) values (?, 'Synthetic', ?, 'Happened', '{}'::jsonb)",
                CurrentTenant.get().value, record,
            )
            if (CurrentTenant.get() == clinicB) throw IllegalStateException("a synthetic failure")
        }

        val turns = runner(routing).oneRound(job).associateBy { it.tenant }

        assertThat((turns.getValue(clinicB) as TenantTurn.Failed).failure).hasMessage("a synthetic failure")
        assertThat(turns.getValue(clinicA)).isInstanceOf(TenantTurn.Done::class.java)
        assertThat(turns.getValue(hospital)).isInstanceOf(TenantTurn.Done::class.java)
        val written = { tenant: TenantId ->
            routing.asTenant(tenant) { it.queryForObject("select count(*) from outbox_event where aggregate_id = ?", Int::class.java, record)!! }
        }
        assertThat(written(clinicA)).isEqualTo(1)
        assertThat(written(clinicB)).isZero()
        assertThat(written(hospital)).isEqualTo(1)
    }

    @Test
    fun `a database that cannot be reached holds up its own tenants only`() {
        val nothingListens = ServerSocket(0).use { it.localPort }
        val nowhere = cell.registerAt("127.0.0.1", nothingListens, cell.shared, "shared")
        try {
            val lost = listOf("a", "b").map {
                cell.addTenant("jobs-lost-$it-${System.nanoTime()}", cell.shared, nowhere, "shared", "عيادة تجريبية تائهة", "Synthetic Lost Clinic")
            }
            started().use { routing ->
                val turns = runner(routing).oneRound(job { CurrentTenant.get() }).associateBy { it.tenant }

                lost.forEach { tenant ->
                    assertThat((turns.getValue(tenant) as TenantTurn.NotServed).reason).isEqualTo(TenantNotServed.Reason.DATABASE_UNREACHABLE)
                }
                listOf(clinicA, clinicB, hospital).forEach { tenant ->
                    assertThat((turns.getValue(tenant) as TenantTurn.Done<TenantId>).value).isEqualTo(tenant)
                }
            }
        } finally {
            cell.forget(nowhere)
        }
    }

    @Test
    fun `a database that stops answering holds up its own rounds only, and is worked again once it answers`() {
        FreezableProxy(cell.serverHost, cell.serverPort).use { proxy ->
            val behindTheProxy = cell.registerAt(proxy.host, proxy.port, cell.shared, "shared")
            try {
                val frozen = cell.addTenant("jobs-frozen-${System.nanoTime()}", cell.shared, behindTheProxy, "shared", "عيادة تجريبية متوقفة", "Synthetic Frozen Clinic")
                started(waitForConnection = Duration.ofSeconds(5)).use { routing ->
                    val done = ConcurrentHashMap<TenantId, AtomicInteger>()
                    val job = object : TenantJob<TenantId> {
                        override val name = "a test"
                        override fun forTenant(): TenantId = routing.jdbc.queryForObject("select id from tenant", UUID::class.java)!!.let(TenantId::of)
                        override fun afterRound(turns: List<TenantTurn<TenantId>>, lastPause: Duration): Duration {
                            turns.filterIsInstance<TenantTurn.Done<TenantId>>().forEach { done.computeIfAbsent(it.tenant) { AtomicInteger() }.incrementAndGet() }
                            return Duration.ofMillis(50)
                        }
                    }
                    val runner = runner(routing, listOf(job))
                    try {
                        runner.start()
                        val count = { tenant: TenantId -> done[tenant]?.get() ?: 0 }
                        assertThat(eventually { count(frozen) >= 1 && count(hospital) >= 1 }).isTrue()

                        // The server stops passing bytes and keeps its connections open: no error comes back.
                        proxy.frozen = true
                        Thread.sleep(500)
                        val frozenBefore = count(frozen)
                        val hospitalBefore = count(hospital)
                        val clinicBefore = count(clinicA)
                        Thread.sleep(3_000)

                        assertThat(count(frozen)).describedAs("rounds of the frozen database").isEqualTo(frozenBefore)
                        assertThat(count(hospital) - hospitalBefore).describedAs("rounds of the hospital's database meanwhile").isGreaterThanOrEqualTo(5)
                        assertThat(count(clinicA) - clinicBefore).describedAs("rounds of the clinics' own database meanwhile").isGreaterThanOrEqualTo(5)

                        proxy.thaw()
                        assertThat(eventually { count(frozen) > frozenBefore }).describedAs("the database is worked again once it answers").isTrue()
                    } finally {
                        proxy.thaw()
                        runner.close()
                    }
                }
            } finally {
                proxy.thaw()
                cell.forget(behindTheProxy)
            }
        }
    }

    private fun eventually(condition: () -> Boolean): Boolean = (1..120).any { if (condition()) true else { Thread.sleep(250); false } }
}
