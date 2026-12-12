package sa.nitasi.core.tenancy.signin

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.web.BeforeSignIn
import sa.nitasi.core.tenancy.web.TenantFromAddress
import sa.nitasi.migrate.OriginForm
import sa.nitasi.migrate.SignInInstances
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/*
 * Sign-in and sign-out at the core, and the re-check (docs/sign-in.md, "Sign-in at the core, as
 * built (step 5)"). Step 4's check and sealed session, put to use.
 */

/**
 * What the core keeps while a browser's sign-in is under way, sealed into a cookie of its own
 * ([UnderWayCookie]): the `state` that ties the callback to this browser, the `nonce` that the token
 * must carry, the PKCE verifier that only the core knows, and when the core sent the browser to
 * sign in. The token must be issued, and the person must have proved who they are, since then.
 */
internal class SignInUnderWay private constructor(val state: String, val nonce: String, val verifier: String, val began: Instant) {

    /** The PKCE challenge of [verifier] (RFC 7636, S256). */
    val challenge: String get() = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun write(): ByteArray = StrictJson.write(mapOf(STATE to state, NONCE to nonce, VERIFIER to verifier, BEGAN to began.epochSecond))

    override fun toString() = "a sign-in begun at $began"

    companion object {
        private const val STATE = "state"
        private const val NONCE = "nonce"
        private const val VERIFIER = "verifier"
        private const val BEGAN = "began"
        private val names = setOf(STATE, NONCE, VERIFIER, BEGAN)

        /** 32 random bytes in base64url, as each of the three values is written. */
        private val RANDOM_TEXT = Regex("^[A-Za-z0-9_-]{43}$")

        fun begin(now: Instant, random: SecureRandom): SignInUnderWay {
            fun randomText() = Base64Url.encode(ByteArray(32).also(random::nextBytes))
            return SignInUnderWay(randomText(), randomText(), randomText(), now.truncatedTo(ChronoUnit.SECONDS))
        }

        /** What [opened] holds, if it was sealed as a sign-in under way and is written as the core writes one. */
        fun read(opened: Seal.Opened): SignInUnderWay? {
            if (opened.purpose != Seal.Purpose.SIGN_IN_UNDER_WAY) return null
            val written = StrictJson.objectIn(opened.content) ?: return null
            if (written.propertyNames().toSet() != names) return null
            val values = listOf(STATE, NONCE, VERIFIER).map { name -> written.text(name)?.takeIf(RANDOM_TEXT::matches) ?: return null }
            return SignInUnderWay(values[0], values[1], values[2], written.moment(BEGAN) ?: return null)
        }
    }
}

/**
 * The key lists of the instances, read from each instance when first needed, kept for an hour, and
 * read again sooner when a token names a key that the list at hand does not hold, which is how a key
 * that the instance has just begun to sign with shows. Kept by issuer: a tenant with two addresses
 * has two issuers and one set of keys, each read where it is used.
 */
internal class KeyLists(private val calls: InstanceCalls, private val clock: Clock) {

    private class Held(val keys: InstanceKeys, val readAt: Instant)

    private val held = ConcurrentHashMap<String, Held>()

    /** The key list of [instance]. */
    fun of(instance: InstanceOfAddress): InstanceKeys {
        val known = held[keyOf(instance)]
        if (known != null && clock.instant().isBefore(known.readAt.plus(KEPT))) return known.keys
        return read(instance)
    }

    /** The key list of [instance] read again, or null if it was read less than [AT_MOST_EVERY] ago: then a key it lacks is not new. */
    fun renewed(instance: InstanceOfAddress): InstanceKeys? {
        val known = held[keyOf(instance)]
        if (known != null && clock.instant().isBefore(known.readAt.plus(AT_MOST_EVERY))) return null
        return read(instance)
    }

    private fun read(instance: InstanceOfAddress): InstanceKeys {
        val keys = try {
            InstanceKeys.read(instance, calls.keyList(instance))
        } catch (e: IllegalArgumentException) {
            throw SignInUnavailable("The key list of $instance is not one the core uses: ${e.message}", e)
        }
        held[keyOf(instance)] = Held(keys, clock.instant())
        return keys
    }

