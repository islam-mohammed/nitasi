package sa.nitasi.core.events.relay

import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.SyntheticTenant
import sa.nitasi.core.TwoTenantCell
import sa.nitasi.core.WithTwoTenants
import sa.nitasi.core.organisation.Code
import sa.nitasi.core.organisation.Facility
import sa.nitasi.core.organisation.Names
import sa.nitasi.core.organisation.NewFacility
import sa.nitasi.core.organisation.OrganisationChanges
import java.time.Duration
import java.time.ZoneId
import java.util.Properties
import java.util.UUID

/**
 * The outbox relay as the core runs it, over the two-tenant setup, against the local Kafka
 * (docs/events.md): what modules write reaches Kafka under its own tenant only, from that tenant's
 * own database, and each record's events arrive in the order they were written. The relay runs by
 * itself in the core, as a job of the runner of scheduled jobs; this test only writes and reads.
 */
@WithTwoTenants
@Timeout(300)
internal class OutboxRelayInTheApplicationIT(
    @Autowired private val changes: OrganisationChanges,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val tenants: TwoTenantCell,
    @Value("\${nitasi.events.kafka-bootstrap}") private val bootstrap: String,
    @Value("\${nitasi.events.kafka-security-protocol}") private val protocol: String,
) {

    private val riyadh = ZoneId.of("Asia/Riyadh")
    private val all get() = listOf(tenants.clinicA, tenants.clinicB, tenants.hospital)

    private fun code(prefix: String) = Code.of("$prefix-${System.nanoTime() % 100_000_000}")

    /** The IDs of the events of [record] that [tenant] wrote, in the order they were written. */
    private fun eventsOf(tenant: SyntheticTenant, record: UUID): List<UUID> = tenant.bound {
        transactions.execute { jdbc.queryForList("select id from outbox_event where aggregate_id = ? order by id", UUID::class.java, record.toString()) }!!
    }.filterNotNull()

    /** Whether every one of [ids] of [tenant] is marked as published. */
    private fun allPublished(tenant: SyntheticTenant, ids: List<UUID>): Boolean = tenant.bound {
        transactions.execute {
            ids.all { id -> jdbc.queryForObject("select published_at is not null from outbox_event where id = ?", Boolean::class.java, id) == true }
        }!!
    }

    /** Reads [topic] from its start until [enough] says so, for a minute at most. */
    private fun read(topic: String, enough: (List<ConsumerRecord<String, ByteArray>>) -> Boolean): List<ConsumerRecord<String, ByteArray>> {
        val settings = Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap)
            put("security.protocol", protocol)
            put(ConsumerConfig.GROUP_ID_CONFIG, "relay-test-${UUID.randomUUID()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")
            put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, "1000")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer::class.java.name)
        }
        KafkaConsumer<String, ByteArray>(settings).use { consumer ->
            consumer.subscribe(listOf(topic))
            val seen = mutableListOf<ConsumerRecord<String, ByteArray>>()
            val until = System.nanoTime() + Duration.ofMinutes(1).toNanos()
            while (System.nanoTime() < until) {
                consumer.poll(Duration.ofMillis(500)).forEach { seen += it }
                if (enough(seen)) return seen
            }
            return seen
        }
    }

    private fun ConsumerRecord<String, ByteArray>.header(name: String): String? = headers().lastHeader(name)?.value()?.toString(Charsets.UTF_8)
    private val ConsumerRecord<String, ByteArray>.eventId: UUID? get() = header("ce_id")?.let(UUID::fromString)

    @Test
    fun `what each tenant writes reaches Kafka under that tenant only, and is marked as published in its own database`() {
        val facilities: Map<SyntheticTenant, Facility> = all.associateWith { tenant ->
            tenant.bound { changes.addFacility(NewFacility(code("RLY"), Names("فرع تجريبي", "Synthetic Branch"), riyadh)) }
        }
        val written: Map<SyntheticTenant, UUID> = facilities.mapValues { (tenant, facility) -> eventsOf(tenant, facility.id.value).single() }

        val records = read("nitasi.facility") { seen -> written.values.all { id -> seen.any { it.eventId == id } } }

        written.forEach { (tenant, id) ->
            val copies = records.filter { it.eventId == id }
            assertThat(copies).describedAs("the event of %s reached Kafka", tenant).isNotEmpty()
            copies.forEach { record ->
                assertThat(record.header("ce_nitasitenant")).describedAs("the tenant of %s's event", tenant).isEqualTo(tenant.id.toString())
                assertThat(record.key()).isEqualTo("${tenant.id}:${facilities.getValue(tenant).id.value}")
                assertThat(record.header("ce_type")).isEqualTo("FacilityAdded")
                assertThat(record.header("ce_nitasiaggregate")).isEqualTo("Facility")
                assertThat(record.header("ce_specversion")).isEqualTo("1.0")
                assertThat(record.value().toString(Charsets.UTF_8)).contains(facilities.getValue(tenant).code.value)
            }
        }
        // No event of one tenant under another's name, among everything on the topic.
        val tenantOf = written.entries.associate { (tenant, id) -> id to tenant.id.toString() }
        records.filter { it.eventId in tenantOf }.forEach { assertThat(it.header("ce_nitasitenant")).isEqualTo(tenantOf[it.eventId]) }

        all.forEach { tenant ->
            val marked = (1..40).any { allPublished(tenant, listOf(written.getValue(tenant))) || run { Thread.sleep(250); false } }
            assertThat(marked).describedAs("%s's event is marked as published", tenant).isTrue()
        }
    }

    @Test
    fun `a record's events reach Kafka in the order they were written`() {
        val clinic = tenants.clinicB
        val facility = clinic.bound { changes.addFacility(NewFacility(code("ORD"), Names("فرع للترتيب", "Synthetic Order Branch"), riyadh)) }
        repeat(6) { i ->
            clinic.bound {
                changes.changeFacility(facility.id, Names("فرع للترتيب $i", "Synthetic Order Branch $i"), riyadh)
                if (i % 2 == 0) changes.switchOffFacility(facility.id) else changes.switchOnFacility(facility.id)
            }
        }
        val written = eventsOf(clinic, facility.id.value)
        assertThat(written).hasSizeGreaterThanOrEqualTo(13)

        val key = "${clinic.id}:${facility.id.value}"
        val records = read("nitasi.facility") { seen -> written.all { id -> seen.any { it.eventId == id } } }

        // What a consumer that skips the events it has handled acts on: each first copy, in the order read.
        val arrived = records.filter { it.key() == key }.mapNotNull { it.eventId }.distinct()
        assertThat(arrived).containsExactlyElementsOf(written)
    }
}
