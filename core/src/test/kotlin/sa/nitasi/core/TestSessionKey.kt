package sa.nitasi.core

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import sa.nitasi.core.tenancy.signin.CoreSignInSettings
import java.security.SecureRandom
import java.util.Base64

/**
 * Gives every core that a test starts a session key (`NITASI_SESSION_KEY`), made up for the run and
 * never written down, after every other source: a test that sets one of its own, as a
 * [TwoTenantCell] does, keeps its own. A core without one does not start, and the key comes from
 * the secrets store everywhere else (P1-30).
 */
internal class TestSessionKey : EnvironmentPostProcessor {

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        environment.propertySources.addLast(MapPropertySource("nitasi-test-session-key", mapOf(CoreSignInSettings.SESSION_KEY to key)))
    }

    companion object {
        private val key: String = Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    }
}
