package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** The command's own rules, which need no database: what it accepts, and how it reads its options. */
class CreateTenantTest {

    private val domain = "nitasi.test"

    private fun request(
        shortName: String = "demo-clinic",
        languages: List<String> = listOf("ar", "en"),
        domains: List<String> = emptyList(),
        facility: FirstFacility = FirstFacility("MAIN", "المنشأة الرئيسية", "Main facility"),
        nameEn: String = "Synthetic Clinic",
        admin: FirstAdmin = FirstAdmin("admin@synthetic.example", "Synthetic", "Administrator"),
    ) = NewTenant(shortName, "عيادة تجريبية", nameEn, "nitasi_shared_01", languages, domains, firstFacility = facility, firstAdmin = admin)

    private fun problems(request: NewTenant) = TenantRules.problems(request, domain)

    @Test
    fun `a complete request has no problem`() {
        assertThat(problems(request())).isEmpty()
        assertThat(problems(request(domains = listOf("portal.demo-clinic.example"), languages = listOf("en")))).isEmpty()
    }

    @Test
    fun `a short name is part of an address, so it must be one`() {
        listOf("Demo-Clinic", "demo_clinic", "-demo", "demo-", "demo.clinic", "", "a".repeat(64), "عيادة").forEach {
            assertThat(problems(request(shortName = it))).describedAs(it).anyMatch { p -> p.contains("--short-name") }
        }
        assertThat(problems(request(shortName = "a".repeat(63)))).isEmpty()
    }

    @Test
    fun `a customer's own domain is a plain lower-case address and not the Nitasi one`() {
        listOf("Portal.Example.com", "https://portal.example.com", "portal.example.com:8080", "portal.example.com/x", "localhost", "10.0.0.1", "").forEach {
            assertThat(problems(request(domains = listOf(it)))).describedAs(it).anyMatch { p -> p.contains("--domain") }
        }
        assertThat(problems(request(domains = listOf("demo-clinic.$domain")))).anyMatch { it.contains("the Nitasi address") }
        assertThat(problems(request(domains = listOf("a.example.com", "a.example.com")))).anyMatch { it.contains("twice") }
    }

    @Test
    fun `each address signs in at its own sign-in address, in the same site`() {
        assertThat(SignInAddresses.of("demo-clinic.$domain", "demo-clinic", domain)).isEqualTo("demo-clinic.login.$domain")
        assertThat(SignInAddresses.of("his-hospital.example", "demo-clinic", domain)).isEqualTo("login.his-hospital.example")
        // An own domain under the base domain is still an own domain.
        assertThat(SignInAddresses.of("portal.demo-clinic.$domain", "demo-clinic", domain)).isEqualTo("login.portal.demo-clinic.$domain")
    }

    @Test
    fun `nothing takes the place of Nitasi's own sign-in address or the ones under it`() {
        assertThat(problems(request(shortName = "login"))).anyMatch { it.contains("--short-name \"login\" is kept") }
        listOf("login.$domain", "demo.login.$domain", "a.b.login.$domain").forEach {
            assertThat(problems(request(domains = listOf(it)))).describedAs(it).anyMatch { p -> p.contains("is under login.$domain") }
        }
        // Names that only look alike are free.
        assertThat(problems(request(shortName = "login-clinic", domains = listOf("login.example.com", "xlogin.$domain")))).isEmpty()
    }

    @Test
    fun `an address that is the sign-in address of another of the tenant's addresses is refused`() {
        assertThat(problems(request(domains = listOf("his.example", "login.his.example"))))
            .anyMatch { it.contains("\"login.his.example\" is the sign-in address of \"his.example\"") }
    }

