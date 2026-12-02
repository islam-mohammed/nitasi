package sa.nitasi.core.tenancy.signin

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.Base64

/*
 * How the check of a sign-in reads what comes from outside (docs/sign-in.md, "The check of a
 * sign-in"): a token, a key list, a cookie. Each is read by one reader here, and strictly: base64
 * written in one way only, JSON in UTF-8 only, each name once, nothing after the object. Whatever
 * is written in a way that readers take differently is refused, so that what the check reads is
 * what any other reader of the same text reads. The freedoms that every JSON reader takes alike
 * remain: spaces, the order of the names, a letter written as an escape.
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

/** JSON read strictly: UTF-8, one object, each name once, nothing after it. */
internal object StrictJson {

    private val mapper: JsonMapper = JsonMapper.builder()
        // A name written twice is refused. Readers differ on which of the two counts.
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        // Jackson 3 refuses anything after the object by itself. Said here so that it stays so.
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    /** The JSON object that [bytes] hold in UTF-8, or null if they hold anything else. */
    fun objectIn(bytes: ByteArray): JsonNode? {
        val text = utf8(bytes) ?: return null
        return try {
            mapper.readTree(text).takeIf { it.isObject }
        } catch (_: JacksonException) {
            null
        }
    }

    fun write(value: Map<String, Any>): ByteArray = mapper.writeValueAsBytes(value)

    /**
     * [bytes] read as UTF-8, which is how JSON is sent (RFC 8259), or null if they are not UTF-8.
     * Jackson, given the bytes, would also take UTF-16 and UTF-32, guessed from the first bytes,
     * and skip a byte-order mark. Given the text, it does neither: a mark is a character that it
     * refuses, as the tests show.
     */
    private fun utf8(bytes: ByteArray): String? =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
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
