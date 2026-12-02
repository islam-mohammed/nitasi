package sa.nitasi.core.tenancy.signin

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_A
import sa.nitasi.core.tenancy.signin.SignInCell.ADDRESS_B
import sa.nitasi.core.tenancy.signin.SignInCell.OWN_ADDRESS_A
import sa.nitasi.core.tenancy.signin.SignInCell.listed
import sa.nitasi.core.tenancy.signin.SignInCell.snapshot
import sa.nitasi.migrate.OriginForm

/** The first rule of the check of a sign-in: the address chooses the instance, through the catalogue (docs/sign-in.md). */
class InstanceOfAddressTest {

    private val catalogue = SignInCell.catalogue
    private val origin = SignInCell.origin

    @Test
    fun `each address signs in at its own tenant's instance, at the sign-in address that belongs to it`() {
        val atA = InstanceOfAddress.of(catalogue, ADDRESS_A, origin)!!
        assertThat(atA.tenant).isEqualTo(SignInCell.clinicA)
        assertThat(atA.address).isEqualTo(ADDRESS_A)
        assertThat(atA.signInAddress).isEqualTo("clinic-a.login.nitasi.test")
        assertThat(atA.issuer).isEqualTo("https://clinic-a.login.nitasi.test")
        assertThat(atA.clientId).isEqualTo("348213051230990341")
        assertThat(atA.keyName).isEqualTo("sign-in-348213051230990341")

        // The tenant's own domain leads to the same tenant and application, at its own sign-in address.
        val atOwnAddress = InstanceOfAddress.of(catalogue, OWN_ADDRESS_A, origin)!!
        assertThat(atOwnAddress.tenant).isEqualTo(SignInCell.clinicA)
        assertThat(atOwnAddress.issuer).isEqualTo("https://login.his-clinic-a.example")
        assertThat(atOwnAddress.clientId).isEqualTo(atA.clientId)

        val atB = InstanceOfAddress.of(catalogue, ADDRESS_B, origin)!!
        assertThat(atB.tenant).isEqualTo(SignInCell.clinicB)
        assertThat(atB.issuer).isEqualTo("https://clinic-b.login.nitasi.test")
        assertThat(atB.clientId).isNotEqualTo(atA.clientId)

        // On a developer machine the sign-in addresses are reached over plain HTTP at a port.
        val local = OriginForm.parse("NITASI_SIGN_IN_ORIGIN", "http://{host}:8180")
        assertThat(InstanceOfAddress.of(catalogue, ADDRESS_A, local)!!.issuer).isEqualTo("http://clinic-a.login.nitasi.test:8180")
    }

    @Test
    fun `no one signs in at an address that the catalogue does not lead from to an instance`() {
        // Not an address of any tenant: unknown, a sign-in address, or written otherwise than the catalogue keeps it.
        listOf("unknown.nitasi.test", "clinic-a.login.nitasi.test", "Clinic-A.nitasi.test", "$ADDRESS_A.", "", "nitasi.test").forEach {
            assertThat(InstanceOfAddress.of(catalogue, it, origin)).describedAs(it).isNull()
        }

        // A tenant that is not served is not signed in to either.
        listOf("suspended", "closed", "setting_up").forEach { status ->
            val cell = snapshot(listed(SignInCell.clinicA, status, "348213051230990341", ADDRESS_A to "clinic-a.login.nitasi.test"))
            assertThat(InstanceOfAddress.of(cell, ADDRESS_A, origin)).describedAs(status).isNull()
        }

        // An address made before sign-in addresses were kept has none, while the tenant's other address has.
        val older = snapshot(listed(SignInCell.clinicA, "active", "348213051230990341", ADDRESS_A to null, OWN_ADDRESS_A to "login.his-clinic-a.example"))
        assertThat(InstanceOfAddress.of(older, ADDRESS_A, origin)).isNull()
        assertThat(InstanceOfAddress.of(older, OWN_ADDRESS_A, origin)).isNotNull()

        // A tenant whose instance has no application of the core yet.
        val noApplication = snapshot(listed(SignInCell.clinicA, "active", null, ADDRESS_A to "clinic-a.login.nitasi.test"))
        assertThat(InstanceOfAddress.of(noApplication, ADDRESS_A, origin)).isNull()
    }
}
