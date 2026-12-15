package sa.nitasi.core.events.relay

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration

/** The relay's settings (docs/events.md, "Settings"). No database, no network. */
class EventSettingsTest {

    private fun settings(keep: Duration) = EventSettings(kafkaBootstrap = "kafka:19092", kafkaSecurityProtocol = "PLAINTEXT", keepPublishedFor = keep)

    @Test
    fun `the least the relay keeps a published event is the time the database waits before it lets one be deleted`() {
        // Tenant migration V7's trigger refuses deleting an event published less than this ago. A later
        // migration that changes the trigger changes this test to read it.
        val v7 = javaClass.getResource("/db/migration/V7__outbox_relay_rights_and_guards.sql")!!.readText()
        val hours = Regex("old\\.published_at > now\\(\\) - interval '(\\d+) hours?'").find(v7)?.groupValues?.get(1)?.toLong()

        assertThat(hours).describedAs("the hours in V7's trigger").isNotNull()
        assertThat(Duration.ofHours(hours!!)).isEqualTo(EventSettings.SHORTEST_KEEP)
    }

    @Test
    fun `a keep shorter than the least is refused at start, and the least itself is taken`() {
        assertThatThrownBy { settings(EventSettings.SHORTEST_KEEP.minusSeconds(1)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(settings(EventSettings.SHORTEST_KEEP).keepPublishedFor).isEqualTo(EventSettings.SHORTEST_KEEP)
    }
}
