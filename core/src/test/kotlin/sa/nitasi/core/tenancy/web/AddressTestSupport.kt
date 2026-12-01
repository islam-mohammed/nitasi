package sa.nitasi.core.tenancy.web

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import sa.nitasi.core.tenancy.CurrentTenant
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.TenantId
import java.util.concurrent.atomic.AtomicInteger

/** The profile under which the tests of the address add what the core does not have yet. */
internal const val ADDRESS_TEST_PROFILE = "address-test"

/**
 * Module code as it will look once there are screens: it reads tenant data through the template
 * that every module gets, in a transaction, and trusts the binding. It answers in plain text so
 * that a test can read it without a JSON library.
 */
@Profile(ADDRESS_TEST_PROFILE)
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
}

/**
 * The header line that signs a test's request in as [tenant], for the stand-in below. Tests take
 * it from here, so that the day sign-in exists (P1-02) this is the one place that changes.
 */
internal fun testSignIn(tenant: TenantId): String = "Authorization: Test $tenant"

/** The header line of a sign-in that the stand-in finds not valid. */
internal const val INVALID_TEST_SIGN_IN = "Authorization: Test bad"

/**
 * A stand-in for sign-in (P1-02): `Authorization: Test <tenant ID>` is a valid sign-in for that
 * tenant, and `Authorization: Test bad` one that is not valid. Nothing like it is in the core.
 */
@Profile(ADDRESS_TEST_PROFILE)
@Configuration(proxyBeanMethods = false)
internal class TestSignInConfiguration {

    @Bean
    @Primary
    fun testSignIn(): SignInCheck = SignInCheck { request ->
        val token = request.getHeader("Authorization")?.removePrefix("Test ")
        when (token) {
            null -> SignIn.None
            else -> runCatching { SignIn.Valid(TenantId.parse(token)) }.getOrDefault(SignIn.Invalid)
        }
    }
}
