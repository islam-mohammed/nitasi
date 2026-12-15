package sa.nitasi.core.events.relay

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantJob
import sa.nitasi.core.tenancy.TenantTurn
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** What one tenant's turn did. */
internal sealed interface Turn {

    /** Nothing was waiting, apart from what is held back. */
    data object NothingWaiting : Turn

    /** Events were read and sent; [confirmed] of them were marked as published. */
    class Sent(
        val read: Int,
        val confirmed: Int,
        /** Why Kafka was unavailable, if it was: the turn then ends its database's round. */
        val unavailable: String?,
        /** The batch was full and every event of it was confirmed: the tenant has more waiting. */
        val more: Boolean,
        /** When the oldest event that this turn read and did not publish happened, if there is one. */
        val oldestLeft: Instant?,
    ) : Turn
}

/** The relay's state, for the health details. Names no tenant. */
internal class RelayStatus(
    val lastRoundAt: Instant?,
    val kafkaUnavailableSince: Instant?,
    val kafkaProblem: String?,
    val publishedSinceStart: Long,
    /** When the oldest event that the relay has seen waiting happened. */
    val oldestWaiting: Instant?,
    val recordsHeld: Int,
    val kindsRefused: List<String>,
)

/**
 * The outbox relay (docs/events.md): publishes each tenant's events from `outbox_event` to Kafka,
 * at least once and in order for each record.
 *
 * It is a job ([TenantJob]), listed in `TenantJobs`, and never binds a tenant: the runner of
 * scheduled jobs calls [forTenant] for each active tenant, in rounds for each database, in a
 * transaction of its own with that tenant bound. In each turn the relay locks the tenant's oldest
 * unpublished events, sends them in waves ([InOrder]), marks each wave's confirmed events as
 * published before the next wave, and the runner commits. So Kafka is never asked to hold an event
 * the database has not committed, and the database never marks an event that Kafka has not
 * confirmed. A turn that finds Kafka unavailable ends its database's round ([endsRound]); that
 * database then pauses twice as long as before, up to a minute.
 *
 * One object serves every tenant, and the rounds of different databases call it at once. What it
 * keeps between turns is keyed by tenant, or is about a kind of record and the same for every
 * tenant, and holds IDs and times only, never an event's content.
 */
