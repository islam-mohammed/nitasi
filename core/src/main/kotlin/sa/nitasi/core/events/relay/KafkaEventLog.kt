package sa.nitasi.core.events.relay

import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ListTopicsOptions
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.ApiException
import org.apache.kafka.common.errors.AuthenticationException
import org.apache.kafka.common.errors.AuthorizationException
import org.apache.kafka.common.errors.InvalidProducerEpochException
import org.apache.kafka.common.errors.OutOfOrderSequenceException
import org.apache.kafka.common.errors.ProducerFencedException
import org.apache.kafka.common.errors.RetriableException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownProducerIdException
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import sa.nitasi.core.tenancy.TenantId
import java.time.Duration
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Where the relay sends events. Kafka in the core; a stand-in that fails on demand in the tests. */
internal interface EventLog : AutoCloseable {

    /**
     * Sends one wave of [tenant]'s events and waits for an answer for each, in the same order. Never
     * throws for a failure of the log: each failure is an answer.
     */
    fun send(tenant: TenantId, wave: List<OutboxEvent>): List<Sent>

    /** Whether the cluster answers now, asked with no event to send. */
    fun clusterAnswers(): Boolean

    override fun close() {}
}

/**
 * How each event looks in Kafka (docs/events.md, "Topic, key and what an event looks like in
 * Kafka"): one topic for each kind of record, the key that keeps a record's events on one
 * partition, and the envelope in CloudEvents headers, binary mode. The event catalogue (P1-08) may
 * replace the rule that names a topic; it is this one function.
 */
internal object Topics {

    /** A kind of record that a topic can be made of: a name in letters and digits that starts with a capital. Tenant migration V7 checks the same. */
    private val KIND = Regex("[A-Z][A-Za-z0-9]{0,99}")

    /** A hyphen goes between a small letter or digit and the capital that follows it. */
    private val WORD_START = Regex("(?<=[a-z0-9])(?=[A-Z])")

    /** `Facility` gives `nitasi.facility`, `LabOrder` gives `nitasi.lab-order`. Null for a kind that is not a name. */
    fun of(kind: String): String? =
        if (KIND.matches(kind)) "nitasi." + kind.replace(WORD_START, "-").lowercase() else null

    /** The same record always has the same key, so its events share a partition and keep their order. */
    fun key(tenant: TenantId, event: OutboxEvent): String = "$tenant:${event.aggregateId}"

    /** The CloudEvents envelope, with the tenant from the binding, never from the event's row. */
    fun headers(tenant: TenantId, event: OutboxEvent): List<Pair<String, String>> = listOf(
        "ce_specversion" to "1.0",
        "ce_id" to event.id.toString(),
        "ce_source" to SOURCE,
        "ce_type" to event.eventType,
        "ce_subject" to event.aggregateId,
        "ce_time" to event.occurredAt.toString(),
        "ce_nitasitenant" to tenant.toString(),
        "ce_nitasiaggregate" to event.aggregateType,
        "content-type" to "application/json",
    )

    const val SOURCE = "/nitasi/core"
}

/**
 * The relay's Kafka producer, made when it is first needed, so that the core starts and serves
 * patients while Kafka cannot be reached, and made again when it breaks.
 *
 * Its settings are fixed here ([producerProperties], docs/events.md, "Settings"): every replica
 * that must hold an event confirms it (`acks=all`); the producer is idempotent, so a send that it
 * repeats by itself is written once; at most five requests are in flight, which Kafka keeps in order
 * for an idempotent producer; no compression.
 *
 * - **A wave has a time limit from its first send.** No send starts after [EventSettings.sendTimeout],
 *   and the answers are waited for at most a moment longer, so a turn never sits idle in its
 *   transaction past the database's limit, however long each send waits for room in the producer.
 * - **An unanswered send is not enough to call Kafka unavailable.** With topics made by the
 *   platform, a send to a kind whose topic does not exist waits and fails in just the same way, and
 *   one partition that takes no writes fails its sends while the rest of the cluster takes theirs.
 *   So when sends go unanswered the log asks the cluster for its topics. If the topic is not there,
 *   only that kind is refused. If Kafka took other events of the same wave, only the record of the
 *   one it did not take is held back. Otherwise Kafka is unavailable, whether the cluster answers
 *   or not.
 * - **A broken producer is made again, once.** The log remembers which producer broke; only that one
 *   is replaced, and it is closed with time for its sends in flight to end. A failure that comes
 *   later from the old producer does not mark the new one.
 *
 * [makeProducer] and [clusterTopics] are Kafka's own in the core; the tests give Kafka's
 * `MockProducer` and a stand-in for the cluster's answer.
 */
