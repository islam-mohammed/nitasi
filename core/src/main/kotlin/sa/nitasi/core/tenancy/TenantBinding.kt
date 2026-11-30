package sa.nitasi.core.tenancy

/*
 * The binding: the tenant that the core has fixed for one piece of work, such as one request
 * (docs/tenancy.md, "Carrying the tenant inside the core").
 *
 * It is held in a Java scoped value. A scoped value has no setter, and it is gone when the work
 * that bound it ends, even when that work fails. It does not follow work onto another thread or
 * into a thread pool: such work has no tenant, and fails closed.
 *
 * Java lets a scoped value be bound again for the code further down. So the value is private to
 * this file, and [TenantBinder] refuses a second binding while one is in force. No code can
 * switch tenant in the middle of a request or a transaction.
 *
 * Reading the tenant is open to every module ([CurrentTenant]). Binding one is not: a build rule
 * (TenantBindingRuleTest) allows [TenantBinder] only in the places that the design lists.
 */

private val boundTenant: ScopedValue<TenantId> = ScopedValue.newInstance()

/** The tenant of the work that is running now. Every module may read it. */
object CurrentTenant {

    /** Whether a tenant is bound for the work that is running now. */
    val isBound: Boolean get() = boundTenant.isBound

    /** The bound tenant. With none bound, refuses: work without a tenant must not go on. */
    fun get(): TenantId {
        if (!boundTenant.isBound) throw NoTenantBound()
        return boundTenant.get()
    }

    /** The bound tenant, or null. For code that has a sensible answer when there is none. */
    fun orNull(): TenantId? = if (boundTenant.isBound) boundTenant.get() else null
}

/**
 * Binds a tenant for one piece of work. Only the places listed in the build rule may use it:
 * a web request after sign-in, an event consumer, a workflow activity, the runner of scheduled
 * jobs, and tests (docs/tenancy.md).
 */
object TenantBinder {

    /**
     * Runs [work] with [tenant] bound, and returns what it returns. The binding ends with [work],
     * whether it returns or throws. Refuses if a tenant is already bound, even the same one:
     * a second binding would be a way to change tenant part-way through.
     */
    fun <T> bind(tenant: TenantId, work: () -> T): T {
        if (boundTenant.isBound) throw TenantAlreadyBound()
        return ScopedValue.where(boundTenant, tenant).call(ScopedValue.CallableOp<T, RuntimeException> { work() })
    }
}

/** Work that needs a tenant ran without one. */
class NoTenantBound :
    IllegalStateException("No tenant is bound for this work, so it cannot reach tenant data (docs/tenancy.md)")

/** Code tried to bind a tenant while one was bound. The binding in force stays as it was. */
class TenantAlreadyBound :
    IllegalStateException("A tenant is already bound for this work; a second binding is refused (docs/tenancy.md)")
