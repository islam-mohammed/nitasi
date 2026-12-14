# Local development

Everything a developer needs runs on their own machine. Nothing here touches a cloud
provider, and every piece of data is synthetic.

## Local services

`compose.yaml` starts them; the dev container starts them too.

| Service | Purpose | From your machine | From the dev container |
| --- | --- | --- | --- |
| PostgreSQL 18 | Main database | `localhost:5432` | `postgres:5432` |
| Apache Kafka 4.4 | Event log fed by the outbox | `localhost:9092` | `kafka:19092` |
| Zitadel 4.22, with its sign-in pages | Sign-in ([sign-in.md](sign-in.md)) | http://login.nitasi.localhost:8180 | See below |
| Temporal (dev server) | Long-running workflows | `localhost:7233`, UI http://localhost:8233 | `temporal:7233` |
| SeaweedFS 4.57 | S3-compatible file storage | http://localhost:8333 | http://s3:8333 |

Local user names and passwords are in `compose.yaml`. They are for a laptop only and are not
secrets. Temporal's dev server keeps its state in memory, so it starts empty after a restart.

**Sign-in.** (The sign-in pages are Zitadel's own with our right-to-left change, built from `sign-in-pages/` on the first start: about four minutes, then reused.) Zitadel runs as four containers: Zitadel itself, its sign-in pages, a small proxy
(Caddy) in front of both on port 8180, and Zitadel's own PostgreSQL, kept apart from the tenant
databases. Zitadel chooses the instance from the host the browser asked for, so it is always
reached by name, never as `localhost`:

- http://login.nitasi.localhost:8180 is Nitasi's own instance, where Nitasi's staff set Zitadel
  up (user `admin`, password in `compose.yaml`). Browsers resolve every `*.localhost` name to the
  machine itself.
- Each tenant has an instance of its own, made by `create-tenant`, at its sign-in address, such as
  http://demo-clinic-a.login.nitasi.localhost:8180.
- On first start, the `zitadel-keys` container makes the keys of Zitadel's two System API users
  into `local/generated/zitadel`: `nitasi-setup`, with which `create-tenant` makes instances, and
  `login-client`, with which the sign-in pages serve every instance. Each tenant's application key
  goes into `local/generated/sign-in-keys`. Git ignores `local/generated`; delete it together with
  Zitadel's data (`docker compose down -v`), never alone, or Zitadel no longer knows the keys.
- `create-tenant` reaches Zitadel past the proxy, at `localhost:8181` (`zitadel:8080` from the dev
  container), as it would inside the cell. `-Plocal` gives it these settings
  ([sign-in.md](sign-in.md#setting-up-a-tenant-as-built-step-3)).
- The core reaches Zitadel the same way, inside the cell, at `NITASI_ZITADEL_API_URL`, naming
  each instance by its sign-in address in Zitadel's own headers
  ([sign-in.md](sign-in.md#reaching-zitadel)). Only a browser goes through the proxy.
- The core seals sessions with a local-only key that `zitadel-keys` makes into
  `local/generated/core-secrets/NITASI_SESSION_KEY`, which the `local` profile reads. On a machine
  set up before P1-02 step 5, run `docker compose up zitadel-keys` once to make it.
- Zitadel's master key in `compose.yaml` is a local-only value, agreed by the owner on
  2 December 2026. It cannot be changed once Zitadel has started with it. To start again from
  nothing, `docker compose down -v` deletes Zitadel's data along with the rest.

## The web app

`npm run dev` in `web/` serves the web app on port 8080, at every tenant's address:
http://demo-clinic-a.nitasi.localhost:8080, http://demo-clinic-b.nitasi.localhost:8080 and
http://demo-hospital-c.nitasi.localhost:8080. It passes every `/api` path on to the core on port
8090, with the host unchanged, because the host names the tenant. That is what the cell's gateway
does (P1-29): the page and the core share one origin, so the session cookie goes with each request
and the core's check of where a request comes from passes, and the way back from each tenant's
sign-in pages (registered at port 8080 when the tenant was made) reaches the core. Set
`NITASI_CORE_URL` if the core is elsewhere.

So on a developer machine:

| Port | What answers |
| --- | --- |
| 8080 | The web app's development server, at each tenant's address, with `/api` passed on to the core |
| 8090 | The core (`application-local.yaml`), tenants only; `http://localhost:8090` answers 404 |
| 8081 | The core's health |
| 8180 | The sign-in pages of every instance (Zitadel, behind its proxy) |

`http://localhost:8080` shows the web app's screen for an address that leads to no customer: the
core answers 404 for `localhost`.

The web app opens on the customer's name and "Sign in" ([sign-in.md](sign-in.md#the-web-apps-sign-in-journey-as-built-step-7)).
Sign in as the tenant's first administrator; `create-development-tenants` prints each one's
made-up password. Keep them in `local/generated/dev-admin-passwords.tsv`, which git ignores: nothing
else keeps them. The sign-in pages ask for a second factor on first sign-in.

## Editor: VS Code

The dev container installs everything below by itself. Without it:

1. Open the repository folder in VS Code. When it offers the **recommended extensions**, choose
   Install All. (Or open the Extensions view and search for `@recommended`.)
2. Remove older Kotlin extensions first, such as `mathiasfrohlich.kotlin` or `fwcd.kotlin`:
   they claim the same files.

   ```sh
   code --uninstall-extension mathiasfrohlich.kotlin
   ```

3. **Kotlin by JetBrains** asks for your region and what it may send to JetBrains. Choose
   **none** for data sharing: its full setting sends error reports that can include pieces of
   the code and of what you were working on. It is a per-user setting
   (`intellij.dataSharing`), so the repository cannot set it for you.
4. Open a `.kt` file in `core/`. The first import reads the Gradle project and builds an index,
   which takes a few minutes and a few gigabytes of memory. It needs Java 25, found through
   `JAVA_HOME`.

`.vscode/settings.json` tells the Kotlin extension that the Gradle project is in `core/`, and the
lint extension that its settings are in `web/`. If Kotlin support stays empty, run
"Developer: Reload Window", then look at the extension's output panel.

The web app's classes are completed and explained by **Tailwind CSS IntelliSense**.

## Databases

The local PostgreSQL has the same layout as production, on a smaller scale
([tenancy.md](tenancy.md)). `database/dev-setup.sql` creates it the first time the container
starts. Every password below is `nitasi-local-only`.

| Database | Holds | The core's login there |
| --- | --- | --- |
| `nitasi_catalogue` | The list of tenants, the databases they live in and their web addresses. No patient data. The core may only read it | `nitasi_core_catalogue` |
| `nitasi_shared_01` | Several small clinics together | `nitasi_core_shared_01` |
| `nitasi_dedicated_01` | One hospital on its own | `nitasi_core_dedicated_01` |
| `nitasi` | Nothing; the superuser's own database | None |

| Role | What it is for |
| --- | --- |
| `nitasi` | The superuser. For setting up and looking around only; the core never uses it |
| `nitasi_owner` | Owns the databases and their tables, and runs the migrations |
| `nitasi_core` | The group that table rights are given to. Nobody logs in as it |
| `nitasi_core_*` | The core's login for one database each. It can read and write what it is granted, and cannot change tables |

### Migrating

The core no longer changes the database when it starts. Migrate first, then start it:

```sh
cd core
./gradlew migrate -Plocal                       # as nitasi_owner: the catalogue, then every database it lists
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun  # reads the catalogue, then each database as the core's own login there
./gradlew integrationTest -Plocal               # migrates first, then runs the tests
```

`-Plocal` fills in the local addresses and logins. Without it, every setting comes from the
`NITASI_*` environment variables, as in the pipeline.

**The databases come from the catalogue.** The step migrates the catalogue, reads the list of
databases from it, and migrates each one, as the owner role that the catalogue names for it. It
inspects each database before it changes it, and stops if one breaks the rules in
[tenancy.md](tenancy.md). `-Plocal` first runs `./gradlew registerDevelopmentDatabases`, which adds
the two local databases to the catalogue if they are not there. It never changes or removes a row.
Making a database and registering it in production belongs to the hosting (P1-29).

The settings the step reads, all set by `-Plocal`:

| Variable | What it is |
| --- | --- |
| `NITASI_MIGRATE_CATALOGUE_URL`, `_USER`, `_PASSWORD` | The catalogue and its owner role |
| `NITASI_CREDENTIAL_LOCAL_OWNER_USER`, `_PASSWORD` | The owner role of every tenant database. `local/owner` is the credential name that the catalogue holds; the variables are its name in capitals, with every other character an underscore |
| `NITASI_REGISTER_DATABASES`, `NITASI_REGISTER_DB_HOST` | Only for `registerDevelopmentDatabases` and `createDevelopmentTenants`: which databases to add, and where they are |
| `NITASI_TENANT_BASE_DOMAIN` | The domain under which every tenant has an address, such as `nitasi.sa`. `-Plocal` sets `nitasi.localhost`, which a browser resolves to your own machine |
| `NITASI_MIGRATE_ALLOW_NO_DATABASES` | `true` lets a catalogue that lists no database pass. For a new cell; not set here |

### Development tenants

The local catalogue starts with databases and no customers. Three synthetic ones, with made-up
names, are made by:

```sh
cd core
./gradlew createDevelopmentTenants -Plocal   # migrates first, then creates what is missing
```

`demo-clinic-a` and `demo-clinic-b` go into the shared database and `demo-hospital-c` into the
dedicated one, each with a first facility `MAIN`. Their addresses are
`demo-clinic-a.nitasi.localhost`, `demo-clinic-b.nitasi.localhost` and
`demo-hospital-c.nitasi.localhost`. Each gets an instance in Zitadel with an administrator `admin`
whose made-up password the task prints, with the address of the tenant's sign-in pages. Nothing
keeps the password, so note it; `docker compose down -v` starts everything again from nothing.
Zitadel must be running. A tenant that exists is left alone, so the task can be run again; one made before
instances were made gets its instance.
A real customer is created with `create-tenant` ([tenancy.md](tenancy.md#creating-a-tenant-step-8)).
Every address answers its sign-in page and the paths of signing in, and everything else only to a
session that the core sealed after a sign-in at the tenant's own instance (P1-02 step 5). To sign
in on this machine, run the core with `bootRun` and the web app with `npm run dev`, and open
http://demo-clinic-a.nitasi.localhost:8080 ([The web app](#the-web-app)).

### The core and its databases

The core has no database of its own in its settings. It reads the catalogue, and connects to each
database that the catalogue lists as the core's own login there
([tenancy.md](tenancy.md#the-routing-as-built-step-5)). Module code gets a connection only with a
tenant bound and only inside a transaction. The local catalogue lists no tenant until you create the
synthetic ones ([above](#development-tenants)), so a local core starts, reports ready and serves no
tenant data until then.

The settings the core reads. The `local` profile sets them for `bootRun`, and `-Plocal` for the
tests:

| Variable | What it is |
| --- | --- |
| `NITASI_CATALOGUE_DB_URL`, `_USER`, `_PASSWORD` | The catalogue and the core's login to it, which can only read. The address is plain: nothing may follow the database name. Passwords are read as they are written |
| `NITASI_CREDENTIAL_LOCAL_CORE_NITASI_SHARED_01_USER`, `_PASSWORD`, and the same for `NITASI_DEDICATED_01` | The core's login to each tenant database. `local/core/nitasi_shared_01` is the credential name that the catalogue holds |
| `NITASI_DB_SSL_MODE` | PostgreSQL's `sslmode` for every connection. `disable` here, because the local databases have no certificate. Without it the core demands `verify-full` |
| `NITASI_ZITADEL_API_URL`, `NITASI_SIGN_IN_ORIGIN`, `NITASI_TENANT_ORIGIN`, `NITASI_SIGN_IN_KEYS_DIR` | How the core reaches each tenant's instance and where its key for it is ([sign-in.md](sign-in.md#the-session-key-and-the-other-settings)) |
| `NITASI_SESSION_KEY` | The key that seals sessions. Read from `local/generated/core-secrets` by the `local` profile; made up for each run by the tests |
| `NITASI_KAFKA_BOOTSTRAP`, `NITASI_KAFKA_SECURITY_PROTOCOL` | Where the outbox relay publishes each tenant's events ([events.md](events.md)): `localhost:9092` (`kafka:19092` in the dev container) and `PLAINTEXT`, because the local Kafka has no certificate. Without the first the core does not start; without the second it demands `SSL`. The core starts and serves while Kafka is down; the events wait |

The core serves tenants on port 8080 and its health on port 8081, which the gateway never
exposes. On a developer machine the `local` profile moves the tenants' port to 8090, because the web
app's development server takes 8080 ([The web app](#the-web-app)). On that port every request is
checked for its address (docs/tenancy.md, "Finding the tenant"), so `http://localhost:8090`
answers 404: `localhost` is no tenant's address.

`http://localhost:8081/actuator/health/readiness` answers UP once the core has read the catalogue
and one database has passed its check. The core checks each listed database as soon as it starts,
and logs either "passed its check and is served" or "is not served" with the reason. If a database
is not served because its login "breaks the rules in docs/tenancy.md", that login could get round
the protection between customers. Either the core was given the wrong login, such as the superuser:
use the core's own login above. Or the local database is older than the setup script: bring it
up to date as described next. The core checks again once a minute, so no restart is needed.

### Bringing an older local database up to date

`compose.yaml` runs the setup script only when the database is first created. After a change to
`database/dev-setup.sql`, or on a database made before these roles existed, run the script once
by hand; it is safe to run again:

```sh
docker compose up -d --wait
docker compose exec postgres psql -U nitasi -d nitasi -f /docker-entrypoint-initdb.d/10-nitasi-dev-setup.sql
```

Or start from nothing, which deletes all local data: `docker compose down -v`, then
`docker compose up -d --wait`.

### Connecting by hand

From a terminal, with no tools to install:

```sh
docker compose exec postgres psql -U nitasi -d nitasi_shared_01    # as the superuser
docker compose exec postgres psql -U nitasi_core_shared_01 -d nitasi_shared_01 -h 127.0.0.1
```

`-h 127.0.0.1` makes the second one sign in with a password, as the core does. In psql, `\l`
lists the databases, `\du` the roles, `\dt` the tables and `\q` quits.

From a graphical tool (pgAdmin, DBeaver, DataGrip, or VS Code with a PostgreSQL extension):

| Setting | Value |
| --- | --- |
| Host | `localhost` (`postgres` from inside the dev container) |
| Port | `5432` |
| Database | `nitasi_shared_01`, or another from the table above |
| User | `nitasi` to look at everything, or a `nitasi_core_*` login to see what the core sees |
| Password | `nitasi-local-only` |
| SSL | Off (local only) |

Do not change tables by hand: write a migration, so that every database gets the same change.

## Technology records

The repository rule is to record, for each new technology, how far it scales and what it would
cost to replace.

| Technology | Used for | How far it scales | Cost to replace |
| --- | --- | --- | --- |
| HikariCP 7 | The core's connection pools: one for each tenant database and one for the catalogue. It came with Spring Boot already; since step 5 of P1-01 the core names it | One pool, with one small housekeeping thread, for each database, and no connection while idle. Hundreds of databases for each core instance by estimate; to be measured (P1-28) | Low: it is named only in the routing package (`sa.nitasi.core.tenancy.routing`). Any JDBC connection pool can take its place |
| Tailwind CSS 4 | Styling the web app | Works at build time only. The CSS sent to a browser grows with the number of different classes used, not with the number of screens, so it stays small | High, and growing: the classes are written throughout the components, so leaving it means restyling every screen. Weeks today, months once many screens exist |
| eslint-plugin-better-tailwindcss | Refuses unknown classes and left or right classes | Runs in lint only | Low: remove it and replace its rules with a test that searches the source |
| Kotlin by JetBrains for VS Code (alpha) | Completion, errors and navigation for Kotlin | One developer's machine; memory grows with the size of the code. Alpha software, partly closed source, free under a JetBrains licence | None for the product: it is an editor extension. IntelliJ IDEA is the alternative |
| Dev container (open specification, containers.dev) | One development environment on every operating system | Not a production concern; one container per developer | Low: it is a JSON file and a compose file. Without it, developers install Java, Node and Docker themselves |
| SeaweedFS | Local S3-compatible storage, standing in for the cloud provider's object storage | Built to scale to billions of files, far beyond local needs | Low: the core speaks only the S3 protocol, so any S3-compatible store replaces it by changing an endpoint |
| Temporal dev server | Local stand-in for the Temporal cluster | One process, in memory; development only | None for the application: the same client code talks to a full cluster |
| Zitadel 4.22 and its sign-in pages | The identity server, chosen by the owner on 1 December 2026 ([sign-in.md](sign-in.md)) | See [sign-in.md, "How far it scales"](sign-in.md#how-far-it-scales-and-what-it-costs-to-replace). Locally, one copy of each | Medium, weeks: see the same section |
| Caddy 2.11 | The local proxy in front of Zitadel, standing in for the cell's gateway (P1-29). It routes the sign-in pages, speaks HTTP/2 without TLS to Zitadel, keeps the host, and drops the headers with which a client could choose the instance | One process; development and pipeline only | Low: one file (`local/sign-in-proxy.Caddyfile`). Any reverse proxy that speaks h2c can replace it |
| shadcn/ui (its command-line tool, 4.24.1) | Copying the web app's shared components into `web/src/components/ui`, where they become our code (P1-22). The tool is run on demand by `npm run shadcn`, which pins its version, and is not installed with the app | Not in the app at all: it writes source files once. The components scale like any of our code | None for the product: the copied components stay ours. Without the tool, a component is copied from its source by hand |
| Base UI 1.9 (`@base-ui/react`) | The keyboard, focus, screen-reader and placement behaviour under the shared components, and the reading direction for them | Only the parts a screen uses reach the browser; the number of screens does not matter | Medium: days for a dozen components, weeks for many. Only the inside of each component in `web/src/components/ui` changes; screens use those components and do not. Radix UI is the alternative |
| cn 0.5 | Joining class names so that a later class wins, inside the shared components. Made by shadcn's team; young (0.x), so `web/src/cn.test.ts` checks that it knows our token names | A few kilobytes; runs as a component draws | Low: clsx with tailwind-merge does the same, one import in each component |
| class-variance-authority 0.7 (with clsx 2) | The table of a shared component's variants, such as a plain or an outlined button | A few kilobytes; a lookup each time a component draws | Low: a variant table is a plain object. Last release November 2024: stable, but quiet |
| Apache Kafka's client (`kafka-clients` 4.4) | The producer of the outbox relay, which publishes each tenant's events to Kafka ([events.md](events.md)). The version Spring Boot 4.2 manages, the same as the local Kafka's | One producer for each copy of the core, shared by all its threads; it sends far more events a second than the relay needs. See [events.md, "How far it scales"](events.md#how-far-it-scales-and-what-it-costs-to-replace) | Low: it is named in one class (`KafkaEventLog`). Any Kafka-protocol log with an idempotent producer works with it unchanged, which Oracle's classic OCI Streaming is not; another kind of log is a new class of a few hundred lines |
| Lucide icons (`lucide-react` 1.89) | Icons, so that a status colour never stands alone. They draw in the colour of their text and are hidden from screen readers, which read the words | Only the icons a screen uses reach the browser | Low to medium: each icon is named where it is used. An arrow must be turned with `rtl:rotate-180` in Arabic |

MinIO, the usual local S3 store, stopped publishing community images in October 2025, which
is why SeaweedFS is used here.

## How this is kept working

The **Dev environment** pipeline check runs whenever the development environment changes. It
starts every service and waits until each is healthy, then builds the dev container, checks the
tool versions inside it and builds the core there.

It downloads a lot from outside registries, which sometimes refuse a request for a moment
(Maven Central's "429 Too Many Requests") or drop a connection. So it keeps Gradle's downloads
between runs, Gradle waits and tries again when a download is refused (`core/gradle.properties`),
and a dev container build that fails is tried once more. The check still fails if a service is
unhealthy or the core does not build.
