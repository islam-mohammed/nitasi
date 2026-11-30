package sa.nitasi.core.tenancy

import java.util.UUID

/**
 * One customer of Nitasi: a clinic, a clinic chain, a hospital or a hospital group
 * (docs/tenancy.md, "Terms"). The catalogue gives each tenant its ID, and every tenant database
 * holds the same ID in its own `tenant` table.
 *
 * An ID is a version 7 UUID (rule T3). Anything else is refused here, so a made-up or damaged
 * value never reaches a binding.
 */
class TenantId private constructor(val value: UUID) {

    override fun equals(other: Any?): Boolean = other is TenantId && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value.toString()

    companion object {

        fun of(value: UUID): TenantId {
            require(value.variant() == 2 && value.version() == 7) {
                "A tenant ID is a version 7 UUID (docs/tenancy.md, rule T3)"
            }
            return TenantId(value)
        }

        /**
         * Reads an ID written in the usual form, such as `0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70`.
         * Java accepts shortened forms such as `1-2-3-4-5`; those are refused. The value is not
         * repeated in the message, because it may come from outside.
         */
        fun parse(text: String): TenantId {
            val value = try {
                UUID.fromString(text)
            } catch (_: IllegalArgumentException) {
                null
            }
            require(value != null && value.toString() == text.lowercase()) { "Not a tenant ID" }
            return of(value)
        }
    }
}
