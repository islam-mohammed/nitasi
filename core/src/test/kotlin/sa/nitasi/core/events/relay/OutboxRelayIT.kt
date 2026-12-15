package sa.nitasi.core.events.relay

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.springframework.boot.health.contributor.Status
import org.springframework.jdbc.core.simple.JdbcClient
import sa.nitasi.core.asTenant
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantTurn
import sa.nitasi.core.tenancy.jobs.TenantJobRunner
import sa.nitasi.core.tenancy.routing.ScratchCell
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The outbox relay over real tenant databases, with a stand-in for Kafka that fails on demand
 * (docs/events.md): a duplicate is possible and a loss is not, each record keeps its order, and
 * whatever Kafka refuses holds back as little as it must. Through the routing and the runner of
 * scheduled jobs as the core wires them, as the core's own logins, against a scratch cell of its
 * own. `OutboxRelayInTheApplicationIT` runs the relay in the core, against a real Kafka.
 */
@Tag("integration")
@Timeout(300)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class OutboxRelayIT {

    private val cell = ScratchCell("relay")
    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital
    private val wait = Duration.ofSeconds(30)

    private lateinit var routing: ScratchCell.Routing
    private lateinit var runner: TenantJobRunner
    private lateinit var jdbc: JdbcClient

    /** A clock that a test moves on by hand. */
    private class MovableClock(@Volatile var now: Instant = Instant.now()) : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        fun moveOn(by: Duration) {
            now = now.plus(by)
        }
    }

    @BeforeAll
    fun createCell() {
        cell.create()
        routing = cell.routing()
        assertThat(routing.refresh()).isTrue()
        runner = TenantJobRunner(routing.catalogue::snapshot, routing.transactions)
        jdbc = JdbcClient.create(routing.dataSource)
    }

    @AfterAll
    fun removeCell() {
        routing.close()
        cell.remove()
    }

    @BeforeEach
    @AfterEach
    fun nothingWaits() {
        // Each test starts with every tenant's outbox published, and leaves it so.
        val drain = relay(StandInLog())
        repeat(20) { if (round(drain).none { it.value is Turn.Sent }) return }
        throw AssertionError("The outboxes did not empty")
    }

    private fun settings(batch: Int = 100, keep: Duration = Duration.ofDays(7)) =
        EventSettings(kafkaBootstrap = "stand-in:9092", kafkaSecurityProtocol = "PLAINTEXT", relayBatch = batch, keepPublishedFor = keep)

    private fun relay(log: EventLog, batch: Int = 100, clock: Clock = Clock.systemUTC(), keep: Duration = Duration.ofDays(7)) =
        OutboxRelay(jdbc, log, settings(batch, keep), clock)

    /** One round of [job] for each database, as each database's schedule runs it. Returns the turns that are done. */
    private fun round(job: TenantJob<Turn>, by: TenantJobRunner = runner): List<TenantTurn.Done<Turn>> {
        job.beforeRound()
        val turns = by.roundOfEachDatabase(job).values.onEach { job.afterRound(it, Duration.ofSeconds(1)) }.flatten()
        return turns.filterIsInstance<TenantTurn.Done<Turn>>()
    }

    /** Rounds until nothing is sent. */
    private fun drain(job: TenantJob<Turn>, by: TenantJobRunner = runner) {
        repeat(50) { if (round(job, by).none { (it.value as? Turn.Sent)?.confirmed?.let { n -> n > 0 } == true }) return }
    }

    /** Writes one event of [record] as [tenant], in a transaction of its own, as a module does, and returns its ID. */
    private fun write(tenant: TenantId, record: String, kind: String = "Synthetic"): UUID = routing.asTenant(tenant) {
        it.queryForObject(
            "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload) values (?, ?, ?, 'Happened', '{}'::jsonb) returning id",
            UUID::class.java, tenant.value, kind, record,
        )!!
    }

    /** Which of [ids] are published, read as the superuser past every barrier. */
    private fun publishedOf(ids: Collection<UUID>): Set<UUID> = cell.shared.asAdmin { shared ->
        val inShared = ids.filter { shared.queryForObject("select count(*) from outbox_event where id = ? and published_at is not null", Int::class.java, it)!! > 0 }
        val inDedicated = cell.dedicated.asAdmin { dedicated ->
            ids.filter { dedicated.queryForObject("select count(*) from outbox_event where id = ? and published_at is not null", Int::class.java, it)!! > 0 }
        }
        (inShared + inDedicated).toSet()
    }

    /** [ids] with every repeat of an ID already seen left out: what a consumer that skips handled events acts on. */
    private fun firstCopies(ids: List<UUID>): List<UUID> = ids.distinct()

    private fun unique() = "relay-${System.nanoTime()}"

    // ---- No crossing ----

    @Test
    fun `each tenant's events are sent under its own tenant, from its own database, and marked as published`() {
        val log = StandInLog()
        val written = listOf(clinicA, clinicB, hospital).associateWith { tenant -> listOf(write(tenant, unique()), write(tenant, unique())) }

        round(relay(log))

        written.forEach { (tenant, ids) ->
            assertThat(log.idsOf(tenant)).describedAs("sent under %s", tenant).containsExactlyElementsOf(ids)
            assertThat(log.held.filter { it.event.id in ids }.map { it.tenant }.distinct()).describedAs("%s's events", tenant).containsExactly(tenant)
        }
        assertThat(publishedOf(written.values.flatten())).containsExactlyInAnyOrderElementsOf(written.values.flatten())
    }

    // ---- Order ----

    @Test
    fun `a record's events keep their order across batches, rounds and waves`() {
        val log = StandInLog()
        val r = unique()
        val s = unique()
        val ofR = mutableListOf<UUID>()
        val ofS = mutableListOf<UUID>()
        repeat(7) { i ->
            ofR += write(clinicA, r)
            if (i % 2 == 0) ofS += write(clinicA, s)
        }

        drain(relay(log, batch = 3))

        assertThat(log.held.filter { it.event.aggregateId == r }.map { it.event.id }).containsExactlyElementsOf(ofR)
        assertThat(log.held.filter { it.event.aggregateId == s }.map { it.event.id }).containsExactlyElementsOf(ofS)
        assertThat(publishedOf(ofR + ofS)).hasSize(ofR.size + ofS.size)
    }

    @Test
    fun `the relay reads by ID, the order the events were written, not by when their transactions started`() {
        val log = StandInLog()
        val r = unique()
        val first = write(clinicB, r)
        // Written later, by a transaction that started earlier, as one that waited for a lock would. As
        // the owner role: the core writes no time of its own (V7).
        val second = cell.shared.asOwner { owner ->
            owner.asTenant(clinicB.value) {
                it.queryForObject(
                    "insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload, occurred_at) " +
                        "values (?, 'Synthetic', ?, 'Happened', '{}'::jsonb, now() - interval '1 hour') returning id",
                    UUID::class.java, clinicB.value, r,
                )!!
            }
        }

        round(relay(log))

        assertThat(log.idsOf(clinicB)).containsExactly(first, second)
    }

    @Test
    fun `two copies of the core on one tenant - while one holds its events the other sends none of them, and each record keeps its order`() {
        val log = StandInLog()
        val r = unique()
        val written = (1..4).map { write(clinicA, r) }
        val copyX = relay(log, batch = 2)
        val copyY = relay(log, batch = 2)
        val runnerOfY = TenantJobRunner(routing.catalogue::snapshot, routing.transactions)
        log.gate = CountDownLatch(1)
        log.arrived = CountDownLatch(1)

        val x = thread(name = "copy-x") { round(copyX) }
        try {
            assertThat(log.arrived!!.await(20, TimeUnit.SECONDS)).describedAs("copy X sends its first wave").isTrue()
            log.arrived = null

            // Copy Y's turn for the clinic meets X's lock and gives way at once.
            round(copyY, runnerOfY)
            assertThat(log.wavesOf(clinicA)).describedAs("only copy X has sent a wave of the clinic's events").hasSize(1)
        } finally {
            log.gate!!.countDown()
            log.gate = null
            x.join(30_000)
        }

        repeat(10) {
            round(copyY, runnerOfY)
            round(copyX)
        }
        assertThat(firstCopies(log.idsOf(clinicA).filter { it in written })).containsExactlyElementsOf(written)
        assertThat(publishedOf(written)).hasSize(4)
    }

    // ---- A duplicate is possible, a loss is not ----

    @Test
    fun `a commit that fails after Kafka confirmed sends the same events again, in order - a duplicate, never a loss`() {
        val log = StandInLog()
        val relay = relay(log)
        val r = unique()
        val written = listOf(write(hospital, r), write(hospital, r))

        // The core stops, or the commit fails, after Kafka has confirmed and the events were marked.
        val failingCommit = object : TenantJob<Turn> by relay {
            override fun forTenant(): Turn {
                val turn = relay.forTenant()
                if (CurrentTenant.get() == hospital) throw IllegalStateException("the commit fails")
                return turn
            }
        }
        round(failingCommit)
        assertThat(log.idsOf(hospital)).containsExactlyElementsOf(written)
        assertThat(publishedOf(written)).describedAs("the marks went with the transaction").isEmpty()

        round(relay)

        assertThat(log.idsOf(hospital)).containsExactlyElementsOf(written + written)
        assertThat(firstCopies(log.idsOf(hospital))).containsExactlyElementsOf(written)
        assertThat(publishedOf(written)).containsExactlyInAnyOrderElementsOf(written)
    }

    @Test
    fun `while Kafka is unavailable nothing is marked and the rest of the round sends nothing, and every event goes once it is back`() {
        val log = StandInLog()
        val relay = relay(log)
        val written = listOf(clinicA, clinicB, hospital).associateWith { write(it, unique()) }
        log.unavailable = "a synthetic outage"
        /**
         * One round of each database, as the schedules run them; returns the turns of the clinics' shared
         * database, and the pause its schedule would take after [lastPause]. The tenants of each round
         * come from the catalogue: no test names them.
         */
        fun roundOfTheClinics(lastPause: Duration): Pair<List<TenantTurn<Turn>>, Duration> {
            relay.beforeRound()
            val turns = runner.roundOfEachDatabase(relay).getValue(cell.sharedId)
            return turns to relay.afterRound(turns, lastPause)
        }

        val (turns, pause) = roundOfTheClinics(Duration.ofSeconds(1))
        // The first clinic found Kafka unavailable and ended the round: the second sent nothing.
        assertThat(log.wavesOf(clinicA).size + log.wavesOf(clinicB).size).describedAs("waves of the clinics in one round").isEqualTo(1)
        assertThat(turns.filterIsInstance<TenantTurn.Skipped>()).hasSize(1)
        val (_, pauseAgain) = roundOfTheClinics(pause)
        round(relay)

        assertThat(log.held).isEmpty()
        assertThat(publishedOf(written.values)).isEmpty()
        // The pause doubles from the last one, up to a minute.
        assertThat(pause).isEqualTo(Duration.ofSeconds(2))
        assertThat(pauseAgain).isEqualTo(Duration.ofSeconds(4))
        assertThat(relay.afterRound(turns, Duration.ofSeconds(50))).isEqualTo(Duration.ofMinutes(1))
        assertThat(relay.status.kafkaUnavailableSince).isNotNull()

        log.unavailable = null
        val (_, pauseAfter) = roundOfTheClinics(pauseAgain)
        round(relay)

        written.forEach { (tenant, id) -> assertThat(log.idsOf(tenant)).contains(id) }
        assertThat(publishedOf(written.values)).hasSize(3)
        assertThat(pauseAfter).isEqualTo(Duration.ofSeconds(1))
        assertThat(relay.status.kafkaUnavailableSince).isNull()
    }

    // ---- What Kafka refuses ----

    @Test
    fun `an event that Kafka refuses holds back its own record only, and is left out of the reads until it is tried again`() {
        val log = StandInLog()
        val clock = MovableClock()
        val relay = relay(log, batch = 3, clock = clock)
        val r = unique()
        val s = unique()
        val ofR = (1..3).map { write(clinicB, r) }
        val ofS = write(clinicB, s)
        log.refuse += ofR.first()

        // The batch holds the three events of the record; the first is refused, so none of them goes.
        round(relay)
        assertThat(log.idsOf(clinicB)).isEmpty()
        assertThat(relay.status.recordsHeld).isEqualTo(1)

        // The next read leaves the held record out, so the batch cannot be filled by it.
        round(relay)
        assertThat(log.idsOf(clinicB)).containsExactly(ofS)

        // A minute later it is tried again, and goes in order once Kafka takes it.
        log.refuse.clear()
        clock.moveOn(Duration.ofMinutes(2))
        drain(relay)
        assertThat(log.idsOf(clinicB)).containsExactlyElementsOf(listOf(ofS) + ofR)
        assertThat(relay.status.recordsHeld).isZero()
        assertThat(publishedOf(ofR + ofS)).hasSize(4)
    }

    @Test
    fun `an event that Kafka keeps refusing is logged once a day, not at each try`() {
        val log = StandInLog()
        val clock = MovableClock()
        val relay = relay(log, clock = clock)
        val refused = write(clinicA, unique())
        log.refuse += refused
        val logger = LoggerFactory.getLogger(OutboxRelay::class.java) as Logger
        val logged = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logged)
        fun timesLogged() = logged.list.count { it.level == Level.ERROR && it.formattedMessage.contains(refused.toString()) }
        try {
            round(relay)
            assertThat(timesLogged()).isEqualTo(1)

            // Tried again each minute; said again only once a day has passed.
            repeat(3) {
                clock.moveOn(Duration.ofMinutes(2))
                round(relay)
            }
            assertThat(log.waves.count { (_, wave) -> wave.any { it.id == refused } }).isEqualTo(4)
            assertThat(timesLogged()).isEqualTo(1)

            clock.moveOn(Duration.ofDays(1))
            round(relay)
            assertThat(timesLogged()).isEqualTo(2)
        } finally {
            logger.detachAppender(logged)
        }
    }

    @Test
    fun `a kind whose topic Kafka refuses holds back that kind only, for every tenant, until it is tried again`() {
        val log = StandInLog()
        val clock = MovableClock()
        val relay = relay(log, clock = clock)
        val missing = listOf(clinicA, hospital).associateWith { write(it, unique(), kind = "NotYetATopic") }
        val others = listOf(clinicA, hospital).associateWith { write(it, unique()) }
        log.refuseKinds += "NotYetATopic"

        round(relay)
        assertThat(publishedOf(others.values)).hasSize(2)
        assertThat(publishedOf(missing.values)).isEmpty()
        assertThat(relay.status.kindsRefused).containsExactly("NotYetATopic")

        // Left out of the reads: not sent again until the minute is up.
        val wavesBefore = log.waves.size
        round(relay)
        assertThat(log.waves.drop(wavesBefore).flatMap { it.second }.map { it.aggregateType }).doesNotContain("NotYetATopic")

        // The platform makes the topic; a minute later the kind goes.
        log.refuseKinds.clear()
        clock.moveOn(Duration.ofMinutes(2))
        round(relay)
        assertThat(publishedOf(missing.values)).hasSize(2)
        assertThat(relay.status.kindsRefused).isEmpty()
    }

    // ---- Clearing ----

    /** An event of clinic A made [madeAgo] and published [publishedAgo], written as the owner role: the core writes no time of its own (V7). */
    private fun planted(madeAgo: String, publishedAgo: String): UUID = cell.shared.asOwner { owner ->
        owner.asTenant(clinicA.value) {
            it.queryForObject(
                "insert into outbox_event (tenant_id, id, aggregate_type, aggregate_id, event_type, payload, published_at) " +
                    "values (?, uuidv7(?::interval), 'Synthetic', ?, 'Happened', '{}'::jsonb, now() - ?::interval) returning id",
                UUID::class.java, clinicA.value, "-$madeAgo", unique(), publishedAgo,
            )!!
        }
    }

    private fun exists(id: UUID) = cell.shared.asAdmin { it.queryForObject("select count(*) from outbox_event where id = ?", Int::class.java, id)!! } == 1

    @Test
    fun `an event is cleared once it was published longer ago than kept, never while it waits however old it is, and at most once an hour`() {
        val log = StandInLog()
        val clock = MovableClock()
        val relay = relay(log, clock = clock, keep = Duration.ofHours(1))
        val longPublished = planted(madeAgo = "3 hours", publishedAgo = "2 hours")
        val lateButRecent = planted(madeAgo = "3 hours", publishedAgo = "10 minutes")
        // Made three hours ago and still waiting: Kafka refuses it each time it is tried.
        val oldWaiting = cell.shared.asOwner { owner ->
            owner.asTenant(clinicA.value) {
                it.queryForObject(
                    "insert into outbox_event (tenant_id, id, aggregate_type, aggregate_id, event_type, payload) " +
                        "values (?, uuidv7(interval '-3 hours'), 'Synthetic', ?, 'Happened', '{}'::jsonb) returning id",
                    UUID::class.java, clinicA.value, unique(),
                )!!
            }
        }
        log.refuse += oldWaiting

        round(relay)
        assertThat(exists(longPublished)).isFalse()
        assertThat(exists(lateButRecent)).describedAs("published 10 minutes ago, though made 3 hours ago").isTrue()
        assertThat(exists(oldWaiting)).describedAs("waiting, though made 3 hours ago").isTrue()

        // Not again within the hour.
        val nextOne = planted(madeAgo = "3 hours", publishedAgo = "2 hours")
        round(relay)
        assertThat(exists(nextOne)).isTrue()
        clock.moveOn(Duration.ofMinutes(61))
        round(relay)
        assertThat(exists(nextOne)).isFalse()
        assertThat(exists(lateButRecent)).isTrue()
        assertThat(exists(oldWaiting)).isTrue()
        assertThat(publishedOf(listOf(oldWaiting))).isEmpty()
    }

    @Test
    fun `the outbox is cleared before the turn sends, so a clearing that fails takes back no event that Kafka confirmed`() {
        val log = StandInLog()
        val relay = relay(log, clock = MovableClock(), keep = Duration.ofHours(1))
        val longPublished = planted(madeAgo = "3 hours", publishedAgo = "2 hours")
        val waiting = write(clinicA, unique())
        // What the turn itself sees of the long-published event as its wave goes out: its own delete, not yet committed.
        val seenAsItSends = CopyOnWriteArrayList<Int>()
        log.onWave = { tenant ->
            if (tenant == clinicA) {
                seenAsItSends += jdbc.sql("select count(*) from outbox_event where id = :id").param("id", longPublished).query { row, _ -> row.getInt(1) }.single()
            }
        }

        round(relay)

        assertThat(seenAsItSends).describedAs("the long-published event, as the turn's wave goes out").containsExactly(0)
        assertThat(publishedOf(listOf(waiting))).hasSize(1)
        assertThat(exists(longPublished)).isFalse()
    }

    @Test
    fun `a busy outbox is cleared in the turns that send, and after a full thousand again in the next turn`() {
        val clock = MovableClock()
        val relay = relay(StandInLog(), clock = clock, keep = Duration.ofHours(1))
        val bulk = unique()
        cell.shared.asOwner { owner ->
            owner.asTenant(clinicA.value) {
                it.update(
                    "insert into outbox_event (tenant_id, id, aggregate_type, aggregate_id, event_type, payload, published_at) " +
                        "select ?, uuidv7(interval '-3 hours'), 'Synthetic', ? || '-' || g, 'Happened', '{}'::jsonb, now() - interval '2 hours' " +
                        "from generate_series(1, 1500) g",
                    clinicA.value, bulk,
                )
            }
        }
        fun left() = cell.shared.asAdmin { it.queryForObject("select count(*) from outbox_event where aggregate_id like ?", Int::class.java, "$bulk-%")!! }

        // The clinic has something to send in each round, as a busy one always has.
        val first = write(clinicA, unique())
        round(relay)
        assertThat(publishedOf(listOf(first))).hasSize(1)
        assertThat(left()).describedAs("left after the first turn, which sent an event").isEqualTo(500)

        val second = write(clinicA, unique())
        round(relay)
        assertThat(publishedOf(listOf(second))).hasSize(1)
        assertThat(left()).describedAs("left after the next turn, at the same time").isZero()
    }

    // ---- Health ----

    @Test
    fun `after an outage, a round with nothing to send asks the cluster, at most every ten seconds, and the health is up once it answers`() {
        val log = StandInLog()
        val clock = MovableClock()
        val relay = relay(log, clock = clock)
        val health = EventRelayHealthIndicator(relay, clock)
        val waiting = write(clinicA, unique())
        log.unavailable = "a synthetic outage"
        round(relay)
        assertThat(health.health().status).isEqualTo(Status.DOWN)

        // Another copy of the core sends the event: this copy has nothing left to send, and so learns nothing by sending.
        drain(relay(StandInLog()))
        assertThat(publishedOf(listOf(waiting))).hasSize(1)

        // A quiet round asks once, and the cluster does not answer.
        clock.moveOn(Duration.ofSeconds(11))
        val askedBefore = log.asked.get()
        round(relay)
        assertThat(log.asked.get()).isEqualTo(askedBefore + 1)
        assertThat(health.health().status).isEqualTo(Status.DOWN)

        // Kafka is back; within ten seconds of asking, this copy does not ask again.
        log.unavailable = null
        clock.moveOn(Duration.ofSeconds(5))
        round(relay)
        assertThat(log.asked.get()).isEqualTo(askedBefore + 1)
        assertThat(health.health().status).isEqualTo(Status.DOWN)

        clock.moveOn(Duration.ofSeconds(6))
        round(relay)
        assertThat(log.asked.get()).isEqualTo(askedBefore + 2)
        assertThat(health.health().status).isEqualTo(Status.UP)
        assertThat(relay.status.kafkaUnavailableSince).isNull()
    }
}
