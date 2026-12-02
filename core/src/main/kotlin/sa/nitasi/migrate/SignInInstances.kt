package sa.nitasi.migrate

import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/*
 * Each tenant's Zitadel instance, made by the command that creates tenants (docs/sign-in.md,
 * "Setting up a tenant", P1-02 step 3). The running core never makes or changes an instance, and
 * never holds the key that does.
 */

/** How a host is written as an origin: `https://{host}` in production, `http://{host}:8180` on a developer machine. */
class OriginForm private constructor(private val scheme: String, private val port: Int?) {

    fun of(host: String) = "$scheme://$host" + (port?.let { ":$it" } ?: "")

    /** False on a developer machine and in the pipeline, which have no certificates. */
    val secure: Boolean get() = scheme == "https"

    override fun toString() = of("{host}")

    companion object {
        private val form = Regex("^(https?)://\\{host}(?::([1-9][0-9]{0,4}))?$")

        fun parse(setting: String, value: String): OriginForm {
            val match = form.matchEntire(value)
                ?: throw IllegalArgumentException("$setting \"$value\" is not written like https://{host} or http://{host}:8180")
            val port = match.groupValues[2].takeIf { it.isNotEmpty() }?.toInt()
            require(port == null || port <= 65535) { "$setting \"$value\" has a port above 65535" }
            return OriginForm(match.groupValues[1], port)
        }
    }
}

/**
 * Where the command reaches Zitadel and how it proves itself there. Zitadel is reached inside the
 * cell, never through the gateway, which exposes no administration (docs/sign-in.md, "Zitadel
 * itself").
 */
class SignInSettings(
    /** Zitadel inside the cell, such as `http://zitadel:8080`. */
    val apiUrl: URI,
    /** Zitadel's own external address, which every token for its System API names: `https://login.nitasi.sa`. */
    val audience: String,
    /** The System API user of this command, as Zitadel's settings declare it with its public key. */
    val systemUser: String,
    /** That user's private key, a PEM file in PKCS#8 form. Only this command holds it. */
    val systemKeyFile: Path,
    /** How a sign-in address is reached from a browser. */
    val signInOrigin: OriginForm,
    /** How a tenant's web address is reached from a browser. */
    val tenantOrigin: OriginForm,
    /** Where each tenant's application key is put, under the name that the catalogue records. */
    val keysDirectory: Path,
) {
    companion object {
        const val API_URL = "NITASI_ZITADEL_API_URL"
        const val AUDIENCE = "NITASI_ZITADEL_AUDIENCE"
        const val SYSTEM_USER = "NITASI_ZITADEL_SYSTEM_USER"
        const val SYSTEM_KEY_FILE = "NITASI_ZITADEL_SYSTEM_KEY_FILE"
        const val SIGN_IN_ORIGIN = "NITASI_SIGN_IN_ORIGIN"
        const val TENANT_ORIGIN = "NITASI_TENANT_ORIGIN"
        const val KEYS_DIRECTORY = "NITASI_SIGN_IN_KEYS_DIR"

        private val origin = Regex("^https?://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[1-9][0-9]{0,4})?$")
        private val user = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

        fun from(lookup: (String) -> String?): SignInSettings {
            fun required(name: String, what: String) =
                lookup(name)?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("$name is not set. It is $what")
            val api = required(API_URL, "Zitadel's address inside the cell, such as http://zitadel:8080")
            val apiUri = URI(api)
            require(apiUri.scheme in setOf("http", "https") && apiUri.host != null && apiUri.rawQuery == null && apiUri.rawPath.orEmpty().trimEnd('/').isEmpty()) {
                "$API_URL \"$api\" is not an address like http://zitadel:8080, with no path"
            }
            val audience = required(AUDIENCE, "Zitadel's own external address, such as https://login.nitasi.sa")
            require(origin.matches(audience)) { "$AUDIENCE \"$audience\" is not an address like https://login.nitasi.sa, with no path" }
            val systemUser = required(SYSTEM_USER, "the name of this command's System API user in Zitadel's settings")
            require(user.matches(systemUser)) { "$SYSTEM_USER \"$systemUser\" is not lower-case letters, digits and hyphens" }
            return SignInSettings(
                apiUrl = apiUri,
                audience = audience,
                systemUser = systemUser,
                systemKeyFile = Path.of(required(SYSTEM_KEY_FILE, "the file that holds that user's private key")),
                signInOrigin = OriginForm.parse(SIGN_IN_ORIGIN, required(SIGN_IN_ORIGIN, "how a sign-in address is reached, such as https://{host}")),
                tenantOrigin = OriginForm.parse(TENANT_ORIGIN, required(TENANT_ORIGIN, "how a tenant's address is reached, such as https://{host}")),
                keysDirectory = Path.of(required(KEYS_DIRECTORY, "the directory of the secrets store where each tenant's application key is put")),
            )
        }
    }
}

