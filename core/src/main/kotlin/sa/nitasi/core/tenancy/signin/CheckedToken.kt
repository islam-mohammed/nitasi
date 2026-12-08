package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.tenancy.TenantId
import tools.jackson.databind.JsonNode
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant

/** Whether a token from a tenant's instance counts. */
internal sealed interface TokenAnswer {

    /** It counts, and [token] is what it says. */
    class Counts(val token: CheckedToken) : TokenAnswer

    /** It does not count. [why] is for the security log and for the tests; a browser is never told. */
    data class Refused(val why: Why) : TokenAnswer

    /** The rules, in the order in which they are checked; at a re-check, [ANOTHER_TENANT] and [SESSION_OVER] come before them all. */
    enum class Why {
        /** Not written as a signed token: not three parts, not base64url, not JSON, too long, or with an extension the core does not know. */
        NOT_A_TOKEN,

        /** Its algorithm is not on the core's list: "no signature", a shared secret, or any other. */
        ALGORITHM_NOT_ALLOWED,

        /** The key list at hand was not read from the instance of the address. */
        KEYS_OF_ANOTHER_INSTANCE,

        /** The instance of the address lists no key of the name that the token gives. */
        UNKNOWN_KEY,

        /** The key of the instance did not sign these very characters. */
        BAD_SIGNATURE,

        /** Its issuer is not, character for character, the instance of the address. */
        WRONG_ISSUER,

        /** It is not meant for the core's application in that instance. */
        WRONG_AUDIENCE,

        /** At the callback: it does not carry the nonce that the core sent. */
        WRONG_NONCE,

        /** At a re-check: the session to re-check is not a session of the tenant of the address. */
        ANOTHER_TENANT,

        /** At a re-check: the session to re-check is over already. No token brings it back. */
        SESSION_OVER,

        /** At a re-check: it is for another account than the session's. */
        ANOTHER_ACCOUNT,

        /** At a re-check: it is for another session of the instance than the session's. */
        ANOTHER_SESSION,

        /** It has expired, is not valid yet, was issued in the future, or does not say. */
        NOT_IN_DATE,

        /**
         * It was issued before the core asked for it: at the callback, before this browser's sign-in
         * began; at a re-check, before the core sent the session's refresh token. A token kept from
         * earlier, even one of the same session that is still in date, is not an answer to this question.
         */
        ISSUED_BEFORE_ASKED,

        /**
         * At the callback: it does not show that the person proved who they are after this browser's
         * sign-in began. The time of the proof (`auth_time`) is missing, earlier, or in the future. A
         * session that the instance still holds in the browser does not sign anyone in by itself.
         */
        NOT_PROVED_NOW,

        /** It does not show that two factors were checked: a passkey, or a password and a second factor. */
        NO_SECOND_FACTOR,

        /** It names no account. */
        NO_ACCOUNT,

        /** It names no session of the instance, so signing out could not end that session there. */
        NO_INSTANCE_SESSION,
    }
}

/**
 * What a token says once it has passed the check of a sign-in (docs/sign-in.md, "The check of a
 * sign-in"). This is the code that decides which tenant a person acts for, so it is small, it
 * reads nothing from a token before the token's signature has been checked, and it trusts nothing
 * that a token says about where it comes from.
 *
 * There are two ways to get one, and no other: [atCallback] for the token of a new sign-in, and
 * [atRecheck] for the token that a session's re-check brings. Both take the instance from the
 * request's address ([InstanceOfAddress]) and that instance's own key list ([InstanceKeys]). The
 * [tenant] is the tenant of the address; no token names one.
 *
 * Fetching the token and the key list from the instance is step 5. Until then nothing calls this.
 */
