package sa.nitasi.core.events.relay

import java.time.Instant
import java.util.UUID

/** One row of `outbox_event`, as the relay reads it for the bound tenant. */
internal class OutboxEvent(
    val id: UUID,
    /** The kind of record the event is about, such as `Facility`. */
    val aggregateType: String,
    /** The record's ID. */
    val aggregateId: String,
    val eventType: String,
    /** The payload as the module wrote it: JSON. Never logged, because it may hold patient data. */
    val payload: String,
    val occurredAt: Instant,
) {
    /** The record: its events keep their order among themselves, and only among themselves. */
    val record: Pair<String, String> get() = aggregateType to aggregateId

    /** Fit for a log: names the event and its record, never the payload. */
    override fun toString() = "$eventType $id of $aggregateType $aggregateId"
}

/** What Kafka answered for one event. */
internal sealed interface Sent {

    /** Kafka holds the event on every replica that must hold it. Only then may it be marked as published. */
    data object Confirmed : Sent

    /**
     * Kafka refused this event: for itself, such as too large ([wholeKind] false), or for its kind,
     * whose topic does not exist or may not be written ([wholeKind] true). Other events may go on;
     * the later events of its record wait.
     */
    class Refused(val why: String, val wholeKind: Boolean = false) : Sent

    /** The cluster did not answer in time or cannot be reached. Every other event would meet the same. */
    class Unavailable(val why: String) : Sent

    /** Not sent, because an earlier event of the wave went unanswered. It waits for the next turn, with the rest of its record. */
    data object NotTried : Sent
}

/** What became of one tenant's batch. */
internal class Waves(
    /** The events that Kafka confirmed, each marked as published before the next wave was sent. */
    val confirmed: List<UUID>,
    /** The events that Kafka refused, with its answer. Their records' later events were not sent. */
    val refused: Map<OutboxEvent, Sent.Refused>,
    /** Why Kafka was unavailable, if it was: then nothing after it was sent. */
    val unavailable: String?,
) {
    /** Whether every event of the batch was confirmed. */
    fun allConfirmed(batch: List<OutboxEvent>) = confirmed.size == batch.size
}

/**
 * Sends a tenant's events in waves, so that the events of one record reach Kafka in the order they
 * were written (docs/events.md, "Order").
 *
 * [events] are in the order the relay read them: by ID, which is the order in which they were
 * written for each record. The first wave holds the first event of each record; the next wave the
 * second of each record whose first was confirmed; and so on. So an event is sent only once the
 * one before it of the same record is confirmed, and an event that Kafka refuses can never be
 * overtaken by a later one of its record.
 *
 * [send] sends one wave and answers for each event in the same order. [marked] is given the events
 * of each wave that Kafka confirmed, before the next wave is sent, so that the relay marks them as
 * it goes. [stillTime] is asked before each wave after the first: a turn that has run long sends no
 * more, and the rest wait for the next turn.
 */
internal object InOrder {

    fun send(
        events: List<OutboxEvent>,
        stillTime: () -> Boolean = { true },
        marked: (List<UUID>) -> Unit = {},
        send: (List<OutboxEvent>) -> List<Sent>,
    ): Waves {
        // `groupBy` keeps the records in the order they first appear, and each record's events in order.
        var waiting: List<ArrayDeque<OutboxEvent>> = events.groupBy { it.record }.values.map { ArrayDeque(it) }
        val confirmed = ArrayList<UUID>(events.size)
        val refused = LinkedHashMap<OutboxEvent, Sent.Refused>()
        var unavailable: String? = null
        var first = true
        while (waiting.isNotEmpty() && unavailable == null && (first || stillTime())) {
            first = false
            val wave = waiting.map { it.first() }
            val answers = send(wave)
            check(answers.size == wave.size) { "Kafka answered for ${answers.size} of ${wave.size} events" }
            val next = ArrayList<ArrayDeque<OutboxEvent>>(waiting.size)
            val confirmedNow = ArrayList<UUID>(wave.size)
            wave.forEachIndexed { i, event ->
                when (val answer = answers[i]) {
                    Sent.Confirmed -> {
                        confirmedNow += event.id
                        val record = waiting[i]
                        record.removeFirst()
                        if (record.isNotEmpty()) next += record
                    }
                    // The record stops here: its later events wait behind this one.
                    is Sent.Refused -> refused[event] = answer
                    is Sent.Unavailable -> if (unavailable == null) unavailable = answer.why
                    // The record waits for the next turn.
                    Sent.NotTried -> Unit
                }
            }
            if (confirmedNow.isNotEmpty()) {
                marked(confirmedNow)
                confirmed += confirmedNow
            }
            waiting = next
        }
        return Waves(confirmed, refused, unavailable)
    }
}
