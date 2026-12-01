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
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck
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
    fun tenantFromAddress(routing: TenantRouting, signInCheck: SignInCheck) =
        FilterRegistrationBean(TenantFromAddress({ routing.catalogue.snapshot }, signInCheck)).apply {
            order = Ordered.HIGHEST_PRECEDENCE + 2
            addUrlPatterns("/*")
            setDispatcherTypes(DispatcherType.REQUEST)
        }

    /** Until sign-in exists (P1-02), which replaces this, no request is signed in. */
    @Bean
    fun signInCheck(): SignInCheck = NoSignInYet
}

/** The answer for every request until P1-02 supplies the real check: no sign-in, so no tenant data. */
internal object NoSignInYet : SignInCheck {
    override fun check(request: HttpServletRequest): SignIn = SignIn.None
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
