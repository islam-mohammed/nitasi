package sa.nitasi.core.tenancy.signin

import jakarta.servlet.http.HttpServletRequest
import sa.nitasi.core.tenancy.web.TenantFromAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant

/*
 * The session cookie (docs/sign-in.md, "The check of a sign-in"): a session sealed for the one
 * address it was made at. `SignInFlow` reads it for every request after sign-in (step 5).
 */

/** What a request's session cookie says, before any re-check. */
internal sealed interface OpenedSession {

    /** The request carries no session cookie. */
    data object None : OpenedSession

    /** The request carries a session cookie that does not count. */
    data class Refused(val why: Why) : OpenedSession

    /** A session that the core sealed for this address, that is not over and not dated ahead of the clock. */
    class Open(val session: Session) : OpenedSession

    enum class Why {
        /**
         * The cookie does not open with the core's keys at this address. It was changed or cut
         * short, sealed with a key that is no longer accepted, or made for another address.
         * Nothing tells these apart, by design.
         */
        DOES_NOT_OPEN,

        /** It opens, but it does not hold a session as the core writes one. Only a holder of a session key can make such a cookie. */
        NOT_A_SESSION,

        /**
         * Its last re-check lies in the future, by more than clocks may differ. A copy of the core
         * whose clock is ahead sealed it, or a holder of a session key. Worth an alarm either way.
         */
        DATED_AHEAD,

        /** The session has passed its end, or has gone unused too long. */
        OVER,

        /** The request carries more than one session cookie, and nothing says which one the browser means. */
        SEVERAL,
    }
}

/** Seals a session into the text of its cookie, and opens it again. */
internal class SessionSeal(private val seal: Seal) {

    /** [session], sealed for the address that was signed in [at], which is an address of the session's own tenant. */
    fun seal(session: Session, at: InstanceOfAddress): String = seal.seal(session, at)

    /**
     * What [sealed] says at [address], the address of the request that carries it, at [now].
     * Never [OpenedSession.None]: a caller that has no cookie does not ask.
     */
    fun open(sealed: String, address: String, now: Instant): OpenedSession {
        val opened = seal.open(Seal.Purpose.SESSION, address, sealed) ?: return OpenedSession.Refused(OpenedSession.Why.DOES_NOT_OPEN)
        val session = Session.read(opened) ?: return OpenedSession.Refused(OpenedSession.Why.NOT_A_SESSION)
        if (session.isDatedAhead(now)) return OpenedSession.Refused(OpenedSession.Why.DATED_AHEAD)
        if (session.isOver(now)) return OpenedSession.Refused(OpenedSession.Why.OVER)
        return OpenedSession.Open(session)
    }
}

/**
 * A cookie that holds a sealed text, as the browser sees it. It belongs to the one address that
 * gave it: it names no domain, so the browser sends it back to that address only, and not to
 * another customer's address under the same domain. No script can read it, and it is not sent
 * with a request that another site started. (Other tenants' addresses under the Nitasi domain are
 * the same site, so the core also checks where a request that changes anything comes from:
 * `TenantFromAddress`.)
 *
 * [secure] is false only where the tenants' addresses are plain HTTP, which is a developer
 * machine and the pipeline (`NITASI_TENANT_ORIGIN`). Everywhere else the cookie is sent over
 * HTTPS only, and its name starts with `__Host-`: a browser then refuses any cookie of that name
 * that was not set by this very address over HTTPS, so another address cannot plant one.
 */
internal open class SealedCookie(baseName: String, private val secure: Boolean) {

    val name: String = if (secure) "__Host-$baseName" else baseName

    /** The `Set-Cookie` header that gives the browser [sealed] for as long as the session can still last. */
    fun giving(sealed: String, lasting: Duration): String {
        require(sealed.isNotEmpty() && sealed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) { "Not a sealed text" }
        return "$name=$sealed; Max-Age=${lasting.seconds.coerceAtLeast(0)}; $attributes"
    }

    /** The `Set-Cookie` header that takes the cookie away again. */
    fun takingAway(): String = "$name=; Max-Age=0; $attributes"

    /** No `Domain`, ever: with one, the browser would send the cookie to other addresses under it. */
    private val attributes = "Path=/; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else ""

    /** The value of every such cookie that [request] carries. A browser that keeps the rules sends one at most. */
    fun carriedBy(request: HttpServletRequest): List<String> = request.cookies.orEmpty().filter { it.name == name }.map { it.value.orEmpty() }
}

/** The session cookie: `__Host-nitasi-session`, or `nitasi-session` where the tenants' addresses are plain HTTP. */
internal class SessionCookie(secure: Boolean) : SealedCookie("nitasi-session", secure)

/**
 * The cookie of a sign-in under way: what the core needs to check the answer of the instance
 * (`SignInUnderWay`), from the start of a sign-in to its callback, for ten minutes at most.
 */
internal class UnderWayCookie(secure: Boolean) : SealedCookie("nitasi-sign-in", secure)

/**
 * Reads the session of a request from its cookie. The address that the cookie must have been
 * sealed for is the request's own, read exactly as `TenantFromAddress` reads it to find the tenant.
 * Nothing else in the request is looked at.
 */
internal class SessionOfRequest(private val seal: SessionSeal, private val cookie: SessionCookie, private val clock: Clock) {

    fun read(request: HttpServletRequest): OpenedSession {
        val carried = cookie.carriedBy(request)
        if (carried.isEmpty()) return OpenedSession.None
        val sealed = carried.singleOrNull() ?: return OpenedSession.Refused(OpenedSession.Why.SEVERAL)
        val address = TenantFromAddress.addressOf(request.serverName) ?: return OpenedSession.Refused(OpenedSession.Why.DOES_NOT_OPEN)
        return seal.open(sealed, address, clock.instant())
    }
}
