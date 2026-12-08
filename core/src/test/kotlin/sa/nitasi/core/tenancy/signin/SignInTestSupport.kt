package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.core.tenancy.routing.ListedTenant
import sa.nitasi.core.tenancy.routing.SignInClient
import sa.nitasi.core.tenancy.routing.SignInPage
import sa.nitasi.migrate.OriginForm
import tools.jackson.databind.json.JsonMapper
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * What the tests of the check of a sign-in share (docs/sign-in.md, "Tests that prove it", step 4).
 * No network and no database: the instances are key pairs that the test makes and throws away, and
 * the catalogue is a snapshot held in memory. Every name is made up.
 */

/** Writes JSON for the tests, with no rules of its own. */
internal val json: JsonMapper = JsonMapper.builder().build()

internal fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun base64Url(text: String): String = base64Url(text.toByteArray(Charsets.UTF_8))

/**
 * A tenant's instance as a test makes one: a signing key of its own under [keyId], the key list
 * that it would answer, and tokens signed however the test asks.
 */
internal class TestInstance(val keyId: String = "402155165764878343", bits: Int = 2048) {

    val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()

    private val public get() = keys.public as RSAPublicKey

    /** The key as a key list describes it, the way Zitadel writes one. [changes] replace or, with null, remove a member. */
    fun listedKey(vararg changes: Pair<String, Any?>): Map<String, Any> {
        val listed = linkedMapOf<String, Any?>(
            "use" to "sig",
            "kty" to "RSA",
            "kid" to keyId,
            "alg" to "RS256",
            "n" to base64Url(unsigned(public.modulus.toByteArray())),
            "e" to base64Url(unsigned(public.publicExponent.toByteArray())),
        )
        changes.forEach { (name, value) -> listed[name] = value }
        @Suppress("UNCHECKED_CAST")
        return listed.filterValues { it != null } as Map<String, Any>
    }

    /** The key list that this instance answers. */
    fun keyList(): ByteArray = keyListOf(listedKey())

    /** A token with [claims], signed by this instance with RS256 as Zitadel signs one. */
    fun token(claims: Map<String, Any?>, header: Map<String, Any?> = mapOf("alg" to "RS256", "kid" to keyId, "typ" to "JWT")): String =
        signed(json.writeValueAsString(header.filterValues { it != null }), json.writeValueAsString(claims.filterValues { it != null }))

    /** A token whose two parts are exactly [header] and [content], signed with [key] by the JDK's [algorithm]. */
    fun signed(header: String, content: String, key: PrivateKey = keys.private, algorithm: String = "SHA256withRSA"): String =
        signedBytes(header.toByteArray(Charsets.UTF_8), content.toByteArray(Charsets.UTF_8), key, algorithm)

