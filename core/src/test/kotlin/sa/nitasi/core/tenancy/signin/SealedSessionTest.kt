package sa.nitasi.core.tenancy.signin

import jakarta.servlet.FilterChain
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.signin.OpenedSession.Why
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_B
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_HOSPITAL
import sa.nitasi.core.tenancy.signin.SignInCell.OWN_ADDRESS_A
import sa.nitasi.core.tenancy.web.NoPathsBeforeSignIn
import sa.nitasi.core.tenancy.web.TenantFromAddress
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/**
 * The sealed session cookie, with no network and no database (docs/sign-in.md, "Tests that prove
 * it", step 4). The session keys are random bytes made for each run; none is written anywhere.
 */
class SealedSessionTest {

    private val now: Instant = Instant.parse("2026-12-02T09:00:00Z")
    /** Made up, and as long as one of Zitadel's: 310 characters. */
    private val refreshToken = "made-up-" + "r".repeat(302)

    private fun newKey() = ByteArray(SessionKeys.KEY_BYTES).also(SecureRandom()::nextBytes)

    private val key = newKey()
    private val plain = Seal(SessionKeys.of(key))
    private val seal = SessionSeal(plain)

    /** Clinic A's address, and the instance it signs in at. */
    private val atA = SignInCell.instanceOf(ADDRESS_A)

    /** The session of someone who signed in at clinic A's address at [now]. */
    private val session = Session.begin(SignInCell.signedInAt(ADDRESS_A, now), refreshToken, now)
    private val sealed = seal.seal(session, atA)

    private fun refusal(opened: OpenedSession): Why? = (opened as? OpenedSession.Refused)?.why

    private fun open(opened: OpenedSession): Session {
        assertThat(refusal(opened)).describedAs("the reason for a refusal").isNull()
        return (opened as OpenedSession.Open).session
    }

    @Test
    fun `a sealed session opens at its own address and says what was sealed`() {
        val opened = open(seal.open(sealed, ADDRESS_A, now.plusSeconds(60)))

        assertThat(opened.tenant).isEqualTo(SignInCell.clinicA)
        assertThat(opened.account).isEqualTo("348213051230990500")
        assertThat(opened.instanceSession).isEqualTo("348213051230990600")
        assertThat(opened.madeAt).isEqualTo(now)
        assertThat(opened.recheckedAt).isEqualTo(now)
        assertThat(opened.endsAt).isEqualTo(now.plus(Duration.ofHours(12)))
        assertThat(opened.refreshToken).isEqualTo(refreshToken)
    }

    @Test
    fun `the browser can read nothing of what it carries`() {
        val carried = String(Base64.getUrlDecoder().decode(sealed), Charsets.ISO_8859_1)
        listOf(refreshToken, session.tenant.toString(), session.account, session.instanceSession, "tenant", "refreshToken").forEach {
            assertThat(sealed).doesNotContain(it)
            assertThat(carried).doesNotContain(it)
        }
        // The same session sealed again reads differently, so two cookies cannot be compared.
        assertThat(seal.seal(session, atA)).isNotEqualTo(sealed)
        assertThat(sealed).matches("[A-Za-z0-9_-]+").hasSizeLessThan(Seal.LONGEST_SEALED_CHARS)
        // Nor does a log read the refresh token.
        assertThat(session.toString()).doesNotContain(refreshToken).contains(session.account)
    }

    @Test
    fun `a cookie changed in any one character does not open`() {
        val letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        sealed.indices.forEach { at ->
            // The next letter, and the letter that differs in the lowest bit only.
            listOf(letters[(letters.indexOf(sealed[at]) + 1) % 64], letters[letters.indexOf(sealed[at]) xor 1]).forEach { other ->
                val changed = sealed.substring(0, at) + other + sealed.substring(at + 1)
                assertThat(refusal(seal.open(changed, ADDRESS_A, now))).describedAs("character %d", at).isEqualTo(Why.DOES_NOT_OPEN)
            }
        }
        // One bit anywhere in what the text stands for: the version, the nonce, the content, the signature.
        val bytes = Base64.getUrlDecoder().decode(sealed)
        bytes.indices.forEach { at ->
            val changed = bytes.copyOf().also { it[at] = (it[at].toInt() xor 0x80).toByte() }
            assertThat(refusal(seal.open(base64Url(changed), ADDRESS_A, now))).describedAs("byte %d", at).isEqualTo(Why.DOES_NOT_OPEN)
        }
    }

