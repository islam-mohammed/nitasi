package sa.nitasi.core.tenancy

import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.PackageInfo

/**
 * Tenancy: which customer a piece of work belongs to, and where that customer's data lives
 * (docs/tenancy.md). Every other module reads the current tenant from here; only the places
 * listed in the build rule may bind one.
 */
@PackageInfo
@ApplicationModule(displayName = "Tenancy")
internal class ModuleMetadata
