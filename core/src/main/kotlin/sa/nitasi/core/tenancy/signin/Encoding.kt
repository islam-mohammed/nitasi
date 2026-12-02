package sa.nitasi.core.tenancy.signin

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.Base64

/*
 * How the check of a sign-in reads what comes from outside (docs/sign-in.md, "The check of a
 * sign-in"): a token, a key list, a cookie. Each is read in one way only, and anything written
 * another way is refused, so that no two readers can ever disagree about what a text says.
 */

/** Base64 for web addresses without padding, as tokens are written (RFC 7515). */
internal object Base64Url {

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /**
     * The bytes that [text] stands for, or null unless [text] is exactly how those bytes are
     * written. Java's own reader takes padding, and takes a last character with loose bits, so
     * that several texts stand for the same bytes; here only one does.
     */
    fun decode(text: String): ByteArray? {
        val bytes = try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { encoder.encodeToString(it) == text }
    }
}

/** JSON read strictly: one object, each name once, nothing after it. */
internal object StrictJson {

    private val mapper: JsonMapper = JsonMapper.builder()
        // A name written twice is refused. Readers differ on which of the two counts.
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        // Jackson 3 refuses anything after the object by itself. Said here so that it stays so.
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    /** The JSON object that [bytes] hold, or null if they hold anything else. */
    fun objectIn(bytes: ByteArray): JsonNode? =
        try {
            mapper.readTree(bytes).takeIf { it.isObject }
        } catch (_: JacksonException) {
            null
        }

    fun write(value: Map<String, Any>): ByteArray = mapper.writeValueAsBytes(value)
}

/** The text under [name], or null if there is none or it is not text. */
internal fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()

/**
 * The moment under [name], written as whole seconds since 1970 as tokens write it, or null if
 * there is none or it is written any other way.
 */
internal fun JsonNode.moment(name: String): Instant? =
    get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
        ?.takeIf { it in 0..LATEST_SECOND }
        ?.let(Instant::ofEpochSecond)

/** The last second of the year 9999. No token or session names a later moment. */
private const val LATEST_SECOND = 253_402_300_799L
