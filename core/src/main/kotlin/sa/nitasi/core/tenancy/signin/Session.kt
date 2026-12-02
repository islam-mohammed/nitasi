package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.migrate.SignInInstances
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The session of one person who has signed in, as the sealed cookie holds it (docs/sign-in.md,
 * "The check of a sign-in"): the tenant, the account in the tenant's instance, the instance's
 * session, when it was made, when it was last re-checked, when it must end, and the refresh token
 * that the re-check uses.
 *
 * There are three ways to get one, and no other. [begin] makes one from a token that passed the
 * check at the callback, so its tenant is the tenant of the address that was signed in at.
 * [rechecked] makes the next one from a token that passed the re-check for the same session. Both
 * take the token only while it lasts. [read] takes one out of what a seal held ([Seal.Opened]),
 * and only a session is ever sealed as one, at an address of its own tenant ([Seal.seal]).
 */
internal class Session private constructor(
    val tenant: TenantId,
    /** The account's ID in the tenant's instance. */
    val account: String,
    /** The instance's own session of this sign-in, which signing out ends there too. */
    val instanceSession: String,
    val madeAt: Instant,
    val recheckedAt: Instant,
    /** When the session ends, whatever its use: [LONGEST] after it was made. */
    val endsAt: Instant,
    /** With this the core asks the instance whether the session may go on. It never leaves the core unsealed. */
    val refreshToken: String,
) {
    init {
        require(account.isNotEmpty() && account.length <= LONGEST_ID) { "Not an account" }
        require(instanceSession.isNotEmpty() && instanceSession.length <= LONGEST_ID) { "Not a session of the instance" }
        require(refreshToken.isNotEmpty() && refreshToken.length <= LONGEST_REFRESH_TOKEN) { "Not a refresh token" }
        require(!recheckedAt.isBefore(madeAt) && recheckedAt.isBefore(endsAt)) { "A session is re-checked between its making and its end" }
        require(!endsAt.isAfter(madeAt.plus(LONGEST))) { "A session lasts at most ${LONGEST.toHours()} hours" }
    }

    /**
     * When the session is over unless it is re-checked first: at its end, or [IDLE] after its last
     * re-check. A session in use is re-checked every few minutes, so one that has gone this long
     * without has not been used. The instance would refuse its refresh token by then; the core
     * does not ask.
     */
    val over: Instant get() = minOf(endsAt, recheckedAt.plus(IDLE))

    fun isOver(now: Instant): Boolean = !now.isBefore(over)

    /**
     * True if the session's last re-check lies later than [now] and the difference allowed between
     * clocks. No copy of the core with the right time wrote that. Such a session would outlast
     * both of its limits, so it is not opened. It was made no later than it was re-checked, so
     * this covers a session made in the future too.
     */
    fun isDatedAhead(now: Instant): Boolean = recheckedAt.isAfter(now.plus(CLOCK_DIFFERENCE))

    /**
     * This session after a re-check at [now] that the instance accepted: [token] passed
     * [CheckedToken.atRecheck] for this session, and [refreshToken] is the one that the instance
     * gave in exchange. Its end does not move. Null if there is no next session: this one is over
     * at [now], and a session that is over stays over, whatever the instance says; or [token]
     * has ended by [now], because one answer of the instance keeps a session going while that
     * answer lasts, and not later.
     */
    fun rechecked(token: CheckedToken, refreshToken: String, now: Instant): Session? {
        require(token.passed == CheckedToken.Check.RECHECK) { "Not the token of a re-check" }
        require(token.tenant == tenant && token.account == account && token.instanceSession == instanceSession) { "The token is not for this session" }
        if (isOver(now) || !token.isInDate(now)) return null
        // Never earlier than the last one: this copy's clock may be behind the copy that sealed it.
        val at = maxOf(recheckedAt, now.truncatedTo(ChronoUnit.SECONDS))
        return Session(tenant, account, instanceSession, madeAt, at, endsAt, refreshToken)
    }

    /** As the cookie holds it, before sealing. */
    fun write(): ByteArray = StrictJson.write(
        mapOf(
            TENANT to tenant.toString(),
            ACCOUNT to account,
            INSTANCE_SESSION to instanceSession,
            MADE to madeAt.epochSecond,
            RECHECKED to recheckedAt.epochSecond,
            ENDS to endsAt.epochSecond,
            REFRESH_TOKEN to refreshToken,
        ),
    )

    /** For a log. Never the refresh token. */
    override fun toString() = "the session of account $account of tenant $tenant, made at $madeAt"

    companion object {

        /** One shift (decision 7). The instance's refresh tokens last as long in all. */
        val LONGEST: Duration = Duration.ofHours(SignInInstances.SESSION_HOURS.toLong())

        /** A session ends after this long without use (decision 7). The instance's refresh tokens last as long unused. */
        val IDLE: Duration = Duration.ofMinutes(SignInInstances.IDLE_MINUTES.toLong())

        /** How far the clocks of two copies of the core may differ: as much as the core's and an instance's. */
        val CLOCK_DIFFERENCE: Duration = CheckedToken.CLOCK_DIFFERENCE

        private const val LONGEST_ID = 200
        private const val LONGEST_REFRESH_TOKEN = 2000

        private const val TENANT = "tenant"
        private const val ACCOUNT = "account"
        private const val INSTANCE_SESSION = "instanceSession"
        private const val MADE = "made"
        private const val RECHECKED = "rechecked"
        private const val ENDS = "ends"
        private const val REFRESH_TOKEN = "refreshToken"
        private val names = setOf(TENANT, ACCOUNT, INSTANCE_SESSION, MADE, RECHECKED, ENDS, REFRESH_TOKEN)

        /**
         * The session of a person who has just signed in: [token] passed [CheckedToken.atCallback],
         * and [refreshToken] came with it from the same instance. The tenant is the token's, which
         * is the tenant of the address. [now] is still within the token's lifetime: a session
         * begins at the callback that checked the token, never later from a token kept since.
         */
        fun begin(token: CheckedToken, refreshToken: String, now: Instant): Session {
            require(token.passed == CheckedToken.Check.CALLBACK) { "Not the token of a new sign-in" }
            require(token.isInDate(now)) { "The token of the sign-in has ended" }
            val made = now.truncatedTo(ChronoUnit.SECONDS)
            return Session(token.tenant, token.account, token.instanceSession, made, made, made.plus(LONGEST), refreshToken)
        }

        /**
         * The session that [opened] holds: what the core has just taken out of a cookie that one of
         * its keys sealed as a session. It takes nothing else, so no session is read from bytes
         * that did not come out of a seal. Null if what was sealed is not a session as the core
         * writes one: sealed for another purpose, a name missing or unknown, a value of the wrong
         * kind, or times that no session has.
         */
        fun read(opened: Seal.Opened): Session? {
            if (opened.purpose != Seal.Purpose.SESSION) return null
            val written = StrictJson.objectIn(opened.content) ?: return null
            if (written.propertyNames().toSet() != names) return null
            return try {
                Session(
                    tenant = TenantId.parse(written.text(TENANT) ?: return null),
                    account = written.text(ACCOUNT) ?: return null,
                    instanceSession = written.text(INSTANCE_SESSION) ?: return null,
                    madeAt = written.moment(MADE) ?: return null,
                    recheckedAt = written.moment(RECHECKED) ?: return null,
                    endsAt = written.moment(ENDS) ?: return null,
                    refreshToken = written.text(REFRESH_TOKEN) ?: return null,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
