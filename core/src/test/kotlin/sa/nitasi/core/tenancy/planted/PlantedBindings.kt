package sa.nitasi.core.tenancy.planted

import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId

/*
 * Planted faults for TenantBindingRuleTest: code that binds a tenant in each of the ways Kotlin
 * can write it. None of it runs; the rule reads the compiled classes. Never copy this into the
 * core.
 */

class BindsDirectly {
    fun run(tenant: TenantId) = TenantBinder.bind(tenant) { 1 }
}

class BindsInsideALambda {
    fun run(tenant: TenantId) = listOf(1, 2).map { n -> TenantBinder.bind(tenant) { n } }
}

class BindsInsideAnObject {
    fun run(tenant: TenantId) = object : Runnable {
        override fun run() {
            TenantBinder.bind(tenant) { }
        }
    }
}

class BindsThroughAReference {
    fun binder(): (TenantId, () -> Int) -> Int = TenantBinder::bind
}

fun bindsAtTopLevel(tenant: TenantId) = TenantBinder.bind(tenant) { 1 }

/** Reads the tenant only, which every module may do. */
class OnlyReads {
    fun run() = CurrentTenant.orNull()
}
