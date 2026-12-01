package sa.nitasi.core.tenancy.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.filter.OncePerRequestFilter
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import java.util.Locale

/**
 * Finds the tenant of each web request from its address, and binds it once the sign-in names the
 * same tenant (docs/tenancy.md, "Finding the tenant"). It is the place in the design called "web
 * request after sign-in", and the only place in the core's web side that binds a tenant.
 *
 * Every request to the core's public port passes through here; the health endpoints have a port
 * of their own, which this never sees. In order:
 *
 * 1. The address is the host name of the request as the core receives it from the cell's gateway.
 *    Nothing else names the tenant: not `X-Forwarded-Host` or `Forwarded` (the core does not
 *    read them, see application.yaml), not another header, a query parameter or the body.
 * 2. An address that the catalogue does not list, or that leads to a tenant still being set up,
 *    is answered 404 with no detail. A tenant that is suspended or closed is answered 403.
 * 3. The sign-in page is answered from the catalogue, with no tenant bound, so no tenant
 *    database can be read before sign-in.
 * 4. Everything else needs a sign-in ([SignInCheck]). None, or one that is not valid: 401. One
 *    that names another tenant: 403, and a security event. One that names this tenant: the
 *    tenant is bound for the rest of the request, and only for it.
 * 5. If the routing then refuses the tenant's data, its reason becomes the answer: 503 when the
 *    tenant's database cannot be used, for that tenant only.
 *
 * A refusal never says why beyond a short code, and never names a database.
 */
internal class TenantFromAddress(
    private val catalogue: () -> CatalogueSnapshot?,
    private val signInCheck: SignInCheck,
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(TenantFromAddress::class.java)
    private val security = LoggerFactory.getLogger(SECURITY_LOG)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val snapshot = catalogue() ?: return refuse(response, Refusal.UNAVAILABLE)
        val tenant = addressOf(request.serverName)?.let { snapshot.byAddress[it] }
        if (tenant == null || tenant.status == "setting_up") return refuse(response, Refusal.NOT_FOUND)
        if (!tenant.isActive) return refuse(response, Refusal.NOT_ACTIVE)

        if (request.method == "GET" && request.requestURI == SIGN_IN_PAGE_PATH) {
            request.setAttribute(SIGN_IN_PAGE_ATTRIBUTE, tenant.signInPage)
            chain.doFilter(request, response)
            return
        }

        when (val signIn = signInCheck.check(request)) {
            SignIn.None, SignIn.Invalid -> refuse(response, Refusal.SIGN_IN_REQUIRED)
            is SignIn.Valid ->
                if (signIn.tenant != tenant.id) {
                    security.warn(
                        "Refused a {} request: its address leads to tenant {} and its sign-in names tenant {}",
                        request.method, tenant.id, signIn.tenant,
                    )
                    refuse(response, Refusal.WRONG_TENANT)
                } else {
                    served(tenant, request, response, chain)
                }
        }
    }

    private fun served(tenant: ListedTenant, request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        try {
            TenantBinder.bind(tenant.id) { chain.doFilter(request, response) }
        } catch (failure: Exception) {
            val refused = notServed(failure)
            if (refused == null || response.isCommitted) throw failure
            log.warn("The data of tenant {} is not served now ({}): {}", tenant.id, refused.reason, refused.message)
            response.reset()
            refuse(response, refusalFor(refused.reason))
        }
    }

    companion object {
        /** The only path answered before sign-in. */
        const val SIGN_IN_PAGE_PATH = "/api/sign-in-page"

        /** Where the request carries the [sa.nitasi.core.tenancy.routing.SignInPage] of its address to [SignInPageController]. */
        const val SIGN_IN_PAGE_ATTRIBUTE = "sa.nitasi.core.tenancy.web.signInPage"

        /** The log of security events, until the audit log exists (P1-05). */
        const val SECURITY_LOG = "sa.nitasi.security"

        /** The same rule as the catalogue's check on `tenant_address.host`. */
        private val address = Regex("""^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$""")

        /**
         * The address as the catalogue keeps it: in lower case, without the dot that may end a
         * full name. Anything that is not a host name, such as an IP address, is no address.
         */
        fun addressOf(host: String?): String? {
            if (host.isNullOrEmpty() || host.length > 254) return null
            val name = host.lowercase(Locale.ROOT).removeSuffix(".")
            return name.takeIf { it.length <= 253 && address.matches(it) }
        }

        fun refusalFor(reason: TenantNotServed.Reason): Refusal = when (reason) {
            TenantNotServed.Reason.UNKNOWN_TENANT -> Refusal.NOT_FOUND
            TenantNotServed.Reason.TENANT_NOT_ACTIVE -> Refusal.NOT_ACTIVE
            TenantNotServed.Reason.CATALOGUE_NOT_READ,
            TenantNotServed.Reason.DATABASE_REFUSED,
            TenantNotServed.Reason.DATABASE_UNREACHABLE,
            -> Refusal.UNAVAILABLE
        }

        /** The routing's refusal behind [failure], however Spring has wrapped it. */
        fun notServed(failure: Throwable): TenantNotServed? =
            generateSequence(failure) { it.cause }.take(50).filterIsInstance<TenantNotServed>().firstOrNull()
    }
}

/** The answers that refuse a request. [code] is for the web app to pick its message; it says nothing more. */
internal enum class Refusal(val status: Int, val code: String?) {
    NOT_FOUND(404, null),
    NOT_ACTIVE(403, "tenant_not_active"),
    SIGN_IN_REQUIRED(401, "sign_in_required"),
    WRONG_TENANT(403, "wrong_tenant"),
    UNAVAILABLE(503, "tenant_unavailable"),
}

internal fun refuse(response: HttpServletResponse, refusal: Refusal) {
    response.status = refusal.status
    response.setHeader("Cache-Control", "no-store")
    if (refusal == Refusal.SIGN_IN_REQUIRED) response.setHeader("WWW-Authenticate", "Bearer")
    val code = refusal.code
    if (code == null) {
        response.setContentLength(0)
        return
    }
    val body = """{"error":"$code"}""".toByteArray(Charsets.UTF_8)
    response.contentType = "application/json"
    response.setContentLength(body.size)
    response.outputStream.write(body)
}
