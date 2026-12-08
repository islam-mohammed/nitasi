package sa.nitasi.core.tenancy

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

/**
 * The place where sign-in plugs in (docs/tenancy.md, "Finding the tenant"). For each web request
 * after the address has chosen a tenant, the core asks this what the request's sign-in says.
 * It binds a tenant only when the answer is [SignIn.Valid] and names the same tenant as the
 * address.
 *
 * The one implementation in the core reads the session cookie that the core sealed when the person
 * signed in, and re-checks it at the tenant's instance every few minutes (docs/sign-in.md, P1-02
 * step 5). When a re-check moves the session on, or ends it, the check gives the browser the new
 * cookie, or takes it away, on [HttpServletResponse]; it writes nothing else there.
 *
 * An implementation reads the sign-in only. It never takes the tenant from a header, a query
 * parameter, a cookie that it did not seal, or the body: a client can set those.
 */
fun interface SignInCheck {

    fun check(request: HttpServletRequest, response: HttpServletResponse): SignIn
}

/** What a request's sign-in says. */
sealed interface SignIn {

    /** The request carries no sign-in. */
    data object None : SignIn

    /** The request carries a sign-in that is not valid: changed, over, ended at the instance, or naming no single tenant. */
    data object Invalid : SignIn

    /**
     * The sign-in could not be checked now: its re-check was due and the tenant's instance could
     * not be asked. The request is refused; the session is kept, so that it goes on once the
     * instance answers again, unless it is over by then.
     */
    data object Unavailable : SignIn

    /** A valid sign-in, which names exactly one tenant, and the account that signed in. */
    data class Valid(val tenant: TenantId, val account: AccountId) : SignIn
}

/**
 * Who signed in: the account's ID in the tenant's own instance of the identity server
 * (docs/sign-in.md, "Who signed in"). It means something only together with the tenant: two
 * tenants' instances may well give two people the same ID. Permissions (P1-04) and the audit log
 * (P1-05) take it from [CurrentAccount].
 */
class AccountId(val value: String) {
    init {
        require(value.isNotEmpty() && value.length <= LONGEST && value.none { it.isISOControl() }) { "Not an account ID" }
    }

    override fun equals(other: Any?) = other is AccountId && other.value == value

    override fun hashCode() = value.hashCode()

    override fun toString() = value

    companion object {
        /** The same limit as the check of a sign-in puts on the account a token names. */
        const val LONGEST = 200
    }
}
