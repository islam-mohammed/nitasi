package sa.nitasi.core.tenancy.signin

import sa.nitasi.migrate.OriginForm
import sa.nitasi.migrate.SignInSettings
import java.net.URI
import java.nio.file.Path

/**
 * What the running core needs to sign people in (docs/sign-in.md, "Sign-in at the core, as built
 * (step 5)"). Each is read from the environment under its own name, as it is written, like every
 * other secret of the core. None has a default: a core without them does not start, rather than
 * start and sign nobody in.
 *
 * The names are those of the command that creates tenants ([SignInSettings]) where the two share a
 * setting, so that the core reaches each instance exactly as it was made.
 */
internal class CoreSignInSettings(
    /** Zitadel inside the cell, never through the gateway: `http://zitadel:8080`. */
    val zitadel: URI,
    /** How a sign-in address is reached from a browser, which is also how each instance names itself. */
    val signInOrigin: OriginForm,
    /** How a tenant's address is reached from a browser: where the instance sends people back, and whether the cookies are `Secure`. */
    val tenantOrigin: OriginForm,
    /** Where the secrets store keeps the key with which the core proves itself to each instance, under the name that the catalogue records. */
    val keysDirectory: Path,
    /** The session keys: the one that seals and, while it is being changed, the other one. */
    val sessionKeys: SessionKeys,
) {
    override fun toString() = "CoreSignInSettings(zitadel=$zitadel, signIn=$signInOrigin, tenants=$tenantOrigin, keys=$keysDirectory)"

    companion object {
        /** The key that seals sessions: 32 random bytes in base64. From the secrets store (P1-30); never in a file of the repository. */
        const val SESSION_KEY = "NITASI_SESSION_KEY"

        /** While the session key is being changed, the other one, which still opens cookies. Otherwise unset. */
        const val SESSION_KEY_ALSO_ACCEPTED = "NITASI_SESSION_KEY_ALSO_ACCEPTED"

        fun from(lookup: (String) -> String?): CoreSignInSettings {
            fun required(name: String, what: String) =
                lookup(name)?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("$name is not set. It is $what")
            val api = required(SignInSettings.API_URL, "Zitadel's address inside the cell, such as http://zitadel:8080")
            val apiUri = try {
                URI(api)
            } catch (_: java.net.URISyntaxException) {
                null
            }
            require(apiUri != null && apiUri.scheme in setOf("http", "https") && apiUri.host != null && apiUri.rawQuery == null && apiUri.rawPath.orEmpty().trimEnd('/').isEmpty()) {
                "${SignInSettings.API_URL} \"$api\" is not an address like http://zitadel:8080, with no path"
            }
            return CoreSignInSettings(
                zitadel = apiUri,
                signInOrigin = OriginForm.parse(SignInSettings.SIGN_IN_ORIGIN, required(SignInSettings.SIGN_IN_ORIGIN, "how a sign-in address is reached, such as https://{host}")),
                tenantOrigin = OriginForm.parse(SignInSettings.TENANT_ORIGIN, required(SignInSettings.TENANT_ORIGIN, "how a tenant's address is reached, such as https://{host}")),
                keysDirectory = Path.of(required(SignInSettings.KEYS_DIRECTORY, "the directory of the secrets store that holds the core's key for each tenant's instance")),
                sessionKeys = SessionKeys.parse(
                    required(SESSION_KEY, "the key that seals sessions, 32 random bytes in base64, from the secrets store"),
                    SESSION_KEY,
                    lookup(SESSION_KEY_ALSO_ACCEPTED),
                    SESSION_KEY_ALSO_ACCEPTED,
                ),
            )
        }
    }
}
