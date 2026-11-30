# Local development

Everything a developer needs runs on their own machine. Nothing here touches a cloud
provider, and every piece of data is synthetic.

## Local services

`compose.yaml` starts them; the dev container starts them too.

| Service | Purpose | From your machine | From the dev container |
| --- | --- | --- | --- |
| PostgreSQL 18 | Main database | `localhost:5432` | `postgres:5432` |
| Apache Kafka 4.4 | Event log fed by the outbox | `localhost:9092` | `kafka:19092` |
| Keycloak 26.8 | Sign-in | http://localhost:8180 | http://keycloak:8080 |
| Temporal (dev server) | Long-running workflows | `localhost:7233`, UI http://localhost:8233 | `temporal:7233` |
| SeaweedFS 4.55 | S3-compatible file storage | http://localhost:8333 | http://s3:8333 |

Local user names and passwords are in `compose.yaml`. They are for a laptop only and are not
secrets. Temporal's dev server keeps its state in memory, so it starts empty after a restart.

## Databases

The local PostgreSQL has the same layout as production, on a smaller scale
([tenancy.md](tenancy.md)). `database/dev-setup.sql` creates it the first time the container
starts. Every password below is `nitasi-local-only`.

| Database | Holds | The core's login there |
| --- | --- | --- |
| `nitasi_catalogue` | The list of tenants and where each one lives (tables arrive in step 3 of P1-01) | `nitasi_core_catalogue` |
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
./gradlew migrate -Plocal                       # as nitasi_owner, both tenant databases
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun  # as nitasi_core_shared_01
./gradlew integrationTest -Plocal               # migrates first, then runs the tests
```

`-Plocal` fills in the local addresses and logins. Without it, every setting comes from the
`NITASI_*` environment variables, as in the pipeline.

If the core refuses to start with "breaks the rules in docs/tenancy.md", its login could get
round the protection between customers. Either it was given the wrong login, such as the
superuser: use the core's own login above. Or the local database is older than the setup script:
bring it up to date as described next.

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
| Dev container (open specification, containers.dev) | One development environment on every operating system | Not a production concern; one container per developer | Low: it is a JSON file and a compose file. Without it, developers install Java, Node and Docker themselves |
| SeaweedFS | Local S3-compatible storage, standing in for the cloud provider's object storage | Built to scale to billions of files, far beyond local needs | Low: the core speaks only the S3 protocol, so any S3-compatible store replaces it by changing an endpoint |
| Temporal dev server | Local stand-in for the Temporal cluster | One process, in memory; development only | None for the application: the same client code talks to a full cluster |
| Keycloak in development mode | Local stand-in for the production identity server | Development mode is single-node with an in-memory database | None for the application: production runs the same Keycloak in production mode |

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