/** What the tenant's first administrator is called. Only synthetic people in development and tests. */
class FirstAdmin(val email: String, val givenName: String, val familyName: String)

/** The tenant as its instance needs it: its short name, its languages, and each address with its sign-in address, the Nitasi one first. */
class TenantForSignIn(
    val shortName: String,
    val displayName: String,
    val languages: List<String>,
    val signInAddresses: Map<String, String>,
    /** Shown on the sign-in pages, light and dark; none if the tenant has not given one. */
    val logo: TenantLogo? = null,
) {
    init {
        require(signInAddresses.isNotEmpty()) { "a tenant has at least its Nitasi address" }
    }

    /** The instance's main domain: the sign-in address of the Nitasi address. */
    val primary: String get() = signInAddresses.values.first()
}

/** What the command made in Zitadel for one tenant. */
class SignInInstance(
    val instanceId: String,
    val organisationId: String,
    /** The core's application in the instance: what the catalogue records, with the name of its key. */
    val clientId: String,
    val keyName: String,
    val firstAdminId: String,
    /** The sign-in pages at the tenant's main sign-in address. */
    val signInPages: String,
    /** The one-time link by which the first administrator chooses a password and a second factor ([FirstAdminAccess.INVITATION]). */
    val invitation: String?,
    /** A made-up password, for the synthetic tenants of a developer machine only ([FirstAdminAccess.PASSWORD]). */
    val password: String?,
)

/** How the first administrator gets in: an invitation for a real customer (decision 5), a made-up password on a developer machine. */
enum class FirstAdminAccess { INVITATION, PASSWORD }

/** Zitadel answered with an error. [code] is the gRPC status code that Zitadel's REST answers carry. */
class ZitadelFailure(val status: Int, val code: Int?, message: String) : RuntimeException(message)

/** Zitadel's HTTP interfaces, as this command uses them. Plain HTTP and JSON, so that no client library stands between. */
internal class Zitadel(private val settings: SignInSettings, private val clock: Clock = Clock.systemUTC()) {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    val json: JsonMapper = JsonMapper.builder().build()
    private val systemKey: PrivateKey by lazy { Pem.privateKey(Files.readString(settings.systemKeyFile), settings.systemKeyFile.toString()) }

    /** A token of the System API user, good for five minutes (Zitadel refuses one issued more than an hour ago). */
    fun systemToken(): String {
        val now = clock.instant().epochSecond
        return Jwt.rs256(systemKey, mapOf("iss" to settings.systemUser, "sub" to settings.systemUser, "aud" to settings.audience, "iat" to now, "exp" to now + 300), json)
    }

    /** A call to the System API, which spans every instance. */
    fun system(method: String, path: String, body: Any? = null): JsonNode = send(method, path, body, systemToken(), null)

    /** A call to the instance at [host], as the holder of [token]. */
    fun instance(host: String, token: String, method: String, path: String, body: Any? = null): JsonNode = send(method, path, body, token, host)

    /** A file sent to the instance at [host] as a form (Zitadel's assets interface, for the logo). */
    fun upload(host: String, token: String, path: String, file: TenantLogo): JsonNode {
        val boundary = "nitasi" + java.util.UUID.randomUUID().toString().replace("-", "")
        val name = file.fileName.replace('"', '_')
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: ${file.contentType}\r\n\r\n"
        val body = head.toByteArray() + file.bytes + "\r\n--$boundary--\r\n".toByteArray()
        return send("POST", path, null, token, host, "multipart/form-data; boundary=$boundary", body)
    }

