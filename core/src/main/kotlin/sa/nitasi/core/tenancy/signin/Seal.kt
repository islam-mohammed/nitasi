package sa.nitasi.core.tenancy.signin

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KDF
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.HKDFParameterSpec

/**
 * The core's session keys (docs/sign-in.md, "The check of a sign-in"). One seals. Two are accepted
 * at any time, so the key can be changed without signing everyone out: every copy of the core is
 * first told to accept the new key as well, then to seal with it and still accept the old one, and
 * a shift later the old one is dropped.
 *
 * Nothing is sealed with a session key itself. Each kind of sealed text has a key of its own,
 * derived from it with HKDF (RFC 5869), so that one kind never uses up another's share of what a key
 * may seal ([Seal]). Whoever holds a session key could still seal a session that names any tenant
 * (known limit 3). The keys come from the secrets store, are held by the core alone, and never
 * appear in a log or a message.
 */
internal class SessionKeys private constructor(private val keys: List<ByteArray>) {

    /** The key that seals what is [label]: derived from the first session key. */
    fun sealing(label: String): SecretKey = derive(keys.first(), label)

    /** The keys that open what is [label]: derived from each session key that is accepted, the sealing one first. */
    fun accepted(label: String): List<SecretKey> = keys.map { derive(it, label) }

    override fun toString() = "SessionKeys(${keys.size} accepted)"

    companion object {

        /** AES-256. */
        const val KEY_BYTES = 32

        /** Each key is [KEY_BYTES] random bytes. The arrays are copied, so the caller may clear its own. */
        fun of(sealing: ByteArray, alsoAccepted: ByteArray? = null): SessionKeys {
            require(sealing.size == KEY_BYTES && (alsoAccepted == null || alsoAccepted.size == KEY_BYTES)) { "A session key is $KEY_BYTES bytes" }
            require(alsoAccepted == null || !MessageDigest.isEqual(sealing, alsoAccepted)) { "The two session keys are the same key" }
            return SessionKeys(listOfNotNull(sealing.copyOf(), alsoAccepted?.copyOf()))
        }

        /**
         * The keys as the settings hold them: each [KEY_BYTES] random bytes written in base64, the
         * sealing one and, while the key is being changed, the other one. The message names the
         * setting, never its value.
         */
        fun parse(sealing: String, sealingSetting: String, alsoAccepted: String?, alsoAcceptedSetting: String): SessionKeys {
            fun bytes(text: String, setting: String): ByteArray {
                val decoded = try {
                    Base64.getDecoder().decode(text.trim())
                } catch (_: IllegalArgumentException) {
                    throw IllegalArgumentException("$setting is not written in base64")
                }
                require(decoded.size == KEY_BYTES) { "$setting must be $KEY_BYTES random bytes in base64 (openssl rand -base64 $KEY_BYTES)" }
                return decoded
            }
            val also = alsoAccepted?.takeIf { it.isNotBlank() }?.let { bytes(it, alsoAcceptedSetting) }
            return of(bytes(sealing, sealingSetting), also)
        }

        /** What every derivation is salted with: the same for every key, as RFC 5869 allows. */
        private val SALT = "nitasi session keys v1".toByteArray(Charsets.UTF_8)

        /** The AES-256 key for [label] under [key]. No two labels give the same key. */
        private fun derive(key: ByteArray, label: String): SecretKey =
            KDF.getInstance("HKDF-SHA256").deriveKey(
                "AES",
                HKDFParameterSpec.ofExtract().addIKM(key).addSalt(SALT).thenExpand("nitasi seal key\n$label".toByteArray(Charsets.UTF_8), KEY_BYTES),
            )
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
 * 800-38D). Each purpose has a key of its own, derived from the session key ([SessionKeys]):
 *
 * - A session is sealed again every five minutes of use, so 5,000 staff at work around the clock
 *   reach that in about eight years. The session key is changed far more often than that.
 * - The cookie of a sign-in under way is sealed as often as anyone asks for a sign-in, a stranger
 *   too. Its key changes every hour by itself ([HOUR]), so it would take more than a million
 *   requests a second to reach the limit, and those seals never count against the sessions' key.
 */
internal class Seal(private val keys: SessionKeys, private val random: SecureRandom = SecureRandom(), private val clock: Clock = Clock.systemUTC()) {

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
        cipher.init(Cipher.ENCRYPT_MODE, keys.sealing(labelsOf(purpose).first()), GCMParameterSpec(TAG_BITS, nonce))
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
        for (key in labelsOf(purpose).flatMap(keys::accepted)) {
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
     * The labels of the keys of [purpose], the one that seals now first. A session's key stays the
     * same. The key of a sign-in under way is the key of the hour: what was sealed in the hour
     * before still opens, which covers the few minutes that a sign-in takes, and nothing older.
     */
    private fun labelsOf(purpose: Purpose): List<String> = when (purpose) {
        Purpose.SESSION -> listOf(purpose.label)
        Purpose.SIGN_IN_UNDER_WAY -> {
            val hour = Math.floorDiv(clock.instant().epochSecond, HOUR.seconds)
            listOf("${purpose.label}/$hour", "${purpose.label}/${hour - 1}")
        }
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

        /** How long one key of the sign-ins under way seals. */
        val HOUR: Duration = Duration.ofHours(1)
    }
}