internal class OutboxRelay(
    private val jdbc: JdbcClient,
    private val log: EventLog,
    private val settings: EventSettings,
    private val clock: Clock = Clock.systemUTC(),
) : TenantJob<Turn> {

    private val logger = LoggerFactory.getLogger(OutboxRelay::class.java)

    override val name = "outbox relay"

    /** What is held back for a while after Kafka refused it: until when, why, and since when its event waits. */
    private class Held(val until: Instant, val why: String, val since: Instant)

    /** Kinds of record that Kafka refused, the same for every tenant. */
    private val kindsRefused = ConcurrentHashMap<String, Held>()

    /** Records that Kafka refused an event of, for each tenant. */
    private val recordsHeld = ConcurrentHashMap<TenantId, ConcurrentHashMap<Pair<String, String>, Held>>()

    private val waitingSince = ConcurrentHashMap<TenantId, Instant>()
    private val lastCleared = ConcurrentHashMap<TenantId, Instant>()

    /** When each refused event was last logged; forgotten after a day, so it is said again once a day and the memory stays small. */
    private val refusalsLoggedAt = ConcurrentHashMap<UUID, Instant>()
    private val kindsLoggedAt = ConcurrentHashMap<String, Instant>()
    private val failuresLogged = ConcurrentHashMap<TenantId, String>()
    private val published = AtomicLong()

    @Volatile
    private var kafkaUnavailableSince: Instant? = null

    @Volatile
    private var kafkaProblem: String? = null

    @Volatile
    private var lastRoundAt: Instant? = null

    /** When this copy last asked the cluster, with nothing to send, whether Kafka is back. */
    @Volatile
    private var lastAskedAt: Instant? = null

    val status: RelayStatus
        get() {
            val held = recordsHeld.values.flatMap { it.values }
            val oldest = (waitingSince.values + held.map { it.since } + kindsRefused.values.map { it.since }).minOrNull()
            return RelayStatus(lastRoundAt, kafkaUnavailableSince, kafkaProblem, published.get(), oldest, held.size, kindsRefused.keys.sorted())
        }

    // ---- One tenant's turn ----

    override fun beforeRound() {
        val now = clock.instant()
        kindsRefused.values.removeIf { it.until <= now }
        recordsHeld.values.forEach { records -> records.values.removeIf { it.until <= now } }
        refusalsLoggedAt.values.removeIf { Duration.between(it, now) >= Duration.ofDays(1) }
    }

    /**
     * One tenant's turn, with the tenant bound and inside the transaction that the runner opened
     * (docs/events.md, "One tenant's turn"). If another copy of the core holds the tenant's events,
     * PostgreSQL refuses at once and the turn fails with that refusal; the runner rolls it back.
     */
    override fun forTenant(): Turn {
        val tenant = CurrentTenant.get()
        limitThisTransaction()
        val now = clock.instant()
        val kinds = kindsRefused.filterValues { it.until > now }.keys
        val records = recordsHeld[tenant]?.filterValues { it.until > now }?.keys.orEmpty()
        val events = oldestUnpublished(tenant, kinds, records)
        // In every turn, as a busy tenant always has something waiting; and before the waves, so that
        // a clearing that fails rolls back no event that Kafka has confirmed.
        clearIfDue(tenant)
        if (events.isEmpty()) return Turn.NothingWaiting
        val started = System.nanoTime()
        val waves = InOrder.send(
            events,
            stillTime = { System.nanoTime() - started < WAVES_FOR.toNanos() },
            marked = { ids -> markPublished(tenant, ids) },
        ) { wave -> log.send(tenant, wave) }
        hold(tenant, waves.refused, now)
        val confirmed = waves.confirmed.toHashSet()
        return Turn.Sent(
            read = events.size,
            confirmed = confirmed.size,
            unavailable = waves.unavailable,
            more = events.size == settings.relayBatch && waves.allConfirmed(events),
            oldestLeft = events.filter { it.id !in confirmed }.minOfOrNull { it.occurredAt },
        )
    }

    override fun hasMore(result: Turn) = result is Turn.Sent && result.more

    /** Kafka is unavailable: the rest of this database's tenants would wait for it as long, so they wait for the next round. */
    override fun endsRound(result: Turn) = result is Turn.Sent && result.unavailable != null

    /**
     * Limits for this transaction only: they end with it, leave nothing on the connection, and bind the
     * relay alone, not every module that shares the core's login. A statement then holds a turn for its
     * limit at most while the server answers, and a turn left waiting is ended by the database itself.
     */
    private fun limitThisTransaction() {
        jdbc.sql("select set_config('statement_timeout', :statement, true), set_config('idle_in_transaction_session_timeout', :idle, true)")
            .param("statement", "${STATEMENT_LIMIT.toMillis()}ms")
            .param("idle", "${IDLE_LIMIT.toMillis()}ms")
            .query().singleRow()
    }

    /**
     * The tenant's oldest unpublished events, locked, leaving out the [kinds] and the [records] that
     * Kafka refused a moment ago; at once refused if another copy of the core holds them.
     */
    private fun oldestUnpublished(tenant: TenantId, kinds: Set<String>, records: Set<Pair<String, String>>): List<OutboxEvent> {
        val leftOut = buildString {
            if (kinds.isNotEmpty()) append(" and aggregate_type not in (:kinds)")
            if (records.isNotEmpty()) append(" and (aggregate_type, aggregate_id) not in (:records)")
        }
        var query = jdbc.sql(
            """
            select tenant_id, id, aggregate_type, aggregate_id, event_type, payload::text as payload, occurred_at
              from outbox_event
             where tenant_id = :tenant and published_at is null$leftOut
             order by id
             limit :batch
               for update nowait
            """.trimIndent(),
        )
            .param("tenant", tenant.value)
            .param("batch", settings.relayBatch)
        if (kinds.isNotEmpty()) query = query.param("kinds", kinds.toList())
        if (records.isNotEmpty()) query = query.param("records", records.map { arrayOf<Any>(it.first, it.second) })
        return query
            .query { row, _ ->
                // The policy shows the bound tenant's rows only. Should it ever show another's, the
                // relay stops here rather than publish it under this tenant.
                check(row.getObject("tenant_id", UUID::class.java) == tenant.value) { "The outbox of tenant $tenant showed a row of another tenant" }
                OutboxEvent(
                    id = row.getObject("id", UUID::class.java),
                    aggregateType = row.getString("aggregate_type"),
                    aggregateId = row.getString("aggregate_id"),
                    eventType = row.getString("event_type"),
                    payload = row.getString("payload"),
                    occurredAt = row.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
                )
            }
            .list()
    }

    /**
     * Marks the events that Kafka confirmed, before the next wave is sent; the statement also keeps the
     * transaction from sitting idle. The turn holds their locks, so each is still unpublished.
     */
    private fun markPublished(tenant: TenantId, confirmed: List<UUID>) {
        val marked = jdbc.sql("update outbox_event set published_at = now() where tenant_id = :tenant and id in (:ids) and published_at is null")
            .param("tenant", tenant.value)
            .param("ids", confirmed)
            .update()
        check(marked == confirmed.size) { "Tenant $tenant: $marked of ${confirmed.size} confirmed events were marked as published" }
    }

    /**
     * Deletes the tenant's events published longer ago than the settings keep them, a thousand at a
     * time, in any turn, waiting or not, before the turn sends. After a turn that deleted fewer than
     * a thousand, the tenant is cleared again an hour later from this copy of the core; after one
     * that deleted a full thousand, more may be due, so in its next turn. A clearing that fails, such
     * as one that meets the statement limit, fails its turn before anything is sent, and is not tried
     * again for an hour, so the tenant's events go in the next turn. Only an event with a time of
     * publishing is chosen, and the database refuses to delete any other (tenant migration V7).
     */
    private fun clearIfDue(tenant: TenantId) {
        val now = clock.instant()
        if (lastCleared[tenant]?.let { Duration.between(it, now) < CLEAR_EVERY } == true) return
        // Noted before the statement: if it fails, the next turns send without trying it again.
        lastCleared[tenant] = now
        val deleted = jdbc.sql(
            """
            delete from outbox_event
             where tenant_id = :tenant
               and id in (select id from outbox_event
                           where tenant_id = :tenant and id < :before
                             and published_at < now() - make_interval(secs => :keep)
                           order by id
                           limit :most)
            """.trimIndent(),
        )
            .param("tenant", tenant.value)
            // The key narrows the search; the time of publishing decides.
            .param("before", lowestIdOf(now.minus(settings.keepPublishedFor)))
            .param("keep", settings.keepPublishedFor.toSeconds().toDouble())
            .param("most", CLEAR_AT_MOST)
            .update()
        if (deleted == CLEAR_AT_MOST) lastCleared.remove(tenant)
    }

    /** Holds back, for [HOLD_FOR], a kind whose topic Kafka refused, or a record whose event Kafka refused. */
    private fun hold(tenant: TenantId, refused: Map<OutboxEvent, Sent.Refused>, now: Instant) {
        refused.forEach { (event, answer) ->
            val held = Held(now.plus(HOLD_FOR), answer.why, event.occurredAt)
            if (answer.wholeKind) {
                kindsRefused[event.aggregateType] = held
                val logged = kindsLoggedAt[event.aggregateType]
                if (logged == null || Duration.between(logged, now) >= Duration.ofHours(1)) {
                    kindsLoggedAt[event.aggregateType] = now
                    logger.error(
                        "Kafka refuses the kind of record {}: {}. Its events wait in every tenant's outbox; other kinds go on. " +
                            "It is tried again each minute (docs/events.md, \"When Kafka refuses an event\").",
                        event.aggregateType, answer.why,
                    )
                }
            } else {
                recordsHeld.computeIfAbsent(tenant) { ConcurrentHashMap() }[event.record] = held
                if (refusalsLoggedAt.putIfAbsent(event.id, now) == null) {
                    logger.error(
                        "Kafka refuses the {} of tenant {}: {}. It stays in the outbox, and the later events of its record wait " +
                            "behind it; it is tried again each minute. An operator must act (docs/events.md, \"When Kafka refuses an event\").",
                        event, tenant, answer.why,
                    )
                }
            }
        }
    }

    // ---- After each round ----

    /**
     * After one database's round: logs what needs saying, and returns that database's pause. While
     * Kafka is unavailable the pause doubles from the last one, at least a second and at most a
     * minute; while a tenant has more waiting there is none; otherwise it is the setting.
     */
    override fun afterRound(turns: List<TenantTurn<Turn>>, lastPause: Duration): Duration {
        var sent = 0
        var more = false
        var unavailable: String? = null
        turns.forEach { turn ->
            when (turn) {
                is TenantTurn.Done -> {
                    failuresLogged.remove(turn.tenant)?.let { logger.info("The outbox relay works for tenant {} again", turn.tenant) }
                    when (val done = turn.value) {
                        is Turn.Sent -> {
                            sent += done.confirmed
                            more = more || done.more
                            if (done.unavailable != null) unavailable = done.unavailable
                            if (done.oldestLeft != null) waitingSince[turn.tenant] = done.oldestLeft else waitingSince.remove(turn.tenant)
                        }
                        Turn.NothingWaiting -> waitingSince.remove(turn.tenant)
                    }
                }
                // Another copy of the core holds this tenant's events: expected, and not a fault.
                is TenantTurn.Failed -> if (!heldByAnotherCopy(turn.failure)) logFailure(turn.tenant, turn.failure)
                // The routing logs a database that it does not serve; a turn left by a round that Kafka ended waits for the next.
                is TenantTurn.NotServed, is TenantTurn.Skipped -> Unit
            }
        }
        published.addAndGet(sent.toLong())
        noteKafka(unavailable, sent)
        if (unavailable == null && sent == 0) askWhetherKafkaIsBack()
        lastRoundAt = clock.instant()
        return when {
            unavailable != null -> minOf(maxOf(lastPause.multipliedBy(2), Duration.ofSeconds(1)), LONGEST_BACKOFF)
            more -> Duration.ZERO
            else -> settings.relayEvery
        }
    }

    /** Says once that Kafka is unavailable, and once that it is back. The rounds of several databases call it at once. */
    @Synchronized
    private fun noteKafka(unavailable: String?, sent: Int) {
        val since = kafkaUnavailableSince
        if (unavailable != null) {
            kafkaProblem = unavailable
            if (since == null) {
                kafkaUnavailableSince = clock.instant()
                logger.error(
                    "Kafka is unavailable to the outbox relay: {}. Events wait in each tenant's outbox; none is lost. " +
                        "The relay tries again, at most a minute apart.",
                    unavailable,
                )
            }
        } else if (since != null && sent > 0) {
            kafkaUnavailableSince = null
            kafkaProblem = null
            logger.info("Kafka confirms the outbox relay's events again, after it was unavailable since {}", since)
        }
    }

    /**
     * After Kafka was unavailable, a round with nothing to send learns nothing about it, so on a quiet
     * night the health would stay down while Kafka is well. Such a round asks the cluster instead, at
     * most once every [ASK_EVERY] from this copy of the core.
     */
    private fun askWhetherKafkaIsBack() {
        if (kafkaUnavailableSince == null) return
        val now = clock.instant()
        synchronized(this) {
            if (lastAskedAt?.let { Duration.between(it, now) < ASK_EVERY } == true) return
            lastAskedAt = now
        }
        if (!log.clusterAnswers()) return
        synchronized(this) {
            val since = kafkaUnavailableSince ?: return
            kafkaUnavailableSince = null
            kafkaProblem = null
            logger.info("Kafka answers the outbox relay again, after it was unavailable since {}", since)
        }
    }

    private fun logFailure(tenant: TenantId, failure: Throwable) {
        val message = "${failure.javaClass.simpleName}: ${failure.message?.lineSequence()?.firstOrNull().orEmpty()}"
        if (failuresLogged.put(tenant, message) != message) {
            logger.error("The outbox relay's turn for tenant {} failed and was rolled back; it is tried again each round", tenant, failure)
        }
    }

    companion object {
        /** How long one statement of a turn may take while the server answers. */
        val STATEMENT_LIMIT: Duration = Duration.ofSeconds(30)

        /** How long a turn's transaction may sit idle, waiting for Kafka, before the database ends it. */
        val IDLE_LIMIT: Duration = Duration.ofSeconds(60)

        /** No wave starts after this; with a wave's own limit it ends well inside [IDLE_LIMIT]. */
        val WAVES_FOR: Duration = Duration.ofSeconds(20)

        /** How long a refused kind or record is left out of the reads before it is tried again. */
        val HOLD_FOR: Duration = Duration.ofMinutes(1)

        val LONGEST_BACKOFF: Duration = Duration.ofMinutes(1)
        val CLEAR_EVERY: Duration = Duration.ofHours(1)

        /** How often, at most, a quiet copy asks the cluster whether Kafka is back. */
        val ASK_EVERY: Duration = Duration.ofSeconds(10)
        const val CLEAR_AT_MOST = 1000

        /** The lowest version 7 UUID of [moment]'s millisecond: every ID made before it is lower. */
        fun lowestIdOf(moment: Instant): UUID = UUID((moment.toEpochMilli() shl 16) or 0x7000L, Long.MIN_VALUE)

        /** PostgreSQL refused the lock at once (`nowait`): another copy of the core holds the tenant's events. */
        fun heldByAnotherCopy(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.any { it is SQLException && it.sqlState == LOCK_NOT_AVAILABLE }

        private const val LOCK_NOT_AVAILABLE = "55P03"
    }
}