    /** A token whose two parts are exactly the bytes [header] and [content], in whatever encoding they are written. */
    fun signedBytes(header: ByteArray, content: ByteArray, key: PrivateKey = keys.private, algorithm: String = "SHA256withRSA"): String {
        val signedPart = base64Url(header) + "." + base64Url(content)
        val signature = Signature.getInstance(algorithm).run {
            initSign(key)
            update(signedPart.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return signedPart + "." + base64Url(signature)
    }

    companion object {
        fun keyListOf(vararg keys: Map<String, Any>): ByteArray = json.writeValueAsBytes(mapOf("keys" to keys.toList()))

        /** A whole number as a key list writes it: without the sign byte that Java puts in front. */
        fun unsigned(bytes: ByteArray): ByteArray = if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }
}

/**
 * Three synthetic tenants as the catalogue would list them, each with its instance: two clinics
 * and a hospital. Clinic A also has a domain of its own, with the sign-in address that belongs to
 * it; both of its sign-in addresses lead to the one instance, as Zitadel serves them.
 */
internal object SignInCell {

    val clinicA: TenantId = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    val clinicB: TenantId = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f71")
    val hospital: TenantId = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f72")

    const val ADDRESS_A = "clinic-a.nitasi.test"
    const val OWN_ADDRESS_A = "his-clinic-a.example"
    const val ADDRESS_B = "clinic-b.nitasi.test"
    const val ADDRESS_HOSPITAL = "hospital.nitasi.test"

    /** How a sign-in address is reached in production. */
    val origin: OriginForm = OriginForm.parse("NITASI_SIGN_IN_ORIGIN", "https://{host}")

    private val database: UUID = UUID.fromString("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f7f")

    fun listed(id: TenantId, status: String, client: String?, vararg addresses: Pair<String, String?>) = ListedTenant(
        id = id,
        status = status,
        databaseId = database,
        addresses = addresses.map { it.first },
        signInPage = SignInPage("عيادة", "Clinic", listOf("ar", "en")),
        signInAddresses = addresses.mapNotNull { (address, signInAt) -> signInAt?.let { address to it } }.toMap(),
        signInClient = client?.let { SignInClient(it, "sign-in-$it") },
    )

    fun snapshot(vararg tenants: ListedTenant) = CatalogueSnapshot(emptyMap(), tenants.associateBy { it.id }, Instant.EPOCH)

    val catalogue: CatalogueSnapshot = snapshot(
        listed(clinicA, "active", "348213051230990341", ADDRESS_A to "clinic-a.login.nitasi.test", OWN_ADDRESS_A to "login.his-clinic-a.example"),
        listed(clinicB, "active", "348213051230990342", ADDRESS_B to "clinic-b.login.nitasi.test"),
        listed(hospital, "active", "348213051230990343", ADDRESS_HOSPITAL to "hospital.login.nitasi.test"),
    )

    /** The instance that [address] signs in at, chosen the only way there is: through the catalogue. */
    fun instanceOf(address: String): InstanceOfAddress = InstanceOfAddress.of(catalogue, address, origin)!!

    // Made once for the whole run: an RSA key takes a moment to make.
    val zitadelA: TestInstance by lazy { TestInstance("402155165764878343") }
    val zitadelB: TestInstance by lazy { TestInstance("402155165764878344") }
    val zitadelOfHospital: TestInstance by lazy { TestInstance("402155165764878345") }

    fun zitadelOf(tenant: TenantId) = when (tenant) {
        clinicA -> zitadelA
        clinicB -> zitadelB
        else -> zitadelOfHospital
    }

    /**
     * What a person holds who has just signed in at [address]: a token of that address's instance
     * that passed the check at [now]. A session is made from nothing else.
     */
    fun signedInAt(address: String, now: Instant, account: String = "348213051230990500", instanceSession: String = "348213051230990600"): CheckedToken {
        val instance = instanceOf(address)
        val zitadel = zitadelOf(instance.tenant)
        val nonce = "made-up-nonce-0123456789-made-up"
        val token = zitadel.token(
            mapOf(
                "iss" to instance.issuer, "sub" to account, "aud" to listOf(instance.clientId, "348213051230990300"), "azp" to instance.clientId,
                "iat" to now.epochSecond, "auth_time" to now.epochSecond, "exp" to now.epochSecond + 300, "nonce" to nonce, "amr" to listOf("pwd", "otp", "mfa"), "sid" to instanceSession,
            ),
        )
        val answer = CheckedToken.atCallback(token, instance, InstanceKeys.read(instance, zitadel.keyList()), nonce, now, now)
        return (answer as? TokenAnswer.Counts)?.token ?: throw AssertionError("The token of the test did not pass the check: $answer")
    }

    /**
     * What the re-check of [session] at [address] brings at [now]: a token of that address's
     * instance for the session's account and its session of the instance, which passed the
     * re-check. A session goes on with nothing else.
     */
    fun recheckOf(address: String, session: Session, now: Instant): CheckedToken {
        val instance = instanceOf(address)
        val zitadel = zitadelOf(instance.tenant)
        val token = zitadel.token(
            mapOf(
                "iss" to instance.issuer, "sub" to session.account, "aud" to listOf(instance.clientId, "348213051230990300"), "azp" to instance.clientId,
                "iat" to now.epochSecond, "exp" to now.epochSecond + 300, "amr" to listOf("pwd", "otp", "mfa"), "sid" to session.instanceSession,
            ),
        )
        val answer = CheckedToken.atRecheck(token, instance, InstanceKeys.read(instance, zitadel.keyList()), session, now, now)
        return (answer as? TokenAnswer.Counts)?.token ?: throw AssertionError("The token of the test did not pass the re-check: $answer")
    }
}

/**
 * What a holder of the session key [key] could seal without the core's code: [content], for the
 * purpose written as [purpose], at [address]. The seal itself seals nothing as a session but a
 * session, so the tests of what a key holder could do write the sealed text by hand. This is also
 * the one place that says how a sealed text is written: a change of that would show here.
 *
 * The key that seals is not [key] itself but the key of [keyLabel] derived from it with HKDF-SHA256
 * (RFC 5869), written out here with HMAC alone, so that it checks the JDK's own derivation.
 */
internal fun sealedByHand(key: ByteArray, purpose: String, address: String, content: ByteArray, keyLabel: String = purpose): String {
    val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derivedByHand(key, keyLabel), "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD("nitasi sealed v1\n$purpose\n$address".toByteArray(Charsets.UTF_8))
    return base64Url(byteArrayOf(1) + nonce + cipher.doFinal(content))
}

/** HKDF-SHA256 (RFC 5869) of [key] for [label], as the core derives a key of each purpose: one block of the expansion. */
internal fun derivedByHand(key: ByteArray, label: String): ByteArray {
    fun hmac(with: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(with, "HmacSHA256"))
        doFinal(data)
    }
    val pseudorandom = hmac("nitasi session keys v1".toByteArray(Charsets.UTF_8), key)
    return hmac(pseudorandom, "nitasi seal key\n$label".toByteArray(Charsets.UTF_8) + byteArrayOf(1))
}
