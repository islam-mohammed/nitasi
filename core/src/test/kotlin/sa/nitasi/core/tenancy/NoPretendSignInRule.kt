package sa.nitasi.core.tenancy

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.annotation.Bean
import org.springframework.stereotype.Component

/**
 * The build rule that keeps the tests honest about sign-in (docs/sign-in.md, "Tests that prove it",
 * step 6). Until step 6 the tests that started the core gave it a stand-in for sign-in, so that a
 * header named the tenant. Now every such test signs in for real, and this rule names any test class
 * through which Spring could again be given a [SignInCheck] of the test's own making:
 *
 * - a Spring component or configuration (anything annotated, or meta-annotated, with `@Component`),
 *   a class with a `@Bean` method, or a hook into the making of a Spring context (an initializer, a
 *   post-processor of beans or of the environment), if it refers to [SignInCheck] or [SignIn];
 * - a field that overrides a bean (`@MockitoBean`, `@MockitoSpyBean`, `@TestBean`) and is a
 *   [SignInCheck].
 *
 * A test that builds a `TenantFromAddress` by hand with a check of its own, without Spring, is not
 * named: that is how the door's own rules are tested without a network.
 *
 * A lambda or an object written inside a class is compiled to a class of its own (`Outer$...`); it is
 * counted as the class it is written in.
 */
object NoPretendSignInRule {

    private val signInTypes: Set<String> = setOf(SignInCheck::class.java.name, SignIn::class.java.name)
    private val hooks = listOf(ApplicationContextInitializer::class.java, BeanFactoryPostProcessor::class.java, BeanPostProcessor::class.java, EnvironmentPostProcessor::class.java)
    private val beanOverrides = setOf(
        "org.springframework.test.context.bean.override.mockito.MockitoBean",
        "org.springframework.test.context.bean.override.mockito.MockitoSpyBean",
        "org.springframework.test.context.bean.override.convention.TestBean",
    )

    fun findProblems(classes: JavaClasses): List<String> {
        val byOuter = classes.groupBy { it.name.substringBefore('$') }
        val problems = byOuter.flatMap { (outer, parts) ->
            val springFacing = parts.firstOrNull(::isSpringFacing)
            val refersToSignIn = parts.any(::refersToSignIn)
            val overriding = parts.flatMap { part -> part.fields.filter { field -> field.rawType.name == SignInCheck::class.java.name && field.annotations.any { it.rawType.name in beanOverrides } } }
            buildList {
                if (springFacing != null && refersToSignIn) add("gives Spring a sign-in check of its own making: $outer (${how(springFacing)})")
                overriding.forEach { add("replaces the core's sign-in check with a bean of its own: $outer (field ${it.name})") }
            }
        }
        return problems.sorted()
    }

    private fun isSpringFacing(javaClass: JavaClass): Boolean =
        javaClass.isAnnotatedWith(Component::class.java) || javaClass.isMetaAnnotatedWith(Component::class.java) ||
            javaClass.methods.any { it.isAnnotatedWith(Bean::class.java) } ||
            hooks.any { javaClass.isAssignableTo(it) }

    private fun how(javaClass: JavaClass): String = when {
        javaClass.isAnnotatedWith(Component::class.java) || javaClass.isMetaAnnotatedWith(Component::class.java) -> "a Spring component"
        javaClass.methods.any { it.isAnnotatedWith(Bean::class.java) } -> "a @Bean method"
        else -> "a hook into the making of a Spring context"
    }

    private fun refersToSignIn(javaClass: JavaClass): Boolean =
        javaClass.directDependenciesFromSelf.any { dependency -> dependency.targetClass.name.substringBefore('$') in signInTypes }
}
