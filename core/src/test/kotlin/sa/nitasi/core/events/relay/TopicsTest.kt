package sa.nitasi.core.events.relay

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.TenantId
import java.time.Instant
import java.util.UUID

/** How an event looks in Kafka (docs/events.md, "Topic, key and what an event looks like in Kafka"). */
class TopicsTest {

    private val tenant = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    private val event = OutboxEvent(
        UUID.fromString("0196f3a2-7c1e-7d4b-9a10-000000000001"), "Facility", "0196f3a2-7c1e-7d4b-9a10-000000000002",
        "FacilityAdded", """{"schemaVersion":1}""", Instant.parse("2026-12-14T08:30:00.123456Z"),
    )

    @Test
    fun `each kind of record has a topic of its own, in lower case with a hyphen between words`() {
        assertThat(Topics.of("Facility")).isEqualTo("nitasi.facility")
        assertThat(Topics.of("Department")).isEqualTo("nitasi.department")
        assertThat(Topics.of("LabOrder")).isEqualTo("nitasi.lab-order")
        assertThat(Topics.of("Hl7Message")).isEqualTo("nitasi.hl7-message")
    }

    @Test
    fun `a kind of record that is not a name gives no topic`() {
        listOf("", "facility", "Lab Order", "Lab.Order", "Lab-Order", "Facility\n", "مرفق", "F".repeat(101)).forEach {
            assertThat(Topics.of(it)).describedAs("%s", it).isNull()
        }
    }

    @Test
    fun `the key is the tenant and the record, so one record's events share a partition and two tenants never share a key`() {
        assertThat(Topics.key(tenant, event)).isEqualTo("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70:0196f3a2-7c1e-7d4b-9a10-000000000002")
    }

    @Test
    fun `the envelope is CloudEvents, with the tenant of the binding`() {
        assertThat(Topics.headers(tenant, event).toMap()).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "ce_specversion" to "1.0",
                "ce_id" to "0196f3a2-7c1e-7d4b-9a10-000000000001",
                "ce_source" to "/nitasi/core",
                "ce_type" to "FacilityAdded",
                "ce_subject" to "0196f3a2-7c1e-7d4b-9a10-000000000002",
                "ce_time" to "2026-12-14T08:30:00.123456Z",
                "ce_nitasitenant" to "0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70",
                "ce_nitasiaggregate" to "Facility",
                "content-type" to "application/json",
            ),
        )
    }

    @Test
    fun `an event names itself in a log without its payload`() {
        assertThat(event.toString()).doesNotContain("schemaVersion").contains("FacilityAdded", event.id.toString())
    }
}
