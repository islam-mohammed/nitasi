package sa.nitasi.core.events.relay

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration

/**
 * The relay's health, shown as `eventRelay` (docs/events.md, "When Kafka is down" and "When Kafka
 * refuses an event"). Readiness and liveness leave it out (application.yaml): patients are served
 * while events wait. Down while Kafka is unavailable, until an event is confirmed again or, in a
 * round with nothing to send, the cluster answers. The details name no tenant: how long the oldest
 * waiting event has waited, how many records are held back, and which kinds Kafka refuses, for the
 * alerts of P1-34. Spring Boot shows the details only where the health endpoint is set to show
 * them, and it is not yet; P1-34 decides who may read them.
 */
internal class EventRelayHealthIndicator(private val relay: OutboxRelay, private val clock: Clock = Clock.systemUTC()) : HealthIndicator {

    override fun health(): Health {
        val status = relay.status
        val since = status.kafkaUnavailableSince
        val health = if (since == null) Health.up() else Health.down().withDetail("kafka", "unavailable since $since: ${status.kafkaProblem}")
        return health
            .withDetail("lastRound", status.lastRoundAt?.toString() ?: "none yet")
            .withDetail("publishedSinceStart", status.publishedSinceStart)
            .withDetail("oldestWaitingSeconds", status.oldestWaiting?.let { Duration.between(it, clock.instant()).toSeconds().coerceAtLeast(0) } ?: 0)
            .withDetail("recordsHeld", status.recordsHeld)
            .withDetail("kindsRefused", status.kindsRefused)
            .build()
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EventSettings::class)
internal class RelayConfiguration {

    /** Kafka, reached only when the relay first sends. The core starts and serves while Kafka cannot be reached. */
    @Bean(destroyMethod = "close")
    fun eventLog(settings: EventSettings): EventLog = KafkaEventLog(settings)

    /** A job, which the runner of scheduled jobs in the tenancy module finds and runs (listed in TenantJobs). */
    @Bean
    fun outboxRelay(jdbc: JdbcClient, eventLog: EventLog, settings: EventSettings) = OutboxRelay(jdbc, eventLog, settings)

    @Bean
    fun eventRelayHealthIndicator(relay: OutboxRelay): HealthIndicator = EventRelayHealthIndicator(relay)
}
