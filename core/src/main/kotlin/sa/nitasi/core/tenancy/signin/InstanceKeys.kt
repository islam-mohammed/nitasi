package sa.nitasi.core.tenancy.signin

import tools.jackson.databind.JsonNode
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec

/**
 * The keys with which one instance signs its tokens, as that instance's own key list gave them
 * (docs/sign-in.md, "The check of a sign-in"). A key list always says which instance it was read
 * from, and the check uses it only for an address that signs in at that instance: a key of another
 * instance does not count, even one that Nitasi also runs.
 *
 * Fetching the list is step 5. It is asked for at the instance of the address, never at an address
 * that a token names.
 */
internal class InstanceKeys private constructor(
    /** The instance that gave this list, as it names itself in its tokens ([InstanceOfAddress.issuer]). */
    val issuer: String,
    private val keys: Map<String, RSAPublicKey>,
) {
    /** The key that the instance lists under [id], or null if it lists none. */
    fun key(id: String): RSAPublicKey? = keys[id]

    val ids: Set<String> get() = keys.keys

    override fun toString() = "the keys $ids of $issuer"

    companion object {

        /** A key list is a few hundred bytes for each key. */
        const val LARGEST_DOCUMENT_BYTES = 64 * 1024

        /** A shorter RSA key can be broken. Zitadel makes keys of 2048 bits. */
        const val SHORTEST_KEY_BITS = 2048

        /** A longer key only costs time for each check. */
        const val LONGEST_KEY_BITS = 8192

        /** The smallest public exponent that NIST allows (SP 800-56B), and the one in general use. */
        private val SMALLEST_EXPONENT: BigInteger = BigInteger.valueOf(65537)

        /**
         * Reads the key list ([document], a JSON Web Key Set) that the instance of [instance]
         * answered.
         *
         * Only a key that can sign a token the core accepts is kept: an RSA key of at least
         * [SHORTEST_KEY_BITS] bits, with a name, meant for signing, and for the algorithm the core
         * names or for none in particular. Any other key is left out, so a token signed with it
         * finds no key. A list in which no such key is found, or one that names two keys alike, is
         * refused as a whole. The message never repeats the document.
         */
        fun read(instance: InstanceOfAddress, document: ByteArray): InstanceKeys {
            val from = instance.issuer
            require(document.size <= LARGEST_DOCUMENT_BYTES) { "The key list of $from is longer than $LARGEST_DOCUMENT_BYTES bytes" }
            val listed = StrictJson.objectIn(document)?.get("keys")?.takeIf { it.isArray }
                ?: throw IllegalArgumentException("What $from answered is not a key list")
            val keys = LinkedHashMap<String, RSAPublicKey>()
            for (entry in listed.values()) {
                val (id, key) = signingKey(entry) ?: continue
                require(keys.put(id, key) == null) { "The key list of $from names two keys alike" }
            }
            require(keys.isNotEmpty()) { "The key list of $from holds no key that the core accepts" }
            return InstanceKeys(from, keys)
        }

        /** The key that [entry] describes with its name, or null if it is not one that may sign a token for the core. */
        private fun signingKey(entry: JsonNode): Pair<String, RSAPublicKey>? {
            if (!entry.isObject || entry.text("kty") != "RSA") return null
            // Both are optional in a key list. When one is there, it must agree.
            if (entry.has("use") && entry.text("use") != "sig") return null
            if (entry.has("alg") && entry.text("alg") !in CheckedToken.ALGORITHMS) return null
            val id = entry.text("kid")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
            val modulus = entry.text("n")?.let(Base64Url::decode)?.let { BigInteger(1, it) } ?: return null
            val exponent = entry.text("e")?.let(Base64Url::decode)?.let { BigInteger(1, it) } ?: return null
            if (modulus.bitLength() !in SHORTEST_KEY_BITS..LONGEST_KEY_BITS) return null
            if (exponent < SMALLEST_EXPONENT) return null
            val key = try {
                KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey
            } catch (_: GeneralSecurityException) {
                return null
            }
            return id to key
        }
    }
}