    /** By issuer and application: a sign-in address given to another instance later does not find the keys of the one before. */
    private fun keyOf(instance: InstanceOfAddress) = "${instance.issuer}\n${instance.clientId}"

    companion object {
        val KEPT: Duration = Duration.ofHours(1)
        val AT_MOST_EVERY: Duration = Duration.ofMinutes(1)
    }
}

/**
 * The checked token of [answer] at [instance] by [check], read with the key list at hand, and
 * once more with the list read again if the token names a key that the list does not hold.
 */
private fun checkedWithKeys(keyLists: KeyLists, instance: InstanceOfAddress, check: (InstanceKeys) -> TokenAnswer): TokenAnswer {
    val first = check(keyLists.of(instance))
    if (first !is TokenAnswer.Refused || first.why != TokenAnswer.Why.UNKNOWN_KEY) return first
    return keyLists.renewed(instance)?.let(check) ?: first
}

/**
 * The re-checks of sessions in this copy of the core. A session's refresh token is good for one
 * re-check: Zitadel gives a new one each time and refuses the old one after (found in step 4). So
 * when several requests of one session find a re-check due at once, as the requests of one page
 * do, one of them asks the instance and the others wait for its answer; and a request that brings
 * the old cookie a little later, because it left the browser before the new cookie arrived, is
 * given the same answer. No request is refused, and nobody is signed out, because another
 * request of their own was first.
 *
 * This holds within one copy of the core. Where several copies serve one address, the gateway sends
 * the requests of one session to one copy (P1-29); otherwise a request that reaches another copy
 * with the old cookie is answered 401, and the web app sends the person to sign in.
 *
 * A sign-out that the instance could not be told of is the one thing that outlives this copy's
 * memory: it is kept in the tenant's database ([SignedOutSessions]), where every copy finds it at
 * the session's re-check, and told to the instance as soon as it answers (docs/sign-in.md, "Signing
 * out while the instance cannot be reached").
 */
