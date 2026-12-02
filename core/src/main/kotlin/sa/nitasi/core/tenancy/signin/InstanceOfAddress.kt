package sa.nitasi.core.tenancy.signin

import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.CatalogueSnapshot
import sa.nitasi.migrate.OriginForm

/**
 * The instance at which one web address signs in (docs/sign-in.md, "The check of a sign-in"), and
 * the first rule of the check: the instance is chosen from the request's address through the
 * catalogue. Nothing that a token, a cookie or a request says can choose another.
 *
 * There is one way to get one, [of], so every token that counts and every session that is sealed
 * leads back to an address that the catalogue lists.
 */
internal class InstanceOfAddress private constructor(
    /** The tenant that the address leads to. A sign-in at this address is a sign-in to this tenant. */
    val tenant: TenantId,
    /** The web address, as the catalogue keeps it. */
    val address: String,
    /** The address of the tenant's instance that belongs to [address]. */
    val signInAddress: String,
    /**
     * How the instance names itself in the tokens it signs for [signInAddress]: that address as
     * an origin, such as `https://demo-clinic.login.nitasi.sa`. A token counts only if its issuer
     * is exactly this.
     */
    val issuer: String,
    /** The core's own application in the instance. A token counts only if it is meant for it. */
    val clientId: String,
    /** The name under which the secrets store keeps the key with which the core proves itself to the instance. */
    val keyName: String,
) {
    override fun toString() = "$issuer for $address"

    companion object {

        /**
         * The instance for [address], which is the request's address as `TenantFromAddress` reads
         * it. Null if no one can sign in there: the catalogue does not list the address, its
         * tenant is not active, or the tenant has no sign-in address or no application yet.
         *
         * [signInOrigin] is how a sign-in address is reached (`NITASI_SIGN_IN_ORIGIN`), the same
         * setting with which `create-tenant` made the instance.
         */
        fun of(snapshot: CatalogueSnapshot, address: String, signInOrigin: OriginForm): InstanceOfAddress? {
            val tenant = snapshot.byAddress[address] ?: return null
            if (!tenant.isActive) return null
            val signInAddress = snapshot.signInAddressOf(address) ?: return null
            val client = tenant.signInClient ?: return null
            return InstanceOfAddress(tenant.id, address, signInAddress, signInOrigin.of(signInAddress), client.clientId, client.keyName)
        }
    }
}
