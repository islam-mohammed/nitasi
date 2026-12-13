package sa.nitasi.core.tenancy.web

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.core.env.ConfigurableEnvironment
import sa.nitasi.core.tenancy.CurrentAccount
import sa.nitasi.core.tenancy.SignInCheck
import sa.nitasi.core.tenancy.signin.ApplicationKeys
import sa.nitasi.core.tenancy.signin.CoreSignInSettings
import sa.nitasi.core.tenancy.signin.ZitadelInstanceCalls
import sa.nitasi.core.tenancy.signin.Seal
import sa.nitasi.core.tenancy.signin.SignInFlow
import sa.nitasi.core.tenancy.signin.TenantSignedOutSessions
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import sa.nitasi.migrate.RawSettings
import java.time.Clock
import sa.nitasi.core.tenancy.routing.SignInPage
import sa.nitasi.core.tenancy.routing.TenantRouting

@Configuration(proxyBeanMethods = false)
internal class TenancyWebConfiguration {

    /**
     * Every request to the public port, right after Spring Boot's observation filter (at
     * `HIGHEST_PRECEDENCE + 1`), so that refusals are counted in the request metrics, and before
     * any filter that reads the request's content. Requests only: Spring Boot's own error page
     * runs with no tenant bound, so it can reach no tenant data.
     */
    @Bean
    fun tenantFromAddress(routing: TenantRouting, signInCheck: SignInCheck, signIns: SignInFlow, settings: CoreSignInSettings) =
        FilterRegistrationBean(TenantFromAddress({ routing.catalogue.snapshot }, signInCheck, signIns, settings.tenantOrigin)).apply {
            order = Ordered.HIGHEST_PRECEDENCE + 2
            addUrlPatterns("/*")
            setDispatcherTypes(DispatcherType.REQUEST)
        }

    /** What the running core needs to sign people in, from the environment. A core without it does not start. */
    @Bean
    fun coreSignInSettings(environment: ConfigurableEnvironment): CoreSignInSettings = CoreSignInSettings.from(RawSettings.of(environment))

    /** Sign-in and sign-out at the core, at each tenant's own instance (P1-02 step 5). */
    @Bean
    fun signInFlow(routing: TenantRouting, settings: CoreSignInSettings, jdbc: JdbcClient, transactions: TransactionTemplate): SignInFlow {
        val clock = Clock.systemUTC()
        return SignInFlow(
            catalogue = { routing.catalogue.snapshot },
            signInOrigin = settings.signInOrigin,
            tenantOrigin = settings.tenantOrigin,
            seal = Seal(settings.sessionKeys, clock = clock),
            calls = ZitadelInstanceCalls(settings.zitadel, settings.tenantOrigin, ApplicationKeys(settings.keysDirectory), clock),
            clock = clock,
            signedOutSessions = TenantSignedOutSessions(jdbc, transactions),
        ).apply { startTellingUntold() }
    }

    /** The check of every request after sign-in: the session cookie that the core sealed, re-checked every five minutes. */
    @Bean
    fun signInCheck(signIns: SignInFlow): SignInCheck = SignInCheck(signIns::check)
}

/**
 * What the sign-in page needs before anyone signs in: the customer's names and languages, from the
 * catalogue. No tenant is bound here, so no tenant database can be read. The logo comes with the
 * sign-in page itself (P1-02).
 */
@RestController
internal class SignInPageController {

    @GetMapping(TenantFromAddress.SIGN_IN_PAGE_PATH)
    fun signInPage(request: HttpServletRequest): ResponseEntity<Map<String, Any>> {
        // Set by the filter, and only for an address that leads to an active tenant.
        val page = request.getAttribute(TenantFromAddress.SIGN_IN_PAGE_ATTRIBUTE) as? SignInPage
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noCache())
            .body(mapOf("names" to mapOf("ar" to page.displayNameAr, "en" to page.displayNameEn), "languages" to page.languages))
    }
}

/**
 * Who is signed in, for the web app (P1-02 step 7): the account's ID in the tenant's own instance,
 * and nothing else. The web app asks it to learn whether the person is signed in: the filter
 * answers it 401 without a session, 503 when the session's re-check could not be made, and 403 at
 * a suspended tenant's address, as it answers every path after sign-in. It reads no tenant
 * database. The person's name lives in the tenant's instance; what the web app shows of it waits
 * for permissions (P1-04).
 */
@RestController
internal class SignedInController {

    @GetMapping(SIGNED_IN_PATH)
    fun signedIn(): ResponseEntity<Map<String, String>> =
        ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(mapOf("account" to CurrentAccount.get().value))

    companion object {
        const val SIGNED_IN_PATH = "/api/signed-in"
    }
}
