package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.entry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.simple.JdbcClient
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.asTenant
import sa.nitasi.core.organisation.Code
import sa.nitasi.core.organisation.NewFacility
import sa.nitasi.core.organisation.OrganisationEvents
import sa.nitasi.core.organisation.Names
import sa.nitasi.core.organisation.internal.JdbcOrganisation
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.TenantNotServed
import sa.nitasi.core.tenancy.routing.ScratchCell
import sa.nitasi.core.tenancy.routing.SignInClient
import tools.jackson.databind.JsonNode
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

/**
 * The command that creates a tenant (docs/tenancy.md, "Creating a tenant"), over a scratch cell
 * built by the real migrations: a catalogue, a shared database that already holds two synthetic
 * clinics, a dedicated one that holds a synthetic hospital, and three more dedicated databases
 * that are registered and empty. Nothing here touches the development databases.
 *
 * What is proven: what the command writes and where, that the core reads it as it reads any
 * tenant's data, and that each way it can fail leaves the cell as the design says.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class CreateTenantIT {

    private val cell = ScratchCell("create")
    private val emptyOne = ScratchTenantDatabase("create_d2")
    private val emptyTwo = ScratchTenantDatabase("create_d3")
    private val emptyThree = ScratchTenantDatabase("create_d4")
    private val domain = TestSignIn.baseDomain("create")

    /** The customers' own domains of this run, apart from every other run's in Zitadel. */
    private val own = "${TestSignIn.run}.example"

    private lateinit var routing: ScratchCell.Routing
    private lateinit var creation: TenantCreation

    /** The scratch owners' logins, by the credential name the scratch register gives them. */
    private val owners = CredentialSource { name ->
        listOf(cell.shared, cell.dedicated, emptyOne, emptyTwo, emptyThree).firstOrNull { "scratch/owner/${it.database}" == name }?.ownerCredential
            ?: throw IllegalStateException("No such scratch credential: $name")
    }

    @BeforeAll
    fun start() {
        cell.create()
        listOf(emptyOne, emptyTwo, emptyThree).forEach {
            it.create()
            cell.registerAt(cell.serverHost, cell.serverPort, it, "dedicated")
        }
        creation = creationWith(TestSignIn.instances(keys))
        routing = cell.routing()
        assertThat(routing.refresh()).isTrue()
    }

    @AfterAll
    fun stop() {
        runCatching { TestSignIn.removeInstances(cell.catalogue, creation.signIn) }
        routing.close()
        listOf(emptyOne, emptyTwo, emptyThree).forEach { it.remove() }
        cell.remove()
    }

    /** The secrets store of this class: where the command puts each tenant's application key. */
    private val keys: Path = Files.createTempDirectory("nitasi-create-keys")

    private fun creationWith(signIn: SignInInstances): TenantCreation {
        val owner = cell.catalogue.ownerCredential
        return TenantCreation(MigrationSettings(cell.catalogue.jdbcUrl, owner.user, owner.password), owners, domain, signIn)
    }

    /** Zitadel's System API, as the command's own user, to see what is there. */
    private val zitadel by lazy { Zitadel(TestSignIn.settings(keys)) }

    /** The IDs of the instances that hold [domain] (a sign-in address), which is none or one. */
    private fun instancesAt(domain: String): List<String> =
        zitadel.system("POST", "/system/v1/instances/_search", mapOf("queries" to listOf(mapOf("domainQuery" to mapOf("domains" to listOf(domain))))))
            .path("result").values().map { it.path("id").asString() }

    /**
     * Zitadel answers reads from views that it brings up to date shortly after each change: waits
     * up to a minute for [check] to pass.
     */
    private fun <T> eventually(check: () -> T): T {
        val until = Instant.now().plusSeconds(60)
        while (true) {
            try {
                return check()
            } catch (e: AssertionError) {
                if (Instant.now().isAfter(until)) throw e
                Thread.sleep(500)
            }
        }
    }

    /** Every domain of the instance [id]. */
    private fun domainsOf(id: String): List<String> =
        zitadel.system("POST", "/system/v1/instances/$id/domains/_search", emptyMap<String, Any>())
            .path("result").values().map { it.path("domain").asString() }

    private val facility = FirstFacility("MAIN", "المنشأة الرئيسية", "Main facility", "Asia/Riyadh")

    private fun tenant(shortName: String, database: String = cell.shared.database, domains: List<String> = emptyList(), languages: List<String> = listOf("ar", "en"), logo: TenantLogo? = null) =
        NewTenant(shortName, "عيادة $shortName", "Synthetic $shortName", database, languages, domains, firstFacility = facility, firstAdmin = TestSignIn.admin, logo = logo)

    /** A 1 by 1 pixel PNG, made up for the tests: a synthetic tenant's logo. */
    private val logo = TenantLogo(
        "logo.png", "image/png",
        Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="),
    )

    /** A value of the web app's design tokens, read from the file by the test's own way: [name] after the first [after] in it. */
    private fun token(name: String, after: String = ""): String {
        val text = Files.readString(Path.of("..", "web", "src", "styles.css"))
        return Regex("--color-$name: *(#[0-9a-fA-F]{6})").find(text, if (after.isEmpty()) 0 else text.indexOf(after))!!.groupValues[1].lowercase()
    }

    /** The sign-in pages of the tenant at [host] as a browser asks for them, through the proxy that stands in for the gateway. */
    private fun signInPage(host: String, path: String, language: String? = null): HttpResponse<String> {
        val proxy = System.getenv("NITASI_TEST_SIGN_IN_PROXY") ?: "http://127.0.0.1:8180"
        val request = HttpRequest.newBuilder(java.net.URI.create(proxy + path))
            .header("Host", "$host:8180")
            .timeout(Duration.ofSeconds(60))
        if (language != null) request.header("Accept-Language", language)
        // HTTP/1.1: the sign-in pages do not take the upgrade to h2c that Java offers by default.
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun catalogueRows(sql: String, vararg args: Any) = cell.catalogue.asOwner { it.queryForList(sql, *args) }

    private fun tenantCount() = cell.catalogue.asOwner { it.queryForObject("select count(*) from tenant", Long::class.java)!! }
    private fun addressCount() = cell.catalogue.asOwner { it.queryForObject("select count(*) from tenant_address", Long::class.java)!! }

    /** What a tenant's database holds of it, read as the owner role with the tenant set. */
    private fun inDatabase(database: ScratchTenantDatabase, id: UUID, sql: String) =
        database.asOwner { owner -> owner.asTenant(id) { it.queryForList(sql) } }

    // What it writes

    @Test
    fun `creates a tenant in a shared database, active, with its addresses and its first facility`() {
        val created = creation.create(tenant("new-clinic", domains = listOf("portal.new-clinic.$own"), languages = listOf("en", "ar")))

        val row = catalogueRows("select * from tenant where id = ?", created.id).single()
        assertThat(row["status"]).isEqualTo("active")
        assertThat(row["short_name"]).isEqualTo("new-clinic")
        assertThat(row["database_kind"]).isEqualTo("shared")
        assertThat(row["display_name_en"]).isEqualTo("Synthetic new-clinic")
        assertThat(row["languages"].toString()).isEqualTo("{en,ar}")
        assertThat(row["database_id"]).isEqualTo(cell.sharedId)
        assertThat(catalogueRows("select host, sign_in_host from tenant_address where tenant_id = ? order by host", created.id).map { it["host"] to it["sign_in_host"] })
            .containsExactly("new-clinic.$domain" to "new-clinic.login.$domain", "portal.new-clinic.$own" to "login.portal.new-clinic.$own")
        assertThat(created.addresses).containsExactly("new-clinic.$domain", "portal.new-clinic.$own")
        assertThat(created.signInAddresses).containsExactly(
            entry("new-clinic.$domain", "new-clinic.login.$domain"), entry("portal.new-clinic.$own", "login.portal.new-clinic.$own"),
        )

        // The core reads them with the rest of the catalogue: each address its own, and nothing for an address it does not know.
        assertThat(routing.refresh()).isTrue()
        val snapshot = routing.catalogue.snapshot!!
        assertThat(snapshot.signInAddressOf("new-clinic.$domain")).isEqualTo("new-clinic.login.$domain")
        assertThat(snapshot.signInAddressOf("portal.new-clinic.$own")).isEqualTo("login.portal.new-clinic.$own")
        assertThat(snapshot.signInAddressOf("new-clinic.login.$domain")).isNull()
        assertThat(snapshot.signInAddressOf("nowhere.$domain")).isNull()

        // The same ID in the tenant's own database, with its first facility and the event for it.
        assertThat(inDatabase(cell.shared, created.id, "select id, legal_name_en from tenant").single()["legal_name_en"]).isEqualTo("Synthetic new-clinic")
        val facilities = inDatabase(cell.shared, created.id, "select id, tenant_id, code, name_en, time_zone, active from facility")
        assertThat(facilities).hasSize(1)
        assertThat(facilities.single()["id"]).isEqualTo(created.facilityId)
        assertThat(facilities.single()["tenant_id"]).isEqualTo(created.id)
        assertThat(facilities.single()["code"]).isEqualTo("MAIN")
        assertThat(facilities.single()["time_zone"]).isEqualTo("Asia/Riyadh")
        assertThat(facilities.single()["active"]).isEqualTo(true)
        val event = inDatabase(cell.shared, created.id, "select event_type, aggregate_type, aggregate_id from outbox_event").single()
        assertThat(event["event_type"]).isEqualTo(OrganisationEvents.FACILITY_ADDED)
        assertThat(event["aggregate_type"]).isEqualTo(OrganisationEvents.FACILITY)
        assertThat(event["aggregate_id"]).isEqualTo(created.facilityId.toString())
    }

    @Test
    fun `the core serves the new tenant after its next reading of the catalogue, and its data stays its own`() {
        val first = creation.create(tenant("served-one"))
        val second = creation.create(tenant("served-two"))
        assertThat(routing.refresh()).isTrue()

        fun facilityIds(tenant: UUID) = routing.asTenant(TenantId.of(tenant)) { it.queryForList("select id from facility", UUID::class.java) }
        assertThat(facilityIds(first.id)).containsExactly(first.facilityId)
        assertThat(facilityIds(second.id)).containsExactly(second.facilityId)
        // The two clinics that were there before see none of it, and it sees none of theirs.
        assertThat(facilityIds(cell.clinicA.value)).doesNotContain(first.facilityId, second.facilityId)
        assertThat(routing.asTenant(TenantId.of(first.id)) { it.queryForList("select id from tenant", UUID::class.java) }).containsExactly(first.id)
    }

    @Test
    fun `the first facility's event is the one the organisation module writes, and the module carries on from it`() {
        val created = creation.create(tenant("module-clinic"))
        assertThat(routing.refresh()).isTrue()
        val organisation = JdbcOrganisation(JdbcClient.create(routing.dataSource))
        val id = TenantId.of(created.id)

        val written = routing.asTenant(id) { organisation.facilities().single() }
        assertThat(written.code.value).isEqualTo("MAIN")
        assertThat(written.timeZone).isEqualTo(ZoneId.of("Asia/Riyadh"))

        // A facility added by the module afterwards has an event of the same shape.
        TenantBinder.bind(id) {
            routing.transactions.execute { organisation.addFacility(NewFacility(Code.of("NORTH"), Names("الشمال", "North"), ZoneId.of("Asia/Riyadh"))) }
        }
        val keys = "select event_type, (select array_agg(k order by k) from jsonb_object_keys(payload) k)::text as keys, payload ->> 'schemaVersion' as version from outbox_event order by id"
        val events = routing.asTenant(id) { it.queryForList(keys) }
        assertThat(events).hasSize(2)
        assertThat(events.map { it["event_type"] }).containsOnly(OrganisationEvents.FACILITY_ADDED)
        assertThat(events[0]["keys"]).isEqualTo(events[1]["keys"])
        assertThat(events[0]["version"]).isEqualTo(events[1]["version"])
    }

    @Test
    fun `a dedicated database takes its one tenant, with its own domain as well`() {
        val created = creation.create(tenant("hospital-d", emptyOne.database, listOf("portal.hospital-d.$own")))

        assertThat(catalogueRows("select database_kind, status from tenant where id = ?", created.id).single())
            .containsEntry("database_kind", "dedicated").containsEntry("status", "active")
        assertThat(inDatabase(emptyOne, created.id, "select code from facility").map { it["code"] }).containsExactly("MAIN")
        assertThat(emptyOne.asAdmin { it.queryForObject("select count(*) from tenant", Long::class.java) }).isNotZero()
    }

    // Its instance in Zitadel

    private fun keyFile(keyName: String): Path = keys.resolve("$keyName.json")

    @Test
    fun `makes the tenant's instance at its sign-in addresses, with the core's application, its key in the store, and an invitation`() {
        val created = creation.create(tenant("instance-clinic", domains = listOf("portal.instance-clinic.$own")))
        val signIn = created.signIn
        val nitasiSignIn = "instance-clinic.login.$domain"

        // The catalogue records the instance, the application and the name of the key, never the key.
        val row = catalogueRows("select sign_in_instance_id, sign_in_client_id, sign_in_key_name from tenant where id = ?", created.id).single()
        assertThat(row).containsEntry("sign_in_instance_id", signIn.instanceId)
            .containsEntry("sign_in_client_id", signIn.clientId)
            .containsEntry("sign_in_key_name", "sign-in-instance-clinic")
        assertThat(signIn.keyName).isEqualTo("sign-in-instance-clinic")

        // The key is in the store under that name, and is the application's.
        val key = zitadel.json.readTree(Files.readString(keyFile(signIn.keyName)))
        assertThat(key.path("clientId").asString()).isEqualTo(signIn.clientId)
        assertThat(key.path("key").asString()).startsWith("-----BEGIN RSA PRIVATE KEY-----")

        // The instance answers at both sign-in addresses and no other address of the tenant.
        eventually { assertThat(instancesAt(nitasiSignIn)).containsExactly(signIn.instanceId) }
        eventually { assertThat(instancesAt("login.portal.instance-clinic.$own")).containsExactly(signIn.instanceId) }
        eventually {
            assertThat(domainsOf(signIn.instanceId)).contains(nitasiSignIn, "login.portal.instance-clinic.$own")
                .doesNotContain("instance-clinic.$domain", "portal.instance-clinic.$own")
        }

        // A real customer's first administrator gets a one-time invitation at the Nitasi sign-in address, and no password.
        assertThat(signIn.password).isNull()
        assertThat(signIn.signInPages).isEqualTo("http://$nitasiSignIn:8180/ui/v2/login/")
        assertThat(signIn.invitation).startsWith("http://$nitasiSignIn:8180/ui/v2/login/verify?code=")
            .contains("&userId=${signIn.firstAdminId}&", "&organization=${signIn.organisationId}&")
            .endsWith("&invite=true")

        // The core reads the application with the rest of the tenant.
        assertThat(routing.refresh()).isTrue()
        assertThat(routing.catalogue.snapshot!!.tenants.getValue(TenantId.of(created.id)).signInClient)
            .isEqualTo(SignInClient(signIn.clientId, signIn.keyName))
    }

    /**
     * Zitadel as the sign-in pages see it, with their own System API user, which reads every
     * instance's settings. Not the command's: it reads them apart from the command's own check.
     */
    private val pages by lazy {
        Zitadel(SignInSettings.from { name ->
            when (name) {
                SignInSettings.SYSTEM_USER -> "login-client"
                SignInSettings.SYSTEM_KEY_FILE -> Path.of(lookupOf(name)!!).resolveSibling("login-client.pem").toString()
                else -> lookupOf(name)
            }
        })
    }

    @Test
    fun `each instance is set as every instance must be, as its sign-in pages read it`() {
        val created = creation.create(tenant("settings-clinic", languages = listOf("en", "ar")))
        val host = "settings-clinic.login.$domain"
        val token = pages.systemToken()
        fun read(path: String) = pages.instance(host, token, "GET", path)

        val login = read("/v2/settings/login").path("settings")
        assertThat(login.path("forceMfa").asBoolean()).describedAs("a second factor for everyone").isTrue()
        assertThat(login.path("allowRegister").asBoolean()).describedAs("registration").isFalse()
        assertThat(login.path("allowExternalIdp").asBoolean()).describedAs("other identity providers").isFalse()
        assertThat(login.path("allowDomainDiscovery").asBoolean()).describedAs("domain discovery").isFalse()
        assertThat(login.path("ignoreUnknownUsernames").asBoolean()).describedAs("unknown user names not told apart").isTrue()
        assertThat(login.path("passwordCheckLifetime").asString()).isEqualTo("43200s")
        assertThat(login.path("secondFactorCheckLifetime").asString()).isEqualTo("43200s")
        assertThat(login.path("secondFactors").values().map { it.asString() })
            .contains("SECOND_FACTOR_TYPE_RECOVERY_CODES")
            .doesNotContain("SECOND_FACTOR_TYPE_OTP_EMAIL", "SECOND_FACTOR_TYPE_OTP_SMS")

        assertThat(read("/v2/settings/password/complexity").path("settings").path("minLength").asString()).isEqualTo("12")
        assertThat(read("/v2/settings/lockout").path("settings").path("maxPasswordAttempts").asString()).isEqualTo("10")
        assertThat(read("/v2/settings/security").path("settings").path("enableImpersonation").asBoolean()).describedAs("impersonation").isFalse()
        val loginPages = read("/v2/features/instance").path("loginV2")
        assertThat(loginPages.path("required").asBoolean()).isTrue()
        assertThat(loginPages.path("baseUri").asString()).isEqualTo("/ui/v2/login/")
        // The tenant's first language is the default of its sign-in pages.
        assertThat(read("/v2/settings").path("defaultLanguage").asString()).isEqualTo("en")
        eventually { assertThat(instancesAt(host)).containsExactly(created.signIn.instanceId) }
    }

    @Test
    fun `each instance's sign-in pages have Nitasi's colours from the design tokens, light and dark, and the tenant's logo`() {
        creation.create(tenant("brand-clinic", logo = logo))
        creation.create(tenant("plain-clinic"))
        val token = pages.systemToken()
        fun branding(host: String) = pages.instance(host, token, "GET", "/v2/settings/branding").path("settings")

        val dark = "@media (prefers-color-scheme: dark)"
        val branded = branding("brand-clinic.login.$domain")
        listOf("lightTheme" to "", "darkTheme" to dark).forEach { (theme, after) ->
            assertThat(branded.path(theme).path("primaryColor").asString()).describedAs("$theme primary").isEqualTo(token("primary", after))
            assertThat(branded.path(theme).path("backgroundColor").asString()).describedAs("$theme background").isEqualTo(token("canvas", after))
            assertThat(branded.path(theme).path("fontColor").asString()).describedAs("$theme font").isEqualTo(token("ink", after))
            assertThat(branded.path(theme).path("warnColor").asString()).describedAs("$theme warning").isEqualTo(token("critical", after))
            // The tenant's own logo, which the instance serves at its own sign-in address.
            val logoUrl = branded.path(theme).path("logoUrl").asString()
            assertThat(logoUrl).describedAs("$theme logo").startsWith("http").contains("brand-clinic.login.$domain")
            val address = java.net.URI.create(logoUrl)
            val served = signInPage("brand-clinic.login.$domain", address.rawPath + (address.rawQuery?.let { "?$it" } ?: ""))
            assertThat(served.statusCode()).describedAs("$theme logo served").isEqualTo(200)
            assertThat(served.headers().firstValue("Content-Type").orElse("")).startsWith("image/")
        }
        // A tenant without a logo shows none, and has the same colours.
        val plain = branding("plain-clinic.login.$domain")
        assertThat(plain.path("lightTheme").path("logoUrl").asString()).isEmpty()
        assertThat(plain.path("lightTheme").path("primaryColor").asString()).isEqualTo(token("primary"))
    }

    @Test
    fun `an instance whose first language is Arabic shows its sign-in pages right to left, and English ones left to right`() {
        creation.create(tenant("arabic-first", languages = listOf("ar", "en")))
        creation.create(tenant("english-first", languages = listOf("en", "ar")))
        val arabic = "arabic-first.login.$domain"
        val english = "english-first.login.$domain"
        fun html(response: HttpResponse<String>) = Regex("<html[^>]*>").find(response.body())?.value ?: "no <html> in: " + response.body().take(200)

        eventually {
            // The first language is the default: no choice of the browser is needed.
            assertThat(html(signInPage(arabic, "/ui/v2/login/loginname"))).contains("lang=\"ar\"").contains("dir=\"rtl\"")
            assertThat(html(signInPage(english, "/ui/v2/login/loginname"))).contains("lang=\"en\"").contains("dir=\"ltr\"")
        }
        // The language of the person's browser, when the instance allows it, decides, and the direction follows.
        assertThat(html(signInPage(arabic, "/ui/v2/login/loginname", "en"))).contains("lang=\"en\"").contains("dir=\"ltr\"")
        assertThat(html(signInPage(english, "/ui/v2/login/loginname", "ar"))).contains("lang=\"ar\"").contains("dir=\"rtl\"")
        // The page itself is in Arabic, not only laid out for it.
        assertThat(signInPage(arabic, "/ui/v2/login/loginname").body()).containsPattern("[\\u0600-\\u06FF]{3,}")
        // Two logos on every page: the customer's (a placeholder, as this tenant has none) and Nitasi's.
        assertThat(signInPage(arabic, "/ui/v2/login/loginname").body()).contains("customer-logo-placeholder").contains("nitasi-logo")
        // The Accounts page has a way back.
        assertThat(signInPage(english, "/ui/v2/login/accounts", "en").body()).contains(">Back</span>")
        assertThat(signInPage(arabic, "/ui/v2/login/accounts").body()).contains("data-testid=\"brand-header\"")
    }

    @Test
    fun `each instance sends people to its own sign-in pages, and back only to the tenant's own addresses`() {
        val created = creation.create(tenant("pages-clinic", domains = listOf("portal.pages-clinic.$own")))
        val host = "pages-clinic.login.$domain"

        // Its issuer is its own sign-in address, so that the tokens of one tenant name that tenant.
        val discovery = zitadel.json.readTree(signInHttp(host, "GET", "/.well-known/openid-configuration").body())
        assertThat(discovery.path("issuer").asString()).isEqualTo("http://$host:8180")

        fun authorize(redirect: String) = signInHttp(
            host, "GET",
            "/oauth/v2/authorize?client_id=${URLEncoder.encode(created.signIn.clientId, Charsets.UTF_8)}&response_type=code&scope=openid" +
                "&redirect_uri=${URLEncoder.encode(redirect, Charsets.UTF_8)}&state=s",
        )
        // From each of the tenant's addresses, to the sign-in pages at the address that asked.
        listOf("http://pages-clinic.$domain:8080", "http://portal.pages-clinic.$own:8080").forEach { origin ->
            eventually {
                val answer = authorize("$origin/api/sign-in/callback")
                assertThat(answer.statusCode()).describedAs("$origin: ${answer.body().take(300)}").isEqualTo(302)
                assertThat(answer.headers().firstValue("Location").orElse("")).describedAs(origin).matches("^(http://${Regex.escape(host)}:8180)?/ui/v2/login/.*")
            }
        }
        // Never back to an address that is not the tenant's.
        listOf("http://elsewhere.$own:8080/api/sign-in/callback", "http://pages-clinic.$domain:8080/other").forEach { redirect ->
            val answer = authorize(redirect)
            assertThat(answer.headers().firstValue("Location").orElse("")).describedAs(redirect).doesNotStartWith(redirect.substringBefore("/api").substringBefore("/other"))
        }
    }

    @Test
    fun `the core's key proves the core at its own tenant's instance and at no other`() {
        val first = creation.create(tenant("key-one"))
        val second = creation.create(tenant("key-two"))

        fun introspect(atHost: String, keyName: String): Int {
            val issuer = zitadel.json.readTree(signInHttp(atHost, "GET", "/.well-known/openid-configuration").body()).path("issuer").asString()
            val key = zitadel.json.readTree(Files.readString(keyFile(keyName)))
            val assertion = clientAssertion(key, issuer)
            val form = mapOf(
                "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
                "client_assertion" to assertion,
                "token" to "not-a-token",
            ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
            return signInHttp(atHost, "POST", "/oauth/v2/introspect", form).statusCode()
        }

        // At its own instance, Zitadel knows the core and answers (an unknown token is simply not active).
        eventually { assertThat(introspect("key-one.login.$domain", first.signIn.keyName)).isEqualTo(200) }
        eventually { assertThat(introspect("key-two.login.$domain", second.signIn.keyName)).isEqualTo(200) }
        // At another tenant's instance, the same key proves nothing.
        // (Zitadel answers 400 or 401 for a client it does not know.)
        assertThat(introspect("key-two.login.$domain", first.signIn.keyName)).isIn(400, 401)
        assertThat(introspect("key-one.login.$domain", second.signIn.keyName)).isIn(400, 401)
    }

    @Test
    fun `refuses a tenant whose key name is in the store already, before it writes anything`() {
        Files.createDirectories(keys)
        Files.writeString(keyFile("sign-in-keyed"), "{}")
        try {
            assertNothingWritten({ creation.create(tenant("keyed")) }, "a key named sign-in-keyed is in the store already")
            // Refused before the catalogue was written, not taken out of it again.
            assertThatThrownBy { creation.create(tenant("keyed")) }.hasMessageStartingWith("Nothing was created: a key named sign-in-keyed")
            eventually { assertThat(instancesAt("keyed.login.$domain")).isEmpty() }
            // And the key that was there is left as it was.
            assertThat(Files.readString(keyFile("sign-in-keyed"))).isEqualTo("{}")
        } finally {
            Files.delete(keyFile("sign-in-keyed"))
        }
    }

    @Test
    fun `when Zitadel cannot be reached, nothing is left anywhere`() {
        val unreachable = SignInSettings.from { name ->
            if (name == SignInSettings.API_URL) "http://127.0.0.1:9" else lookupOf(name)
        }
        val tenants = tenantCount()
        val addresses = addressCount()
        assertThatThrownBy { creationWith(SignInInstances(unreachable)).create(tenant("unreached")) }
            .hasMessageContaining("Nothing was created in Zitadel, so the tenant was taken out of the catalogue again.")
        assertThat(tenantCount()).isEqualTo(tenants)
        assertThat(addressCount()).isEqualTo(addresses)
        assertThat(Files.exists(keyFile("sign-in-unreached"))).isFalse()
    }

    @Test
    fun `when the instance cannot be set up, it is removed again, and so is the tenant`() {
        // A stray instance, made by hand, holds the sign-in address of the tenant's own domain.
        val stray = zitadel.system(
            "POST", "/system/v1/instances/_create",
            mapOf(
                "instanceName" to "stray.${TestSignIn.run}",
                "firstOrgName" to "Stray",
                "customDomain" to "login.portal.stray.$own",
                "machine" to mapOf("userName" to "stray", "name" to "Stray"),
            ),
        ).path("instanceId").asString()
        try {
            val tenants = tenantCount()
            assertThatThrownBy { creation.create(tenant("stray-clinic", domains = listOf("portal.stray.$own"))) }
                .hasMessageContaining("could not be set up, so it was removed again.")
                .hasMessageContaining("Nothing was created in Zitadel, so the tenant was taken out of the catalogue again.")
            assertThat(tenantCount()).isEqualTo(tenants)
            eventually { assertThat(instancesAt("stray-clinic.login.$domain")).isEmpty() }
            assertThat(Files.exists(keyFile("sign-in-stray-clinic"))).isFalse()
            eventually { assertThat(instancesAt("login.portal.stray.$own")).containsExactly(stray) }
        } finally {
            creation.signIn.remove(stray)
        }
    }

    /** A setting as the machine or the pipeline gives it. */
    private fun lookupOf(name: String): String? = if (name == SignInSettings.KEYS_DIRECTORY) keys.toString() else System.getenv(name)

    /** A request to a tenant's instance at its sign-in address [host], as a browser or the core would make it, inside the cell. */
    private fun signInHttp(host: String, method: String, path: String, form: String? = null): HttpResponse<String> {
        val settings = TestSignIn.settings(keys)
        val request = HttpRequest.newBuilder(settings.apiUrl.resolve(path))
            .header("x-zitadel-instance-host", host)
            .header("x-zitadel-public-host", "$host:8180")
            .timeout(Duration.ofSeconds(30))
        if (form != null) {
            request.header("Content-Type", "application/x-www-form-urlencoded").method(method, HttpRequest.BodyPublishers.ofString(form))
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody())
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** What the core will send to prove itself (RFC 7523): a token signed with its application key, for the instance's issuer. */
    private fun clientAssertion(key: JsonNode, issuer: String): String {
        val now = Instant.now().epochSecond
        val pkcs1 = Base64.getMimeDecoder().decode(key.path("key").asString().substringAfter("-----BEGIN RSA PRIVATE KEY-----").substringBefore("-----END RSA PRIVATE KEY-----"))
        val private = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Pkcs1.toPkcs8(pkcs1)))
        val claims = mapOf("iss" to key.path("clientId").asString(), "sub" to key.path("clientId").asString(), "aud" to issuer, "iat" to now, "exp" to now + 60)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString(zitadel.json.writeValueAsBytes(mapOf("alg" to "RS256", "typ" to "JWT", "kid" to key.path("keyId").asString())))
        val payload = encoder.encodeToString(zitadel.json.writeValueAsBytes(claims))
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(private)
            update("$header.$payload".toByteArray())
            sign()
        }
        return "$header.$payload.${encoder.encodeToString(signature)}"
    }

    // What it refuses, before it writes anything

    private fun assertNothingWritten(refused: () -> Unit, message: String) {
        val tenants = tenantCount()
        val addresses = addressCount()
        assertThatThrownBy(refused).hasMessageContaining(message)
        assertThat(tenantCount()).describedAs("tenants").isEqualTo(tenants)
        assertThat(addressCount()).describedAs("addresses").isEqualTo(addresses)
    }

    @Test
    fun `refuses a short name or an address that is taken`() {
        creation.create(tenant("taken-name", domains = listOf("portal.taken.$own")))

        assertNothingWritten({ creation.create(tenant("taken-name")) }, "short name taken-name exists already (active)")
        assertNothingWritten(
            { creation.create(tenant("other-name", domains = listOf("portal.taken.$own"))) },
            "the address portal.taken.$own is taken already, as an address of another tenant",
        )
        // The Nitasi address of a tenant that exists is taken too, by whatever name it is asked for.
        assertNothingWritten({ creation.create(tenant("x", domains = listOf("taken-name.$domain"))) }, "taken-name.$domain is taken already, as an address")
    }

    @Test
    fun `an address and a sign-in address never stand for each other, across tenants`() {
        creation.create(tenant("sign-in-owner", domains = listOf("his.sign-in.$own")))

        // Another tenant's sign-in address may not become an address.
        assertNothingWritten(
            { creation.create(tenant("sign-in-a", domains = listOf("login.his.sign-in.$own"))) },
            "the address login.his.sign-in.$own is taken already, as the sign-in address of his.sign-in.$own",
        )
        // An address may not become another tenant's sign-in address: a tenant whose own domain is
        // her.sign-in (under this run's domain) would sign in at login.her.sign-in, an address already.
        creation.create(tenant("sign-in-b", domains = listOf("login.her.sign-in.$own")))
        assertNothingWritten(
            { creation.create(tenant("sign-in-c", domains = listOf("her.sign-in.$own"))) },
            "the sign-in address login.her.sign-in.$own of her.sign-in.$own is taken already, as an address of another tenant",
        )
    }

    @Test
    fun `refuses a second tenant in a dedicated database, and a database that is not registered`() {
        assertNothingWritten({ creation.create(tenant("second-hospital", cell.dedicated.database)) }, "is a dedicated database and holds a tenant already")
        assertNothingWritten({ creation.create(tenant("lost", "nitasi_nowhere")) }, "is not registered in the catalogue")
    }

    @Test
    fun `refuses a request that breaks a rule, naming each one, before it reads or writes anything`() {
        assertNothingWritten(
            { creation.create(tenant("Bad_Name", languages = listOf("fr"))) },
            "--short-name",
        )
        assertThatThrownBy { creation.create(tenant("Bad_Name", languages = listOf("fr"))) }.hasMessageContaining("--languages")
    }

    @Test
    fun `refuses a database that is behind this build`() {
        emptyTwo.asOwner { it.update("delete from flyway_schema_history where version = ?", SchemaVersion.expected().version) }
        try {
            assertNothingWritten({ creation.create(tenant("behind", emptyTwo.database)) }, "is not at the version of this build")
        } finally {
            // Put back what the plant removed, by migrating the scratch database again.
            emptyTwo.remove()
            emptyTwo.create()
        }
    }

    // What it leaves behind when it fails part-way

    @Test
    fun `a failure in the tenant's database takes the tenant out of the catalogue again`() {
        val tenants = tenantCount()
        val addresses = addressCount()
        emptyTwo.asOwner { it.execute("alter table facility add constraint planted_refusal check (false)") }
        try {
            assertThatThrownBy { creation.create(tenant("half-made", emptyTwo.database, listOf("portal.half-made.$own"))) }
                .hasMessageContaining("Nothing was created in")
                .hasMessageContaining("its instance was removed again, and the tenant was taken out of the catalogue again")
        } finally {
            emptyTwo.asOwner { it.execute("alter table facility drop constraint planted_refusal") }
        }
        assertThat(tenantCount()).isEqualTo(tenants)
        assertThat(addressCount()).isEqualTo(addresses)
        // And nothing stayed in the database: its transaction was one.
        assertThat(emptyTwo.asAdmin { it.queryForObject("select count(*) from tenant", Long::class.java) }).isZero()
        // Nor in Zitadel, nor in the store.
        eventually { assertThat(instancesAt("half-made.login.$domain")).isEmpty() }
        eventually { assertThat(instancesAt("login.portal.half-made.$own")).isEmpty() }
        assertThat(Files.exists(keyFile("sign-in-half-made"))).isFalse()
        // The name and the sign-in addresses are free again: the same request now succeeds.
        assertThat(creation.statusOf("half-made")).isNull()
        val again = creation.create(tenant("half-made", emptyTwo.database, listOf("portal.half-made.$own")))
        eventually { assertThat(instancesAt("half-made.login.$domain")).containsExactly(again.signIn.instanceId) }
    }

    @Test
    fun `when the catalogue cannot make the tenant active, the tenant stays set up and served nowhere, and the message says so`() {
        cell.catalogue.asOwner {
            it.execute("create function refuse_active() returns trigger language plpgsql as \$\$ begin raise exception 'planted refusal'; end \$\$")
            it.execute("create trigger refuse_active before update on tenant for each row when (new.status = 'active') execute function refuse_active()")
        }
        try {
            assertThatThrownBy { creation.create(tenant("unfinished")) }
                .hasMessageContaining("is still setting_up and so served nowhere")
                .hasMessageContaining("Set its status to active")
        } finally {
            cell.catalogue.asOwner {
                it.execute("drop trigger refuse_active on tenant")
                it.execute("drop function refuse_active()")
            }
        }
        assertThat(creation.statusOf("unfinished")).isEqualTo("setting_up")
        val created = catalogueRows("select id from tenant where short_name = 'unfinished'").single()["id"] as UUID

        // The tenant is in its database, and the core refuses it all the same.
        assertThat(inDatabase(cell.shared, created, "select id from facility")).hasSize(1)
        assertThat(routing.refresh()).isTrue()
        assertThatThrownBy { routing.asTenant(TenantId.of(created)) { it.queryForList("select 1") } }
            .rootCause()
            .isInstanceOfSatisfying(TenantNotServed::class.java) { assertThat(it.reason).isEqualTo(TenantNotServed.Reason.TENANT_NOT_ACTIVE) }

        // A new run is refused by name, so nothing is made twice.
        assertThatThrownBy { creation.create(tenant("unfinished")) }.hasMessageContaining("exists already (setting_up)")
    }

    // The three synthetic tenants of a developer machine

    @Test
    fun `makes the three development tenants once, and leaves them alone the next time`() {
        val wanted = DevelopmentDatabases(
            listOf("shared" to cell.shared.database, "dedicated" to emptyThree.database), cell.serverHost, cell.serverPort, "local/owner",
        )
        val before = tenantCount()

        DevelopmentTenants.create(creation, wanted)

        assertThat(tenantCount()).isEqualTo(before + 3)
        val made = catalogueRows("select short_name, status, database_kind from tenant where short_name like 'demo-%' order by short_name")
        assertThat(made.map { it["short_name"] }).containsExactly("demo-clinic-a", "demo-clinic-b", "demo-hospital-c")
        assertThat(made.map { it["status"] }).containsOnly("active")
        assertThat(made.map { it["database_kind"] }).containsExactly("shared", "shared", "dedicated")
        val signIn = "select host, sign_in_host from tenant_address where host like 'demo-%' order by host"
        assertThat(catalogueRows(signIn).map { it["host"] to it["sign_in_host"] }).containsExactly(
            "demo-clinic-a.$domain" to "demo-clinic-a.login.$domain",
            "demo-clinic-b.$domain" to "demo-clinic-b.login.$domain",
            "demo-hospital-c.$domain" to "demo-hospital-c.login.$domain",
        )

        // A developer machine whose tenants were made before sign-in addresses were kept: the next
        // run gives them theirs, and changes nothing else.
        cell.catalogue.asOwner { it.update("update tenant_address set sign_in_host = null where host in (?, ?)", "demo-clinic-a.$domain", "demo-hospital-c.$domain") }
        DevelopmentTenants.create(creation, wanted)
        assertThat(tenantCount()).isEqualTo(before + 3)
        assertThat(catalogueRows(signIn).map { it["host"] to it["sign_in_host"] }).containsExactly(
            "demo-clinic-a.$domain" to "demo-clinic-a.login.$domain",
            "demo-clinic-b.$domain" to "demo-clinic-b.login.$domain",
            "demo-hospital-c.$domain" to "demo-hospital-c.login.$domain",
        )
        assertThat(creation.fillMissingSignInAddresses("demo-clinic-a")).isZero()

        // Each has its instance, kept from the first run.
        val instances = "select short_name, sign_in_instance_id from tenant where short_name like 'demo-%' order by short_name"
        val first = catalogueRows(instances).associate { it["short_name"] to it["sign_in_instance_id"] as String? }
        assertThat(first.values).doesNotContainNull().doesNotHaveDuplicates()
        first.forEach { (short, instance) -> eventually { assertThat(instancesAt("$short.login.$domain")).describedAs("$short").containsExactly(instance) } }

        // A developer machine whose tenants were made before instances were: the next run gives
        // them one, and leaves the others as they are.
        creation.signIn.removeKey("sign-in-demo-clinic-b")
        creation.signIn.remove(first.getValue("demo-clinic-b")!!)
        cell.catalogue.asOwner {
            it.update("update tenant set sign_in_instance_id = null, sign_in_client_id = null, sign_in_key_name = null where short_name = 'demo-clinic-b'")
        }
        DevelopmentTenants.create(creation, wanted)
        val second = catalogueRows(instances).associate { it["short_name"] to it["sign_in_instance_id"] as String? }
        assertThat(second["demo-clinic-a"]).isEqualTo(first["demo-clinic-a"])
        assertThat(second["demo-hospital-c"]).isEqualTo(first["demo-hospital-c"])
        assertThat(second["demo-clinic-b"]).isNotNull().isNotEqualTo(first["demo-clinic-b"])
        eventually { assertThat(instancesAt("demo-clinic-b.login.$domain")).containsExactly(second["demo-clinic-b"]) }
        assertThat(Files.exists(keyFile("sign-in-demo-clinic-b"))).isTrue()
        // A tenant that has one is not given another.
        assertThat(creation.giveSignInInstance("demo-clinic-a", TestSignIn.admin, FirstAdminAccess.PASSWORD)).isNull()
    }

    @Test
    fun `a synthetic tenant's first administrator gets a made-up password, and a real one's never does`() {
        val made = creation.create(
            NewTenant(
                "password-clinic", "عيادة", "Synthetic password-clinic", cell.shared.database,
                firstFacility = facility, firstAdmin = TestSignIn.admin, firstAdminAccess = FirstAdminAccess.PASSWORD,
            ),
        )
        assertThat(made.signIn.invitation).isNull()
        assertThat(made.signIn.password).hasSizeGreaterThanOrEqualTo(SignInInstances.MIN_PASSWORD_LENGTH)
        assertThat(made.signIn.signInPages).isEqualTo("http://password-clinic.login.$domain:8180/ui/v2/login/")
    }

    @Test
    fun `the running core cannot create a tenant, whatever it is handed`() {
        // The core's own logins can read the catalogue and nothing more: the command needs the owner's.
        assertThatThrownBy {
            Register.inTransaction(cell.catalogue.jdbcUrl, cell.catalogue.coreCredential.user, cell.catalogue.coreCredential.password) {
                it.update("insert into tenant_address (host, tenant_id) values ('forged.nitasi.test', ?)", cell.clinicA.value)
            }
        }.rootCause().hasMessageContaining("permission denied")
    }
}
