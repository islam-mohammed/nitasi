package sa.nitasi.core.events.relay

import sa.nitasi.core.tenancy.TenantId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for Kafka in the relay's tests: it keeps what it confirmed in the order it arrived,
 * as one partition would for each key, and fails on demand.
 */
internal class StandInLog : EventLog {

    /** One event as the stand-in holds it: the tenant it was sent for, and the event. */
    class Held(val tenant: TenantId, val event: OutboxEvent) {
        override fun toString() = "$tenant/$event"
    }

    /** Every event confirmed, in the order it was confirmed. */
    val held = CopyOnWriteArrayList<Held>()

    /** Every wave asked for, confirmed or not, with the tenant it was sent for. */
    val waves = CopyOnWriteArrayList<Pair<TenantId, List<OutboxEvent>>>()

    /** When set, every event is answered as Kafka being unavailable, and none is held. */
    @Volatile
    var unavailable: String? = null

    /** Events refused for themselves, by ID. */
    val refuse: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** Kinds of record refused as a whole, as for a topic that does not exist. */
    val refuseKinds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** When set, a wave waits here before it is answered, as a slow Kafka would make it. */
    @Volatile
    var gate: CountDownLatch? = null

    /** Counted down when a wave has arrived, before it waits at [gate]. */
    @Volatile
    var arrived: CountDownLatch? = null

    /** When set, called for each wave as it arrives, on the turn's own thread and inside its transaction. */
    @Volatile
    var onWave: ((TenantId) -> Unit)? = null

    override fun send(tenant: TenantId, wave: List<OutboxEvent>): List<Sent> {
        waves += tenant to wave
        onWave?.invoke(tenant)
        arrived?.countDown()
        gate?.await(30, TimeUnit.SECONDS)
        unavailable?.let { why -> return wave.map { Sent.Unavailable(why) } }
        return wave.map { event ->
            when {
                event.aggregateType in refuseKinds -> Sent.Refused("no topic, says the stand-in", wholeKind = true)
                event.id in refuse -> Sent.Refused("refused by the stand-in")
                else -> {
                    held += Held(tenant, event)
                    Sent.Confirmed
                }
            }
        }
    }

    /** How many times the relay asked whether the cluster answers. */
    val asked = AtomicInteger()

    override fun clusterAnswers(): Boolean {
        asked.incrementAndGet()
        return unavailable == null
    }

    /** The IDs held for [tenant], in the order they arrived. */
    fun idsOf(tenant: TenantId): List<UUID> = held.filter { it.tenant == tenant }.map { it.event.id }

    /** The waves sent for [tenant]. */
    fun wavesOf(tenant: TenantId): List<List<OutboxEvent>> = waves.filter { it.first == tenant }.map { it.second }
}
