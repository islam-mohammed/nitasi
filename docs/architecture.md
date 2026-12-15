# Architecture in one page

The full architecture document is kept by the owner:
[HIS Platform Architecture: The Whole Picture](https://claude.ai/artifact/Up2DAHXAGJ5JwCkWJJQGSp).
This page is the short version for anyone working in the code.

## Shape

- **A modular monolith core.** One service, eight modules: patients, scheduling, clinical records,
  orders, pharmacy, laboratory, dental, billing and claims. Three more serve them all: `tenancy`,
  which keeps customers apart, `organisation`, which holds each customer's facilities and
  departments, and `events`, which carries each module's events to Kafka. Module boundaries are
  enforced by a test.
- **Five satellite services,** added as they are needed: integration hub, AI gateway, real-time,
  analytics, imaging.
- **Events as the backbone.** A module writes an event to an outbox table in the same transaction
  as its data. A relay publishes it to a Kafka-protocol event log, at least once and in order for
  each record. Designed in [events.md](events.md) (P1-07): the relay is a module of its own,
  `events`, and runs as a job that the `tenancy` module runs for each customer in turn, with that
  customer bound.
- **Country packs.** Code sets, VAT rules, tooth numbering and gateways differ by country and are
  never written into a core module.
- **One cell per country.** Patient data for Saudi Arabia stays in Saudi Arabia.
- **Customers kept apart.** How one customer's data is separated from another's is designed in
  [tenancy.md](tenancy.md). It was built in nine steps, and all are in place: the database
  roles with a separate migration step, the table pattern with the test that enforces it, the
  `tenancy` module with the catalogue of tenants, a migration step that takes its databases
  from that catalogue and inspects each one before and after it changes it, the routing, which
  gives each piece of work a connection to its own tenant's database and to no other, each
  tenant's facilities and departments, with an event for every change, the check at the door
  that finds the customer from the web address and refuses a sign-in for another customer, the
  command that creates a customer, and tests that try to cross from one customer to another,
  from the web address down to the database. The database tests of each new module are written
  over the same setup of two clinics and a hospital (`@WithTwoTenants`).
- **Sign-in.** Designed in [sign-in.md](sign-in.md) (P1-02, not built yet). Each customer has its
  own instance of a self-hosted Zitadel, chosen by the owner on 1 December 2026 in place of
  Keycloak. The core accepts only a sign-in that the instance of the request's address signed, and
  keeps the session itself, in a sealed cookie.

## Technology

| Part | Choice |
| --- | --- |
| Core | Kotlin on the JVM, Spring Boot |
| Database | PostgreSQL; one database per hospital, a shared one for small clinics |
| Events | Outbox table in PostgreSQL feeding Apache Kafka |
| Long-running work | Temporal |
| Web | React and TypeScript, styled with Tailwind CSS, right-to-left first |
| Mobile | React Native |
| AI services | Python, behind a single AI gateway |
| Sign-in and access | Zitadel, self-hosted, and a policy engine |
| Running it | Kubernetes, Helm, Argo CD, OpenTofu, OpenTelemetry |

## Rules the code must keep

1. The core never waits for a gateway. Calls to NPHIES, ZATCA and others run as durable workflows.
2. Every AI output is a draft until a person signs it.
3. Patient text goes only to models that run inside the Kingdom or that we host ourselves.
4. Nothing reaches production without two human approvals: the merge, then the release.

## Hosting

Oracle Cloud, chosen by the owner on 28 November 2026 because it is the cheaper option: about
$750 a month for the pilot on list prices, against about $1,950 on Google Cloud.

- **Primary site:** Oracle Cloud, Riyadh. **Secondary site:** Oracle Cloud, Jeddah.
- **Backups:** encrypted copies with a second provider inside the Kingdom.
- **How far it scales:** Riyadh and Jeddah are both full Oracle Cloud commercial regions, so
  the primary and the secondary site stay inside the Kingdom. The pilot sizing above sits far below
  what either region offers. The limits that bite first are this tenancy's per-region service
  limits, which Oracle raises on request, and PostgreSQL's single writer, which the pilot does not
  approach. Confirm the compute, storage and database limits with Oracle before the pilot grows,
  and record the agreed numbers here.
- **Exit:** the core uses only portable services (Kubernetes, PostgreSQL, S3-compatible storage,
  a Kafka-protocol event log), so moving to another provider is estimated at one to three weeks.
  Infrastructure code may name Oracle; application code may not.
- **Accepted risk:** Oracle also sells a competing hospital system.
