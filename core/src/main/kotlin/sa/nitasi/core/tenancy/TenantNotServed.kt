package sa.nitasi.core.tenancy

/*
 * What the routing answers in place of a connection (docs/tenancy.md, "How one request reaches
 * its data"). Each one is a refusal: work that meets one must stop, never go on without data or
 * with another tenant's.
 */

/**
 * The bound tenant cannot be given its data now. [reason] is for the place that answers the
 * user, which maps it to a status (step 7 of P1-01). The message is for the log, never for a
 * user: it names a database.
 */
class TenantNotServed(val reason: Reason, message: String, cause: Throwable? = null) : RuntimeException(message, cause) {

    enum class Reason {
        /** The core has not read the catalogue yet, so it knows no tenant. */
        CATALOGUE_NOT_READ,

        /** The catalogue lists no such tenant. */
        UNKNOWN_TENANT,

        /** The tenant is being set up, suspended or closed. Only an active tenant is served. */
        TENANT_NOT_ACTIVE,

        /** The tenant's database breaks the rules for the core's login, or is behind this build (rule R6). */
        DATABASE_REFUSED,

        /**
         * The tenant's database cannot be reached, the core cannot log in to it, or every
         * connection that this core may open to it is in use and none came free in time.
         */
        DATABASE_UNREACHABLE,
    }
}

/**
 * Code asked for a statement outside a transaction. The tenant is set for one transaction only,
 * so outside one PostgreSQL would refuse every tenant table anyway (rules R7 and R8).
 */
class NoTransaction :
    IllegalStateException("Tenant data is read and written only inside a transaction (docs/tenancy.md, rule R8)")

/**
 * A connection was used while the tenant it was taken for was not the bound one: after its work
 * ended, under another tenant's work, or on another thread. A connection serves one tenant, and
 * only while that tenant is bound.
 */
class NotThisTenantsConnection :
    IllegalStateException("This connection was taken for another tenant's work, or that work has ended (docs/tenancy.md)")
