# Nitasi

Nitasi (نِطاسي, classical Arabic for a master physician) is a hospital information system for
Arab healthcare markets. It launches in Saudi Arabia, for private mid-size hospitals and clinics.

The design is described in the architecture document, summarised in
[docs/architecture.md](docs/architecture.md). The name Nitasi uses for each thing in a clinic or a
hospital is in [docs/glossary.md](docs/glossary.md).

## What is in this repository

| Folder | What it holds | Built with |
| --- | --- | --- |
| `core/` | The core service: one deployable made of modules | Kotlin, Spring Boot, PostgreSQL |
| `web/` | The web application, Arabic first, with English | React, TypeScript, Vite, Tailwind CSS |
| `docs/` | Design notes and decisions | Markdown |
| `.github/` | The pipeline, code owners and pull request template | GitHub Actions |

The integration hub, AI gateway, mobile app and deployment files get their own folders as they are built.

### Core modules

`core/` is a modular monolith. Each folder under `core/src/main/kotlin/sa/nitasi/core/` is one module:

| Module | Covers |
| --- | --- |
| `tenancy` | Which customer a piece of work belongs to, and where that customer's data lives |
| `patients` | Identity, demographics and insurance coverage |
| `scheduling` | Appointments, clinics and resources |
| `clinical` | Encounters, notes, diagnoses and vital signs |
| `orders` | Requests for tests, procedures and medication |
| `pharmacy` | Dispensing, formulary and stock |
| `laboratory` | Specimens, tests and results |
| `dental` | Tooth charting, treatment plans and dental procedures |
| `billing` | Charges, invoices, eligibility, authorisation and claims |

A module may use another module's top-level package only. Anything in a deeper package is private
to its module. A test fails the build when this rule is broken.

## Running it on your machine

### The easy way: the dev container (any operating system)

You need only **Docker** and **VS Code** with the Dev Containers extension (or a JetBrains IDE).

1. In VS Code, run **Dev Containers: Clone Repository in Container Volume** and give it
   `https://github.com/islam-mohammed/nitasi`. On Windows and macOS this is much faster than
   opening a folder from your own disk.
2. Wait for the first build (several minutes; later starts take seconds). It installs Java 25,
   Node 26, Git and the GitHub CLI, and starts every local service.
3. In the container's terminal, run the core and the web app as in steps 2 and 3 below.

The same setup works in GitHub Codespaces, in a browser.

### Without the dev container

You need Java 25, Node.js 26 and Docker.

```sh
# 1. Start the local services (PostgreSQL, Kafka, Zitadel, Temporal, file storage)
docker compose up -d --wait

# 2. Migrate the local databases, then run the core service. On a laptop it serves tenants on port
#    8090 and its health on port 8081 (http://localhost:8081/actuator/health).
cd core
./gradlew migrate -Plocal
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun

# 3. Run the web application at a tenant's address (http://demo-clinic-a.nitasi.localhost:8080),
#    which passes /api on to the core (docs/local-development.md, "The web app")
cd web
npm ci
npm run dev
```

## Checks

| Command | What it checks | Needs a database |
| --- | --- | --- |
| `cd core && ./gradlew check` | Compiles, unit tests, module boundaries | No |
| `cd core && ./gradlew integrationTest -Plocal` | Migrates the databases, then starts the service against PostgreSQL as its own role. Checks the database roles, that every table keeps customers apart, that two synthetic clinics cannot reach each other's rows, and that each customer's work is given a connection to its own database and to no other | Yes |
| `cd web && npm run lint` | Code rules | No |
| `cd web && npm run typecheck` | Types | No |
| `cd web && npm test` | Screens behave correctly in Arabic and English | No |
| `cd web && npm run build` | The production bundle builds | No |

The pipeline in `.github/workflows/ci.yml` runs all of these on every pull request. A second one,
`.github/workflows/security.yml`, scans the code, the history and the dependencies; see
[docs/security-scans.md](docs/security-scans.md).

### Pipeline status

The architecture document lists ten checks. This table shows which exist today.

| Check | Status |
| --- | --- |
| Build and unit tests | In place |
| Module-boundary tests | In place |
| Integration tests with a real PostgreSQL | In place |
| Migration check | In place (the migration step runs before the integration tests, and from the image before it starts) |
| Arabic and English interface tests | In place (first tests) |
| Integration tests with the event bus | Not yet: arrives with the outbox relay |
| Contract tests | Not yet: arrives with the first API |
| Gateway conformance (NPHIES, ZATCA) | Not yet: arrives with the integration hub |
| Security scans | In place: code analysis, secrets, dependencies and licences. Container images are scanned by [the image pipeline](docs/container-images.md) |
| AI evaluation and speed check | Not yet: arrive with the AI gateway and the first screens |

## How a change ships

1. Every change arrives as a pull request. Nothing is pushed straight to `main`.
2. The pipeline must pass.
3. The owner approves the merge. A clinical advisor also approves any change to a clinical workflow.
4. Releases are a separate, second approval.

Steps 1 and 2 are enforced by the repository, not by habit; the rules are recorded in
[.github/rulesets](.github/rulesets/README.md).

## Rules that do not bend

- No password, key, token or certificate is ever committed, in any file, for any environment.
- No real patient data in this repository, in tests, or in any test environment.
- Patient data stays inside the Kingdom of Saudi Arabia.

## Licence

Proprietary. All rights reserved by the owner. No licence is granted.