    private fun send(method: String, path: String, body: Any?, token: String, instanceHost: String?, contentType: String? = null, raw: ByteArray? = null): JsonNode {
        val builder = HttpRequest.newBuilder(settings.apiUrl.resolve(path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
        if (instanceHost != null) {
            // Inside the cell, the instance is named by this header (docs/sign-in.md, "Zitadel
            // itself"); the gateway removes it from every request that comes from outside.
            builder.header("x-zitadel-instance-host", instanceHost)
            builder.header("x-zitadel-public-host", instanceHost)
        }
        if (raw != null) {
            builder.header("Content-Type", contentType!!)
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(raw))
        } else if (body != null) {
            builder.header("Content-Type", "application/json")
            builder.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val text = response.body().orEmpty()
        val tree = runCatching { if (text.isBlank()) json.createObjectNode() else json.readTree(text) }.getOrElse { json.createObjectNode() }
        if (response.statusCode() !in 200..299) {
            val code = tree.get("code")?.takeIf { it.isNumber }?.asInt()
            val message = tree.get("message")?.asString() ?: text.take(300)
            throw ZitadelFailure(response.statusCode(), code, "Zitadel answered $method $path with ${response.statusCode()}: $message")
        }
        return tree
    }
}

/** A JSON Web Token signed with RS256, as Zitadel's System API takes them. */
internal object Jwt {
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    fun rs256(key: PrivateKey, claims: Map<String, Any>, json: JsonMapper): String {
        val header = base64.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val payload = base64.encodeToString(json.writeValueAsBytes(claims))
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update("$header.$payload".toByteArray())
            sign()
        }
        return "$header.$payload.${base64.encodeToString(signature)}"
    }
}

internal object Pem {
    private const val BEGIN = "-----BEGIN PRIVATE KEY-----"
    private const val END = "-----END PRIVATE KEY-----"

