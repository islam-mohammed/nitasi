package sa.nitasi.core.tenancy.web

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import sa.nitasi.core.tenancy.CurrentAccount
import sa.nitasi.core.tenancy.CurrentTenant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The profile that adds the endpoint below and nothing else. The tests that reach it sign in for real
 * (P1-02 step 6): no test has a stand-in for sign-in.
 */
internal const val TEST_ENDPOINT_PROFILE = "test-endpoint"

/**
 * Module code as it will look once there are screens: it reads tenant data through the template
 * that every module gets, in a transaction, and trusts the binding. It answers in plain text so
 * that a test can read it without a JSON library.
 */
@Profile(TEST_ENDPOINT_PROFILE)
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

/** What [TenantFromAddress] is given in the tests of its other rules: none of the paths before sign-in may be reached. */
internal object NoPathsBeforeSignIn : BeforeSignIn {
    override fun start(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached the start of a sign-in")

    override fun callback(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached the callback of a sign-in")

    override fun signOut(request: HttpServletRequest, response: HttpServletResponse) = throw AssertionError("reached sign-out")
}