    @Test
    fun `a cookie cut short or made longer does not open`() {
        (0 until sealed.length).forEach { length ->
            assertThat(refusal(seal.open(sealed.take(length), ADDRESS_A, now))).describedAs("the first %d characters", length).isEqualTo(Why.DOES_NOT_OPEN)
        }
        (1 until sealed.length).forEach { from ->
            assertThat(refusal(seal.open(sealed.drop(from), ADDRESS_A, now))).describedAs("without the first %d characters", from).isEqualTo(Why.DOES_NOT_OPEN)
        }
        listOf("A", "AA", "AAAA", "=", "==", " ", "\n", sealed).forEach { more ->
            assertThat(refusal(seal.open(sealed + more, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
            assertThat(refusal(seal.open(more + sealed, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
        }
        // Cut on a byte, so that what is left is still written properly.
        val bytes = Base64.getUrlDecoder().decode(sealed)
        listOf(0, 1, 12, 13, 28, 29, bytes.size - 17, bytes.size - 16, bytes.size - 1).forEach { length ->
            assertThat(refusal(seal.open(base64Url(bytes.copyOf(length)), ADDRESS_A, now))).describedAs("the first %d bytes", length).isEqualTo(Why.DOES_NOT_OPEN)
        }
    }

    @Test
    fun `two keys are accepted, and a cookie sealed with a key that is no longer accepted does not open`() {
        val older = key
        val newer = newKey()
        val newest = newKey()

        // First every copy of the core accepts the new key as well, then they seal with it.
        val accepting = SessionSeal(Seal(SessionKeys.of(sealing = older, alsoAccepted = newer)))
        val changed = SessionSeal(Seal(SessionKeys.of(sealing = newer, alsoAccepted = older)))
        assertThat(open(accepting.open(sealed, ADDRESS_A, now)).account).isEqualTo(session.account)
        assertThat(open(changed.open(sealed, ADDRESS_A, now)).account).isEqualTo(session.account)
        val sealedWithNewer = changed.seal(session, atA)
        assertThat(open(accepting.open(sealedWithNewer, ADDRESS_A, now)).account).isEqualTo(session.account)
        // A core that knows the older key only cannot open what the newer one sealed.
        assertThat(refusal(seal.open(sealedWithNewer, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)

        // The older key is dropped, and later the next change begins.
        val dropped = SessionSeal(Seal(SessionKeys.of(sealing = newer)))
        val next = SessionSeal(Seal(SessionKeys.of(sealing = newest, alsoAccepted = newer)))
        listOf(dropped, next).forEach { later ->
            assertThat(refusal(later.open(sealed, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
            assertThat(open(later.open(sealedWithNewer, ADDRESS_A, now)).account).isEqualTo(session.account)
        }
        // A key that never was one of the core's.
        assertThat(refusal(SessionSeal(Seal(SessionKeys.of(newKey(), newKey()))).open(sealed, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
    }

    @Test
    fun `a session key is 32 bytes, the two differ, and neither shows`() {
        listOf(0, 16, 31, 33, 64).forEach { size ->
            assertThatThrownBy { SessionKeys.of(ByteArray(size)) }.describedAs("%d bytes", size).isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { SessionKeys.of(newKey(), ByteArray(size)) }.describedAs("%d bytes", size).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { SessionKeys.of(key, key.copyOf()) }.hasMessageContaining("the same key")

        val keys = SessionKeys.of(key, newKey())
        assertThat(keys.accepted("session")).hasSize(2)
        assertThat(keys.accepted("session").first().encoded).isEqualTo(keys.sealing("session").encoded)
        // Each purpose has a key of its own, derived from the session key and never the session key itself.
        assertThat(keys.sealing("session").encoded).isEqualTo(derivedByHand(key, "session")).isNotEqualTo(key)
        assertThat(keys.sealing("sign-in-under-way/1").encoded).isEqualTo(derivedByHand(key, "sign-in-under-way/1"))
            .isNotEqualTo(keys.sealing("session").encoded).isNotEqualTo(keys.sealing("sign-in-under-way/2").encoded)
        assertThat(keys.toString()).isEqualTo("SessionKeys(2 accepted)")
    }

    /** [session] in use until [until]: re-checked every 25 minutes, as a session in use is, and the last time at [until]. */
    private fun usedUntil(until: Instant): Session {
        var used = session
        var at = now
        while (at.isBefore(until)) {
            at = minOf(until, at.plus(Duration.ofMinutes(25)))
            used = used.rechecked(SignInCell.recheckOf(ADDRESS_A, used, at), "refresh-token-2", at)!!
        }
        return used
    }

    @Test
    fun `a session past its end does not open, however lately it was re-checked`() {
        val end = now.plus(Duration.ofHours(12))
        // In use to the last: re-checked ten minutes before the end.
        val used = usedUntil(end.minus(Duration.ofMinutes(10)))
        val cookie = seal.seal(used, atA)
        assertThat(used.endsAt).isEqualTo(end)
        assertThat(used.recheckedAt).isEqualTo(end.minus(Duration.ofMinutes(10)))

        assertThat(open(seal.open(cookie, ADDRESS_A, end.minusSeconds(1))).refreshToken).isEqualTo("refresh-token-2")
        assertThat(refusal(seal.open(cookie, ADDRESS_A, end))).isEqualTo(Why.OVER)
        assertThat(refusal(seal.open(cookie, ADDRESS_A, end.plusSeconds(1)))).isEqualTo(Why.OVER)
        assertThat(refusal(seal.open(cookie, ADDRESS_A, end.plus(Duration.ofDays(400))))).isEqualTo(Why.OVER)
    }

    @Test
    fun `a session that is over is not re-checked back to life`() {
        val end = now.plus(Duration.ofHours(12))
        val used = usedUntil(end.minus(Duration.ofMinutes(10)))
        // A token that passed the re-check a second before the end, and the answer arriving at the end.
        val inTime = SignInCell.recheckOf(ADDRESS_A, used, end.minusSeconds(1))
        assertThat(used.rechecked(inTime, "refresh-token-3", end.minusSeconds(1))!!.recheckedAt).isEqualTo(end.minusSeconds(1))
        // At its end and after it, there is no next session: an answer, not a failure.
        assertThat(used.rechecked(inTime, "refresh-token-3", end)).isNull()
        assertThat(used.rechecked(inTime, "refresh-token-3", end.plusSeconds(3600))).isNull()

        // Unused for thirty minutes: the same.
        val idle = now.plus(Session.IDLE)
        val early = SignInCell.recheckOf(ADDRESS_A, session, idle.minusSeconds(1))
        assertThat(session.rechecked(early, "refresh-token-2", idle.minusSeconds(1))).isNotNull()
        assertThat(session.rechecked(early, "refresh-token-2", idle)).isNull()
    }

    @Test
    fun `a session dated ahead of the clock does not open`() {
        // A copy of the core whose clock is ahead seals a session, and a copy with the right time
        // is given it. Its times would carry it past both of its limits.
        fun madeAhead(by: Duration): String {
            val ahead = now.plus(by)
            return seal.seal(Session.begin(SignInCell.signedInAt(ADDRESS_A, ahead), refreshToken, ahead), atA)
        }
        // A minute is allowed between clocks, and no more.
        open(seal.open(madeAhead(Duration.ofSeconds(60)), ADDRESS_A, now))
        assertThat(refusal(seal.open(madeAhead(Duration.ofSeconds(61)), ADDRESS_A, now))).isEqualTo(Why.DATED_AHEAD)

        // Made a day ahead: without the rule it would open now, and twenty hours on with no idle end.
        val aDayAhead = madeAhead(Duration.ofDays(1))
        assertThat(refusal(seal.open(aDayAhead, ADDRESS_A, now))).isEqualTo(Why.DATED_AHEAD)
        assertThat(refusal(seal.open(aDayAhead, ADDRESS_A, now.plus(Duration.ofHours(20))))).isEqualTo(Why.DATED_AHEAD)
        open(seal.open(aDayAhead, ADDRESS_A, now.plus(Duration.ofDays(1))))
        assertThat(refusal(seal.open(madeAhead(Duration.ofDays(3650)), ADDRESS_A, now))).isEqualTo(Why.DATED_AHEAD)

        // Made at the right time and re-checked ahead of the clock, which only a key holder can write.
        val made = now.epochSecond
        fun recheckedAhead(by: Long) = sealedByHand(
            key, "session", ADDRESS_A,
            json.writeValueAsBytes(
                mapOf(
                    "tenant" to SignInCell.clinicA.toString(), "account" to "348213051230990500", "instanceSession" to "348213051230990600",
                    "made" to made, "rechecked" to made + by, "ends" to made + 12 * 3600, "refreshToken" to refreshToken,
                ),
            ),
        )
        open(seal.open(recheckedAhead(60), ADDRESS_A, now))
        assertThat(refusal(seal.open(recheckedAhead(61), ADDRESS_A, now))).isEqualTo(Why.DATED_AHEAD)
        assertThat(refusal(seal.open(recheckedAhead(11 * 3600), ADDRESS_A, now))).isEqualTo(Why.DATED_AHEAD)
    }

    @Test
    fun `a re-check on a copy whose clock is behind never moves the last re-check back`() {
        // Signed in on one copy, re-checked half a minute "earlier" on another, within what clocks may differ.
        val behind = now.minusSeconds(30)
        val used = session.rechecked(SignInCell.recheckOf(ADDRESS_A, session, behind), "refresh-token-2", behind)!!

        assertThat(used.recheckedAt).isEqualTo(session.recheckedAt)
        assertThat(used.refreshToken).isEqualTo("refresh-token-2")
        open(seal.open(seal.seal(used, atA), ADDRESS_A, behind))
    }

    @Test
    fun `a session that has gone thirty minutes without a re-check is over`() {
        val idle = now.plus(Duration.ofMinutes(30))
        assertThat(session.over).isEqualTo(idle)

        open(seal.open(sealed, ADDRESS_A, idle.minusSeconds(1)))
        assertThat(refusal(seal.open(sealed, ADDRESS_A, idle))).isEqualTo(Why.OVER)
        assertThat(refusal(seal.open(sealed, ADDRESS_A, idle.plusSeconds(3600)))).isEqualTo(Why.OVER)

        // A re-check gives it thirty minutes more, and never moves its end.
        val recheckedAt = now.plus(Duration.ofMinutes(25))
        val used = session.rechecked(SignInCell.recheckOf(ADDRESS_A, session, recheckedAt), "refresh-token-2", recheckedAt)!!
        assertThat(used.madeAt).isEqualTo(now)
        assertThat(used.recheckedAt).isEqualTo(recheckedAt)
        assertThat(used.endsAt).isEqualTo(session.endsAt)
        assertThat(used.over).isEqualTo(now.plus(Duration.ofMinutes(55)))
        assertThat(open(seal.open(seal.seal(used, atA), ADDRESS_A, idle.plusSeconds(600))).recheckedAt).isEqualTo(recheckedAt)
    }

    @Test
    fun `a session is made and re-checked only from a token that passed the check for it`() {
        val made = Session.begin(SignInCell.signedInAt(ADDRESS_B, now.plusMillis(750)), refreshToken, now.plusMillis(750))
        assertThat(made.tenant).isEqualTo(SignInCell.clinicB)
        // Whole seconds, as the cookie writes them.
        assertThat(made.madeAt).isEqualTo(now)
        assertThat(made.endsAt).isEqualTo(now.plus(Session.LONGEST))
        assertThat(Session.LONGEST).isEqualTo(Duration.ofHours(12))
        assertThat(Session.IDLE).isEqualTo(Duration.ofMinutes(30))

        // A token that passed the re-check of another session: of another tenant, of another account,
        // of another session of the instance. Each of them is a true re-check, and none is this session's.
        val later = now.plusSeconds(300)
        fun recheckOfAnother(address: String, account: String = session.account, instanceSession: String = session.instanceSession): CheckedToken {
            val another = Session.begin(SignInCell.signedInAt(address, now, account, instanceSession), refreshToken, now)
            return SignInCell.recheckOf(address, another, later)
        }
        listOf(
            recheckOfAnother(ADDRESS_B),
            recheckOfAnother(ADDRESS_A, account = "348213051230990501"),
            recheckOfAnother(ADDRESS_A, instanceSession = "348213051230990601"),
        ).forEach { other ->
            assertThatThrownBy { session.rechecked(other, "refresh-token-2", later) }.describedAs("%s", other).hasMessage("The token is not for this session")
        }
        val recheck = SignInCell.recheckOf(ADDRESS_A, session, later)
        assertThat(session.rechecked(recheck, "refresh-token-2", later)!!.refreshToken).isEqualTo("refresh-token-2")

        // A token says which check it passed. A session begins with the token of a sign-in and goes
        // on with the token of a re-check, and neither stands in for the other.
        val signIn = SignInCell.signedInAt(ADDRESS_A, later)
        assertThat(signIn.passed).isEqualTo(CheckedToken.Check.CALLBACK)
        assertThat(recheck.passed).isEqualTo(CheckedToken.Check.RECHECK)
        assertThatThrownBy { session.rechecked(signIn, "refresh-token-2", later) }.hasMessage("Not the token of a re-check")
        assertThatThrownBy { Session.begin(recheck, refreshToken, later) }.hasMessage("Not the token of a new sign-in")
        // A refresh token that is none, and one that would not fit.
        listOf("", "r".repeat(2001)).forEach { token ->
            assertThatThrownBy { Session.begin(SignInCell.signedInAt(ADDRESS_A, now), token, now) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `a cookie opens at no address but the one it was sealed for`() {
        val elsewhere = listOf(
            ADDRESS_B, ADDRESS_HOSPITAL,
            // Not even at the same tenant's other address, nor at its sign-in address.
            OWN_ADDRESS_A, "clinic-a.login.nitasi.test",
            "clinic-a.nitasi.tes", "clinic-a.nitasi.testt", "xclinic-a.nitasi.test", "a.nitasi.test", "nitasi.test", "Clinic-A.nitasi.test", "$ADDRESS_A.", "$ADDRESS_A:443",
        )
        elsewhere.forEach { address ->
            assertThat(refusal(seal.open(sealed, address, now))).describedAs(address).isEqualTo(Why.DOES_NOT_OPEN)
        }
        // And one sealed at the tenant's other address opens there, and not at this one.
        val atOwnAddress = seal.seal(session, SignInCell.instanceOf(OWN_ADDRESS_A))
        assertThat(open(seal.open(atOwnAddress, OWN_ADDRESS_A, now)).tenant).isEqualTo(SignInCell.clinicA)
        assertThat(refusal(seal.open(atOwnAddress, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
    }

    @Test
    fun `a session is sealed only for an address of its own tenant`() {
        listOf(ADDRESS_B, ADDRESS_HOSPITAL).forEach { address ->
            assertThatThrownBy { seal.seal(session, SignInCell.instanceOf(address)) }
                .describedAs(address)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("A session is sealed only for an address of its own tenant")
        }
        val ofClinicB = Session.begin(SignInCell.signedInAt(ADDRESS_B, now), refreshToken, now)
        assertThatThrownBy { seal.seal(ofClinicB, atA) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(open(seal.open(seal.seal(ofClinicB, SignInCell.instanceOf(ADDRESS_B)), ADDRESS_B, now)).tenant).isEqualTo(SignInCell.clinicB)
    }

    @Test
    fun `what a seal held cannot be changed once it has been opened`() {
        val opened = plain.open(Seal.Purpose.SESSION, ADDRESS_A, sealed)!!
        assertThat(Session.read(opened)!!.tenant).isEqualTo(SignInCell.clinicA)

        // Whoever is handed the content writes over it with a session of clinic B.
        val forB = Session.begin(SignInCell.signedInAt(ADDRESS_B, now), "r", now).write()
        val handed = opened.content
        handed.fill(' '.code.toByte())
        forB.copyInto(handed)
        assertThat(Session.read(plain.open(Seal.Purpose.SESSION, ADDRESS_A, sealed)!!)!!.tenant).isEqualTo(SignInCell.clinicA)

        // What is read from the opened seal afterwards is still what was sealed.
        assertThat(opened.content).isEqualTo(session.write()).isNotSameAs(handed)
        assertThat(Session.read(opened)!!.tenant).isEqualTo(SignInCell.clinicA)
    }

    @Test
    fun `a token that passed its check keeps a session going while it lasts, and not later`() {
        // The token of a sign-in at nine ends five minutes later; clocks may differ by a minute.
        val signIn = SignInCell.signedInAt(ADDRESS_A, now)
        assertThat(signIn.expiresAt).isEqualTo(now.plusSeconds(300))
        assertThat(Session.begin(signIn, refreshToken, now.plusSeconds(359)).madeAt).isEqualTo(now.plusSeconds(359))
        listOf(now.plusSeconds(360), now.plus(Duration.ofHours(6))).forEach { later ->
            assertThatThrownBy { Session.begin(signIn, refreshToken, later) }.describedAs("%s", later).hasMessage("The token of the sign-in has ended")
        }

        // The re-check at 09:05 brings a token that ends at 09:10. It keeps the session going then,
        // and is no answer of the instance at 09:30, at 09:55 or at 10:20.
        val at0905 = now.plusSeconds(300)
        val checked = SignInCell.recheckOf(ADDRESS_A, session, at0905)
        assertThat(checked.expiresAt).isEqualTo(at0905.plusSeconds(300))
        val used = session.rechecked(checked, "refresh-token-2", at0905)!!
        assertThat(used.rechecked(checked, "refresh-token-2", at0905.plusSeconds(359))).isNotNull()
        assertThat(used.rechecked(checked, "refresh-token-2", at0905.plusSeconds(360))).isNull()
        listOf(25L, 50L, 75L).forEach { minutes ->
            val later = at0905.plus(Duration.ofMinutes(minutes))
            assertThat(used.isOver(later)).describedAs("the session over at %s", later).isEqualTo(minutes > 25)
            assertThat(used.rechecked(checked, "refresh-token-2", later)).describedAs("re-checked at %s", later).isNull()
        }
    }

    @Test
    fun `a sign-in under way is sealed with the key of the hour, and opens in that hour and the next only`() {
        val hour = Instant.parse("2026-12-08T10:00:00Z")
        fun at(instant: Instant) = Seal(SessionKeys.of(key), clock = Clock.fixed(instant, ZoneOffset.UTC))
        val underWay = at(hour.plusSeconds(3590)).sealUnderWay(ByteArray(40), ADDRESS_A)

        assertThat(at(hour).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, underWay)).isNotNull()
        assertThat(at(hour.plusSeconds(3600 + 600)).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, underWay)).describedAs("in the next hour").isNotNull()
        assertThat(at(hour.plusSeconds(7200)).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, underWay)).describedAs("two hours on").isNull()
        assertThat(at(hour.minusSeconds(1)).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, underWay)).describedAs("the hour before").isNull()

        // The key of the hour is derived from the session key, and is not the key that seals sessions.
        val label = "sign-in-under-way/" + hour.epochSecond / 3600
        val byHand = sealedByHand(key, "sign-in-under-way", ADDRESS_A, byteArrayOf(7), keyLabel = label)
        assertThat(at(hour).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, byHand)!!.content).containsExactly(7)
        val withTheSessionsKey = sealedByHand(key, "sign-in-under-way", ADDRESS_A, byteArrayOf(7), keyLabel = "session")
        assertThat(at(hour).open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, withTheSessionsKey)).isNull()
    }

    @Test
    fun `one kind of sealed text does not open as another`() {
        // The other kind may hold any bytes, even ones written exactly like a session.
        val underWay = plain.sealUnderWay(session.write(), ADDRESS_A)

        assertThat(refusal(seal.open(underWay, ADDRESS_A, now))).isEqualTo(Why.DOES_NOT_OPEN)
        assertThat(plain.open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, sealed)).isNull()
        assertThat(plain.open(Seal.Purpose.SESSION, ADDRESS_A, underWay)).isNull()

        val openedUnderWay = plain.open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, underWay)!!
        assertThat(openedUnderWay.purpose).isEqualTo(Seal.Purpose.SIGN_IN_UNDER_WAY)
        assertThat(openedUnderWay.content).isEqualTo(session.write())
        val openedSession = plain.open(Seal.Purpose.SESSION, ADDRESS_A, sealed)!!
        assertThat(openedSession.purpose).isEqualTo(Seal.Purpose.SESSION)
        assertThat(openedSession.content).isEqualTo(session.write())
    }

    @Test
    fun `a session is read only out of what was sealed as a session`() {
        // The bytes are a session's, to the letter. They were sealed as something else, where
        // anything may be sealed, so they are not read as a session.
        val underWay = plain.open(Seal.Purpose.SIGN_IN_UNDER_WAY, ADDRESS_A, plain.sealUnderWay(session.write(), ADDRESS_A))!!
        assertThat(Session.read(underWay)).isNull()

        val asSession = plain.open(Seal.Purpose.SESSION, ADDRESS_A, sealed)!!
        assertThat(Session.read(asSession)!!.account).isEqualTo(session.account)
    }

    @Test
    fun `what would not fit in a cookie is not sealed`() {
        // A browser would drop the cookie or cut it. A session is some 700 characters, sealed.
        assertThat(sealed.length).isLessThan(1000)
        plain.sealUnderWay(ByteArray(2000), ADDRESS_A)
        assertThatThrownBy { plain.sealUnderWay(ByteArray(3000), ADDRESS_A) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("does not fit in a cookie")
    }

    @Test
    fun `what opens but is not a session as the core writes one is refused`() {
        // Only a holder of a session key can make these. They show that the opening itself keeps the
        // rules of a session, and trusts no one to have kept them when sealing.
        val made = now.epochSecond
        val good = mapOf<String, Any?>(
            "tenant" to SignInCell.clinicA.toString(), "account" to "348213051230990500", "instanceSession" to "348213051230990600",
            "made" to made, "rechecked" to made, "ends" to made + 12 * 3600, "refreshToken" to refreshToken,
        )
        fun sealedText(content: String) = sealedByHand(key, "session", ADDRESS_A, content.toByteArray())
        fun sealedMap(vararg changes: Pair<String, Any?>) = sealedText(json.writeValueAsString((good + changes).filterValues { it != null }))

        assertThat(open(seal.open(sealedMap(), ADDRESS_A, now)).refreshToken).isEqualTo(refreshToken)

        val notSessions = good.keys.map { sealedMap(it to null) } + listOf(
            sealedMap("role" to "administrator"),
            // Longer than a shift, by a second and by years.
            sealedMap("ends" to made + 12 * 3600 + 1),
            sealedMap("ends" to made + 10L * 365 * 86_400),
            // Times that no session has.
            sealedMap("rechecked" to made - 1),
            sealedMap("rechecked" to made + 12 * 3600),
            sealedMap("ends" to made),
            sealedMap("made" to made.toString()),
            sealedMap("made" to made + 0.5),
            sealedMap("ends" to -1),
            // Not a tenant's ID: a UUID of another kind, another way of writing one, no UUID at all.
            sealedMap("tenant" to "7f1e6b1c-2d3a-4c5b-8a9d-0e1f2a3b4c5d"),
            sealedMap("tenant" to SignInCell.clinicA.toString().uppercase() + " "),
            sealedMap("tenant" to "clinic-a"),
            sealedMap("tenant" to listOf(SignInCell.clinicA.toString(), SignInCell.clinicB.toString())),
            sealedMap("account" to ""),
            sealedMap("account" to 348213051230990500),
            sealedMap("account" to "a".repeat(201)),
            sealedMap("instanceSession" to ""),
            sealedMap("refreshToken" to ""),
            sealedText(""), sealedText("[]"), sealedText("null"), sealedText("{}"),
            sealedText(json.writeValueAsString(good) + json.writeValueAsString(good)),
            // A name written twice.
            sealedText(json.writeValueAsString(good).dropLast(1) + ""","tenant":"${SignInCell.clinicB}"}"""),
            // The same session in an encoding other than UTF-8.
            sealedByHand(key, "session", ADDRESS_A, json.writeValueAsString(good).toByteArray(Charsets.UTF_16BE)),
            sealedByHand(key, "session", ADDRESS_A, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + json.writeValueAsBytes(good)),
        )
        notSessions.forEachIndexed { number, cookie ->
            assertThat(refusal(seal.open(cookie, ADDRESS_A, now))).describedAs("cookie %d", number).isEqualTo(Why.NOT_A_SESSION)
        }
    }

    @Test
    fun `the cookie belongs to its one address, and no script and no other site gets it`() {
        val cookie = SessionCookie(secure = true)
        assertThat(cookie.name).isEqualTo("__Host-nitasi-session")
        assertThat(cookie.giving(sealed, Duration.ofMinutes(30))).isEqualTo("__Host-nitasi-session=$sealed; Max-Age=1800; Path=/; HttpOnly; SameSite=Strict; Secure")
        assertThat(cookie.takingAway()).isEqualTo("__Host-nitasi-session=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict; Secure")
        assertThat(cookie.giving(sealed, Duration.ofSeconds(-5))).contains("; Max-Age=0; ")
        // Never a domain: with one, a browser would send clinic A's cookie to clinic B's address.
        listOf(cookie.giving(sealed, Duration.ofHours(12)), cookie.takingAway()).forEach { assertThat(it.lowercase()).doesNotContain("domain") }
        // Only a sealed text goes into the header, so nothing can add to it.
        listOf("", "a b", "a;b", "a; Domain=nitasi.test", "a\r\nSet-Cookie: x=y", "a=b", "é").forEach { value ->
            assertThatThrownBy { cookie.giving(value, Duration.ofMinutes(30)) }.describedAs(value).isInstanceOf(IllegalArgumentException::class.java)
        }

        // Where the tenants' addresses are plain HTTP, which is a developer machine and the pipeline only.
        val local = SessionCookie(secure = false)
        assertThat(local.name).isEqualTo("nitasi-session")
        assertThat(local.giving(sealed, Duration.ofMinutes(30))).isEqualTo("nitasi-session=$sealed; Max-Age=1800; Path=/; HttpOnly; SameSite=Strict")
    }

    private val cookie = SessionCookie(secure = true)

    private fun request(host: String, vararg cookies: Cookie) = MockHttpServletRequest("GET", "/api/x").apply {
        serverName = host
        if (cookies.isNotEmpty()) setCookies(*cookies)
    }

    private fun reader(at: Instant = now) = SessionOfRequest(seal, cookie, Clock.fixed(at, ZoneOffset.UTC))

    @Test
    fun `a request's session is read from its one session cookie, for its own address`() {
        val ours = Cookie(cookie.name, sealed)

        assertThat(reader().read(request(ADDRESS_A))).isEqualTo(OpenedSession.None)
        assertThat(reader().read(request(ADDRESS_A, Cookie("theme", "dark"), Cookie("nitasi-session", sealed), Cookie("__host-nitasi-session", sealed)))).isEqualTo(OpenedSession.None)
        assertThat(open(reader().read(request(ADDRESS_A, Cookie("theme", "dark"), ours))).tenant).isEqualTo(SignInCell.clinicA)
        // The address as `TenantFromAddress` reads it: case and a final dot do not matter.
        assertThat(open(reader().read(request("Clinic-A.Nitasi.TEST.", ours))).tenant).isEqualTo(SignInCell.clinicA)

        // Two session cookies: nothing says which one the browser means, even if one is good.
        assertThat(refusal(reader().read(request(ADDRESS_A, ours, Cookie(cookie.name, sealed))))).isEqualTo(Why.SEVERAL)
        assertThat(refusal(reader().read(request(ADDRESS_A, Cookie(cookie.name, "x"), ours)))).isEqualTo(Why.SEVERAL)

        assertThat(refusal(reader().read(request(ADDRESS_A, Cookie(cookie.name, ""))))).isEqualTo(Why.DOES_NOT_OPEN)
        assertThat(refusal(reader().read(request(ADDRESS_A, Cookie(cookie.name, "x"))))).isEqualTo(Why.DOES_NOT_OPEN)
        listOf(ADDRESS_B, ADDRESS_HOSPITAL, OWN_ADDRESS_A, "localhost", "127.0.0.1").forEach { host ->
            assertThat(refusal(reader().read(request(host, ours)))).describedAs(host).isEqualTo(Why.DOES_NOT_OPEN)
        }
        // The time is the core's own.
        assertThat(refusal(reader(now.plus(Session.IDLE)).read(request(ADDRESS_A, ours)))).isEqualTo(Why.OVER)

        // Nothing else in a request names the address.
        val elsewhere = request(ADDRESS_B, ours).apply {
            addHeader("X-Forwarded-Host", ADDRESS_A)
            addHeader("Forwarded", "host=$ADDRESS_A")
            addParameter("host", ADDRESS_A)
        }
        assertThat(refusal(reader().read(elsewhere))).isEqualTo(Why.DOES_NOT_OPEN)
    }

    /**
     * How step 5 will put the cookie behind `SignInCheck`, without the re-check: only to show here
     * what `TenantFromAddress` answers. It is not the real one.
     */
    private fun signInCheck(reader: SessionOfRequest) = SignInCheck { request, _ ->
        when (val opened = reader.read(request)) {
            OpenedSession.None -> SignIn.None
            is OpenedSession.Refused -> SignIn.Invalid
            is OpenedSession.Open -> SignIn.Valid(opened.session.tenant, AccountId(opened.session.account))
        }
    }

    private class Answer(val status: Int, val body: String, val boundDuring: TenantId?)

    private fun through(host: String, sealedCookie: String?): Answer {
        var bound: TenantId? = null
        val request = if (sealedCookie == null) request(host) else request(host, Cookie(cookie.name, sealedCookie))
        val response = MockHttpServletResponse()
        TenantFromAddress({ SignInCell.catalogue }, signInCheck(reader()), NoPathsBeforeSignIn, SignInCell.origin).doFilter(request, response, FilterChain { _, _ -> bound = CurrentTenant.orNull() })
        return Answer(response.status, response.contentAsString, bound)
    }

    @Test
    fun `clinic A's cookie is refused at clinic B's address and at the hospital's`() {
        val atHome = through(ADDRESS_A, sealed)
        assertThat(atHome.status).isEqualTo(200)
        assertThat(atHome.boundDuring).isEqualTo(SignInCell.clinicA)

        listOf(ADDRESS_B, ADDRESS_HOSPITAL, OWN_ADDRESS_A).forEach { host ->
            val answer = through(host, sealed)
            assertThat(answer.status).describedAs(host).isEqualTo(401)
            assertThat(answer.body).isEqualTo("""{"error":"sign_in_required"}""")
            assertThat(answer.boundDuring).isNull()
        }
        assertThat(through(ADDRESS_A, null).status).isEqualTo(401)
        assertThat(CurrentTenant.isBound).isFalse()
    }

    @Test
    fun `a cookie that a holder of the session key sealed for another tenant's address is still refused there`() {
        // Known limit 3: whoever holds the session key can seal clinic A's session for clinic B's
        // address. The seal opens; the second line, in `TenantFromAddress`, refuses it.
        val forged = sealedByHand(key, "session", ADDRESS_B, session.write())
        assertThat(open(seal.open(forged, ADDRESS_B, now)).tenant).isEqualTo(SignInCell.clinicA)

        val answer = through(ADDRESS_B, forged)

        assertThat(answer.status).isEqualTo(403)
        assertThat(answer.body).isEqualTo("""{"error":"wrong_tenant"}""")
        assertThat(answer.boundDuring).isNull()
    }
}
