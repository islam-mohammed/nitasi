package sa.nitasi.planted.signin

import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import org.springframework.test.context.bean.override.mockito.MockitoBean
import sa.nitasi.core.tenancy.SignIn
import sa.nitasi.core.tenancy.SignInCheck

/*
 * Pretend sign-ins planted for `NoPretendSignInRuleTest`, each a way a test could give the core a
 * sign-in check of its own making. They are outside `sa.nitasi.core`, so that Spring's scan of the
 * application never finds them: no test ever runs with one of them.
 */

@Configuration(proxyBeanMethods = false)
class PretendSignInConfiguration {
    @Bean
    fun pretend(): SignInCheck = SignInCheck { _, _ -> SignIn.None }
}

@Component
class PretendSignInComponent : SignInCheck {
    override fun check(request: jakarta.servlet.http.HttpServletRequest, response: jakarta.servlet.http.HttpServletResponse): SignIn = SignIn.None
}

/** A `@Bean` method on a class with no annotation of its own, which Spring takes when the class is registered. */
class PretendSignInBeanMethod {
    @Bean
    fun pretend(): SignInCheck = SignInCheck { _, _ -> SignIn.None }
}

class PretendSignInInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        context.beanFactory.registerSingleton("pretend", SignInCheck { _, _ -> SignIn.None })
    }
}

class PretendSignInByMock {
    @MockitoBean
    lateinit var check: SignInCheck
}

/** Not named: a check made by hand for a test of the door's own rules, given to no Spring context. */
class SignInCheckWithoutSpring {
    val check = SignInCheck { _, _ -> SignIn.None }
}
