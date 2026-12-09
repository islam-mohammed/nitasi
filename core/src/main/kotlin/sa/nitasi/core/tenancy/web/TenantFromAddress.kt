package sa.nitasi.core.tenancy.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.filter.OncePerRequestFilter
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import sa.nitasi.migrate.OriginForm
import sa.nitasi.migrate.SignInInstances
import java.util.Locale

/**
 * The paths that are answered before sign-in, besides the sign-in page (docs/sign-in.md, "How a
 * sign-in works"). They run with no tenant bound, so no tenant database can be read there.
 */
internal interface BeforeSignIn {
    /** `GET /api/sign-in/start`. */
    fun start(request: HttpServletRequest, response: HttpServletResponse)

    /** `GET /api/sign-in/callback`. */
    fun callback(request: HttpServletRequest, response: HttpServletResponse)

    /** `POST /api/sign-out`. */
    fun signOut(request: HttpServletRequest, response: HttpServletResponse)
}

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
 *    is answered 404 with no detail. A tenant that is suspended or closed is answered 403, except
 *    that its staff can still sign out.
 * 3. A request that may change something (any method but GET, HEAD and OPTIONS) must come from a
 *    page of this very address: its `Origin`, or the browser's `Sec-Fetch-Site: same-origin` where
 *    it sends no origin. Otherwise 403. Every tenant's address under the Nitasi domain is the same
 *    site for a browser, so the cookie's `SameSite` alone would let a page at another tenant's
 *    address send such a request with this address's session (point 1 for step 5).
 * 4. The sign-in page is answered from the catalogue, and the start of a sign-in, its callback and
 *    sign-out by [BeforeSignIn], all with no tenant bound, so no tenant database can be read
 *    before sign-in.
 * 5. Everything else needs a sign-in ([SignInCheck]). None, or one that is not valid: 401. One
 *    that could not be checked now: 503. One that names another tenant: 403, and a security
 *    event. One that names this tenant: the tenant, and the account that signed in, are bound for
 *    the rest of the request, and only for it.
 * 6. If the routing then refuses the tenant's data, its reason becomes the answer: 503 when the
 *    tenant's database cannot be used, for that tenant only.
 *
 * A refusal never says why beyond a short code, and never names a database.
 */
internal class TenantFromAddress(
    private val catalogue: () -> CatalogueSnapshot?,
    private val signInCheck: SignInCheck,
    private val beforeSignIn: BeforeSignIn,
    /** How a tenant's address is reached (`NITASI_TENANT_ORIGIN`): the origin that a page of the address has. */
    private val tenantOrigin: OriginForm,
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(TenantFromAddress::class.java)
    private val security = LoggerFactory.getLogger(SECURITY_LOG)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val snapshot = catalogue() ?: return refuse(response, Refusal.UNAVAILABLE)
        val address = addressOf(request.serverName) ?: return refuse(response, Refusal.NOT_FOUND)
        val tenant = snapshot.byAddress[address]
        if (tenant == null || tenant.status == "setting_up") return refuse(response, Refusal.NOT_FOUND)

        if (request.method !in SAFE_METHODS && !fromThisAddress(request, address)) {
            security.warn(
                "Refused a {} request at {} from another origin ({})",
                forTheLog(request.method), address, forTheLog(request.getHeader("Origin") ?: request.getHeader("Sec-Fetch-Site")),
            )
            return refuse(response, Refusal.WRONG_ORIGIN)
        }
        // Signing out is answered at a suspended or closed tenant's address too: it takes the
        // cookie away, and reads nothing of the tenant.
        if (request.method == "POST" && request.requestURI == SIGN_OUT_PATH) return beforeSignIn.signOut(request, response)
        if (!tenant.isActive) return refuse(response, Refusal.NOT_ACTIVE)

        when (request.method to request.requestURI) {
            "GET" to SIGN_IN_PAGE_PATH -> {
                request.setAttribute(SIGN_IN_PAGE_ATTRIBUTE, tenant.signInPage)
                chain.doFilter(request, response)
                return
            }
            "GET" to START_PATH -> return beforeSignIn.start(request, response)
            "GET" to CALLBACK_PATH -> return beforeSignIn.callback(request, response)
        }

        when (val signIn = signInCheck.check(request, response)) {
            SignIn.None, SignIn.Invalid -> refuse(response, Refusal.SIGN_IN_REQUIRED)
            SignIn.Unavailable -> refuse(response, Refusal.SIGN_IN_UNAVAILABLE)
            is SignIn.Valid ->
                if (signIn.tenant != tenant.id) {
                    security.warn(
                        "Refused a {} request: its address leads to tenant {} and its sign-in names tenant {}",
                        request.method, tenant.id, signIn.tenant,
                    )
                    refuse(response, Refusal.WRONG_TENANT)
                } else {
                    served(tenant, signIn.account, request, response, chain)
                }
        }
    }

    /**
     * True if [request] comes from a page of [address] itself. A browser names the origin of a page
     * that sends anything but GET and HEAD (the Fetch standard), and says in `Sec-Fetch-Site` how
     * the page is related to the address. A request that says neither, as no browser sends it, is
     * taken to come from elsewhere.
     */
    private fun fromThisAddress(request: HttpServletRequest, address: String): Boolean {
        val origins = request.getHeaders("Origin")?.toList().orEmpty()
        if (origins.isNotEmpty()) return origins.singleOrNull() == tenantOrigin.of(address)
        return request.getHeaders("Sec-Fetch-Site")?.toList().orEmpty().singleOrNull() == "same-origin"
    }

    private fun served(tenant: ListedTenant, account: AccountId, request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        try {
            TenantBinder.bind(tenant.id, account) { chain.doFilter(request, response) }
        } catch (failure: Exception) {
            val refused = notServed(failure)
            if (refused == null || response.isCommitted) throw failure
            log.warn("The data of tenant {} is not served now ({}): {}", tenant.id, refused.reason, refused.message)
            // The session's cookie, if its re-check gave a new one, outlives the refusal: the refresh
            // token it holds is the only one that the instance still takes.
            val cookies = response.getHeaders(SET_COOKIE).toList()
            response.reset()
            cookies.forEach { response.addHeader(SET_COOKIE, it) }
            refuse(response, refusalFor(refused.reason))
        }
    }

    companion object {
        /** What the web app asks before sign-in: the customer's names and languages. */
        const val SIGN_IN_PAGE_PATH = "/api/sign-in-page"

        /** Where a sign-in starts: the core sends the browser on to the instance of the address. */
        const val START_PATH = "/api/sign-in/start"

        /** Where the instance sends the browser back, as the setup command registered it. */
        const val CALLBACK_PATH = SignInInstances.CALLBACK_PATH

        /** Where the person signs out. */
        const val SIGN_OUT_PATH = "/api/sign-out"

        /** The methods that change nothing (RFC 9110), and so are not checked for where they come from. */
        private val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")

        private const val SET_COOKIE = "Set-Cookie"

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

        /**
         * What a request says, as the security log may hold it: letters, digits and the signs of an
         * origin only, at most 100 characters. Nothing a client sends can start a line of its own.
         */
        fun forTheLog(said: String?): String =
            said?.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ":/.-_[]" }?.take(100) ?: "none"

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
    WRONG_ORIGIN(403, "wrong_origin"),
    UNAVAILABLE(503, "tenant_unavailable"),
    SIGN_IN_UNAVAILABLE(503, "sign_in_unavailable"),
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
