plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    // Writes the list of every dependency (SBOM) that the security pipeline scans.
    id("org.cyclonedx.bom") version "3.6.1"
}

group = "sa.nitasi"
version = "0.1.0-SNAPSHOT"

// Tomcat 11.0.27, which Spring Boot 4.2.0 brings, has critical vulnerabilities, and 11.0.28 and
// 11.0.29 have CVE-2026-133325, which 11.0.30 fixes (tomcat.apache.org/security-11.html). Remove
// this once Spring Boot brings 11.0.30 or later.
extra["tomcat.version"] = "11.0.30"

// The PostgreSQL driver 42.7.14, which Spring Boot 4.2.0 brings, has the vulnerabilities that its
// maintainers published with 42.7.15 on 23 November 2026 (github.com/pgjdbc/pgjdbc, security
// advisories; six rated high). The databases that the dependency scan reads did not list them on
// 13 December 2026, so the scan passed. Remove this once Spring Boot brings 42.7.15 or later.
extra["postgresql.version"] = "42.7.15"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    compilerOptions {
        // Treat Spring's nullability annotations as part of the Kotlin type system.
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

repositories {
    mavenCentral()
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:2.2.0")
    }
    dependencies {
        // kafka-clients 4.4.0 brings snappy-java 1.1.10.7 and lz4-java 1.11.2 (at.yawk.lz4, the
        // maintained copy of org.lz4), which have known vulnerabilities: GHSA-gwq9-9ffj-mvrv,
        // GHSA-q233-g92q-qxp6 and GHSA-xqrx-qh46-34m7 in snappy-java, fixed in 1.1.10.9;
        // GHSA-mcr4-qmvw-px4g, GHSA-gm45-99xc-r7wv and GHSA-343h-94h5-c4wr in lz4-java, fixed in
        // 1.11.4 (osv.dev). The relay compresses nothing, but both are on the class path, and the
        // dependency and image scans refuse them. Remove these once kafka-clients brings the fixed ones.
        dependency("org.xerial.snappy:snappy-java:1.1.10.12")
        dependency("at.yawk.lz4:lz4-java:1.11.4")
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // The connection pools of the routing: one for each tenant database (sa.nitasi.core.tenancy.routing).
    // Spring Boot's JDBC starter brings it and sets its version; it is named here because the code names it.
    implementation("com.zaxxer:HikariCP")
    // Flyway alone, without Spring Boot's starter: the running core must never migrate at start.
    // Migrations run in a separate step as the owner role (`migrate`, see sa.nitasi.migrate).
    implementation("org.flywaydb:flyway-core")
    // Kafka's own client: the producer of the outbox relay (sa.nitasi.core.events.relay,
    // docs/events.md). Spring Boot sets its version, the same as the local Kafka's. Spring's
    // wrapper (spring-kafka) is not needed for a producer.
    implementation("org.apache.kafka:kafka-clients")
    implementation("org.springframework.modulith:spring-modulith-api")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Fast tests: no database, no network. Part of `check`.
tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
}

// `-Plocal` fills in the settings of the local databases that compose.yaml and
// database/dev-setup.sql create. For a developer machine only. Without it, every setting comes
// from the environment, as in the pipeline and in production.
val localDatabases: Map<String, String> = run {
    val host = System.getenv("NITASI_DB_HOST") ?: "localhost"
    val password = "nitasi-local-only"
    // What compose.yaml's services make on first start (local/zitadel-keys.sh). Git ignores it.
    val generated = file("../local/generated").canonicalFile
    mapOf(
        // The core's login to the catalogue, which lists the tenant databases.
        "NITASI_CATALOGUE_DB_URL" to "jdbc:postgresql://$host:5432/nitasi_catalogue",
        "NITASI_CATALOGUE_DB_USER" to "nitasi_core_catalogue",
        "NITASI_CATALOGUE_DB_PASSWORD" to password,
        // The core's own login to each tenant database, under the name that the catalogue gives
        // it (local/core/<database>).
        "NITASI_CREDENTIAL_LOCAL_CORE_NITASI_SHARED_01_USER" to "nitasi_core_shared_01",
        "NITASI_CREDENTIAL_LOCAL_CORE_NITASI_SHARED_01_PASSWORD" to password,
        "NITASI_CREDENTIAL_LOCAL_CORE_NITASI_DEDICATED_01_USER" to "nitasi_core_dedicated_01",
        "NITASI_CREDENTIAL_LOCAL_CORE_NITASI_DEDICATED_01_PASSWORD" to password,
        // The local databases are throwaway and have no certificate.
        "NITASI_DB_SSL_MODE" to "disable",
        "NITASI_MIGRATE_CATALOGUE_URL" to "jdbc:postgresql://$host:5432/nitasi_catalogue",
        "NITASI_MIGRATE_CATALOGUE_USER" to "nitasi_owner",
        "NITASI_MIGRATE_CATALOGUE_PASSWORD" to password,
        // The owner credential that the register names for each database (local/owner).
        "NITASI_CREDENTIAL_LOCAL_OWNER_USER" to "nitasi_owner",
        "NITASI_CREDENTIAL_LOCAL_OWNER_PASSWORD" to password,
        // Which databases `registerDevelopmentDatabases` puts in the register, and where they are.
        "NITASI_REGISTER_DATABASES" to "shared:nitasi_shared_01,dedicated:nitasi_dedicated_01",
        "NITASI_REGISTER_DB_HOST" to host,
        // The domain under which every development tenant has an address (docs/local-development.md).
        "NITASI_TENANT_BASE_DOMAIN" to "nitasi.localhost",
        // Each tenant's Zitadel instance (docs/sign-in.md, "Setting up a tenant"). The command
        // reaches Zitadel past its proxy, as it would inside the cell, with the local-only key of
        // its System API user. In the dev container Zitadel is reached by name.
        "NITASI_ZITADEL_API_URL" to (System.getenv("NITASI_ZITADEL_API_URL") ?: "http://localhost:8181"),
        "NITASI_ZITADEL_AUDIENCE" to "http://login.nitasi.localhost:8180",
        "NITASI_ZITADEL_SYSTEM_USER" to "nitasi-setup",
        "NITASI_ZITADEL_SYSTEM_KEY_FILE" to generated.resolve("zitadel/nitasi-setup.pem").path,
        "NITASI_SIGN_IN_ORIGIN" to "http://{host}:8180",
        "NITASI_TENANT_ORIGIN" to "http://{host}:8080",
        // Stands in for the secrets store, which keeps each tenant's application key.
        "NITASI_SIGN_IN_KEYS_DIR" to generated.resolve("sign-in-keys").path,
        // The local Kafka (compose.yaml), where the outbox relay publishes (docs/events.md). In the
        // dev container it is reached by name.
        "NITASI_KAFKA_BOOTSTRAP" to (System.getenv("NITASI_KAFKA_BOOTSTRAP") ?: "localhost:9092"),
        "NITASI_KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
        "NITASI_TEST_ADMIN_DB_URL" to "jdbc:postgresql://$host:5432/nitasi",
        "NITASI_TEST_ADMIN_DB_USER" to "nitasi",
        "NITASI_TEST_ADMIN_DB_PASSWORD" to password,
    )
}
val useLocalDatabases = providers.gradleProperty("local").isPresent

// Puts the local databases in the catalogue's register, which the migration step reads. For a
// developer machine and the pipeline. Making a database, and registering it in production, belongs to
// the hosting (P1-29); the command that creates a tenant needs it to be registered already.
val registerDevelopmentDatabases by tasks.registering(JavaExec::class) {
    description = "Registers the local databases in the catalogue (development and pipeline only)."
    group = "database"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "sa.nitasi.core.NitasiCoreApplicationKt"
    args("register-development-databases")
    if (useLocalDatabases) environment(localDatabases)
}

// The migration step: brings the catalogue and every database that it lists to the current
// version as the owner role. The running core cannot change tables. Needs the NITASI_MIGRATE_*
// and NITASI_CREDENTIAL_* variables, or -Plocal.
val migrate by tasks.registering(JavaExec::class) {
    dependsOn(registerDevelopmentDatabases)
    description = "Migrates the catalogue and the tenant databases as the owner role."
    group = "database"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "sa.nitasi.core.NitasiCoreApplicationKt"
    args("migrate")
    if (useLocalDatabases) environment(localDatabases)
}

// The synthetic tenants of a developer machine: two clinics in the shared database and one hospital
// in the dedicated one, each with a first facility. Not part of `integrationTest`: the tests make
// their own tenants in scratch databases, and the pipeline needs none. Run it after `migrate`.
val createDevelopmentTenants by tasks.registering(JavaExec::class) {
    dependsOn(migrate)
    description = "Creates the synthetic development tenants in the local catalogue (development only)."
    group = "database"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "sa.nitasi.core.NitasiCoreApplicationKt"
    args("create-development-tenants")
    if (useLocalDatabases) environment(localDatabases)
    onlyIf { useLocalDatabases || System.getenv("NITASI_REGISTER_DATABASES") != null }
}

// Registering is for development: it runs only with -Plocal, or where the pipeline names the
// databases to register.
registerDevelopmentDatabases.configure {
    onlyIf { useLocalDatabases || System.getenv("NITASI_REGISTER_DATABASES") != null }
}

// Tests that need a running PostgreSQL. Run with `./gradlew integrationTest`. The databases are
// migrated first, so the tests always see the current tables.
tasks.register<Test>("integrationTest") {
    description = "Runs the tests that need a running PostgreSQL database."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    dependsOn(migrate)
    shouldRunAfter(tasks.test)
    // The result depends on a live database, which Gradle cannot see. Never reuse an old one.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    if (useLocalDatabases) environment(localDatabases)
    // The tests of the sign-in pages name the host they ask for, as a browser does.
    jvmArgs("-Djdk.httpclient.allowRestrictedHeaders=host")
}

// The sign-in pages take their colours from the web app's design tokens, the one place where a
// colour is written (docs/sign-in.md, "The sign-in pages, right to left"). The file is copied into
// the command, never copied by hand, so there is no second list of colours to keep up to date.
tasks.processResources {
    from("../web/src/styles.css") {
        into("sign-in")
    }
}
