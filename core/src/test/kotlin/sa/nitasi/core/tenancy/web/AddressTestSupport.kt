package sa.nitasi.core.tenancy.web

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import sa.nitasi.core.tenancy.AccountId
import sa.nitasi.core.tenancy.CurrentAccount
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantId
import java.util.concurrent.atomic.AtomicInteger

/** The profile under which the tests of the address add what the core does not have yet: the endpoint below, and the stand-in for sign-in. */
internal const val ADDRESS_TEST_PROFILE = "address-test"

/** The profile that adds the endpoint below and nothing else, for tests that sign in for real (P1-02 step 5). */
internal const val TEST_ENDPOINT_PROFILE = "test-endpoint"

/**
 * Module code as it will look once there are screens: it reads tenant data through the template
 * that every module gets, in a transaction, and trusts the binding. It answers in plain text so
 * that a test can read it without a JSON library.
 */
@Profile(ADDRESS_TEST_PROFILE, TEST_ENDPOINT_PROFILE)
@RestController
internal class WhoAmIController(private val jdbc: JdbcTemplate, private val transactions: TransactionTemplate) {

    /** How many times it ran. A refused request must not reach it. */
    val calls = AtomicInteger()

    @GetMapping("/api/test/who-am-i")
    fun whoAmI(): String {
        calls.incrementAndGet()
        return transactions.execute {
            val tenants = jdbc.queryForList("select id::text from tenant order by id", String::class.java)
            val database = jdbc.queryForObject("select current_database()", String::class.java)
            "bound=${CurrentTenant.get()};database=$database;tenants=${tenants.joinToString(",")}"
        }!!
    }

    /** Who signed in, as module code sees it: the tenant and the account bound for the request. */
    @GetMapping("/api/test/who-signed-in")
    fun whoSignedIn(): String {
        calls.incrementAndGet()
        return "tenant=${CurrentTenant.get()};account=${CurrentAccount.get()}"
    }
}

/**
 * The header line that signs a test's request in as [tenant], for the stand-in below. Tests take
 * it from here, so that the day sign-in exists (P1-02) this is the one place that changes.
 */
internal fun testSignIn(tenant: TenantId): String = "Authorization: Test $tenant"

/** The header line of a sign-in that the stand-in finds not valid. */
internal const val INVALID_TEST_SIGN_IN = "Authorization: Test bad"

/** The account that the stand-in says signed in. Made up. */
internal val TEST_ACCOUNT = AccountId("synthetic-test-account")

/** What [TenantFromAddress] is given in the tests of its other rules: none of the paths before sign-in may be reached. */
internal object NoPathsBeforeSignIn : BeforeSignIn {
    override fun start(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached the start of a sign-in")

    override fun callback(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached the callback of a sign-in")

    override fun signOut(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached sign-out")
}

/**
 * A stand-in for sign-in (P1-02): `Authorization: Test <tenant ID>` is a valid sign-in for that
 * tenant, and `Authorization: Test bad` one that is not valid. Nothing like it is in the core.
 */
@Profile(ADDRESS_TEST_PROFILE)
@Configuration(proxyBeanMethods = false)
internal class TestSignInConfiguration {

    @Bean
    @Primary
    fun testSignIn(): SignInCheck = SignInCheck { request, _ ->
        val token = request.getHeader("Authorization")?.removePrefix("Test ")
        when (token) {
            null -> SignIn.None
            else -> runCatching { SignIn.Valid(TenantId.parse(token), TEST_ACCOUNT) }.getOrDefault(SignIn.Invalid)
        }
    }
}
