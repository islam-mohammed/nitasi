# Permissions: who may see and do what inside a customer

**Status: comparison and recommendation, 14 December 2026, for the owner to decide.** Task P1-03.
Nothing is adopted or installed by this task. Once the owner decides, the decision is recorded at
the top of this document, in "Technology records" of [local-development.md](local-development.md)
and in "Technology" of [architecture.md](architecture.md). Task P1-04 then builds it.

[tenancy.md](tenancy.md) keeps one customer from another. [sign-in.md](sign-in.md) tells the core
who signed in and for which customer (`CurrentTenant`, `CurrentAccount`). This document is about
the next wall, inside one customer: which of its staff may see which patient, and do what.

## In brief

1. **Recommendation: write the rules inside the core, in Kotlin, as a module of its own, and add
   no policy engine.** The rules read their data from the customer's own database through the
   routing, inside the request's own transaction, so they inherit every barrier P1-01 built and
   cost about one indexed query per request (estimated).
2. **Why not an engine.** Every engine we looked at either keeps no data, so the core does the
   hard part (fetching the facts and narrowing lists in SQL) anyway and adds a second language and
   a thing that can be down; or keeps its own copy of who treats whom, outside the customer's
   database and its row-level security, late by seconds. Because a customer may only combine
   Nitasi's own permissions, and never write rules, the power of a policy language buys little
   today.
3. **The way back stays open.** The module's public side is a small interface. If customers one
   day need to write their own conditions, or a service outside the core has to decide on its
   own, Cedar is the engine to put behind that interface (weeks, not months).

## The requirement

