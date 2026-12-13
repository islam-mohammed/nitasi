package sa.nitasi.core.tenancy.web

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.NoAccountBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId

/** What the web app is told about who signed in (P1-02 step 7), with no database and no server. */
class SignedInControllerTest {

    private val clinicA = TenantId.parse("0196f3a2-7c1e-7d4b-9a10-2b3c4d5e6f70")
    private val account = AccountId("348213051230990500")

    @Test
    fun `answers the account bound for the request, and nothing more, never to be kept`() {
        val answer = TenantBinder.bind(clinicA, account) { SignedInController().signedIn() }

        assertThat(answer.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(answer.body).isEqualTo(mapOf("account" to "348213051230990500"))
        assertThat(answer.headers.cacheControl).isEqualTo("no-store")
    }

    @Test
    fun `refuses where no person signed in, rather than answer for nobody`() {
        assertThatThrownBy { SignedInController().signedIn() }.isInstanceOf(NoAccountBound::class.java)
        assertThatThrownBy { TenantBinder.bind(clinicA) { SignedInController().signedIn() } }.isInstanceOf(NoAccountBound::class.java)
    }
}