internal class Rechecks(
    private val calls: InstanceCalls,
    private val keyLists: KeyLists,
    private val clock: Clock,
    private val signedOutSessions: SignedOutSessions,
) {

    private val log = LoggerFactory.getLogger(Rechecks::class.java)
    private val security = LoggerFactory.getLogger(TenantFromAddress.SECURITY_LOG)

    /** What became of a session at its re-check. */
    sealed interface Outcome {
        /** The instance answered, the answer passed the check, and the session goes on as [session]. */
        class Continued(val session: Session) : Outcome

        /** The session is over: the instance refused, its answer did not pass the check, or the person signed out. [why] is for the security log. */
        data class Ended(val why: String, val signedOut: Boolean = false) : Outcome

        /** The instance could not be asked. The session is neither ended nor moved on. */
        data class Unavailable(val why: String) : Outcome
    }

    private class Kept(val outcome: Outcome, val until: Instant)

    private val running = ConcurrentHashMap<String, CompletableFuture<Outcome>>()
    private val recent = ConcurrentHashMap<String, Kept>()

    /** Sign-outs that the instance has not been told of yet, by the key of the session signed out. */
    private val untold = ConcurrentHashMap<String, Untold>()

    /**
     * Re-checks [session] at [instance], or takes the answer that another request of the same
     * session has just had. A session recorded as signed out is ended without asking the instance
     * whether it may go on; the instance is told of the sign-out instead.
     */
    fun recheck(session: Session, instance: InstanceOfAddress): Outcome = once(session, instance) {
        val key = keyOf(session, instance)
        if (signedOutSessions.holds(session.tenant, key, clock.instant())) {
            tell(Untold(instance, session.refreshToken, key, session.over.plus(Session.CLOCK_DIFFERENCE)))
            Outcome.Ended("signed out while its instance could not be told", signedOut = true)
        } else {
            ask(session, instance)
        }
    }

    /**
     * True if the person of [session] signed out at this copy of the core within the last
     * [SIGNED_OUT_KEPT]. Such a cookie is refused here even before its re-check is due: one that
     * left the browser before sign-out, or one that a re-check racing the sign-out gave.
     */
    fun signedOut(session: Session, instance: InstanceOfAddress): Boolean =
        (recent[keyOf(session, instance)]?.takeIf { clock.instant().isBefore(it.until) }?.outcome as? Outcome.Ended)?.signedOut == true

    /**
     * Ends [session] at [instance] when the person signs out. A re-check of it that is under way is
     * waited for, and the session that a re-check gave is ended instead; while the core asks the
     * instance, a re-check that starts waits and then finds the session ended. Every session of the
     * chain is marked as signed out, so that this copy of the core refuses its cookie at once.
     *
     * If the instance cannot be told, every session of the chain is recorded as signed out in the
     * tenant's database until it would be over anyway, and the instance is told later ([tellUntold]).
     */
    fun end(session: Session, instance: InstanceOfAddress): SignOut {
        val signedOut = Outcome.Ended("signed out", signedOut = true)
        val chain = mutableListOf(session)
        try {
            repeat(CHAIN) {
                val current = chain.last()
                val key = keyOf(current, instance)
                val latest = recent[key]?.takeIf { clock.instant().isBefore(it.until) }?.outcome
                val next = (latest?.let { forThe(current, it) } as? Outcome.Continued)?.session
                when {
                    next != null -> chain += next
                    latest is Outcome.Ended -> return SignOut(endedThere = false, withdrawn = false)
                    else -> {
                        val mine = CompletableFuture<Outcome>()
                        val other = running.putIfAbsent(key, mine)
                        if (other != null) {
                            waitFor(other)
                        } else {
                            try {
                                val earlier = kept(key)
                                if (earlier == null) {
                                    // Marked first: a re-check that starts from here on finds the session ended.
                                    keep(key, signedOut, SIGNED_OUT_KEPT)
                                    mine.complete(signedOut)
                                    val told = tellInstance(instance, current.refreshToken)
                                    if (told.done) return SignOut(told.endedThere, told.withdrawn)
                                    // The latest session of the chain is over last; a copy of the core whose clock is behind keeps it a little longer.
                                    val overAt = chain.maxOf { it.over }.plus(Session.CLOCK_DIFFERENCE)
                                    val recorded = record(current.tenant, chain.map { keyOf(it, instance) }, overAt)
                                    untold.putIfAbsent(key, Untold(instance, told.refreshToken, key, overAt))
                                    return SignOut(told.endedThere, told.withdrawn, recorded = recorded)
                                }
                                // A re-check finished just before: follow it on the next turn.
                                mine.complete(earlier)
                            } finally {
                                if (!mine.isDone) mine.complete(signedOut)
                                running.remove(key, mine)
                            }
                        }
                    }
                }
            }
            return SignOut(endedThere = false, withdrawn = false)
        } finally {
            chain.forEach { keep(keyOf(it, instance), signedOut, SIGNED_OUT_KEPT) }
        }
    }

    /**
     * What signing out did at the instance. [recorded] is null when the instance was told, or there
     * was nothing to tell it; otherwise whether the sign-out was kept in the tenant's database.
     */
    data class SignOut(val endedThere: Boolean, val withdrawn: Boolean, val recorded: Boolean? = null)

    /**
     * A sign-out that the instance has not been told of: [refreshToken] is the one that the instance
     * still takes, if any does. Told until [overAt], when the session would be over anyway.
     */
    private class Untold(val instance: InstanceOfAddress, val refreshToken: String, val key: String, val overAt: Instant)

    /** What the instance did when told of a sign-out. [done] if no refresh token of the session is left there; else [refreshToken] is the one to withdraw. */
    private class Told(val endedThere: Boolean, val withdrawn: Boolean, val done: Boolean, val refreshToken: String)

    /**
     * Tells the instance of every sign-out that it has not been told of yet, until each session
     * would be over anyway. Run in the background every [TELL_EVERY], and only in the copy of
     * the core that knows of the sign-out; a copy that finds a recorded one at a re-check tells the
     * instance itself.
     */
    fun tellUntold() {
        untold.values.toList().forEach { pending ->
            if (!clock.instant().isBefore(pending.overAt)) {
                untold.remove(pending.key, pending)
                log.info("A sign-out of {} was never told to the instance; its session is over now, and the instance drops its refresh token by itself", pending.instance)
            } else {
                tell(pending)
            }
        }
    }

    /** Tells the instance of [pending], and keeps it to try again later unless that is done. */
    private fun tell(pending: Untold) {
        val told = tellInstance(pending.instance, pending.refreshToken)
        if (told.done) {
            untold.remove(pending.key)
            security.info("Told {} of a sign-out that it could not be told of before; its session ended there: {}", pending.instance, told.endedThere)
        } else {
            untold[pending.key] = Untold(pending.instance, told.refreshToken, pending.key, pending.overAt)
        }
    }

    /** Records the sign-out of the sessions under [keys] in the tenant's database. False if it could not be. */
    private fun record(tenant: TenantId, keys: List<String>, overAt: Instant): Boolean = try {
        signedOutSessions.record(tenant, keys, overAt, clock.instant())
        true
    } catch (e: SignInUnavailable) {
        security.warn("A sign-out at an instance that could not be told was not recorded for tenant {}; only this copy of the core refuses its cookie, for {} minutes: {}", tenant, SIGNED_OUT_KEPT.toMinutes(), e.message)
        false
    }

    private fun once(session: Session, instance: InstanceOfAddress, work: () -> Outcome): Outcome {
        val key = keyOf(session, instance)
        kept(key)?.let { return forThe(session, it) }
        val mine = CompletableFuture<Outcome>()
        val other = running.putIfAbsent(key, mine)
        if (other != null) return waitFor(other)?.let { forThe(session, it) } ?: Outcome.Unavailable("another request's re-check of the session did not answer in time")
        try {
            // Another request may have finished between the first look and taking the turn.
            kept(key)?.let { earlier ->
                mine.complete(earlier)
                return forThe(session, earlier)
            }
            val outcome = try {
                work()
            } catch (e: SignInUnavailable) {
                Outcome.Unavailable(e.message.orEmpty())
            }
            if (outcome !is Outcome.Unavailable) keep(key, outcome, KEPT)
            mine.complete(outcome)
            return outcome
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            running.remove(key, mine)
        }
    }

    /** The outcome kept for [key], if it is still kept. */
    private fun kept(key: String): Outcome? = recent[key]?.takeIf { clock.instant().isBefore(it.until) }?.outcome

    /** The outcome of another request's re-check, or null if it did not come in time. */
    private fun waitFor(other: CompletableFuture<Outcome>): Outcome? = try {
        other.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: ExecutionException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    /** Keeps [outcome] for [key] for [lasting]. A session that went on is never replaced by an ending, except by signing out. */
    private fun keep(key: String, outcome: Outcome, lasting: Duration) {
        val now = clock.instant()
        recent.entries.removeIf { !now.isBefore(it.value.until) }
        recent.compute(key) { _, held ->
            val replaces = held == null || !now.isBefore(held.until) || held.outcome !is Outcome.Continued || (outcome as? Outcome.Ended)?.signedOut == true
            if (replaces) Kept(outcome, now.plus(lasting)) else held
        }
    }

    /** [outcome] as the answer for [session]: a session that went on is given only to the session it came from. */
    private fun forThe(session: Session, outcome: Outcome): Outcome {
        if (outcome !is Outcome.Continued) return outcome
        val next = outcome.session
        val same = next.tenant == session.tenant && next.account == session.account && next.instanceSession == session.instanceSession
        return if (same) outcome else Outcome.Ended("another session's re-check")
    }

    private fun ask(session: Session, instance: InstanceOfAddress): Outcome {
        keyLists.of(instance)
        val askedAt = clock.instant()
        return when (val answer = calls.refresh(instance, session.refreshToken)) {
            is InstanceCalls.Answer.Unreachable -> Outcome.Unavailable(answer.reason)
            is InstanceCalls.Answer.Refused -> Outcome.Ended("the instance refused the refresh token (${answer.error})")
            is InstanceCalls.Answer.Tokens -> {
                // From here the old refresh token is used up. If the answer cannot be checked, the new
                // one is withdrawn: nobody else holds it, and it must keep nothing going.
                val checked = try {
                    // Never earlier than the question, even if this machine's clock stepped back.
                    val now = maxOf(clock.instant(), askedAt)
                    checkedWithKeys(keyLists, instance) { keys -> CheckedToken.atRecheck(answer.idToken, instance, keys, session, askedAt, now) } to now
                } catch (e: SignInUnavailable) {
                    calls.revoke(instance, answer.refreshToken)
                    return Outcome.Ended("the instance's answer could not be checked: ${e.message}")
                }
                when (val token = checked.first) {
                    is TokenAnswer.Refused -> {
                        calls.revoke(instance, answer.refreshToken)
                        Outcome.Ended(token.why.name)
                    }
                    is TokenAnswer.Counts -> session.rechecked(token.token, answer.refreshToken, checked.second)?.let(Outcome::Continued)
                        ?: Outcome.Ended("the session was over by the time the instance answered").also { calls.revoke(instance, answer.refreshToken) }
                }
            }
        }
    }

    /**
     * Signing out at the instance: its own session ended, and the refresh token withdrawn, which
     * ending the session does not do. Done once no refresh token of the session is left there: the
     * one the refresh gave is withdrawn, or the instance refused [refreshToken] itself.
     */
    private fun tellInstance(instance: InstanceOfAddress, refreshToken: String): Told =
        when (val answer = calls.refresh(instance, refreshToken)) {
            is InstanceCalls.Answer.Tokens -> {
                // The instance's own answer names its session; the core needs no check of its own to pass it back.
                val ended = calls.endSession(instance, answer.idToken)
                val withdrawn = calls.revoke(instance, answer.refreshToken)
                Told(ended, withdrawn, done = withdrawn, refreshToken = answer.refreshToken)
            }
            is InstanceCalls.Answer.Refused -> Told(endedThere = false, withdrawn = calls.revoke(instance, refreshToken), done = true, refreshToken = refreshToken)
            is InstanceCalls.Answer.Unreachable -> {
                val withdrawn = calls.revoke(instance, refreshToken)
                Told(endedThere = false, withdrawn = withdrawn, done = withdrawn, refreshToken = refreshToken)
            }
        }

    /** Who knows the refresh token of a session can find its re-check here; nobody else. */
    private fun keyOf(session: Session, instance: InstanceOfAddress): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("${instance.issuer}\n${session.refreshToken}".toByteArray(Charsets.UTF_8)))

    companion object {
        /** How long an answer is given to later requests of the same session: longer than a request takes to leave the browser. */
        val KEPT: Duration = Duration.ofMinutes(1)

        /** How long a signed-out session is refused here before its re-check: as long as a cookie goes without one, and a minute more. */
        val SIGNED_OUT_KEPT: Duration = SignInFlow.RECHECK_EVERY.plus(KEPT)

        /** How long a request waits for another request's re-check: longer than the instance is given to answer. */
        val WAIT: Duration = Duration.ofSeconds(25)

        /** How many re-checks in a row sign-out follows; a session re-checks once every five minutes. */
        private const val CHAIN = 4

        /** How often the instance is told again of a sign-out that it could not be told of. */
        val TELL_EVERY: Duration = Duration.ofSeconds(20)
    }
}