internal class KafkaEventLog(
    private val settings: EventSettings,
    private val makeProducer: (Properties) -> Producer<String, ByteArray> = { KafkaProducer(it) },
    clusterTopics: (() -> Set<String>?)? = null,
) : EventLog {

    private val made = AtomicInteger()

    /** The topics the cluster lists, or null if it does not answer. */
    private val clusterTopics: () -> Set<String>? = clusterTopics ?: ::topicsFromTheAdmin

    @Volatile
    private var producer: Producer<String, ByteArray>? = null

    /** The producer that broke, if one did: only that one is replaced. */
    @Volatile
    private var broken: Producer<String, ByteArray>? = null

    @Volatile
    private var admin: Admin? = null

    @Volatile
    private var closed = false

    override fun send(tenant: TenantId, wave: List<OutboxEvent>): List<Sent> {
        val began = System.nanoTime()
        val sendUntil = began + settings.sendTimeout.toNanos()
        val waitUntil = sendUntil + MARGIN.toNanos()
        val producer = try {
            producer()
        } catch (e: Exception) {
            val why = "the producer cannot be made: ${brief(e)}"
            return wave.map { Sent.Unavailable(why) }
        }
        val answers = wave.map { CompletableFuture<Sent>() }
        val tried = BooleanArray(wave.size)
        for ((i, event) in wave.withIndex()) {
            // The wave's time is up: the rest wait for the next turn.
            if (System.nanoTime() >= sendUntil) {
                for (j in i until wave.size) answers[j].complete(Sent.NotTried)
                break
            }
            tried[i] = true
            val topic = Topics.of(event.aggregateType)
            if (topic == null) {
                answers[i].complete(Sent.Refused("the kind of record \"${event.aggregateType}\" is not a name that a topic can be made of", wholeKind = true))
                continue
            }
            val record = ProducerRecord<String, ByteArray>(
                topic, null, null, Topics.key(tenant, event), event.payload.toByteArray(Charsets.UTF_8),
                Topics.headers(tenant, event).map { (name, value) -> RecordHeader(name, value.toByteArray(Charsets.UTF_8)) },
            )
            try {
                producer.send(record) { _, failure -> answers[i].complete(if (failure == null) Sent.Confirmed else answer(failure, producer)) }
            } catch (e: Exception) {
                answers[i].complete(answer(e, producer))
            }
            // No answer for this one: each of the rest would wait as long again.
            val now = answers[i].getNow(null)
            if (now is Sent.Unavailable) {
                for (j in i + 1 until wave.size) answers[j].complete(now)
                break
            }
        }
        val got = answers.map { answer ->
            try {
                answer.get((waitUntil - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                Sent.Unavailable("Kafka did not confirm within ${settings.sendTimeout.toSeconds()} seconds")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Sent.Unavailable("the relay was interrupted while it waited for Kafka")
            }
        }
        if (got.none { it is Sent.Unavailable }) return got
        return heldIfOthersWentThrough(askTheCluster(wave, got, tried), tried)
    }

    /**
     * Some sends went unanswered. If the cluster does not answer either, every one of them stays
     * unavailable. If it answers: an event whose kind has no topic is refused for its kind; one that
     * was not sent waits for the next turn; one that was sent and went unanswered stays unavailable,
     * unless [heldIfOthersWentThrough] finds that Kafka took other events of the wave.
     */
    private fun askTheCluster(wave: List<OutboxEvent>, got: List<Sent>, tried: BooleanArray): List<Sent> {
        val topics = clusterTopics() ?: return got
        return got.mapIndexed { i, answer ->
            val topic = Topics.of(wave[i].aggregateType)
            when {
                answer !is Sent.Unavailable -> answer
                topic != null && topic !in topics -> Sent.Refused("the cluster answers, and has no topic $topic", wholeKind = true)
                !tried[i] -> Sent.NotTried
                else -> answer
            }
        }
    }

    /**
     * Kafka took other events of this wave, so it is there: an event that it did not take met its own
     * partition's trouble, not Kafka's. Its record is held back, and every other record goes on.
     */
    private fun heldIfOthersWentThrough(got: List<Sent>, tried: BooleanArray): List<Sent> {
        if (got.none { it === Sent.Confirmed }) return got
        return got.mapIndexed { i, answer ->
            if (answer is Sent.Unavailable && tried[i]) Sent.Refused("Kafka took other events of its wave and not this one: ${answer.why}") else answer
        }
    }

    override fun clusterAnswers(): Boolean = clusterTopics() != null

    /** The topics the cluster lists, from Kafka's admin client, or null if it does not answer in time. */
    private fun topicsFromTheAdmin(): Set<String>? =
        try {
            admin().listTopics(ListTopicsOptions().timeoutMs(ASK_FOR.toMillis().toInt())).names()
                .get(ASK_FOR.toMillis() + MARGIN.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }

    /**
     * What a failure means for the relay. A failure of [from], the producer itself, marks that one
     * producer broken, and a new one is made; one that comes from a producer already replaced marks
     * nothing.
     */
    private fun answer(failure: Throwable, from: Producer<String, ByteArray>): Sent {
        val why = brief(failure)
        return when (failure) {
            // This kind may not be written; the others may go on.
            is TopicAuthorizationException -> Sent.Refused(why, wholeKind = true)
            is RetriableException -> Sent.Unavailable(why)
            // Every event would meet these.
            is AuthenticationException, is AuthorizationException -> Sent.Unavailable(why)
            // The producer's own state, not the event's.
            is OutOfOrderSequenceException, is UnknownProducerIdException, is InvalidProducerEpochException, is ProducerFencedException -> {
                markBroken(from)
                Sent.Unavailable(why)
            }
            // The event itself, such as one too large.
            is ApiException -> Sent.Refused(why)
            // The client itself: closed, in a state it cannot leave, interrupted.
            else -> {
                markBroken(from)
                Sent.Unavailable(why)
            }
        }
    }

    @Synchronized
    private fun markBroken(from: Producer<String, ByteArray>) {
        if (from === producer) broken = from
    }

    @Synchronized
    private fun producer(): Producer<String, ByteArray> {
        check(!closed) { "The relay's producer is closed" }
        val current = producer
        if (current != null && current !== broken) return current
        val fresh = makeProducer(producerProperties(made.incrementAndGet()))
        producer = fresh
        broken = null
        // Time for the sends in flight of other rounds to end; theirs fail as they would anyway, and
        // their failure, from the old producer, marks nothing.
        if (current != null) Thread.ofVirtual().name("nitasi-relay-producer-close").start { runCatching { current.close(settings.sendTimeout.plus(MARGIN)) } }
        return fresh
    }

    @Synchronized
    private fun admin(): Admin {
        check(!closed) { "The relay's producer is closed" }
        return admin ?: Admin.create(
            Properties().apply {
                put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, settings.kafkaBootstrap)
                put(AdminClientConfig.SECURITY_PROTOCOL_CONFIG, settings.kafkaSecurityProtocol)
                put(AdminClientConfig.CLIENT_ID_CONFIG, "nitasi-core-relay-admin")
                put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, ASK_FOR.toMillis().toString())
                put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, ASK_FOR.toMillis().toString())
            },
        ).also { admin = it }
    }

    /** The producer's settings, fixed here; [number] tells one producer of this copy from the next. KafkaEventLogTest holds them. */
    internal fun producerProperties(number: Int) = Properties().apply {
        put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, settings.kafkaBootstrap)
        put("security.protocol", settings.kafkaSecurityProtocol)
        put(ProducerConfig.CLIENT_ID_CONFIG, "nitasi-core-relay-$number")
        put(ProducerConfig.ACKS_CONFIG, "all")
        put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
        put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, "5")
        put(ProducerConfig.LINGER_MS_CONFIG, "5")
        put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "none")
        val timeout = settings.sendTimeout.toMillis()
        // Kafka requires the whole time for a send to cover one request and the wait before it.
        put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeout.toString())
        put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, (timeout / 2).toString())
        // How long a send may wait for Kafka to say where a topic is, or for room in the producer.
        put(ProducerConfig.MAX_BLOCK_MS_CONFIG, timeout.toString())
        put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
        put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer::class.java.name)
    }

    /**
     * Closes the producer and the admin client outside the lock. Kafka fails the sends still pending
     * from the producer's own thread as it closes, and waits for that thread; their failure takes the
     * lock ([markBroken]), so closing inside it would leave both waiting for ever, and the core would
     * not stop.
     */
    override fun close() {
        val (closingProducer, closingAdmin) = synchronized(this) {
            closed = true
            val taken = producer to admin
            producer = null
            admin = null
            taken
        }
        closingProducer?.let { runCatching { it.close(Duration.ofSeconds(5)) } }
        closingAdmin?.let { runCatching { it.close(Duration.ofSeconds(5)) } }
    }

    companion object {
        /** Beyond Kafka's own limit, the time the relay waits for an answer that is on its way. */
        val MARGIN: Duration = Duration.ofSeconds(2)

        /** How long the relay waits for the cluster to list its topics. */
        val ASK_FOR: Duration = Duration.ofSeconds(5)

        /** A failure in one line, for a log. Kafka's messages name topics and brokers, never an event's content. */
        fun brief(failure: Throwable): String {
            val root = generateSequence(failure) { it.cause }.last()
            val own = "${failure.javaClass.simpleName}: ${failure.message?.lineSequence()?.firstOrNull().orEmpty()}"
            return if (root === failure) own else "$own (${root.javaClass.simpleName}: ${root.message?.lineSequence()?.firstOrNull().orEmpty()})"
        }
    }
}
