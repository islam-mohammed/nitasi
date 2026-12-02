package sa.nitasi.core.tenancy.signin

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The core's session keys (docs/sign-in.md, "The check of a sign-in"). One seals. Two are accepted
 * at any time, so the key can be changed without signing everyone out: every copy of the core is
 * first told to accept the new key as well, then to seal with it and still accept the old one, and
 * a shift later the old one is dropped.
 *
 * Whoever holds a key here could seal a session that names any tenant (known limit 3). The keys
 * come from the secrets store, are held by the core alone, and never appear in a log or a message.
 */
internal class SessionKeys private constructor(
    /** The key that every new cookie is sealed with. */
    val sealing: SecretKey,
    /** The keys that open a cookie: [sealing], and the other one if there is one. */
    val accepted: List<SecretKey>,
) {
    override fun toString() = "SessionKeys(${accepted.size} accepted)"

    companion object {

        /** AES-256. */
        const val KEY_BYTES = 32

        /** Each key is [KEY_BYTES] random bytes. The arrays are copied, so the caller may clear its own. */
        fun of(sealing: ByteArray, alsoAccepted: ByteArray? = null): SessionKeys {
            require(sealing.size == KEY_BYTES && (alsoAccepted == null || alsoAccepted.size == KEY_BYTES)) { "A session key is $KEY_BYTES bytes" }
            require(alsoAccepted == null || !MessageDigest.isEqual(sealing, alsoAccepted)) { "The two session keys are the same key" }
            val first = SecretKeySpec(sealing, "AES")
            return SessionKeys(first, listOfNotNull(first, alsoAccepted?.let { SecretKeySpec(it, "AES") }))
        }
    }
}

/**
 * Sealing: what the core gives a browser to carry so that the browser can neither read nor change
 * it (docs/sign-in.md, "Terms"). The content is encrypted and signed in one step with AES-256 in
 * GCM mode, the JDK's own, under a fresh random nonce for each seal.
 *
 * A seal is bound to what it is for and to the one web address it was made at. Both are signed
 * with the content without being part of it, so a cookie carried to another address, or one kind
 * of cookie sent as another, does not open. Altered, cut short, sealed with a key that is no
 * longer accepted, or made for another address: they all fail the same way, and [open] does not
 * say which.
 *
 * How far it goes: with random nonces, one key should seal no more than 2^32 cookies (NIST SP
 * 800-38D). A session is sealed again every five minutes of use, so 5,000 staff at work around the
 * clock reach that in about eight years. The session key is changed far more often than that.
 * Step 5 also seals a cookie for each sign-in that someone starts, with the same key and as often
 * as a stranger asks; it must limit that rate or give that purpose a key of its own.
 */
internal class Seal(private val keys: SessionKeys, private val random: SecureRandom = SecureRandom()) {

    /** What a sealed text is for. One kind never opens as another. */
    enum class Purpose(val label: String) {
        /** The session of a person who has signed in. */
        SESSION("session"),

        /** What the core needs to check the answer of a sign-in that is under way (step 5). */
        SIGN_IN_UNDER_WAY("sign-in-under-way"),
    }

    /**
     * What a sealed text held, once it has opened, with what it was sealed for. There is one way
     * to get one, [open]: whoever holds one knows that a key of the seal that opened it sealed
     * this content for this purpose. A [Session] is read from nothing else.
     *
     * That is a key of that seal, which is the core's only if the seal is the core's: code that
     * makes a seal with a key of its own can open what it sealed by hand. No type closes that
     * inside one module; it has to be written on purpose.
     */
    class Opened private constructor(val purpose: Purpose, private val held: ByteArray) {

        /** What the seal held. A copy each time, so nothing done to it changes what is read from this later. */
        val content: ByteArray get() = held.copyOf()

        companion object {
            /** The opening itself. It is here, and not in [Seal], so that nothing else can make an [Opened]. */
            fun of(seal: Seal, purpose: Purpose, address: String, sealed: String): Opened? =
                seal.contentOf(purpose, address, sealed)?.let { Opened(purpose, it) }
        }
    }

    /**
     * [session], sealed for the address that was signed in [at]. Nothing but a [Session] is ever
     * sealed as one, so what opens as a session was a session; and it is sealed only for an
     * address that the catalogue leads from to the session's own tenant, never for any text.
     */
    fun seal(session: Session, at: InstanceOfAddress): String {
        require(session.tenant == at.tenant) { "A session is sealed only for an address of its own tenant" }
        return seal(Purpose.SESSION, at.address, session.write())
    }

    /** [content], which is what the core keeps while a sign-in is under way (step 5), sealed at [address]. */
    fun sealUnderWay(content: ByteArray, address: String): String = seal(Purpose.SIGN_IN_UNDER_WAY, address, content)

    /** What was sealed into [sealed] for [purpose] at [address], or null if it does not open there. */
    fun open(purpose: Purpose, address: String, sealed: String): Opened? = Opened.of(this, purpose, address, sealed)

    /** [content], sealed for [purpose] at [address], as text that fits in a cookie. */
    private fun seal(purpose: Purpose, address: String, content: ByteArray): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, keys.sealing, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(binding(purpose, address))
        val sealed = Base64Url.encode(byteArrayOf(VERSION) + nonce + cipher.doFinal(content))
        // A browser drops a cookie that is too long, or cuts it. Better to fail here, where it shows.
        check(sealed.length <= LONGEST_SEALED_CHARS) { "What was to be sealed for $purpose does not fit in a cookie" }
        return sealed
    }

    /** The content that was sealed into [sealed] for [purpose] at [address], or null if it does not open there. */
    private fun contentOf(purpose: Purpose, address: String, sealed: String): ByteArray? {
        val bytes = Base64Url.decode(sealed) ?: return null
        if (bytes.size < 1 + NONCE_BYTES + TAG_BITS / 8 || bytes[0] != VERSION) return null
        val binding = binding(purpose, address)
        for (key in keys.accepted) {
            try {
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 1, NONCE_BYTES))
                cipher.updateAAD(binding)
                return cipher.doFinal(bytes, 1 + NONCE_BYTES, bytes.size - 1 - NONCE_BYTES)
            } catch (_: AEADBadTagException) {
                // Not sealed with this key, for this purpose, at this address; or changed since.
            }
        }
        return null
    }

    /**
     * What every seal is signed together with. No purpose holds a line break and the address comes
     * last, so no two pairs of purpose and address are ever written alike.
     */
    private fun binding(purpose: Purpose, address: String): ByteArray =
        "nitasi sealed v$VERSION\n${purpose.label}\n$address".toByteArray(Charsets.UTF_8)

    companion object {
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val VERSION: Byte = 1
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128

        /** A browser keeps about 4096 bytes for a cookie's name and value together. */
        const val LONGEST_SEALED_CHARS = 3800
    }
}
