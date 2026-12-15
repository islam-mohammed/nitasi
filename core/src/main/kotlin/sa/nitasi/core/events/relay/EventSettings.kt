package sa.nitasi.core.events.relay

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * The settings of the relay (`nitasi.events.*`, docs/events.md, "Settings"). Kafka's address comes
 * from the environment and has no default, so a deployment that forgot it fails at start instead of
 * keeping every event in the outbox without a word. The producer's own settings are fixed in
 * [KafkaEventLog], not open to a setting: they are what keeps the promises.
 */
@ConfigurationProperties("nitasi.events")
internal class EventSettings(
    /** Kafka's addresses, such as `kafka:19092`, separated by commas. */
    val kafkaBootstrap: String,
    /** `SSL`, or `PLAINTEXT` on a developer machine and in the pipeline only. */
    val kafkaSecurityProtocol: String = "SSL",
    /** The pause between two rounds when nothing is waiting. */
    val relayEvery: Duration = Duration.ofSeconds(1),
    /** The most events that one tenant's turn sends. */
    val relayBatch: Int = 100,
    /** How long Kafka has to confirm one wave of events. */
    val sendTimeout: Duration = Duration.ofSeconds(10),
    /** How long a published event is kept in the outbox before the relay deletes it. */
    val keepPublishedFor: Duration = Duration.ofDays(7),
) {
    init {
        require(kafkaBootstrap.isNotBlank() && kafkaBootstrap.none { it.isWhitespace() }) {
            "nitasi.events.kafka-bootstrap must be Kafka's addresses, such as kafka:19092, with no spaces"
        }
        require(kafkaSecurityProtocol in PROTOCOLS) { "nitasi.events.kafka-security-protocol must be one of ${PROTOCOLS.joinToString(", ")}" }
        require(relayEvery >= Duration.ofMillis(10) && relayEvery <= Duration.ofMinutes(1)) { "nitasi.events.relay-every must be between 10 ms and a minute" }
        require(relayBatch in 1..1000) { "nitasi.events.relay-batch must be between 1 and 1000" }
        // The last wave of a turn must end well inside the time a transaction may sit idle (OutboxRelay.IDLE_LIMIT).
        require(sendTimeout >= Duration.ofSeconds(1) && sendTimeout <= Duration.ofSeconds(20)) { "nitasi.events.send-timeout must be between 1 and 20 seconds" }
        require(keepPublishedFor >= SHORTEST_KEEP) { "nitasi.events.keep-published-for must be at least ${SHORTEST_KEEP.toHours()} hour(s)" }
    }

    override fun toString() = "EventSettings(kafka=$kafkaBootstrap, protocol=$kafkaSecurityProtocol)"

    companion object {
        /** SASL comes with the secrets store (P1-30). The modes without encryption are for a developer machine and the pipeline. */
        val PROTOCOLS = listOf("SSL", "PLAINTEXT")

        /**
         * The least the relay keeps a published event. It moves together with the hour in the trigger
         * of tenant migration V7, which refuses deleting an event published less than that ago: kept
         * for less, the relay's clearing would be refused. EventSettingsTest fails when they differ.
         */
        val SHORTEST_KEEP: Duration = Duration.ofHours(1)
    }
}