    @Test
    fun `an address with no room for its sign-in address is refused`() {
        // 253 characters in all: an address, but too long to have login. in front of it.
        val long = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(58), "sa").joinToString(".")
        assertThat(long).hasSize(253)
        assertThat(problems(request(domains = listOf(long)))).singleElement().satisfies({ assertThat(it).contains("has no room for its sign-in address") })
    }

    @Test
    fun `the sign-in page offers the languages that the catalogue allows`() {
        listOf(listOf("ar"), listOf("en"), listOf("ar", "en"), listOf("en", "ar")).forEach { assertThat(problems(request(languages = it))).isEmpty() }
        listOf(emptyList(), listOf("fr"), listOf("ar", "ar"), listOf("ar", "en", "fr"), listOf("AR")).forEach {
            assertThat(problems(request(languages = it))).describedAs("$it").anyMatch { p -> p.contains("--languages") }
        }
    }

    @Test
    fun `names are held to the rule of the tables`() {
        listOf("", " Padded", "Padded ", "Tab\there", "a".repeat(201)).forEach {
            assertThat(problems(request(nameEn = it))).describedAs(it).anyMatch { p -> p.contains("--name-en") }
        }
        assertThat(problems(request(nameEn = "a".repeat(200)))).isEmpty()
    }

    @Test
    fun `the first administrator has an email address and names that the instance accepts`() {
        listOf("", "admin", "admin@", "@synthetic.example", "admin@Synthetic.Example", "admin@localhost", "a b@synthetic.example", "admin@synthetic.example ").forEach {
            assertThat(problems(request(admin = FirstAdmin(it, "A", "B")))).describedAs(it).anyMatch { p -> p.contains("--admin-email") }
        }
        assertThat(problems(request(admin = FirstAdmin("first.last+x@hospital.example.sa", "A", "B")))).isEmpty()
        assertThat(problems(request(admin = FirstAdmin("a@synthetic.example", " A", "B")))).anyMatch { it.contains("--admin-given-name") }
        assertThat(problems(request(admin = FirstAdmin("a@synthetic.example", "A", "")))).anyMatch { it.contains("--admin-family-name") }
    }

    @Test
    fun `the first facility has a code and a time zone that the module accepts`() {
        listOf("main", "-MAIN", "MAIN-", "MA IN", "", "A".repeat(21)).forEach {
            assertThat(problems(request(facility = FirstFacility(it, "أ", "A")))).describedAs(it).anyMatch { p -> p.contains("--facility-code") }
        }
        listOf("Riyadh", "Asia/Nowhere", "UTC", "Asia/Riyadh ", "").forEach {
            assertThat(problems(request(facility = FirstFacility("MAIN", "أ", "A", it)))).describedAs(it).anyMatch { p -> p.contains("--time-zone") }
        }
        assertThat(problems(request(facility = FirstFacility("MAIN", "أ", "A", "Asia/Dubai")))).isEmpty()
    }

    @Test
    fun `options are read strictly`() {
        val parsed = CommandOptions.parse(
            arrayOf("--short-name=demo", "--domain=a.example.com", "--domain=b.example.com"),
            CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED,
        )
        assertThat(parsed["short-name"]).containsExactly("demo")
        assertThat(parsed["domain"]).containsExactly("a.example.com", "b.example.com")

        fun refused(vararg args: String) = assertThatThrownBy { CommandOptions.parse(arrayOf(*args), CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED) }
        refused("--short-nam=demo").hasMessageContaining("Unknown option --short-nam")
        refused("short-name=demo").hasMessageContaining("is not an option")
        refused("--short-name").hasMessageContaining("is not an option")
        refused("--short-name=a", "--short-name=b").hasMessageContaining("--short-name is given twice")
    }

    @Test
    fun `a request is built from the options, with the defaults the design names`() {
        val options = CommandOptions.parse(
            arrayOf(
                "--short-name=demo", "--name-ar=عيادة", "--name-en=Clinic", "--database=nitasi_shared_01",
                "--facility-code=MAIN", "--facility-name-ar=رئيسية", "--facility-name-en=Main",
                "--admin-email=admin@synthetic.example", "--admin-given-name=Synthetic", "--admin-family-name=Administrator",
            ),
            CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED,
        )
        val built = CreateTenantOptions.request(options)
        assertThat(built.languages).containsExactly("ar", "en")
        assertThat(built.ownDomains).isEmpty()
        assertThat(built.legalNameEn).isEqualTo("Clinic")
        assertThat(built.firstFacility.timeZone).isEqualTo("Asia/Riyadh")
        assertThat(built.firstAdmin.email).isEqualTo("admin@synthetic.example")
        assertThat(built.firstAdmin.familyName).isEqualTo("Administrator")
        // No logo unless one is given.
        assertThat(built.logo).isNull()
        // A real customer's first administrator gets an invitation, never a password.
        assertThat(built.firstAdminAccess).isEqualTo(FirstAdminAccess.INVITATION)

        val missing = CommandOptions.parse(arrayOf("--short-name=demo"), CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED)
        assertThatThrownBy { CreateTenantOptions.request(missing) }.hasMessage("--name-ar is required")
        // A tenant cannot be made without someone to sign in first.
        val noAdmin = CommandOptions.parse(
            arrayOf(
                "--short-name=demo", "--name-ar=عيادة", "--name-en=Clinic", "--database=nitasi_shared_01",
                "--facility-code=MAIN", "--facility-name-ar=رئيسية", "--facility-name-en=Main",
            ),
            CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED,
        )
        assertThatThrownBy { CreateTenantOptions.request(noAdmin) }.hasMessage("--admin-email is required")
    }

    @Test
    fun `a logo is read from the file the option names, before anything is written`(@org.junit.jupiter.api.io.TempDir directory: java.nio.file.Path) {
        val file = directory.resolve("clinic.svg").also { java.nio.file.Files.writeString(it, "<svg xmlns=\"http://www.w3.org/2000/svg\"/>") }
        fun request(logo: String) = CreateTenantOptions.request(
            CommandOptions.parse(
                arrayOf(
                    "--short-name=demo", "--name-ar=عيادة", "--name-en=Clinic", "--database=nitasi_shared_01",
                    "--facility-code=MAIN", "--facility-name-ar=رئيسية", "--facility-name-en=Main",
                    "--admin-email=admin@synthetic.example", "--admin-given-name=Synthetic", "--admin-family-name=Administrator",
                    "--logo=$logo",
                ),
                CreateTenantOptions.SINGLE, CreateTenantOptions.REPEATED,
            ),
        )
        assertThat(request(file.toString()).logo!!.contentType).isEqualTo("image/svg+xml")
        assertThatThrownBy { request(directory.resolve("missing.png").toString()) }.isInstanceOf(Exception::class.java)
        assertThatThrownBy { request(directory.resolve("clinic.gif").toString()) }.hasMessageContaining("not a .png, .jpg or .svg")
    }

    @Test
    fun `the base domain must be set, and must be a domain`() {
        assertThatThrownBy { TenantCreation.from { null } }.hasMessageContaining(TenantCreation.BASE_DOMAIN)
        assertThatThrownBy { TenantCreation.from(settings("localhost:8080")) }.hasMessageContaining("is not a domain with")
        assertThatThrownBy { TenantCreation.from(settings("Nitasi")) }.hasMessageContaining("is not a domain with")
        // Upper case is read as the lower case that the catalogue keeps.
        TenantCreation.from(settings("Nitasi.SA"))
    }

    private fun settings(baseDomain: String): (String) -> String? = (mapOf(
        TenantCreation.BASE_DOMAIN to baseDomain,
        MigrationSettings.CATALOGUE_URL to "jdbc:postgresql://localhost:5432/x",
        MigrationSettings.CATALOGUE_USER to "u",
        MigrationSettings.CATALOGUE_PASSWORD to "p",
    ) + SignInSettingsTest.complete)::get
}
