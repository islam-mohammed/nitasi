package sa.nitasi.core.events.relay

import org.apache.kafka.clients.producer.Callback
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.errors.AuthenticationException
import org.apache.kafka.common.errors.NotEnoughReplicasException
import org.apache.kafka.common.errors.OutOfOrderSequenceException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import sa.nitasi.core.tenancy.TenantId
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The relay's Kafka producer and how it reads Kafka's answers (docs/events.md, "When Kafka is
 * down", "When Kafka refuses an event"), with Kafka's own `MockProducer` in place of a broker and a
 * stand-in for the cluster's list of topics. No network.
 */
@Timeout(60)
class KafkaEventLogTest {

    private val tenant = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    private val settings = EventSettings(kafkaBootstrap = "kafka:19092", kafkaSecurityProtocol = "PLAINTEXT", sendTimeout = Duration.ofSeconds(1))

    /** For a test that answers sends by hand: the longest time a wave may wait, so that an answer the test gives is never late. */
    private val held = EventSettings(kafkaBootstrap = "kafka:19092", kafkaSecurityProtocol = "PLAINTEXT", sendTimeout = Duration.ofSeconds(20))
    private var made = 0

    private fun event(kind: String = "Facility", record: String = "record-${++made}") =
        OutboxEvent(UUID.randomUUID(), kind, record, "Changed", """{"schemaVersion":1}""", Instant.parse("2026-12-16T08:00:00Z"))

    /** A MockProducer that answers each send at once: confirmed, or with the failure that [fails] gives for its record. */
    private class AnsweringProducer(private val fails: (ProducerRecord<String, ByteArray>) -> RuntimeException? = { null }) :
        MockProducer<String, ByteArray>(true, null, StringSerializer(), ByteArraySerializer()) {
        override fun send(record: ProducerRecord<String, ByteArray>, callback: Callback?): Future<RecordMetadata> {
            val failure = fails(record) ?: return super.send(record, callback)
            callback?.onCompletion(null, failure)
            return CompletableFuture.failedFuture(failure)
        }
    }

    /** A MockProducer that takes [each] to send, as one does that waits for room in a full buffer. */
    private class SlowProducer(private val each: Duration) : MockProducer<String, ByteArray>(true, null, StringSerializer(), ByteArraySerializer()) {
        override fun send(record: ProducerRecord<String, ByteArray>, callback: Callback?): Future<RecordMetadata> {
            Thread.sleep(each)
            return super.send(record, callback)
        }
    }

    /**
     * A MockProducer that closes as Kafka's own producer does: its own thread fails the sends still
     * pending, and closing waits for that thread.
     */
    private class ClosingProducer : MockProducer<String, ByteArray>(false, null, StringSerializer(), ByteArraySerializer()) {
        override fun close(timeout: Duration) {
            val network = Thread.ofPlatform().daemon().name("stand-in-producer-network-thread").start {
                while (errorNext(KafkaException("Producer is closed forcefully."))) Unit
            }
            network.join()
            super.close(timeout)
        }
    }

    /** A MockProducer whose sends are answered only when the test says so; it notes the time it was given to close. */
    private class HeldProducer : MockProducer<String, ByteArray>(false, null, StringSerializer(), ByteArraySerializer()) {
        @Volatile
        var closedWithin: Duration? = null

        override fun close(timeout: Duration) {
            closedWithin = timeout
            super.close(timeout)
        }
    }

    /** The producers the log made, in order. */
    private val producers = CopyOnWriteArrayList<Producer<String, ByteArray>>()

    private fun logOf(
        vararg next: Producer<String, ByteArray>,
        with: EventSettings = settings,
        topics: () -> Set<String>? = { setOf("nitasi.facility", "nitasi.department") },
    ): KafkaEventLog {
        val queue = ArrayDeque(next.toList())
        return KafkaEventLog(with, makeProducer = { queue.removeFirst().also { producers += it } }, clusterTopics = topics)
    }

    /** Runs a send on a thread of its own, for a producer whose answers the test gives while the log waits. */
    private fun KafkaEventLog.sendInTheBackground(wave: List<OutboxEvent>) = CompletableFuture.supplyAsync { send(tenant, wave) }

    private fun eventually(condition: () -> Boolean) = assertThat((1..200).any { if (condition()) true else { Thread.sleep(10); false } }).isTrue()

    @Test
    fun `each event goes to its kind's topic, under the key of its tenant and record, with the envelope of the binding`() {
        val producer = AnsweringProducer()
        val facility = event("Facility")
        val order = event("LabOrder")

        val answers = logOf(producer, topics = { setOf("nitasi.facility", "nitasi.lab-order") }).send(tenant, listOf(facility, order))

        assertThat(answers).containsExactly(Sent.Confirmed, Sent.Confirmed)
        assertThat(producer.history().map { it.topic() to it.key() }).containsExactly(
            "nitasi.facility" to "$tenant:${facility.aggregateId}",
            "nitasi.lab-order" to "$tenant:${order.aggregateId}",
        )
        val headers = producer.history().first().headers().associate { it.key() to String(it.value()) }
        assertThat(headers).containsEntry("ce_nitasitenant", tenant.toString()).containsEntry("ce_id", facility.id.toString())
        assertThat(String(producer.history().first().value())).isEqualTo(facility.payload)
    }

    @Test
    fun `each failure is read for what it means - Kafka down, the kind refused, or the event refused`() {
        fun answerTo(failure: RuntimeException): Sent = logOf(AnsweringProducer { failure }).send(tenant, listOf(event())).single()

        listOf(TimeoutException("no answer"), NotEnoughReplicasException("too few"), AuthenticationException("who are you")).forEach {
            assertThat(answerTo(it)).describedAs("%s", it).isInstanceOf(Sent.Unavailable::class.java)
        }
        assertThat((answerTo(TopicAuthorizationException("not this topic")) as Sent.Refused).wholeKind).isTrue()
        assertThat((answerTo(RecordTooLargeException("too large")) as Sent.Refused).wholeKind).isFalse()
    }

    @Test
    fun `a broken producer is made again, and an event's own refusal breaks nothing`() {
        listOf(OutOfOrderSequenceException("out of order"), KafkaException("the client itself")).forEach { failure ->
            producers.clear()
            var first = true
            val log = logOf(AnsweringProducer { if (first) failure.also { first = false } else null }, AnsweringProducer())

            assertThat(log.send(tenant, listOf(event())).single()).describedAs("%s", failure).isInstanceOf(Sent.Unavailable::class.java)
            assertThat(log.send(tenant, listOf(event())).single()).isEqualTo(Sent.Confirmed)
            assertThat(producers).describedAs("producers made after %s", failure).hasSize(2)
        }

        producers.clear()
        var first = true
        val log = logOf(AnsweringProducer { if (first) RecordTooLargeException("too large").also { first = false } else null }, AnsweringProducer())
        log.send(tenant, listOf(event()))
        log.send(tenant, listOf(event()))
        assertThat(producers).describedAs("producers made after an event's own refusal").hasSize(1)
    }

    @Test
    fun `only the producer that broke is replaced, once - a late failure of the old one does not mark the new one`() {
        val old = HeldProducer()
        val new = AnsweringProducer()
        val log = logOf(old, new, AnsweringProducer(), with = held)

        // Two rounds have sends in flight on the old producer.
        val first = log.sendInTheBackground(listOf(event()))
        val second = log.sendInTheBackground(listOf(event()))
        eventually { old.history().size == 2 }

        // The old producer breaks under the first send; the next wave is given a new producer.
        old.errorNext(KafkaException("the old producer is broken"))
        assertThat((first.get().single() as Sent.Unavailable).why).contains("the old producer is broken")
        assertThat(log.send(tenant, listOf(event())).single()).isEqualTo(Sent.Confirmed)

        // The second send in flight now fails on the old producer, as its closing makes it.
        old.errorNext(KafkaException("the old producer was closed"))
        assertThat((second.get().single() as Sent.Unavailable).why).contains("the old producer was closed")

        // The new producer goes on: no third is made.
        assertThat(log.send(tenant, listOf(event())).single()).isEqualTo(Sent.Confirmed)
        assertThat(producers).containsExactly(old, new)
        // Closed with time for the sends of other rounds still in flight on it to end.
        eventually { old.closed() }
        assertThat(old.closedWithin).isGreaterThanOrEqualTo(held.sendTimeout)
    }

    @Test
    fun `a missing topic refuses its kind only, and an event not sent waits for the next turn`() {
        val missing = event("Ward")
        val other = event("Facility")
        val log = logOf(AnsweringProducer { if (it.topic() == "nitasi.ward") TimeoutException("not present in metadata") else null })

        val answers = log.send(tenant, listOf(missing, other))

        assertThat((answers[0] as Sent.Refused).wholeKind).isTrue()
        assertThat(answers[1]).isEqualTo(Sent.NotTried)
    }

    @Test
    fun `when the cluster does not answer either, Kafka is unavailable`() {
        val log = logOf(AnsweringProducer { TimeoutException("no answer") }, topics = { null })

        val answers = log.send(tenant, listOf(event(), event()))

        assertThat(answers).allSatisfy { assertThat(it).isInstanceOf(Sent.Unavailable::class.java) }
        assertThat(log.clusterAnswers()).isFalse()
    }

    @Test
    fun `an event that Kafka does not take while it takes the others of its wave holds back its own record only`() {
        val producer = HeldProducer()
        val log = logOf(producer, with = held)
        val taken = event()
        val refused = event()

        val answers = log.sendInTheBackground(listOf(taken, refused))
        eventually { producer.history().size == 2 }
        producer.completeNext()
        producer.errorNext(NotEnoughReplicasException("one partition takes no writes"))

        val got = answers.get()
        assertThat(got[0]).isEqualTo(Sent.Confirmed)
        assertThat(got[1]).isInstanceOf(Sent.Refused::class.java)
        assertThat((got[1] as Sent.Refused).wholeKind).isFalse()
        assertThat((got[1] as Sent.Refused).why).contains("one partition takes no writes")
    }

    @Test
    fun `a wave sends nothing after its time is up, however long each send waits`() {
        val log = logOf(SlowProducer(Duration.ofMillis(600)))
        val wave = (1..5).map { event() }

        val began = System.nanoTime()
        val answers = log.send(tenant, wave)
        val took = Duration.ofNanos(System.nanoTime() - began)

        // Two sends fit in the second the wave has; the rest wait for the next turn.
        assertThat(answers.take(2)).containsOnly(Sent.Confirmed)
        assertThat(answers.drop(2)).containsOnly(Sent.NotTried)
        assertThat(took).isLessThan(settings.sendTimeout.plus(Duration.ofSeconds(1)))
    }

    @Test
    fun `the core stops while sends are pending - Kafka fails them from its own thread as it closes, and nothing waits for ever`() {
        val producer = ClosingProducer()
        val log = logOf(producer, with = held)
        val pending = log.sendInTheBackground(listOf(event()))
        eventually { producer.history().size == 1 }

        val closing = CompletableFuture.runAsync { log.close() }

        assertThat(closing).describedAs("closing the log").succeedsWithin(Duration.ofSeconds(10))
        assertThat((pending.get(10, TimeUnit.SECONDS).single() as Sent.Unavailable).why).contains("closed forcefully")
        assertThat(producer.closed()).isTrue()
    }

    @Test
    fun `when no producer can be made, Kafka is unavailable and the core goes on`() {
        val log = KafkaEventLog(settings, makeProducer = { throw KafkaException("no resolvable bootstrap urls") }, clusterTopics = { null })

        assertThat(log.send(tenant, listOf(event())).single()).isInstanceOf(Sent.Unavailable::class.java)
    }

    @Test
    fun `the producer's settings are the ones the promises rest on`() {
        val properties: Properties = KafkaEventLog(settings).producerProperties(3)

        assertThat(properties).containsEntry(ProducerConfig.ACKS_CONFIG, "all")
            .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
            .containsEntry(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, "5")
            .containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "none")
            .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "1000")
            .containsEntry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "500")
            .containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, "1000")
            .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "kafka:19092")
            .containsEntry("security.protocol", "PLAINTEXT")
            .containsEntry(ProducerConfig.CLIENT_ID_CONFIG, "nitasi-core-relay-3")
    }
}