    /** An RSA private key in PKCS#8 PEM form. [source] names the file in a message, never its content. */
    fun privateKey(pem: String, source: String): PrivateKey {
        require(BEGIN in pem && END in pem) { "$source does not hold a private key in PKCS#8 PEM form ($BEGIN)" }
        val der = Base64.getMimeDecoder().decode(pem.substringAfter(BEGIN).substringBefore(END))
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    }
}

/**
 * Makes, sets up and removes the tenants' instances. Every setting that every instance gets is
 * here, in one place ([configure]), as docs/sign-in.md, "Settings of every instance", lists them.
 */
class SignInInstances internal constructor(
    private val settings: SignInSettings,
    private val zitadel: Zitadel,
    private val clock: Clock,
    /** How long to wait for a new instance to answer. Zitadel makes it in the background. */
    private val readyWithin: Duration,
) {
    constructor(settings: SignInSettings) : this(settings, Zitadel(settings), Clock.systemUTC(), Duration.ofSeconds(120))

    private val log = LoggerFactory.getLogger(SignInInstances::class.java)

    /** Nitasi's colours, which every instance's sign-in pages take. */
    private val colours: BrandColours by lazy { BrandColours.fromBuild() }
    private val random = SecureRandom()

    /** The name under which a tenant's application key is kept: the catalogue records it, never the key. */
    fun keyNameOf(shortName: String) = "sign-in-$shortName"

    /** True if a key of this name is in the store already, so that nothing would overwrite it. */
    fun keyExists(keyName: String): Boolean = Files.exists(keyFile(keyName))

    /**
     * Makes the tenant's instance and everything in it, or nothing: if a step fails, the instance
     * is removed again, and the message says so, or which instance is left if that fails too.
     */
    fun create(tenant: TenantForSignIn, admin: FirstAdmin, access: FirstAdminAccess): SignInInstance {
        val keyName = keyNameOf(tenant.shortName)
        check(!keyExists(keyName)) { "a key named $keyName is in the store already, at ${keyFile(keyName)}. Remove it if no tenant uses it" }
        val made = zitadel.system(
            "POST", "/system/v1/instances/_create",
            mapOf(
                // ASCII only, and with a dot, so that the domain Zitadel makes from it under its own
                // address can never equal a sign-in address, which has a single label there.
                "instanceName" to "tenant.${tenant.shortName}",
                "firstOrgName" to tenant.displayName,
                "customDomain" to tenant.primary,
                "defaultLanguage" to tenant.languages.first(),
                "machine" to mapOf(
                    "userName" to "nitasi-setup",
                    "name" to "Nitasi setup",
                    // Only for this command's run: it expires within the hour.
                    "personalAccessToken" to mapOf("expirationDate" to clock.instant().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString()),
                ),
            ),
        )
        val instanceId = made.path("instanceId").asString()
        val organisationId = made.path("details").path("resourceOwner").asString()
        val token = made.path("pat").asString()
        check(instanceId.isNotEmpty() && organisationId.isNotEmpty() && token.isNotEmpty()) { "Zitadel made an instance but did not say its ID, organisation or token" }
        log.info("{}: instance {} made at {}", tenant.shortName, instanceId, tenant.primary)
        try {
            return setUp(tenant, instanceId, organisationId, token, keyName, admin, access)
        } catch (e: Exception) {
            val removed = runCatching { removeKey(keyName); remove(instanceId) }
            throw IllegalStateException(
                "The instance of ${tenant.shortName} could not be set up, so it was " +
                    (if (removed.isSuccess) "removed again." else "left as instance $instanceId, which no address serves yet; remove it with Zitadel's System API (DeleteInstance). ${removed.exceptionOrNull()?.message}") +
                    " ${e.message}",
                e,
            )
        }
    }

    private fun setUp(tenant: TenantForSignIn, instanceId: String, organisationId: String, token: String, keyName: String, admin: FirstAdmin, access: FirstAdminAccess): SignInInstance {
        val host = tenant.primary
        awaitReady(host, token)
        // Only once the instance answers: before that, Zitadel does not know it yet, and its newer
        // AddCustomDomain answers success without giving it the domain, which then stays taken. This
        // older call refuses instead, and the domain it adds is freed when the instance is removed.
        tenant.signInAddresses.values.drop(1).forEach { domain ->
            zitadel.system("POST", "/system/v1/instances/$instanceId/domains", mapOf("domain" to domain))
        }
        configure(host, token, tenant.languages, tenant.logo)

        val project = zitadel.instance(host, token, "POST", "/management/v1/projects", mapOf("name" to "Nitasi")).path("id").asString()
        val application = zitadel.instance(
            host, token, "POST", "/management/v1/projects/$project/apps/oidc",
            mapOf(
                "name" to "Nitasi core",
                "redirectUris" to tenant.signInAddresses.keys.map { settings.tenantOrigin.of(it) + CALLBACK_PATH },
                "postLogoutRedirectUris" to tenant.signInAddresses.keys.map { settings.tenantOrigin.of(it) + "/" },
                "responseTypes" to listOf("OIDC_RESPONSE_TYPE_CODE"),
                "grantTypes" to listOf("OIDC_GRANT_TYPE_AUTHORIZATION_CODE", "OIDC_GRANT_TYPE_REFRESH_TOKEN"),
                "appType" to "OIDC_APP_TYPE_WEB",
                // The core proves itself with a key, never a shared password (docs/sign-in.md, step 5 of a sign-in).
                "authMethodType" to "OIDC_AUTH_METHOD_TYPE_PRIVATE_KEY_JWT",
                "version" to "OIDC_VERSION_1_0",
                // Zitadel takes plain-HTTP addresses only in its development mode, so it is on where the
                // tenants' addresses are plain HTTP (a developer machine, the pipeline) and never where
                // they are HTTPS. The addresses are written out, so they are matched exactly either way.
                "devMode" to !settings.tenantOrigin.secure,
                "accessTokenType" to "OIDC_TOKEN_TYPE_JWT",
                "accessTokenRoleAssertion" to false,
                "idTokenRoleAssertion" to false,
                "idTokenUserinfoAssertion" to false,
            ),
        )
        val applicationId = application.path("appId").asString()
        val clientId = application.path("clientId").asString()
        check(applicationId.isNotEmpty() && clientId.isNotEmpty()) { "Zitadel made the core's application but did not say its ID" }

        // Zitadel makes the key and shows it once. It goes into the store, under the name the catalogue records.
        val key = zitadel.instance(host, token, "POST", "/management/v1/projects/$project/apps/$applicationId/keys", mapOf("type" to "KEY_TYPE_JSON"))
        val keyFile = String(Base64.getDecoder().decode(key.path("keyDetails").asString()))
        check(zitadel.json.readTree(keyFile).path("clientId").asString() == clientId) { "the key Zitadel made is not for the core's application" }
        putKey(keyName, keyFile)

        val password = if (access == FirstAdminAccess.PASSWORD) madeUpPassword() else null
        val user = zitadel.instance(
            host, token, "POST", "/v2/users/new",
            buildMap {
                put("organizationId", organisationId)
                put("username", "admin")
                put("human", buildMap {
                    put("profile", mapOf("givenName" to admin.givenName, "familyName" to admin.familyName, "preferredLanguage" to tenant.languages.first()))
                    put("email", mapOf("email" to admin.email, "isVerified" to true))
                    if (password != null) put("password", mapOf("password" to password, "changeRequired" to false))
                })
            },
        ).path("id").asString()
        check(user.isNotEmpty()) { "Zitadel made the first administrator but did not say its ID" }
        val invitation = if (access == FirstAdminAccess.INVITATION) {
            val code = zitadel.instance(host, token, "POST", "/v2/users/$user/invite_code", mapOf("returnCode" to emptyMap<String, Any>())).path("inviteCode").asString()
            check(code.isNotEmpty()) { "Zitadel made no invitation code" }
            settings.signInOrigin.of(host) + "/ui/v2/login/verify?" +
                listOf("code" to code, "userId" to user, "organization" to organisationId, "invite" to "true")
                    .joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        } else {
            null
        }
        return SignInInstance(instanceId, organisationId, clientId, keyName, user, settings.signInOrigin.of(host) + LOGIN_PAGES, invitation, password)
    }

    /** Zitadel makes a new instance in the background; its first answer can take some seconds. */
    private fun awaitReady(host: String, token: String) {
        val until = clock.instant().plus(readyWithin)
        while (true) {
            val failure = try {
                zitadel.instance(host, token, "GET", "/auth/v1/users/me")
                return
            } catch (e: ZitadelFailure) {
                e
            }
            if (clock.instant().isAfter(until)) throw IllegalStateException("the new instance at $host did not answer within ${readyWithin.seconds} seconds: ${failure.message}", failure)
            Thread.sleep(1000)
        }
    }

    /** The settings of every instance (docs/sign-in.md, "Settings of every instance"), then read back. */
    private fun configure(host: String, token: String, languages: List<String>, logo: TenantLogo?) {
        fun call(method: String, path: String, body: Any? = null, alreadySo: Int? = null) {
            try {
                zitadel.instance(host, token, method, path, body)
            } catch (e: ZitadelFailure) {
                // Zitadel refuses a change that changes nothing; the read-back below shows what is set.
                if (alreadySo == null || e.code != alreadySo) throw e
            }
        }
        call(
            "PUT", "/admin/v1/policies/login",
            // Zitadel replaces the whole policy, so every field is given.
            mapOf(
                "allowUsernamePassword" to true,
                "allowRegister" to false,
                "allowExternalIdp" to false,
                "forceMfa" to true,
                "forceMfaLocalOnly" to false,
                "passwordlessType" to "PASSWORDLESS_TYPE_ALLOWED",
                "hidePasswordReset" to false,
                "ignoreUnknownUsernames" to true,
                "defaultRedirectUri" to "",
                // No check outlives a session of the core (12 hours, decision 7).
                "passwordCheckLifetime" to "${SESSION_HOURS * 3600}s",
                "externalLoginCheckLifetime" to "${SESSION_HOURS * 3600}s",
                "mfaInitSkipLifetime" to "0s",
                "secondFactorCheckLifetime" to "${SESSION_HOURS * 3600}s",
                "multiFactorCheckLifetime" to "${SESSION_HOURS * 3600}s",
                "allowDomainDiscovery" to false,
                "disableLoginWithEmail" to false,
                "disableLoginWithPhone" to true,
            ),
            alreadySo = FAILED_PRECONDITION,
        )
        call("POST", "/admin/v1/policies/login/second_factors", mapOf("type" to "SECOND_FACTOR_TYPE_RECOVERY_CODES"), alreadySo = ALREADY_EXISTS)
        // No codes by email or SMS.
        listOf(3, 4).forEach { call("DELETE", "/admin/v1/policies/login/second_factors/$it", alreadySo = NOT_FOUND) }
        call(
            "PUT", "/admin/v1/policies/password/complexity",
            mapOf("minLength" to MIN_PASSWORD_LENGTH, "hasUppercase" to false, "hasLowercase" to false, "hasNumber" to false, "hasSymbol" to false),
            alreadySo = FAILED_PRECONDITION,
        )
        call("PUT", "/admin/v1/policies/password/age", mapOf("maxAgeDays" to 0, "expireWarnDays" to 0), alreadySo = FAILED_PRECONDITION)
        call("PUT", "/admin/v1/policies/password/lockout", mapOf("maxPasswordAttempts" to MAX_ATTEMPTS, "maxOtpAttempts" to MAX_ATTEMPTS), alreadySo = FAILED_PRECONDITION)
        call(
            "PUT", "/admin/v1/settings/oidc",
            mapOf(
                "accessTokenLifetime" to "${TOKEN_MINUTES * 60}s",
                "idTokenLifetime" to "${TOKEN_MINUTES * 60}s",
                "refreshTokenIdleExpiration" to "${IDLE_MINUTES * 60}s",
                "refreshTokenExpiration" to "${SESSION_HOURS * 3600}s",
            ),
            alreadySo = FAILED_PRECONDITION,
        )
        call("PUT", "/admin/v1/restrictions", mapOf("disallowPublicOrgRegistration" to true, "allowedLanguages" to mapOf("list" to languages)), alreadySo = FAILED_PRECONDITION)
        // A relative address, so that each sign-in address sends people to its own sign-in pages.
        call("PUT", "/v2/features/instance", mapOf("loginV2" to mapOf("required" to true, "baseUri" to LOGIN_PAGES)))
        // Branding: Nitasi's colours, from the web app's design tokens, and the tenant's logo. Zitadel keeps
        // a draft and shows the active policy, so it is activated once all of it is in.
        call(
            "PUT", "/admin/v1/policies/label",
            mapOf(
                "primaryColor" to colours.of(colours.light, "primary"),
                "backgroundColor" to colours.of(colours.light, "canvas"),
                "warnColor" to colours.of(colours.light, "critical"),
                "fontColor" to colours.of(colours.light, "ink"),
                "primaryColorDark" to colours.of(colours.dark, "primary"),
                "backgroundColorDark" to colours.of(colours.dark, "canvas"),
                "warnColorDark" to colours.of(colours.dark, "critical"),
                "fontColorDark" to colours.of(colours.dark, "ink"),
                "hideLoginNameSuffix" to false,
                // Light or dark as the person's device says.
                "themeMode" to "THEME_MODE_AUTO",
            ),
            alreadySo = FAILED_PRECONDITION,
        )
        if (logo != null) {
            zitadel.upload(host, token, "/assets/v1/instance/policy/label/logo", logo)
            zitadel.upload(host, token, "/assets/v1/instance/policy/label/logo/dark", logo)
        }
        call("POST", "/admin/v1/policies/label/_activate", emptyMap<String, Any>())

        fun problems(): List<String> = buildList {
            // The branding as the sign-in pages read it: the active one.
            val branding = zitadel.instance(host, token, "GET", "/v2/settings/branding").path("settings")
            listOf("lightTheme" to colours.light, "darkTheme" to colours.dark).forEach { (theme, expected) ->
                listOf("primaryColor" to "primary", "backgroundColor" to "canvas", "warnColor" to "critical", "fontColor" to "ink").forEach { (name, token) ->
                    val found = branding.path(theme).path(name).asString().lowercase()
                    if (found != colours.of(expected, token)) add("the $theme $name of the sign-in pages is $found, not ${colours.of(expected, token)}")
                }
                if ((logo != null) != branding.path(theme).path("logoUrl").asString().isNotEmpty()) {
                    add(if (logo != null) "the $theme logo is not set" else "a $theme logo is set that was not given")
                }
            }
            // Zitadel 4 offers token exchange to every application that is given the grant, and no
            // longer lets it be switched off. The core's application is not given it, and nobody may
            // act as another person.
            val security = zitadel.instance(host, token, "GET", "/admin/v1/policies/security").path("policy")
            if (security.path("enableImpersonation").asBoolean()) add("one person may act as another (impersonation)")
            val login = zitadel.instance(host, token, "GET", "/admin/v1/policies/login").path("policy")
            if (!login.path("forceMfa").asBoolean()) add("a second factor is not required")
            if (login.path("allowRegister").asBoolean()) add("people may register themselves")
            if (login.path("allowExternalIdp").asBoolean()) add("other identity providers are allowed")
            val factors: Set<String> = login.path("secondFactors").values().mapTo(HashSet<String>()) { factor: JsonNode -> factor.asString() }
            if ("SECOND_FACTOR_TYPE_RECOVERY_CODES" !in factors) add("recovery codes are not offered")
            if ("SECOND_FACTOR_TYPE_OTP_EMAIL" in factors || "SECOND_FACTOR_TYPE_OTP_SMS" in factors) add("codes by email or SMS are offered: $factors")
            val minLength = zitadel.instance(host, token, "GET", "/admin/v1/policies/password/complexity").path("policy").path("minLength").asString()
            if (minLength != MIN_PASSWORD_LENGTH.toString()) add("passwords may be shorter than $MIN_PASSWORD_LENGTH ($minLength)")
            val lockout = zitadel.instance(host, token, "GET", "/admin/v1/policies/lockout").path("policy").path("maxPasswordAttempts").asString()
            if (lockout != MAX_ATTEMPTS.toString()) add("the lockout is not after $MAX_ATTEMPTS attempts ($lockout)")
            val loginPages = zitadel.instance(host, token, "GET", "/v2/features/instance").path("loginV2")
            if (!loginPages.path("required").asBoolean() || loginPages.path("baseUri").asString() != LOGIN_PAGES) {
                add("the instance does not send people to the sign-in pages at its own address ($loginPages)")
            }
        }
        // Zitadel answers reads from views that it brings up to date shortly after each change, so a
        // setting just made may not show at once. Read until all show, for up to [SETTLE_SECONDS].
        val until = clock.instant().plusSeconds(SETTLE_SECONDS)
        var found = problems()
        while (found.isNotEmpty() && clock.instant().isBefore(until)) {
            Thread.sleep(500)
            found = problems()
        }
        check(found.isEmpty()) { "the instance at $host was not set as every instance must be: " + found.joinToString("; ") }
    }

    /** Removes an instance with everything in it, and frees its domains. One that is gone already is no error. */
    fun remove(instanceId: String) {
        try {
            zitadel.system("POST", "/zitadel.instance.v2.InstanceService/DeleteInstance", mapOf("instanceId" to instanceId))
            log.info("Instance {} removed", instanceId)
        } catch (e: ZitadelFailure) {
            if (e.code != NOT_FOUND && e.status != 404) throw e
        }
    }

    /** Takes a tenant's application key out of the store. */
    fun removeKey(keyName: String) {
        Files.deleteIfExists(keyFile(keyName))
    }

    private fun keyFile(keyName: String): Path = settings.keysDirectory.resolve("$keyName.json")

    /** Written whole or not at all, and readable by its owner alone where the file system allows it. */
    private fun putKey(keyName: String, content: String) {
        Files.createDirectories(settings.keysDirectory)
        val target = keyFile(keyName)
        val temporary = Files.createTempFile(settings.keysDirectory, ".$keyName", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------")) }
            Files.writeString(temporary, content)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun madeUpPassword(): String {
        val letters = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..20).map { letters[random.nextInt(letters.length)] }.joinToString("")
    }

    companion object {
        /** Where Zitadel sends people back to the core after they sign in (docs/sign-in.md, "How a sign-in works"). */
        const val CALLBACK_PATH = "/api/sign-in/callback"
        const val LOGIN_PAGES = "/ui/v2/login/"
        const val MIN_PASSWORD_LENGTH = 12
        const val MAX_ATTEMPTS = 10
        const val TOKEN_MINUTES = 5
        const val IDLE_MINUTES = 30
        const val SESSION_HOURS = 12

        /** How long Zitadel's views may take to show a change. */
        private const val SETTLE_SECONDS = 60L

        // The gRPC status codes that Zitadel's answers carry.
        private const val NOT_FOUND = 5
        private const val ALREADY_EXISTS = 6
        private const val FAILED_PRECONDITION = 9
    }
}
