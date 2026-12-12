package sa.nitasi.core.tenancy.signin

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Sessions signed out while their instance could not be told (docs/sign-in.md, "Signing out while
 * the instance cannot be reached"). Until the instance is told, it would still take the session's
 * refresh token, so a copy of the cookie taken before the sign-out would go on at its next re-check.
 * Each such session is kept here, by its key, until it would be over anyway; every copy of the core
 * looks here at a session's re-check, before it asks the instance, and so does a copy that has just
 * started.
 *
 * Only a hash of the instance's issuer and the refresh token is kept, never the token itself.
 */
internal interface SignedOutSessions {

    /**
     * Records that the sessions of [tenant] under [keys] are signed out, until [overAt]. Throws
     * [SignInUnavailable] if they could not be recorded.
     */
    fun record(tenant: TenantId, keys: Collection<String>, overAt: Instant, now: Instant)

    /**
     * True if the session of [tenant] under [key] is recorded as signed out, and would not be over
     * by [now]. Throws [SignInUnavailable] if the record cannot be read.
     */
    fun holds(tenant: TenantId, key: String, now: Instant): Boolean
}

/**
 * [SignedOutSessions] in the table `signed_out_session` of each tenant's own database, through the
 * core's routing, as every module reaches its tables.
 *
 * It binds the tenant itself: sign-out and the re-check run before the request's tenant is bound.
 * It is a place listed in `TenantBindingPlaces`, agreed by the owner on 12 December 2026. The tenant
 * is always the tenant of a session that the core sealed, at an address of that same tenant
 * ([Rechecks] is given no other), and it is bound for one transaction only.
 */
internal class TenantSignedOutSessions(private val jdbc: JdbcClient, private val transactions: TransactionTemplate) : SignedOutSessions {

    override fun record(tenant: TenantId, keys: Collection<String>, overAt: Instant, now: Instant) = inTheDatabaseOf(tenant) {
        // Rows of sessions that are over keep nothing from going on; they go when the tenant next records one.
        jdbc.sql("delete from signed_out_session where tenant_id = :tenant and over_at <= :now")
            .param("tenant", tenant.value).param("now", moment(now)).update()
        keys.distinct().forEach { key ->
            jdbc.sql(
                """
                insert into signed_out_session (tenant_id, token_hash, over_at) values (:tenant, :key, :over)
                on conflict (tenant_id, token_hash) do nothing
                """.trimIndent(),
            ).param("tenant", tenant.value).param("key", key).param("over", moment(overAt)).update()
        }
    }

    override fun holds(tenant: TenantId, key: String, now: Instant): Boolean = inTheDatabaseOf(tenant) {
        jdbc.sql("select count(*) from signed_out_session where tenant_id = :tenant and token_hash = :key and over_at > :now")
            .param("tenant", tenant.value).param("key", key).param("now", moment(now))
            .query(Long::class.java).single() > 0
    }

    private fun <T> inTheDatabaseOf(tenant: TenantId, work: () -> T): T = try {
        TenantBinder.bind(tenant) { transactions.execute { work() } as T }
    } catch (e: RuntimeException) {
        // The tenant's database cannot be used now: refused by the routing, or not answering.
        throw SignInUnavailable("The signed-out sessions of tenant $tenant cannot be read or written now: ${e.javaClass.simpleName}: ${e.message}", e)
    }

    private fun moment(at: Instant): OffsetDateTime = OffsetDateTime.ofInstant(at, ZoneOffset.UTC)
}