/**
 * Sign-in and sign-out at the core (docs/sign-in.md, "How a sign-in works"), and the check of every
 * request after sign-in, with its re-check every five minutes.
 *
 * Nothing here binds a tenant or reads a tenant's database, but for one record: a sign-out that the
 * instance could not be told of, which [SignedOutSessions] keeps in the database of the session's
 * own tenant, at an address of that tenant only. The instance of a request always comes
 * from the request's own address through the catalogue ([InstanceOfAddress.of]); a session is made
 * only from a token that passed the check ([Session.begin]), and read only out of a cookie that the
 * core sealed ([SessionOfRequest]).
 */
internal class SignInFlow(
    private val catalogue: () -> CatalogueSnapshot?,
    private val signInOrigin: OriginForm,
    tenantOrigin: OriginForm,
    private val seal: Seal,
    private val calls: InstanceCalls,
    private val clock: Clock,
    /** Where a sign-out that the instance could not be told of is kept, for every copy of the core. */
    signedOutSessions: SignedOutSessions,
    private val random: SecureRandom = SecureRandom(),
) : BeforeSignIn, AutoCloseable {

    private val security = LoggerFactory.getLogger(TenantFromAddress.SECURITY_LOG)
    private val log = LoggerFactory.getLogger(SignInFlow::class.java)

    private val sessionCookie = SessionCookie(tenantOrigin.secure)
    private val underWayCookie = UnderWayCookie(tenantOrigin.secure)
    private val sessions = SessionOfRequest(SessionSeal(seal), sessionCookie, clock)
    private val keyLists = KeyLists(calls, clock)
    private val rechecks = Rechecks(calls, keyLists, clock, signedOutSessions)

    /** Tells the instances of sign-outs that they could not be told of, once [startTellingUntold] has started it. */
    private val background: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { work ->
        Thread(work, "nitasi-sign-out").apply { isDaemon = true }
    }

    /** Starts telling the instances, every [Rechecks.TELL_EVERY], of sign-outs that they could not be told of when they happened. */
    fun startTellingUntold() {
        val every = Rechecks.TELL_EVERY.toMillis()
        background.scheduleWithFixedDelay(
            {
                try {
                    tellUntold()
                } catch (e: Throwable) {
                    log.error("Telling the instances of sign-outs failed; it runs again at its next turn", e)
                }
            },
            every, every, TimeUnit.MILLISECONDS,
        )
    }

    /** One turn of telling the instances of sign-outs that they could not be told of. */
    fun tellUntold() = rechecks.tellUntold()

    override fun close() {
        background.shutdownNow()
    }

    /** The check of a request after sign-in ([sa.nitasi.core.tenancy.SignInCheck]). */
    fun check(request: HttpServletRequest, response: HttpServletResponse): SignIn =
        when (val opened = sessions.read(request)) {
            OpenedSession.None -> SignIn.None
            is OpenedSession.Refused -> {
                noteRefusedCookie(request, opened.why)
                response.addHeader(SET_COOKIE, sessionCookie.takingAway())
                SignIn.Invalid
            }
            is OpenedSession.Open -> goingOn(request, response, opened.session)
        }

    private fun goingOn(request: HttpServletRequest, response: HttpServletResponse, session: Session): SignIn {
        val now = clock.instant()
        val atThisAddress = instanceOf(request)
        // Signed out here a moment ago: refused at once, though not yet due for its re-check.
        if (atThisAddress != null && rechecks.signedOut(session, atThisAddress)) {
            response.addHeader(SET_COOKIE, sessionCookie.takingAway())
            return SignIn.Invalid
        }
        if (now.isBefore(session.recheckedAt.plus(RECHECK_EVERY))) return SignIn.Valid(session.tenant, AccountId(session.account))
        // The seal holds a session only for an address of its own tenant; a session of another tenant
        // here was sealed by a holder of the session key, and its refresh token goes to no instance.
        val instance = atThisAddress?.takeIf { it.tenant == session.tenant }
        if (instance == null) {
            security.warn("Ended {} at {}: the address has no sign-in now, or is another tenant's", session, TenantFromAddress.forTheLog(request.serverName))
            response.addHeader(SET_COOKIE, sessionCookie.takingAway())
            return SignIn.Invalid
        }
        return when (val outcome = rechecks.recheck(session, instance)) {
            is Rechecks.Outcome.Continued -> {
                val next = outcome.session
                response.addHeader(SET_COOKIE, sessionCookie.giving(seal.seal(next, instance), lasting(next, now)))
                SignIn.Valid(next.tenant, AccountId(next.account))
            }
            is Rechecks.Outcome.Ended -> {
                security.info("Ended {} at its re-check at {}: {}", session, instance.address, outcome.why)
                response.addHeader(SET_COOKIE, sessionCookie.takingAway())
                SignIn.Invalid
            }
            is Rechecks.Outcome.Unavailable -> {
                log.warn("Could not re-check {} at {}; the request is refused and the session kept: {}", session, instance, outcome.why)
                SignIn.Unavailable
            }
        }
    }

    /**
     * `GET /api/sign-in/start`: sends the browser to the instance of its address to sign in, with the
     * authorisation code flow, PKCE, a `state` and a `nonce`, and keeps what the callback needs in a
     * sealed cookie. It asks the instance to sign the person in afresh (`prompt=login`); the check
     * at the callback holds to that whatever the browser does with the request (`auth_time`).
     */
    override fun start(request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        val instance = instanceOf(request) ?: return toTheApp(response, SIGN_IN_UNAVAILABLE)
        val underWay = SignInUnderWay.begin(clock.instant(), random)
        response.addHeader(SET_COOKIE, underWayCookie.giving(seal.sealUnderWay(underWay.write(), instance.address), UNDER_WAY_FOR))
        val asked = buildList {
            add("client_id" to instance.clientId)
            add("response_type" to "code")
            add("scope" to "openid offline_access")
            add("redirect_uri" to calls.callbackOf(instance))
            add("state" to underWay.state)
            add("nonce" to underWay.nonce)
            add("code_challenge" to underWay.challenge)
            add("code_challenge_method" to "S256")
            add("prompt" to "login")
            request.getParameterValues("lang")?.singleOrNull()?.takeIf { it in LANGUAGES }?.let { add("ui_locales" to it) }
        }
        response.status = HttpServletResponse.SC_SEE_OTHER
        response.setHeader("Location", instance.issuer + "/oauth/v2/authorize?" + asked.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" })
    }

    /**
     * `GET /api/sign-in/callback`: the instance sends the browser back here with a one-time code.
     * The core exchanges it at the same instance, checks the ID token by every rule, and seals the
     * session into the cookie. Whatever happens, the cookie of the sign-in under way is taken away:
     * it is good for one answer.
     */
    override fun callback(request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        response.addHeader(SET_COOKIE, underWayCookie.takingAway())
        val address = TenantFromAddress.addressOf(request.serverName) ?: return refused(request, response, "the request has no address")
        val instance = instanceOf(request) ?: return refused(request, response, "the address has no sign-in", SIGN_IN_UNAVAILABLE)
        val underWay = underWayOf(request, address) ?: return refused(request, response, "no sign-in is under way in this browser")
        val began = underWay.began
        if (clock.instant().isAfter(began.plus(UNDER_WAY_FOR)) || began.isAfter(clock.instant().plus(CheckedToken.CLOCK_DIFFERENCE))) {
            return refused(request, response, "the sign-in took longer than ${UNDER_WAY_FOR.toMinutes()} minutes")
        }
        val state = request.getParameterValues("state")?.singleOrNull()
        if (state == null || !MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), underWay.state.toByteArray(Charsets.UTF_8))) {
            return refused(request, response, "the answer is not for the sign-in under way in this browser (state)")
        }
        // Whatever the address bar says goes to the log only as letters, digits and a few signs.
        request.getParameterValues("error")?.let { said -> return refused(request, response, "the instance answered ${said.joinToString { it.filter { c -> c.isLetterOrDigit() || c in "_.-" }.take(60) }}") }
        val code = request.getParameterValues("code")?.singleOrNull()?.takeIf { it.isNotEmpty() && it.length <= LONGEST_CODE }
            ?: return refused(request, response, "the answer has no code")

        try {
            keyLists.of(instance)
            when (val answer = calls.signIn(instance, code, underWay.verifier)) {
                is InstanceCalls.Answer.Unreachable -> refused(request, response, "the instance could not be asked: ${answer.reason}", SIGN_IN_UNAVAILABLE)
                is InstanceCalls.Answer.Refused -> refused(request, response, "the instance refused the code (${answer.error})")
                is InstanceCalls.Answer.Tokens -> {
                    val now = clock.instant()
                    // The refresh token is the core's from here: if the answer cannot be checked, it is withdrawn.
                    val checkedAnswer = try {
                        checkedWithKeys(keyLists, instance) { keys -> CheckedToken.atCallback(answer.idToken, instance, keys, underWay.nonce, minOf(began, now), now) }
                    } catch (e: SignInUnavailable) {
                        calls.revoke(instance, answer.refreshToken)
                        throw e
                    }
                    when (val checked = checkedAnswer) {
                        is TokenAnswer.Refused -> {
                            calls.revoke(instance, answer.refreshToken)
                            refused(request, response, checked.why.name)
                        }
                        is TokenAnswer.Counts -> {
                            val session = Session.begin(checked.token, answer.refreshToken, now)
                            response.addHeader(SET_COOKIE, sessionCookie.giving(seal.seal(session, instance), lasting(session, now)))
                            security.info("Signed in: {} at {}", session, instance.address)
                            toTheApp(response, null)
                        }
                    }
                }
            }
        } catch (e: SignInUnavailable) {
            refused(request, response, e.message.orEmpty(), SIGN_IN_UNAVAILABLE)
        }
    }

    /**
     * `POST /api/sign-out`: takes the session cookie away, and ends the sign-in at the instance too:
     * the instance's own session, and the refresh token, which ending that session does not
     * withdraw. Answered 204 whether or not there was a session, so that the web app can always
     * go on to its signed-out page.
     */
    override fun signOut(request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        response.addHeader(SET_COOKIE, sessionCookie.takingAway())
        response.status = HttpServletResponse.SC_NO_CONTENT
        val session = (sessions.read(request) as? OpenedSession.Open)?.session ?: return
        val instance = instanceOf(request)?.takeIf { it.tenant == session.tenant }
        if (instance == null) {
            security.info("Signed out: {}, at an address that has no sign-in now", session)
            return
        }
        val done = rechecks.end(session, instance)
        if (done.recorded == null) {
            security.info("Signed out: {} at {}; the instance's session ended there: {}; the refresh token withdrawn: {}", session, instance.address, done.endedThere, done.withdrawn)
        } else {
            security.warn(
                "Signed out: {} at {}, which could not be told; recorded in the tenant's database: {}. The core tells the instance when it answers",
                session, instance.address, done.recorded,
            )
        }
    }

    /** How long the browser keeps the cookie of [session]: until it is over unless re-checked first, in whole seconds as the session counts them. */
    private fun lasting(session: Session, now: Instant): Duration = Duration.ofSeconds(session.over.epochSecond - now.epochSecond)

    /** The instance that the request's address signs in at, through the routing's own reading of the catalogue. */
    private fun instanceOf(request: HttpServletRequest): InstanceOfAddress? {
        val snapshot = catalogue() ?: return null
        val address = TenantFromAddress.addressOf(request.serverName) ?: return null
        return InstanceOfAddress.of(snapshot, address, signInOrigin)
    }

    private fun underWayOf(request: HttpServletRequest, address: String): SignInUnderWay? {
        val sealed = underWayCookie.carriedBy(request).singleOrNull() ?: return null
        return seal.open(Seal.Purpose.SIGN_IN_UNDER_WAY, address, sealed)?.let(SignInUnderWay::read)
    }

    private fun refused(request: HttpServletRequest, response: HttpServletResponse, why: String, answer: String = SIGN_IN_FAILED) {
        security.warn("Refused a sign-in at {}: {}", TenantFromAddress.forTheLog(request.serverName), why)
        toTheApp(response, answer)
    }

    private fun noteRefusedCookie(request: HttpServletRequest, why: OpenedSession.Why) {
        when (why) {
            OpenedSession.Why.OVER -> log.debug("A session cookie at {} is over", TenantFromAddress.forTheLog(request.serverName))
            // Only a copy of the core with a clock far ahead, or a holder of a session key, seals such a cookie.
            OpenedSession.Why.DATED_AHEAD, OpenedSession.Why.NOT_A_SESSION -> security.error("Refused a session cookie at {}: {}. Check the clocks and who holds the session key", TenantFromAddress.forTheLog(request.serverName), why)
            else -> security.warn("Refused a session cookie at {}: {}", TenantFromAddress.forTheLog(request.serverName), why)
        }
    }

    /** Back into the web app, at its start, with the outcome of the sign-in for it to show; null when the person is signed in. */
    private fun toTheApp(response: HttpServletResponse, outcome: String?) {
        response.status = HttpServletResponse.SC_SEE_OTHER
        response.setHeader("Location", if (outcome == null) "/" else "/?sign-in=$outcome")
    }

    companion object {
        const val SET_COOKIE = "Set-Cookie"

        /** A session is re-checked at the instance this long after its last re-check: as long as the instance's tokens last (decision 7). */
        val RECHECK_EVERY: Duration = Duration.ofMinutes(SignInInstances.TOKEN_MINUTES.toLong())

        /** How long a sign-in may take, from its start to its callback. */
        val UNDER_WAY_FOR: Duration = Duration.ofMinutes(10)

        /** What the web app is told when a sign-in did not count: the person may try again. */
        const val SIGN_IN_FAILED = "failed"

        /** What the web app is told when sign-in cannot be reached now: the instance does not answer, or the address has none. */
        const val SIGN_IN_UNAVAILABLE = "unavailable"

        /** The languages of the sign-in pages that the web app may ask for. */
        private val LANGUAGES = setOf("ar", "en")

        /** Zitadel's codes are well under this. */
        private const val LONGEST_CODE = 2000
    }
}