Decided on 2 December 2026 (P1-04's row in the plan; the owner left the choice to Claude). These
are requirements, not questions:

- **Zitadel holds identity only.** Every permission is decided and kept in Nitasi.
- **Rules combine role, department and relationship to the patient.**
- **Emergency access** needs a stated reason and raises an alert.
- **A customer's own administrators give roles**, in Nitasi's screens. After a customer is set
  up, only they add users and give roles.
- **Nitasi ships a standard set of roles.** A customer may build its own roles only from Nitasi's
  list of permissions, never new permissions.
- **Administering users does not by itself give access to patient records.**
- **Nitasi staff act inside a customer only through support access** that the customer grants,
  limited in time and logged.
- **No real customer goes live before P1-02, P1-04 and P1-05 are done.**

What follows from what is already built:

- **Fail closed.** The core binds no tenant without a sign-in and refuses work with none
  ([tenancy.md](tenancy.md#carrying-the-tenant-inside-the-core)). Permissions must do the same: a
  decision that cannot be made is a refusal.
- **One customer's rows never reach another**, by the routing and the table pattern
  ([tenancy.md](tenancy.md#what-the-database-enforces)). Any data a rule reads, and any table
  that keeps roles, falls under the same pattern.
- **Inherited limits of sign-in** ([sign-in.md](sign-in.md#known-limits), limits 4, 9 and 12). A
  deactivated account goes on working for up to 5 minutes. Removing someone's access must
  deactivate the account or withdraw their refresh tokens, not only end their sessions. The
  administration of users needs its own access to each customer's Zitadel instance. P1-04 builds
  all three; the choice made here does not change them, but a role taken away inside Nitasi can
  and should take effect at the next request, with no such delay.
- **Later tasks lean on this one.** The audit log (P1-05) records every read and write of patient
  data, and with it the reason access was allowed. The AI context builder (P5-02) collects "only
  what the requesting user may see". Partner apps (P7-11) act with a limited token inside a
  chart. Search (P1-20) returns lists that must be narrowed the same way as any other list.

## Terms

| Term | Meaning |
| --- | --- |
| Permission | One thing that may be done, from Nitasi's fixed list, such as "read a patient's clinical record" or "give roles". Customers cannot add one |
| Role | A named set of permissions. Nitasi ships standard roles; a customer may build its own from the same permissions |
| Grant | A role given to one account, at one facility or department, from a date and possibly until one |
| Relationship | Why this person is connected to this patient now: the doctor of the visit, a nurse of the ward the patient is on, a member of the care team |
| Decision | The answer to "may this account do this, to this patient, now": allowed or refused, with the reason |
| Scope | The answer to "which patients may this account see": a condition the core adds to a list's query |
| Emergency access | Access outside the normal rules, for a stated reason, limited in time, that raises an alert |
| Support access | Access by a member of Nitasi's staff, granted by the customer, limited in time and logged |
| Engine | A product that evaluates rules written in its own language. Inside the core's process (a library) or beside it (a service) |

## What any answer must do

These are the questions the comparison asks of every candidate. The answers for the recommended
one are worked out under [The recommendation in detail](#the-recommendation-in-detail).

1. **Where a decision is made,** inside the core's process or in a service beside it, and what
   each request pays for it in time.
2. **How a rule gets its data** (the person's department, their relationship to this patient)
   without ever reading another customer's rows.
3. **How a list is narrowed** ("which patients may this person see"), not only a single yes or no.
4. **How each customer's own roles are kept** under the table pattern, and how Nitasi's fixed list
   of permissions is kept.
5. **How a rule is written, tested and reviewed,** and how a wrong rule is caught before it
   reaches a hospital.
6. **What the core does when the engine cannot answer.** It must refuse, never allow.
7. **What the audit log needs** from each decision, the emergency access above all.

## The candidates

Three kinds, as for every choice here: with what we already have, written inside the core, and the
products that exist. The products fall in two families, and the family matters more than the
product:

- **Rule engines without data** (Open Policy Agent, Cedar, Cerbos, Casbin). They answer from the
  facts they are handed. The core must still fetch those facts from the customer's database and
  pass them in, on every decision.
- **Relationship stores** in the manner of Google's Zanzibar (OpenFGA, SpiceDB, Permify, Topaz).
  They keep their own copy of who is related to what, in their own database, and answer both
  "may this person see this patient" and "which patients may this person see" from that copy.

Versions, licences and dates below were read on 14 December 2026 from each project's GitHub
repository and releases, and the Java libraries' versions from Maven Central. Statements about how
each one works are from the project's own documentation, read the same day.

### With what we already have

| What | Why it does not do the job |
| --- | --- |
| PostgreSQL row-level security policies, one per rule | The table pattern allows exactly one policy on each table, the tenant's (T7 in [tenancy.md](tenancy.md#tables)); a second policy is an exception the owner agrees to, table by table. A policy cannot say why it allowed a row, so the audit log gets no reason, and a refused row is simply missing, so a person is never told "you may not". Emergency access would mean a policy that reads a second table on every row of every query |
| Spring Security's method security (`@PreAuthorize`, `@PostFilter`), version 7.2.0 (Maven Central, 19 November 2026) | The core does not use Spring Security: its sign-in is its own, `TenantFromAddress` and `SignInCheck`. Bringing the framework in for its annotations adds a second way to hold the signed-in person, and its `@PostFilter` narrows a list after it was loaded, page by page, which breaks paging and loads rows the person may not see. Its access control list module keeps its tables without a tenant and numbers its rows with sequences, both refused by the table pattern |
| Zitadel's own roles and actions | Decided against on 2 December 2026: Zitadel holds identity only |

### Written inside the core

A new module of the core (named `access` below) holds the list of permissions, the standard
roles, the customer's roles and grants, and the rules, all in Kotlin, and offers other modules a
small interface: a decision for one action, and a scope for a list. No new technology.
[The recommendation in detail](#the-recommendation-in-detail) sets out how it answers each
question.

### The products that exist

| | Open Policy Agent | Cedar | Cerbos | OpenFGA | SpiceDB |
| --- | --- | --- | --- | --- | --- |
| Family | Rule engine without data | Rule engine without data | Rule engine without data | Relationship store | Relationship store |
| Version, release | 1.23.2, 9 December 2026 | Rust library 4.15.0, 16 November 2026; Java binding `cedar-java` 4.11.0, 29 October 2026 | 0.58.0, 23 November 2026; Java client 0.20.1, August 2026 | 1.23.1, 10 December 2026; Java client 0.11.2, 12 November 2026 | 1.57.2, 14 December 2026; Java client 1.6.0, 26 May 2026 |
| Stable releases in the last six months | 21 | 7 | 5 | 11 | 7 |
| Licence | Apache 2.0 | Apache 2.0 | Apache 2.0 | Apache 2.0 | Apache 2.0 |
| Who stands behind it | A CNCF graduated project. Its creators and most of Styra's staff joined Apple in August 2025; every maintainer of the main repository now works at Apple. Governance and licence unchanged, by the project's own note of 20 August 2025 | Made by AWS; a CNCF sandbox project since 8 October 2025. The Java binding "typically lags" the Rust library, by its own README | The company Cerbos. The engine is free; its paid product, Cerbos Hub (from $933 a month for production, by its pricing page), adds managed rollout, audit log storage and the embedded engine | Started by Okta (Auth0); a CNCF incubating project since 28 October 2025 | The company AuthZed. No CNCF project. A paid self-hosted edition exists |
| Rules written in | Rego | Cedar | YAML with CEL conditions | Its own model language, with CEL conditions | Its own schema language, with CEL caveats |
| Where it runs | A service beside the core (sidecar). Or inside the JVM, compiled to WebAssembly, through `opa-java-wasm` 2.1.1 (18 November 2026), which the project calls "community supported" and "not a replacement" for the server: no bundles, no decision logs, no list narrowing | Inside the core: a Rust library reached through JNI, shipped in the jar as native libraries for Linux, macOS and Windows | A service beside the core, reached over gRPC. The embedded engine is WebAssembly for browsers and the edge, built by the paid Hub; there is none for the JVM | A service with its own database (PostgreSQL, MySQL or SQLite) | A service with its own database (PostgreSQL for one region; CockroachDB or Spanner for more) |
| Gets its data | Handed in by the core on each call, or loaded as data bundles that it holds in memory, at about 20 times their size as JSON (its performance page) | Handed in by the core on each call, as entities | Handed in by the core on each call | Its own copy of relationships, written to it by the core; up to 100 more may be passed with a call | Its own copy of relationships, written to it by the core |
| Narrows a list | The server's Compile API turns a rule into a `WHERE` clause for PostgreSQL and others (its SQL data filtering, improved in 1.22 and 1.23). Conditions on the listed row's own columns; whether it writes the semi-join that a relationship on another table needs was not checked | Experimental only: typed partial evaluation (`tpe`), which the Rust documentation says may change "in any release, including patch releases" | `PlanResources` returns a condition tree. Adapters turn it into JPA or Spring Data queries (the Spring Data one is an alpha, not on Maven Central); none for plain JDBC or jOOQ | `ListObjects` returns IDs: at most 1,000 and 3 seconds by default, and then whatever it found in time | `LookupResources` returns IDs, "suitable" below about 10,000 resources by its own guide; beyond that, check a page of our own rows in bulk |
| Time per decision | About 45 µs for a role rule in its own benchmark example, plus the call over the local host (estimated 0.2 to 1 ms) | 4 to 20 µs measured by its authors (paper, March 2024), plus building the entities and crossing JNI (estimated tens of µs) | Not published; estimated as Open Policy Agent's, as it is also a call to a process beside the core | Not checked; estimated 1 to 10 ms, as each check is a call over the network that reads the service's own database | Not checked; estimated as OpenFGA's |
| If it cannot answer | The core must refuse: every request stops | Inside the process: fails with the request | The core must refuse: every request stops | The core must refuse: every request stops | The core must refuse: every request stops |

Others, in a line each:

| Candidate | Why it is not in the table |
| --- | --- |
| Permify 1.7.6 (5 November 2026) | A relationship store like OpenFGA, part of FusionAuth since November 2025, under AGPL-3.0: the relationship stores' costs, with a licence question added |
| Topaz 0.33.31 (10 December 2026) | Open Policy Agent with a relationship store of its own beside it: both families' costs at once. Its company, Aserto, has ceased operations (its own site, through a search; the page did not load), so the project rests on its remaining maintainers |
| jCasbin 2.0.0 (13 December 2026), now an Apache incubator project | A Java library, so it runs inside the core, and it knows roles within a domain (a tenant). But its rules are a model file and its policies a table of strings in its own format, which neither follows the table pattern nor narrows a list in SQL. It adds a format, not a capability, over Kotlin |
| Oso | The open-source library (`osohq/oso`) was archived on 22 October 2026, last release 0.27.3 in January 2024. What is offered now is Oso Cloud, a service outside the Kingdom that every check calls; its self-hosted copy is a read-only fallback |
| Keycloak's authorisation services | Keycloak was replaced by Zitadel on 1 December 2026, and identity holds no permissions |

## How the candidates answer each question

### 1. Where a decision is made, and what it costs each request

| Candidate | Where | Time each request pays, beyond its own work |
| --- | --- | --- |
| Inside the core | In the request's own thread and transaction | The rule itself: microseconds. Its data: the account's grants, one indexed query on the request's connection, about 0.1 to 0.5 ms; the relationship to the patient, folded into the record's own query or one more indexed query of the same size. **Under 1 ms in all, estimated**, not measured; P1-28 measures it |
| Open Policy Agent beside the core | A process in the same pod, over HTTP on the local host | The same data queries, since the engine has none of its own, plus a call that serialises the facts to JSON: about 0.2 to 1 ms more, estimated. The rule itself is about 45 µs in its own benchmark example |
| Open Policy Agent inside the JVM (WebAssembly) | In the request's thread | The same data queries, plus copying the facts into the WebAssembly memory. Not measured, and without list narrowing (see 3) |
| Cedar | In the request's thread, through JNI | The same data queries, plus turning the facts into Cedar entities and crossing into Rust: tens of µs, estimated; the rule itself 4 to 20 µs, measured by its authors |
| Cerbos | A process beside the core, over gRPC | The same data queries, plus the call: about 0.2 to 1 ms more, estimated |
| OpenFGA, SpiceDB | A service with its own database, over the network | No data queries in the core, but each check is a call that walks the relationships in the service's own database: 1 to 10 ms, estimated, not checked. A list is slower (see 3) |

The rule engines do not save the core any database work: the facts a rule needs live in the
customer's database and only the core may read them. They add a step on top.

### 2. How a rule gets its data without reading another customer's rows

- **Inside the core:** the rules read grants and relationships through the routing `DataSource`,
  with the tenant bound, in the request's transaction. Row-level security, the routing, the
  binding rule and `EndToEndIsolationIT` all apply unchanged. Nothing new can cross.
- **Rule engines without data:** the same, because the core fetches the facts and hands them over.
  Two new places hold them for a moment: the call to the engine, and, for Open Policy Agent and
  Cerbos beside the core, a process shared by every customer of that copy of the core. Neither
  keeps them, but any cache inside the engine would have to start its keys with the tenant
  ([tenancy.md](tenancy.md#known-limits), limit 11), and we cannot guard what a product caches.
- **Relationship stores:** a second copy of who treats whom, which is itself patient data (that a
  patient is on the oncology ward says something about them), kept outside the customer's
  database. It is not under row-level security; customers are kept apart there by a store or a
  prefix for each customer, which our own code chooses on every call, exactly the "filtering by
  tenant in application code only" that [tenancy.md](tenancy.md#alternatives-considered) refused.
  OpenFGA's own guide recommends "a single store for all tenants", with the boundary written into
  the model; SpiceDB documents no multi-tenancy of its own.
  A hospital that chose a dedicated database would find its relationships in a shared store, or
  we would run a store for each hospital. The copy is filled from the outbox (P1-07), so it lags:
  a nurse just put on a ward cannot see the patient for some seconds, and one taken off can still
  see them for as long. Emergency access would have to write to it directly, and still wait for
  it.

### 3. How a list is narrowed

"Which patients may this person see" is a list screen with paging, and later search (P1-20) and
the AI context builder (P5-02).

- **Inside the core:** the `access` module gives the list's query a condition, a semi-join on the
  grants and relationships by equality (`exists (select 1 from ... where tenant_id = ... and
  patient_id = p.id and account_id = ...)`). Equality uses an index under row-level security
  ([tenancy.md](tenancy.md#what-module-code-has-to-live-with)). The database pages the narrowed
  list, so a page holds only what the person may see, and costs about what an unnarrowed page
  costs (estimated).
- **Rule engines without data:** Open Policy Agent's server can write a `WHERE` clause itself;
  Cerbos hands back a condition tree that we turn into SQL (it has no adapter for plain JDBC or
  jOOQ); Cedar's partial evaluation is experimental. Each needs the rules written so that they can
  be turned into SQL, and the facts on other tables (the relationship) still have to be in the
  query. That is the same SQL as inside the core, plus a translation between, which we must keep
  correct and test against the engine's own answer for single records.
- **Relationship stores:** they answer with a list of IDs (OpenFGA at most 1,000 within 3 seconds
  by default; SpiceDB suited below about 10,000), which the core then loads
  with `id in (...)`. Paging, sorting by name and search have to happen after the store answers,
  and the list grows with the patients a person may see: in a hospital, a department's doctors may
  see thousands.

### 4. Where the roles and the list of permissions are kept

- **Inside the core:** the list of permissions is a Kotlin type in the module's public package,
  reviewed like code and released with the core. A customer's roles and grants are tables of the
  customer's database, under the table pattern. Standard roles are code too, so every customer
  gets a fix to one at the next release. A permission stored in a role is checked against the list
  when it is written; one no longer on the list is ignored when it is read, which refuses.
- **Rule engines without data:** the rules are files, released with the core or loaded by the
  engine. A customer's own roles cannot be rule files (customers never write rules), so they are
  rows in the customer's database all the same, handed to the engine as facts. The engine adds
  nothing here.
- **Relationship stores:** roles and grants become relationships in the store, beside the copy of
  2, with the same questions of keeping customers apart and keeping in step.

### 5. How a rule is written, tested and reviewed

The rules decide who reads patient records, so a wrong rule is a patient-safety and a privacy
fault. They need review by a clinical advisor (CLAUDE.md: any change to a clinical workflow).

- **Inside the core:** rules are Kotlin, in one module, reviewed in the pull request like the
  check of a sign-in. Three guards:
  - **A decision table** in the repository: each standard role, against each permission, against
    each relationship (none, same department, care team, emergency access, support access), with
    the expected answer. One test runs every row. It is also the page a clinical advisor reads and
    approves; a change to a row is a change the advisor sees in the pull request.
  - **Each rule removed in turn** to see a test fail, as P1-01 and P1-02 did with their guards.
  - **A build rule that every endpoint declares its permission**, and a test that calls every
    endpoint as an account with no grant and expects a refusal. Without it, a forgotten check is a
    leak inside the customer, as a forgotten tenant filter would be between customers.
- **Rule engines without data:** each has its own test runner (Open Policy Agent's `opa test`,
  Cedar's validator against a schema, Cerbos's policy tests), and Cedar has a symbolic compiler
  (`cedar-policy-symcc` 0.9.1, 25 November 2026) that can prove properties of a rule set, such as
  "no rule lets an administrator read a record". That is real, and the strongest argument for an
  engine. But the same decision table and the same endpoint guard are still needed in the core,
  because the bugs that matter most are in what the core hands to the engine and in the endpoint
  that forgot to ask. A reviewer then reads two languages.
- **Relationship stores:** a model file with its own test format; the same remarks.

### 6. When the engine cannot answer

- **Inside the core:** a decision needs only the customer's database, which the request needs
  anyway. If the database is down, the request fails as it would without permissions. The
  decision returns "allowed" only from an explicit rule; any exception, unknown permission or
  missing fact is a refusal. Emergency access keeps working whenever the record itself can be
  read, which is the moment it is needed.
- **Any engine beside the core:** if it does not answer, the core must refuse, so it becomes one
  more thing that stops the whole hospital at night, with its own copies, health checks and
  upgrades. Emergency access stops with it.
- **Cedar inside the process:** fails with the request, like the core's own code; a fault in its
  native library can bring down the whole process of the core, which code on the JVM cannot.

### 7. What the audit log needs from each decision

P1-05 designs the log. From permissions it needs, for every decision on patient data: the tenant,
the account, the patient or record, the permission asked, the answer, and **why**: the grant and
its department, the relationship, or the emergency access with its stated reason. Support access
also names the Nitasi staff member and the customer's grant. Refusals go to the security log.

Emergency access raises an alert: starting one writes an event to the outbox in the same
transaction as the access itself, so the alert cannot be lost and cannot be sent for access that
did not happen.

- **Inside the core:** the decision is a Kotlin value that carries its reason; the audit log and
  the event take it as it is.
- **Rule engines:** they return which rule decided (Cedar returns the deciding policies; Open
  Policy Agent and Cerbos can log each decision), which the core then maps back to a grant or a
  relationship. Open Policy Agent's own decision logs would be a second place patient IDs go.
- **Relationship stores:** answer yes or no; the reason has to be found again by the core.

## Scale, replacement and running cost

| Candidate | How far it scales | Cost to replace | Cost to run |
| --- | --- | --- | --- |
| Inside the core | It scales with the customer's database, which every request already uses: one or two indexed reads per request, and a semi-join on lists. Reads do not touch PostgreSQL's single writer. Estimated; P1-28 measures it | Medium: weeks to put an engine behind the module's interface (the rules are rewritten; the tables, the interface and the tests stay). Other modules do not change, because only `access` decides | Nothing new to run, patch or scan. The work is ours: the module in P1-04, and every rule change reviewed |
| Open Policy Agent or Cerbos beside the core | A stateless process for each copy of the core: scales with the core. Little memory if the core hands in the facts; data held in Open Policy Agent takes about 20 times its JSON size | Weeks: rules rewritten from Rego or YAML | One more container in each pod, its image scanned, its releases followed (Open Policy Agent had 21 stable releases in six months); a second language to know. Cerbos's paid Hub is optional |
| Cedar inside the core | In the process: scales with the core | Weeks: rules rewritten from Cedar | A native library inside the core's image, for each platform we build on; its releases followed, with the Java binding behind the Rust library; a second language to know |
| OpenFGA or SpiceDB | A service and its own database, scaled apart from the core. Single checks scale well; lists are the limit (above 1,000 to 10,000 IDs, by their own documents) | Months: the copy of relationships, its feed from the outbox and every list path change | A service and its database in each cell (or for each hospital), with backups, upgrades, security advisories and its own isolation between customers to prove |

## Recommendation

**Write the rules inside the core, in Kotlin, as a module of its own (`access`), and adopt no
policy engine now.**

- **Fit.** It meets every part of the requirement with what is already built: the data is in the
  customer's database, read through the routing; lists are narrowed in the query itself; roles are
  tables under the table pattern; a role taken away counts at the next request; emergency access
  needs nothing that the record itself does not need; every decision carries its reason for the
  audit log.
- **How far it scales.** One or two indexed reads per request and a semi-join on list queries,
  under 1 ms per request (estimated; P1-28 measures it). No new limit beyond PostgreSQL's, which
  the core already has.
- **Cost to replace.** Weeks: the module's interface is the only place other modules meet
  permissions, so an engine can be put behind it later without touching them.
- **Cost to run.** Nothing new to host, license, patch or scan. The cost is the work in P1-04 and
  the discipline of reviewing every rule change, with a clinical advisor where it touches care.
- **What it means for the business.** The road to the first customer gets no new product, no new
  licence question and no new thing that can stop a hospital at night. What a hospital's auditor
  and the regulators (the NCA's controls, the Saudi personal data law) ask about is least
  privilege, emergency access and the log: those are the rules and the decision table, which we
  own and can show, rather than an engine's configuration.
- **The trade.** We own the correctness of a safety-critical rule set ourselves, without an
  engine's validator or analysis. The decision table, the removal of each rule in turn, the
  endpoint guard and the clinical advisor's review are how we pay for that.

The alternatives, in a line each:

| Alternative | Why not |
| --- | --- |
| Cedar | The best engine for us, and first choice if one is needed later: in the process, Apache 2.0, a validator and provable properties. Not now: its Java binding is a native library over JNI that lags the Rust library, its list narrowing is experimental, and with permissions fixed by Nitasi a policy language adds a second language more than it adds safety |
| Open Policy Agent | Widely used and well tested, and its server can write SQL for lists. But it keeps no data, so the core does the data work anyway; it adds a sidecar that every request depends on (the in-JVM form cannot narrow lists), Rego for reviewers and clinical advisors to read, and a project whose maintainers now all work for one company |
| Cerbos | Like Open Policy Agent, in YAML, always as a service beside the core; its list narrowing has no adapter for how the core reaches the database |
| OpenFGA, SpiceDB, Permify, Topaz | A second store of who treats whom outside the customer's database and its row-level security, kept apart by our own code and late by seconds; another database to run in each cell; lists answered as capped lists of IDs |
| Spring Security, row-level security policies, jCasbin, Oso, Zitadel or Keycloak | See [With what we already have](#with-what-we-already-have) and [The products that exist](#the-products-that-exist) |

**What would change this recommendation:**

- Customers must write their own conditions, not only combine Nitasi's permissions (the owner
  decided against this on 2 December 2026). Then Cedar, behind the same interface.
- A service outside the core must decide on its own, in another language, without asking the core:
  for example the integration hub answering a partner without a round trip, or the mobile app
  deciding offline. P5-02 and P7-11 as planned ask the core, so they do not.
- P1-28 measures the decision or the list narrowing as too slow on real list screens.
- Relationships become a deep graph (teams of teams across facilities, delegations), where a
  relationship store's walk beats SQL.

## The recommendation in detail

What P1-04 would build. It is a sketch for P1-04 to design properly, not decided here.

### The module's public side

- `Permission`: Nitasi's fixed list. Each has a stable code, whether it reaches patient data, and
  whether a change to who holds it needs a clinical advisor. Its Arabic and English names live in
  the web app's strings.
- A decision for one action: given a permission and, where there is one, the patient or the
  record, the answer and its reason. With no tenant or no account bound, it refuses, as
  `CurrentTenant` and `CurrentAccount` already do.
- A scope for a list: a condition that only the `access` module can make, which a module's list
  query must take. A list method without one does not compile, in the way that a session can only
  be made from a `CheckedToken`.
- Events: a role given or taken away, emergency access started and ended, support access granted,
  used and ended. Each goes to the outbox in the same transaction.

### Its tables

Each under the table pattern and tested with `@WithTwoTenants`, `assertSeenOnlyBy` and
`assertEachClinicReadsOnlyItsOwnRows`, with a row in `EndToEndIsolationIT`. Names are a sketch:

| Table | Holds |
| --- | --- |
| `staff_account` | Each account of the customer's Zitadel instance that Nitasi knows: the account's ID, name, active or not |
| `role`, `role_permission` | The customer's own roles and the permissions each holds (by code). Standard roles are code, not rows |
| `role_grant` | A role given to an account, at a facility or a department, from and until, and who gave it |
| `care_relationship` | An explicit relationship between an account and a patient (a care team), from and until, until the clinical modules supply their own |
| `emergency_access` | Who, which patient, the stated reason, when it started and when it ends |
| `support_access` | The customer's grant to Nitasi's support: who granted it, to whom, from and until, and its scope |

### Relationship to the patient

The patient record (P2-01), visits (P2-10) and admissions (P4-13) do not exist yet. P1-04 can
build roles, departments, explicit care teams, emergency access and support access now, and an
interface through which each clinical module says who is related to a patient (the doctor of a
visit, the nurses of the ward a patient is on). Each of those tasks then adds its own
relationship to the decision table. Until P2-01 exists there is no patient table to refer to, so
the relationship tables of P1-04 arrive with or after it.

### Kept from P1-02

- Removing someone's access deactivates the account at the instance or withdraws their refresh
  tokens ([sign-in.md](sign-in.md#known-limits), limit 12).
- Administering users needs its own access to each instance (limit 9).
- Giving roles is a permission like any other. Holding it gives no access to patient records.

## Not checked

- No time was measured. Every time above is an estimate, labelled so. A small trial was not run,
  because no question between two close candidates needed one: the deciding facts are where the
  data lives and how lists are narrowed, not the speed of evaluation.
- No product was installed or run.
- No lawyer has looked at any licence. All five products in the table are Apache 2.0; Permify is
  AGPL-3.0 and is not recommended.
- What a Saudi, Egyptian or Emirati regulator requires of access control in detail is for the
  compliance mapping (P3-23), which waits for P1-04.

## Once the owner decides

The decision is recorded in three places, in the form already used:

1. At the top of this document: the decision, its date and "chosen by the owner".
2. A row in "Technology records" of [local-development.md](local-development.md). If the
   recommendation is taken, it names no new technology, so the row says so:
   `| Permissions inside the core (no engine) | Who may see and do what inside a customer (P1-03, P1-04; permissions.md) | One or two indexed reads per request and a semi-join on lists, in the customer's own database; estimated, P1-28 measures it | Medium, weeks: an engine (Cedar first) can be put behind the module's interface without changing other modules |`
3. In "Technology" of [architecture.md](architecture.md), the line "Sign-in and access" changes
   from "Zitadel, self-hosted, and a policy engine" to "Zitadel, self-hosted, for identity;
   permissions decided inside the core (permissions.md)".