internal class CheckedToken private constructor(
    /** Which of the two checks it passed. A session begins with one that passed the first, and goes on with one that passed the second. */
    val passed: Check,
    /** The tenant of the address whose instance signed the token. */
    val tenant: TenantId,
    /** The account's ID in that instance. */
    val account: String,
    /** The instance's own session of this sign-in. */
    val instanceSession: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
) {
    override fun toString() = "a token for account $account of tenant $tenant"

    /**
     * True while the token may still be acted on: until its end and the minute allowed between
     * clocks, as in the check itself. A token that passed the check is good for a session then,
     * not for ever after.
     */
    fun isInDate(now: Instant): Boolean = now.isBefore(expiresAt.plus(CLOCK_DIFFERENCE))

    /** The two checks: of a new sign-in ([atCallback]), and of a session that goes on ([atRecheck]). */
    enum class Check { CALLBACK, RECHECK }

    companion object {

        /**
         * The short list of signing algorithms. Zitadel signs with RS256 unless an instance's keys
         * are changed, which the setup command never does. Each name here needs its own line in
         * [signedBy]: the algorithm that checks a signature is never taken from the token.
         */
        val ALGORITHMS: Set<String> = setOf("RS256")

        /** How far the instance's clock and the core's may differ. */
        val CLOCK_DIFFERENCE: Duration = Duration.ofMinutes(1)

        /** Zitadel's tokens are under 2,000 characters. */
        const val LONGEST_TOKEN_CHARS = 16 * 1024

        private const val LONGEST_ID = 200

        /** How Zitadel marks a sign-in in which several factors were checked (RFC 8176). */
        private const val TWO_FACTORS = "mfa"

        /**
         * At the callback of a sign-in at the address of [instance]: [token] is the ID token that
         * the instance answered for the one-time code, [keys] its key list, and [nonce] what the
         * core sent with this browser's sign-in and kept in its sealed cookie, with the moment
         * [began] at which the core sent the browser to sign in. The token must have been issued
         * since then, and the person must have proved who they are since then (`auth_time`): a
         * session that the instance still holds in the browser signs no one in by itself.
         */
        fun atCallback(token: String, instance: InstanceOfAddress, keys: InstanceKeys, nonce: String, began: Instant, now: Instant): TokenAnswer {
            require(nonce.isNotEmpty()) { "The core sends a nonce with every sign-in" }
            require(!began.isAfter(now)) { "A sign-in comes back after it began" }
            return check(Check.CALLBACK, token, instance, keys, askedAt = began, provedSince = began, now) { claims ->
                val carried = claims.text("nonce")
                if (carried == null || !MessageDigest.isEqual(carried.toByteArray(Charsets.UTF_8), nonce.toByteArray(Charsets.UTF_8))) TokenAnswer.Why.WRONG_NONCE else null
            }
        }

        /**
         * At the re-check of [session] at the address of [instance]: [token] is the ID token that
         * the instance answered for the session's refresh token. The same rules, except that
         * where a new sign-in must carry the nonce, this must be for the same account and the same
         * session of the instance. A session that is over at [now] is not re-checked at all.
         * [askedAt] is when the core sent the refresh token: the token must have been issued since,
         * so that it is the instance's answer now, and not a token of the session kept from before.
         */
        fun atRecheck(token: String, instance: InstanceOfAddress, keys: InstanceKeys, session: Session, askedAt: Instant, now: Instant): TokenAnswer {
            require(!askedAt.isAfter(now)) { "The instance answers after it was asked" }
            if (session.tenant != instance.tenant) return TokenAnswer.Refused(TokenAnswer.Why.ANOTHER_TENANT)
            if (session.isOver(now)) return TokenAnswer.Refused(TokenAnswer.Why.SESSION_OVER)
            return check(Check.RECHECK, token, instance, keys, askedAt, provedSince = null, now) { claims ->
                when {
                    claims.text("sub") != session.account -> TokenAnswer.Why.ANOTHER_ACCOUNT
                    claims.text("sid") != session.instanceSession -> TokenAnswer.Why.ANOTHER_SESSION
                    else -> null
                }
            }
        }

        private fun check(
            which: Check,
            token: String,
            instance: InstanceOfAddress,
            keys: InstanceKeys,
            askedAt: Instant,
            provedSince: Instant?,
            now: Instant,
            proof: (JsonNode) -> TokenAnswer.Why?,
        ): TokenAnswer {
            fun refused(why: TokenAnswer.Why) = TokenAnswer.Refused(why)

            // Three parts, each written in the one way that RFC 7515 allows.
            if (token.length > LONGEST_TOKEN_CHARS) return refused(TokenAnswer.Why.NOT_A_TOKEN)
            val parts = token.split('.')
            if (parts.size != 3) return refused(TokenAnswer.Why.NOT_A_TOKEN)
            val header = Base64Url.decode(parts[0])?.let(StrictJson::objectIn) ?: return refused(TokenAnswer.Why.NOT_A_TOKEN)
            val content = Base64Url.decode(parts[1]) ?: return refused(TokenAnswer.Why.NOT_A_TOKEN)
            val signature = Base64Url.decode(parts[2]) ?: return refused(TokenAnswer.Why.NOT_A_TOKEN)

            // The header is not signed yet, so it only ever narrows: it may name one of the
            // algorithms on the list and one of the instance's keys, and nothing else in it is read.
            // A key or an address of a key written in the header is never looked at.
            val algorithm = header.text("alg")
            if (algorithm == null || algorithm !in ALGORITHMS) return refused(TokenAnswer.Why.ALGORITHM_NOT_ALLOWED)
            // "crit" lists extensions that a reader must understand or refuse. The core knows none.
            if (header.has("crit")) return refused(TokenAnswer.Why.NOT_A_TOKEN)

            // The key is that instance's: from the key list read from the instance of the address.
            if (keys.issuer != instance.issuer) return refused(TokenAnswer.Why.KEYS_OF_ANOTHER_INSTANCE)
            val key = header.text("kid")?.let(keys::key) ?: return refused(TokenAnswer.Why.UNKNOWN_KEY)
            if (!signedBy(key, algorithm, "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII), signature)) return refused(TokenAnswer.Why.BAD_SIGNATURE)

            // From here the instance of the address has signed every character that is read.
            val claims = StrictJson.objectIn(content) ?: return refused(TokenAnswer.Why.NOT_A_TOKEN)

            // Compared, never followed: nothing is fetched from, or trusted because of, what this says.
            if (claims.text("iss") != instance.issuer) return refused(TokenAnswer.Why.WRONG_ISSUER)
            if (!meantFor(instance.clientId, claims)) return refused(TokenAnswer.Why.WRONG_AUDIENCE)
            proof(claims)?.let { return refused(it) }

            val expiresAt = claims.moment("exp") ?: return refused(TokenAnswer.Why.NOT_IN_DATE)
            val issuedAt = claims.moment("iat") ?: return refused(TokenAnswer.Why.NOT_IN_DATE)
            if (!now.isBefore(expiresAt.plus(CLOCK_DIFFERENCE))) return refused(TokenAnswer.Why.NOT_IN_DATE)
            if (issuedAt.isAfter(now.plus(CLOCK_DIFFERENCE))) return refused(TokenAnswer.Why.NOT_IN_DATE)
            if (claims.has("nbf")) {
                val notBefore = claims.moment("nbf") ?: return refused(TokenAnswer.Why.NOT_IN_DATE)
                if (notBefore.isAfter(now.plus(CLOCK_DIFFERENCE))) return refused(TokenAnswer.Why.NOT_IN_DATE)
            }

            // An answer to the question the core asked just now, not a token of the same session
            // kept from earlier, which would still be in date for its few minutes (found in the
            // review of step 4). The core takes the token straight from the instance, so this
            // guards against a mistake in the core's own code more than against a stranger.
            if (issuedAt.isBefore(askedAt.minus(CLOCK_DIFFERENCE))) return refused(TokenAnswer.Why.ISSUED_BEFORE_ASKED)

            // Zitadel's sign-in pages send a browser that still has a session of the instance
            // straight back, with nothing asked (found in the review of step 4). Asking for a new
            // sign-in (`prompt=login`) travels through the browser, which can drop it; this does not.
            if (provedSince != null) {
                val proved = claims.moment("auth_time") ?: return refused(TokenAnswer.Why.NOT_PROVED_NOW)
                if (proved.isBefore(provedSince.minus(CLOCK_DIFFERENCE)) || proved.isAfter(now.plus(CLOCK_DIFFERENCE))) return refused(TokenAnswer.Why.NOT_PROVED_NOW)
            }

            // Zitadel's sign-in pages ask for the second factor; its token endpoint does not insist
            // on one. So the core reads what the token says was checked (found in step 4).
            if (!showsTwoFactors(claims)) return refused(TokenAnswer.Why.NO_SECOND_FACTOR)

            val account = claims.text("sub")?.takeIf { it.isNotEmpty() && it.length <= LONGEST_ID } ?: return refused(TokenAnswer.Why.NO_ACCOUNT)
            val instanceSession = claims.text("sid")?.takeIf { it.isNotEmpty() && it.length <= LONGEST_ID } ?: return refused(TokenAnswer.Why.NO_INSTANCE_SESSION)
            return TokenAnswer.Counts(CheckedToken(which, instance.tenant, account, instanceSession, issuedAt, expiresAt))
        }

        /**
         * True if [key] signed [signed]. The algorithm is one of [ALGORITHMS], each written out
         * here with the JDK's own check for it. A signature of the wrong length, or one that the
         * JDK cannot read, is simply not a signature.
         */
        private fun signedBy(key: RSAPublicKey, algorithm: String, signed: ByteArray, signature: ByteArray): Boolean {
            val check = when (algorithm) {
                "RS256" -> "SHA256withRSA"
                else -> return false
            }
            return try {
                Signature.getInstance(check).run {
                    initVerify(key)
                    update(signed)
                    verify(signature)
                }
            } catch (_: GeneralSecurityException) {
                false
            }
        }

        /**
         * True if the token says that two factors were checked when the person signed in
         * (decision 7: a second factor for everyone). Zitadel lists what was checked under `amr`,
         * and adds [TWO_FACTORS] when it was a passkey, which it counts as two, or two of password,
         * authenticator app, security key and recovery code.
         */
        private fun showsTwoFactors(claims: JsonNode): Boolean {
            val checked = claims.get("amr")?.takeIf { it.isArray } ?: return false
            return checked.values().any { it.isString && it.stringValue() == TWO_FACTORS }
        }

        /**
         * True if the token is meant for the core's application [clientId]: it lists it as an
         * audience, and if it says for whom it was issued (`azp`), that is the application too.
         * Zitadel also lists the application's project, so a token that lists several audiences
         * must say for whom it was issued (OpenID Connect Core, 3.1.3.7).
         */
        private fun meantFor(clientId: String, claims: JsonNode): Boolean {
            val audience = claims.get("aud") ?: return false
            val listed = when {
                audience.isString -> listOf(audience.stringValue())
                audience.isArray && audience.values().all { it.isString } -> audience.values().map { it.stringValue() }
                else -> return false
            }
            if (clientId !in listed) return false
            if (claims.has("azp")) return claims.text("azp") == clientId
            return listed.size == 1
        }
    }
}
