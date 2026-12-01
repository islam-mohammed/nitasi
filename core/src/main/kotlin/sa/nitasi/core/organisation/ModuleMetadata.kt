package sa.nitasi.core.organisation

import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.PackageInfo

/**
 * Organisation: the current tenant's facilities and the departments inside them
 * (docs/tenancy.md, "Where data lives"). Other modules look them up through
 * [OrganisationDirectory]; every change goes through [OrganisationChanges], which writes an event
 * for it in the same transaction.
 */
@PackageInfo
@ApplicationModule(displayName = "Organisation")
internal class ModuleMetadata
