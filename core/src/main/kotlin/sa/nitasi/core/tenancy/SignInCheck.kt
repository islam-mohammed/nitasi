package sa.nitasi.core.tenancy

import jakarta.servlet.http.HttpServletRequest

/**
 * The place where sign-in plugs in (docs/tenancy.md, "Finding the tenant"). For each web request
 * after the address has chosen a tenant, the core asks this what the request's sign-in says.
 * It binds a tenant only when the answer is [SignIn.Valid] and names the same tenant as the
 * address.
 *
 * Sign-in itself is P1-02. It supplies the one implementation, which checks the token's signature
 * and reads the one tenant it names. Until then the core's own [SignIn.None] answer stands for
 * every request, so no address returns a tenant's data.
 *
 * An implementation reads the sign-in token only. It never takes the tenant from another header,
 * a query parameter, a cookie that it did not sign, or the body: a client can set those.
 */
fun interface SignInCheck {

    fun check(request: HttpServletRequest): SignIn
}

/** What a request's sign-in says. */
sealed interface SignIn {

    /** The request carries no sign-in. */
    data object None : SignIn

    /** The request carries a sign-in that is not valid: badly signed, expired, or naming no single tenant. */
    data object Invalid : SignIn

    /** A valid sign-in, which names exactly one tenant. */
    data class Valid(val tenant: TenantId) : SignIn
}
