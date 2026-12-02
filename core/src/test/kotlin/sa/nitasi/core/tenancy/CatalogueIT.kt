package sa.nitasi.core.tenancy

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import sa.nitasi.core.DatabaseRoleCheck
import sa.nitasi.core.ScratchTenantDatabase
import sa.nitasi.core.TestDatabases
import sa.nitasi.core.TestDatabases.use
import sa.nitasi.migrate.CatalogueMigrations

/**
 * The catalogue (docs/tenancy.md, "Where data lives"): the real one in development and the
 * pipeline, and a scratch one built by the real migrations, where the tests write synthetic
 * tenants and plant faults. Only synthetic names and addresses are used.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CatalogueIT {

    private val scratch = ScratchTenantDatabase("catalogue", CatalogueMigrations::migrate)
    private val tables = listOf("tenant_database", "tenant", "tenant_address")

    @BeforeAll
    fun createScratch() = scratch.create()

    @AfterAll
    fun removeScratch() = scratch.remove()

    // The real catalogue

    @Test
    fun `the catalogue is migrated, and its tables belong to the owner role`() {
        val settings = TestDatabases.migrationSettings()
        TestDatabases.connect(settings.catalogueUrl, settings.catalogueUser, settings.cataloguePassword).use { owner ->
            tables.forEach { table ->
                val tableOwner = owner.queryForObject(
                    "select pg_get_userbyid(relowner) from pg_class where oid = to_regclass(?)",
                    String::class.java,
                    "public.$table",
                )
                assertThat(tableOwner).describedAs(table).isEqualTo(settings.catalogueUser)
            }
            assertThat(CatalogueStructure.findProblems(owner)).isEmpty()
        }
    }

    @Test
    fun `the core's login to the catalogue keeps the role rules, and can only read`() {
        coreLogin().use { core ->
            assertThat(DatabaseRoleCheck.findProblems(core)).isEmpty()
            core.queryForList("select id, kind, host, port, database_name, credential_name from tenant_database limit 1")
            assertRefused(core, "select owner_credential_name from tenant_database")
            assertRefused(core, "select * from tenant_database")
            tables.forEach { table ->
                if (table != "tenant_database") core.queryForList("select * from $table limit 1")
                assertRefused(core, "delete from $table")
                assertRefused(core, "truncate $table")
            }
            assertRefused(core, "update tenant set status = 'active'")
            assertRefused(core, "insert into tenant_address (host, tenant_id) values ('x.example.sa', uuidv7())")
            assertRefused(core, "create table not_allowed (id int)")
        }
    }

    // What the tables accept and refuse, in the scratch catalogue

    @Test
    fun `a dedicated database takes one tenant, a shared one many`(): Unit = scratch.asOwner { owner ->
        val dedicated = database(owner, "dedicated", "scratch_dedicated")
        val shared = database(owner, "shared", "scratch_shared")
        try {
            tenant(owner, "hospital-one", dedicated, "dedicated")
            assertRefused(owner, tenantSql("hospital-two", dedicated, "dedicated"), "tenant_one_in_each_dedicated_database")

            tenant(owner, "clinic-one", shared, "shared")
            tenant(owner, "clinic-two", shared, "shared")

            // The tenant must say the database's true kind, so the one-tenant rule cannot be dodged.
            assertRefused(owner, tenantSql("clinic-three", dedicated, "shared"), "foreign key")
            // And a database's kind cannot change under its tenants.
            assertRefused(owner, "update tenant_database set kind = 'shared' where id = '$dedicated'", "foreign key")
        } finally {
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    @Test
    fun `nothing is deleted by itself`(): Unit = scratch.asOwner { owner ->
        val shared = database(owner, "shared", "scratch_cascade")
        try {
            val clinic = tenant(owner, "clinic-cascade", shared, "shared")
            owner.update("insert into tenant_address (host, tenant_id) values ('clinic-cascade.nitasi.example', '$clinic')")

            assertRefused(owner, "delete from tenant_database", "foreign key")
            assertRefused(owner, "delete from tenant", "foreign key")
        } finally {
            owner.execute("delete from tenant_address")
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    @Test
    fun `a database's address and credential are names, never a connection string or a password`(): Unit = scratch.asOwner { owner ->
        listOf(
            "credential_name" to "nitasi/db?password=hunter2",
            "credential_name" to "user:hunter2@db",
            "credential_name" to "Hunter2!",
            "credential_name" to "",
            "owner_credential_name" to "nitasi/db?password=hunter2",
            "owner_credential_name" to "Hunter2!",
            "owner_credential_name" to "",
            // The owner role's credential is never the core's own login (rule R1).
            "owner_credential_name" to "nitasi/db/scratch",
            "host" to "jdbc:postgresql://db",
            "host" to "db:5432",
            "host" to "DB.example.sa",
            "database_name" to "nitasi;drop",
            "database_name" to "Nitasi",
        ).forEach { (column, value) ->
            val values = mutableMapOf(
                "host" to "db.example.sa",
                "database_name" to "scratch_names",
                "credential_name" to "nitasi/db/scratch",
                "owner_credential_name" to "nitasi/owner/scratch",
            )
            values[column] = value
            assertRefused(
                owner,
                "insert into tenant_database (kind, host, database_name, credential_name, owner_credential_name) " +
                    "values ('shared', '${values["host"]}', '${values["database_name"]}', '${values["credential_name"]}', " +
                    "'${values["owner_credential_name"]}')",
                "check constraint",
            )
        }
    }

    @Test
    fun `a tenant's ID, short name, languages and logo are checked`(): Unit = scratch.asOwner { owner ->
        val shared = database(owner, "shared", "scratch_checks")
        try {
            fun refused(column: String, value: String) = assertRefused(
                owner,
                tenantSql("clinic-checked", shared, "shared", column to value),
                "constraint",
            )
            refused("id", "'aaaaaaaa-0000-0000-0000-000000000001'") // another variant: PostgreSQL gives no version
            refused("id", "'0196f3a2-7c1e-4d4b-9a10-2b3c4d5e6f70'") // version 4
            refused("id", "'00000000-0000-0000-0000-000000000000'")
            refused("short_name", "'Clinic'")
            refused("short_name", "'-clinic'")
            refused("short_name", "'clinic.one'")
            refused("status", "'open'")
            refused("display_name_ar", "' '")
            refused("languages", "'{}'")
            refused("languages", "'{ar,ar}'")
            refused("languages", "'{fr}'")
            refused("logo", "'\\x00'::bytea") // a logo with no type
            refused("logo_type", "'image/png'") // a type with no logo

            val svg = tenantSql("clinic-logo", shared, "shared", "logo" to "'\\x3c737667'::bytea", "logo_type" to "'image/svg+xml'")
            assertRefused(owner, svg, "constraint")
            val tooLarge = tenantSql("clinic-logo", shared, "shared", "logo" to "decode(repeat('00', 262145), 'hex')", "logo_type" to "'image/png'")
            assertRefused(owner, tooLarge, "constraint")

            tenant(owner, "clinic-checked", shared, "shared")
            val languages = owner.queryForObject("select languages::text || ' ' || status from tenant", String::class.java)
            assertThat(languages).isEqualTo("{ar,en} setting_up")
        } finally {
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    @Test
    fun `a web address is a full name in lower case, with no scheme, port or path`(): Unit = scratch.asOwner { owner ->
        val shared = database(owner, "shared", "scratch_addresses")
        try {
            val clinic = tenant(owner, "clinic-address", shared, "shared")
            listOf(
                "clinic.nitasi.sa",
                "demo-clinic.nitasi.sa",
                "portal.clinic-own-domain.example",
            ).forEach { owner.update("insert into tenant_address (host, tenant_id) values (?, '$clinic')", it) }

            listOf(
                "Clinic.nitasi.sa",
                "https://clinic.nitasi.sa",
                "clinic.nitasi.sa:443",
                "clinic.nitasi.sa/path",
                "localhost",
                "clinic..nitasi.sa",
                "-clinic.nitasi.sa",
            ).forEach { host ->
                assertRefused(owner, "insert into tenant_address (host, tenant_id) values ('$host', '$clinic')", "check constraint")
            }
            // One address leads to one tenant.
            val other = tenant(owner, "clinic-other", shared, "shared")
            assertRefused(owner, "insert into tenant_address (host, tenant_id) values ('clinic.nitasi.sa', '$other')", "tenant_address_pkey")
        } finally {
            owner.execute("delete from tenant_address")
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    @Test
    fun `a sign-in address is a full name too, belongs to one address, and is never that address`(): Unit = scratch.asOwner { owner ->
        val shared = database(owner, "shared", "scratch_sign_in")
        try {
            val clinic = tenant(owner, "clinic-sign-in", shared, "shared")
            fun insert(host: String, signIn: String?) =
                "insert into tenant_address (host, tenant_id, sign_in_host) values ('$host', '$clinic', ${signIn?.let { "'$it'" } ?: "null"})"
            owner.execute(insert("clinic.nitasi.sa", "clinic.login.nitasi.sa"))
            owner.execute(insert("portal.clinic.example", "login.portal.clinic.example"))
            // An address made before sign-in addresses were kept has none, and is not refused for it.
            owner.execute(insert("older.clinic.example", null))

            listOf(
                "Clinic.login.nitasi.sa",
                "https://clinic.login.nitasi.sa",
                "clinic.login.nitasi.sa:443",
                "clinic.login.nitasi.sa/path",
                "localhost",
                "-clinic.login.nitasi.sa",
                "a".repeat(250) + ".sa",
            ).forEachIndexed { i, signIn -> assertRefused(owner, insert("bad-$i.clinic.example", signIn), "check constraint") }
            // An address is not its own sign-in address.
            assertRefused(owner, insert("same.clinic.example", "same.clinic.example"), "check constraint")
            // One sign-in address belongs to one address.
            assertRefused(owner, insert("second.clinic.example", "clinic.login.nitasi.sa"), "tenant_address_sign_in_host_key")
            // And the core may not give one.
            assertThat(owner.queryForObject("select has_column_privilege('${scratch.login}', 'tenant_address', 'sign_in_host', 'update')", Boolean::class.java)).isFalse()
        } finally {
            owner.execute("delete from tenant_address")
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    @Test
    fun `a tenant's instance, application and key name come all together, each once, and never from the core`(): Unit = scratch.asOwner { owner ->
        val shared = database(owner, "shared", "scratch_instances")
        try {
            val clinic = tenant(owner, "clinic-instance", shared, "shared")
            val other = tenant(owner, "clinic-instance-b", shared, "shared")
            fun give(tenant: Any, instance: String?, client: String?, key: String?) =
                "update tenant set sign_in_instance_id = ${instance?.let { "'$it'" } ?: "null"}, " +
                    "sign_in_client_id = ${client?.let { "'$it'" } ?: "null"}, sign_in_key_name = ${key?.let { "'$it'" } ?: "null"} where id = '$tenant'"

            owner.execute(give(clinic, "350000000000000001", "350000000000000002@nitasi", "sign-in-clinic-instance"))
            // A tenant made before instances were kept has none.
            assertThat(owner.queryForObject("select sign_in_instance_id is null from tenant where id = '$other'", Boolean::class.java)).isTrue()

            // All three or none.
            assertRefused(owner, give(other, "350000000000000003", null, null), "tenant_sign_in_complete")
            assertRefused(owner, give(other, null, "350000000000000004@nitasi", "sign-in-b"), "tenant_sign_in_complete")
            assertRefused(owner, give(other, "350000000000000003", "350000000000000004@nitasi", null), "tenant_sign_in_complete")
            // Each in its own form: Zitadel's IDs are digits, and a key name is a plain name, never a path or a key.
            listOf(
                give(other, "abc", "c@nitasi", "sign-in-b"),
                give(other, "1".repeat(41), "c@nitasi", "sign-in-b"),
                give(other, "35", "c nitasi", "sign-in-b"),
                give(other, "35", "c@nitasi", "../sign-in-b"),
                give(other, "35", "c@nitasi", "Sign-In-B"),
                give(other, "35", "c@nitasi", "-----BEGIN PRIVATE KEY-----"),
            ).forEach { assertRefused(owner, it, "check constraint") }
            // One instance and one key for each tenant.
            assertRefused(owner, give(other, "350000000000000001", "35@nitasi", "sign-in-b"), "tenant_sign_in_instance_key")
            assertRefused(owner, give(other, "36", "36@nitasi", "sign-in-clinic-instance"), "tenant_sign_in_key_name_key")
            // The core reads them, and may change none.
            listOf("sign_in_instance_id", "sign_in_client_id", "sign_in_key_name").forEach { column ->
                assertThat(owner.queryForObject("select has_column_privilege('${scratch.login}', 'tenant', '$column', 'select')", Boolean::class.java)).describedAs(column).isTrue()
                assertThat(owner.queryForObject("select has_column_privilege('${scratch.login}', 'tenant', '$column', 'update')", Boolean::class.java)).describedAs(column).isFalse()
            }
        } finally {
            owner.execute("delete from tenant")
            owner.execute("delete from tenant_database")
        }
    }

    // The rules can fail

    @Test
    fun `the scratch catalogue keeps the rules before any fault is planted`() {
        assertThat(scratch.asOwner { CatalogueStructure.findProblems(it) }).isEmpty()
        assertThat(scratch.asCore { DatabaseRoleCheck.findProblems(it) }).isEmpty()
    }

    private class Fault(val name: String, val plant: String, val remove: String, val rule: String, val about: String, val asSuperuser: Boolean = false)

    private val faults = listOf(
        Fault("the core's group may add tenants", "grant insert on tenant to nitasi_core", "revoke insert on tenant from nitasi_core", "C2", "public.tenant"),
        Fault("the core's login may change addresses", "grant update on tenant_address to ${scratch.login}", "revoke update on tenant_address from ${scratch.login}", "C2", "${scratch.login} on public.tenant_address"),
        Fault("the core's group may pass reading on", "grant select on tenant to nitasi_core with grant option", "revoke grant option for select on tenant from nitasi_core", "C2", "public.tenant"),
        Fault(
            "the core's group may read the name of an owner credential",
            "grant select (owner_credential_name) on tenant_database to nitasi_core",
            "revoke select (owner_credential_name) on tenant_database from nitasi_core",
            "C6",
            "tenant_database.owner_credential_name",
        ),
        Fault("everyone may read the databases", "grant select on tenant_database to public", "revoke select on tenant_database from public", "C3", "public.tenant_database (SELECT)"),
        Fault("a column for a password", "alter table tenant_database add column db_password text", "alter table tenant_database drop column db_password", "C4", "tenant_database.db_password"),
        Fault("a connection string", "alter table tenant_database add column jdbc_url text", "alter table tenant_database drop column jdbc_url", "C4", "tenant_database.jdbc_url"),
        Fault(
            "a function that runs as its owner",
            "create function scratch_add_tenant() returns void language sql security definer as 'select'",
            "drop function scratch_add_tenant()",
            "C5",
            "scratch_add_tenant()",
        ),
        Fault(
            "a rule on a table",
            "create rule scratch_rule as on update to tenant_address do also select 1",
            "drop rule scratch_rule on tenant_address",
            "C5",
            "scratch_rule on public.tenant_address",
        ),
        Fault(
            "a table owned by another role",
            "alter table tenant_address owner to ${scratch.login}",
            "alter table tenant_address owner to ${scratch.owner}",
            "C1",
            "tenant_address (${scratch.login})",
            asSuperuser = true,
        ),
        Fault(
            "an owner that bypasses row-level security",
            "alter role ${scratch.owner} bypassrls",
            "alter role ${scratch.owner} nobypassrls",
            "C1",
            scratch.owner,
            asSuperuser = true,
        ),
    )

    @TestFactory
    fun `each planted fault is named`(): List<DynamicTest> = faults.map { fault ->
        DynamicTest.dynamicTest(fault.name) {
            run(fault.plant, fault.asSuperuser)
            try {
                assertThat(scratch.asAdmin { CatalogueStructure.findProblems(it) }).anySatisfy {
                    assertThat(it).startsWith("${fault.rule}: ").contains(fault.about)
                }
            } finally {
                run(fault.remove, fault.asSuperuser)
            }
            assertThat(scratch.asAdmin { CatalogueStructure.findProblems(it) }).describedAs("after removing the fault").isEmpty()
        }
    }

    // Helpers

    private fun run(statement: String, asSuperuser: Boolean) {
        if (asSuperuser) scratch.asAdmin { it.execute(statement) } else scratch.asOwner { it.execute(statement) }
    }

    private fun coreLogin() = TestDatabases.connect(
        TestDatabases.setting("NITASI_CATALOGUE_DB_URL"),
        TestDatabases.setting("NITASI_CATALOGUE_DB_USER"),
        TestDatabases.setting("NITASI_CATALOGUE_DB_PASSWORD"),
    )

    private fun database(owner: JdbcTemplate, kind: String, name: String): String =
        owner.queryForObject(
            "insert into tenant_database (kind, host, database_name, credential_name, owner_credential_name) " +
                "values (?, 'db.example.sa', ?, ?, ?) returning id::text",
            String::class.java,
            kind,
            name,
            "nitasi/db/$name",
            "nitasi/owner/$name",
        )!!

    private fun tenantSql(shortName: String, database: String, kind: String, vararg changes: Pair<String, String>): String {
        val values = linkedMapOf(
            "short_name" to "'$shortName'",
            "database_id" to "'$database'",
            "database_kind" to "'$kind'",
            "display_name_ar" to "'عيادة تجريبية'",
            "display_name_en" to "'Synthetic clinic'",
        )
        values.putAll(changes)
        return "insert into tenant (${values.keys.joinToString()}) values (${values.values.joinToString()}) returning id::text"
    }

    private fun tenant(owner: JdbcTemplate, shortName: String, database: String, kind: String): String =
        owner.queryForObject(tenantSql(shortName, database, kind), String::class.java)!!

    private fun assertRefused(jdbc: JdbcTemplate, statement: String, reason: String = "permission denied") {
        assertThatThrownBy { jdbc.execute(statement) }
            .describedAs(statement)
            .rootCause()
            .hasMessageContaining(reason)
    }
}
