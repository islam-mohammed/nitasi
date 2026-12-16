package sa.nitasi.core.events.relay

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Sending in waves (docs/events.md, "Order"): an event is sent only once the one before it of the
 * same record is confirmed, a refused event holds back its own record only, and Kafka being
 * unavailable stops the turn while keeping what was confirmed. No database, no Kafka.
 */
class InOrderTest {

    private var made = 0

    private fun event(kind: String, record: String) =
        OutboxEvent(UUID(0, (++made).toLong()), kind, record, "Changed", "{}", Instant.EPOCH)

    /** A stand-in for Kafka that records each wave and answers with [answer]. */
    private class Log(val answer: (OutboxEvent) -> Sent = { Sent.Confirmed }) {
        val waves = mutableListOf<List<OutboxEvent>>()
        fun send(wave: List<OutboxEvent>): List<Sent> {
            waves += wave
            return wave.map(answer)
        }
    }

    @Test
    fun `each wave holds the next event of each record, so a record's events go one after another`() {
        val a1 = event("Facility", "a")
        val b1 = event("Facility", "b")
        val a2 = event("Facility", "a")
        val c1 = event("Department", "a")
        val a3 = event("Facility", "a")
        val b2 = event("Facility", "b")
        val log = Log()

        val waves = InOrder.send(listOf(a1, b1, a2, c1, a3, b2), send = log::send)

        // A department and a facility with the same ID are different records.
        assertThat(log.waves).containsExactly(listOf(a1, b1, c1), listOf(a2, b2), listOf(a3))
        assertThat(waves.confirmed).containsExactlyInAnyOrder(a1.id, b1.id, a2.id, c1.id, a3.id, b2.id)
        assertThat(waves.refused).isEmpty()
        assertThat(waves.unavailable).isNull()
        assertThat(waves.allConfirmed(listOf(a1, b1, a2, c1, a3, b2))).isTrue()
    }

    @Test
    fun `an event that Kafka refuses holds back the later events of its record, and no other record`() {
        val a1 = event("Facility", "a")
        val b1 = event("Facility", "b")
        val a2 = event("Facility", "a")
        val b2 = event("Facility", "b")
        val b3 = event("Facility", "b")
        val log = Log { if (it === b2) Sent.Refused("too large") else Sent.Confirmed }

        val waves = InOrder.send(listOf(a1, b1, a2, b2, b3), send = log::send)

        assertThat(log.waves).containsExactly(listOf(a1, b1), listOf(a2, b2))
        assertThat(log.waves.flatten()).doesNotContain(b3)
        assertThat(waves.confirmed).containsExactlyInAnyOrder(a1.id, b1.id, a2.id)
        assertThat(waves.refused.keys).containsExactly(b2)
        assertThat(waves.refused.getValue(b2).why).isEqualTo("too large")
        assertThat(waves.unavailable).isNull()
    }

    @Test
    fun `each wave's confirmed events are handed over to be marked before the next wave is sent`() {
        val a1 = event("Facility", "a")
        val b1 = event("Facility", "b")
        val a2 = event("Facility", "a")
        val b2 = event("Facility", "b")
        val happened = mutableListOf<String>()
        val log = Log { if (it === b2) Sent.Refused("too large") else Sent.Confirmed }

        InOrder.send(
            listOf(a1, b1, a2, b2),
            marked = { ids -> happened += "marked $ids" },
            send = { wave -> happened += "sent ${wave.map { it.id }}"; log.send(wave) },
        )

        assertThat(happened).containsExactly(
            "sent ${listOf(a1.id, b1.id)}", "marked ${listOf(a1.id, b1.id)}",
            "sent ${listOf(a2.id, b2.id)}", "marked ${listOf(a2.id)}",
        )
    }

    @Test
    fun `Kafka unavailable stops the turn, and what it confirmed before stays confirmed`() {
        val a1 = event("Facility", "a")
        val b1 = event("Facility", "b")
        val a2 = event("Facility", "a")
        val b2 = event("Facility", "b")
        val a3 = event("Facility", "a")
        val log = Log { if (it === b2) Sent.Unavailable("no answer") else Sent.Confirmed }

        val waves = InOrder.send(listOf(a1, b1, a2, b2, a3), send = log::send)

        // The second wave is answered in full; no third wave is sent.
        assertThat(log.waves).containsExactly(listOf(a1, b1), listOf(a2, b2))
        assertThat(waves.confirmed).containsExactlyInAnyOrder(a1.id, b1.id, a2.id)
        assertThat(waves.unavailable).isEqualTo("no answer")
        assertThat(waves.allConfirmed(listOf(a1, b1, a2, b2, a3))).isFalse()
    }

    @Test
    fun `a turn that has run long sends no more waves, and the rest wait`() {
        val a1 = event("Facility", "a")
        val a2 = event("Facility", "a")
        val a3 = event("Facility", "a")
        val log = Log()
        var asked = 0

        val waves = InOrder.send(listOf(a1, a2, a3), stillTime = { ++asked < 2 }, send = log::send)

        assertThat(log.waves).containsExactly(listOf(a1), listOf(a2))
        assertThat(waves.confirmed).containsExactly(a1.id, a2.id)
        assertThat(waves.unavailable).isNull()
    }

    @Test
    fun `nothing to send sends nothing`() {
        val log = Log()
        val waves = InOrder.send(emptyList(), send = log::send)
        assertThat(log.waves).isEmpty()
        assertThat(waves.confirmed).isEmpty()
    }
}
