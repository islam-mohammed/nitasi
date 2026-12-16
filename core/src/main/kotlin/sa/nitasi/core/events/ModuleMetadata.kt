package sa.nitasi.core.events

import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.PackageInfo

/**
 * Events: carrying what each module writes to its tenant's outbox out to Kafka, where the rest of
 * the system reads it (docs/events.md). The relay is in `events.relay`, which no other module can
 * reach. The event catalogue (P1-08) and the subscriptions of consumers (P1-15) will be the public
 * interface here.
 */
@PackageInfo
@ApplicationModule(displayName = "Events")
internal class ModuleMetadata
