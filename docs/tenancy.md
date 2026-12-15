# Tenancy: keeping customers apart

**Status: design, 29 November 2026. All nine steps are built; see [Build order](#build-order).**
Task P1-01.
The owner settled the open points on 29 November 2026. They are recorded under
[What is fixed and what each customer chooses](#what-is-fixed-and-what-each-customer-chooses).
Two points found while building were decided on 1 December 2026: how a migration adds a foreign
key to an existing table ([below](#adding-a-foreign-key-to-an-existing-table)), and that the
hosting must let large objects be withdrawn ([How far it scales](#how-far-it-scales-and-what-it-costs-to-replace)).

A mistake in this part shows one customer's patients to another. So the design puts several
barriers between customers, refuses to work when it does not know the customer, and is proven by
tests that every later table has to pass.

## Terms

| Term | Meaning |
| --- | --- |
| Cell | One country's complete deployment. See [architecture.md](architecture.md) |
| Tenant | One customer: the organisation that signs the contract and answers for its patients' data. A clinic, a clinic chain, a hospital or a hospital group |
| Facility | One site of a tenant where care is given, such as a hospital or a branch clinic. Every tenant has at least one |
| Department | A unit inside a facility, such as a ward, an outpatient clinic, the pharmacy or the laboratory |
| Catalogue | A small database in each cell. It lists the tenants and says where each one's data lives. It holds no patient data |
| Dedicated database | A database that holds one tenant |
| Shared database | A database that holds many tenants |
| Binding | The tenant that the core has fixed for one piece of work, such as one request |

**The wall stands at the tenant.** Nothing in the core reads across tenants. Inside a tenant, data
is shared on purpose: a patient has one record across all the tenant's facilities. What a user
may see inside their own tenant is limited by permissions (P1-04), which use facility and
department. It is not limited by the mechanism in this document.

A tenant belongs to one cell. A group that works in two countries is one tenant in each, because
patient data does not cross a border.

## The design in brief

1. Each tenant's data lives in exactly one database. By default a hospital gets a dedicated one
   and small clinics share one. The customer can choose otherwise at setup.
2. Both kinds have the same tables and run the same code. A dedicated database is a shared
   database with one tenant in it.
3. Every table that holds customer data carries the tenant's ID. PostgreSQL itself refuses to
   return or change a row of any other tenant (row-level security).
4. A request finds its tenant from the signed sign-in token, and the web address must agree.
5. With no tenant bound, module code gets no database connection.
6. A test fails the build when a new table lacks any of this.

## What is fixed and what each customer chooses

Decided by the owner on 29 November 2026.

**Fixed for every customer:**

| Rule | Why |
| --- | --- |
| Every customer has its own web address under a Nitasi domain (needs P0-12), for example `demo-clinic.nitasi.sa` | It is how the core knows the tenant before sign-in |
| An account belongs to one tenant. A doctor who works for two unrelated customers has two accounts | A shared account spans two customers, so neither could choose it alone. It would need one sign-in system across customers, and a stolen account would then reach several of them |

An account works in every facility of its own tenant. A customer's own corporate sign-in can be
connected to its tenant; that is designed in P1-02 ([sign-in.md](sign-in.md)).

**Chosen by each customer at setup:**

| Choice | Options | Default | Changing it later |
| --- | --- | --- | --- |
| How a hospital group is set up | One tenant with its hospitals as facilities, so a patient has one record across the group. Or one tenant for each hospital: stronger separation, but no shared record and separate accounts | One tenant | Joining or splitting tenants is a data migration. Not built |
| Database | Shared with other customers, or dedicated | Shared for small clinics, dedicated for hospitals | Possible: a copy of the tenant's rows and a change in the catalogue. The tool is not built |
| Database server, for a dedicated database | Its own PostgreSQL server, or a server shared with other dedicated databases | Its own server in production | Possible with a short stop: the database is moved and the catalogue changed. Not built |
| Web address | The Nitasi address alone, or the customer's own domain as well | The Nitasi address alone | Easy: one more row in the catalogue, and a certificate |

- The choices are options of the command that creates a tenant (step 8 of the build order). Setup
  screens come with the setup playbook (P6-10).
- Every release is tested on a shared and on a dedicated database anyway, so the first two choices
  add no code. The server choice means that backup and restore are built and rehearsed for both
  kinds of server (P1-29, P1-33).
- What each option gives is under [Dedicated and shared compared](#dedicated-and-shared-compared)
  and [Known limits](#known-limits). A customer should see both before choosing.
- Only its own server lets one customer be restored to a point in time by itself or hold its own
  key, and only then are its database credentials separate by more than a permission setting.
- The prices of the options are the owner's to set.

## How one request reaches its data

1. The gateway passes the request on with the address the user typed.
2. The core looks the address up in the catalogue and learns the tenant.
3. The core checks the sign-in token: it must be validly signed and name the same tenant.
4. The core binds the tenant for the length of the request.
5. When code asks for the database, the core picks the connection pool of that tenant's
   database. With no tenant bound there is no connection.
6. The first statement of the transaction tells PostgreSQL the tenant.
7. PostgreSQL returns and accepts only that tenant's rows.

## The barriers

| # | Barrier | What it stops |
| --- | --- | --- |
| 1 | Routing. The tenant chooses the database, and each database has its own login | One customer's request reaching another customer's database |
| 2 | Row-level security in every database, forced on every table | Code that forgets to filter by tenant. A routing mistake: in the wrong database no row matches the tenant, and a write is refused |
| 3 | Fail closed. No tenant, no connection | Background work or a new thread that runs without a tenant |
| 4 | Checks in the pipeline: a structure test and isolation tests | A new table, key, view, function or grant that weakens barriers 1 to 3 |

A tenant in a dedicated database stands behind barriers 1 and 2. Tenants in a shared database
are kept apart from each other by barrier 2 alone. Both barriers follow the binding, so a wrong
binding defeats both. See [Known limits](#known-limits).

## Finding the tenant

- Each tenant has its own web address. The catalogue maps addresses to tenants.
- **Before sign-in** the address chooses the tenant, and the core serves only what the sign-in
  page needs: the customer's display name, logo and languages. These are kept in the catalogue,
  so no tenant database is read before sign-in.
- **After sign-in** the tenant comes from the signed token. A token names exactly one tenant.
- The address and the token must name the same tenant. If they differ, the request is refused and
  a security event is recorded.
- The core never takes the tenant from a header, a query parameter or the request body, because
  a client can set those. The address is taken only as the cell's own gateway reports it.

| Case | Answer |
| --- | --- |
| Unknown address | 404, with no detail |
| Token and address name different tenants | 403, and a security event |
| Tenant suspended or closed | 403 |
| The tenant's database is unreachable or at the wrong version | 503 for that tenant only |

Sign-in itself is P1-02. P1-01 builds the address lookup and the place where the token check plugs
in. P1-02 built sign-in ([sign-in.md](sign-in.md)); from its step 5 the core serves a tenant's data
only to a session that it sealed after a sign-in at that tenant's own instance.

**As built (step 7).** One filter, `TenantFromAddress` in `sa.nitasi.core.tenancy.web`, sees every
request to the core's public port, and it is the only place on the web side that binds a tenant.

- **The address is the request's host name as the core receives it.** The core reads no
  `X-Forwarded-Host`, `Forwarded` or `X-Forwarded-For` header (`server.forward-headers-strategy:
  none`), and says so itself, because Spring Boot would read them by itself on Kubernetes. Case,
  a final dot and the port do not matter; an IP address or `localhost` is no address. A request
  whose request line names one host and whose Host header names another, or that has two Host
  headers, is refused by the server (400) before the core sees it, and so is an HTTP/1.1 request
  with no Host header. HTTP/1.0 does not require one: such a request reaches the check with no
  address and is answered 404.
- **The catalogue's addresses are read with its tenants**, once a minute and in the same statement,
  so an address and its tenant's status always come from one reading.
- **Answers.** As in the table above, with two choices made while building: an address that leads
  to a tenant still being set up is answered 404, like an unknown one, because nothing of it is
  open yet; and a core that has never read the catalogue answers 503 to every request. A refusal
  has no body beyond a short code (`{"error":"sign_in_required"}`, `tenant_not_active`,
  `wrong_tenant`, `tenant_unavailable`) for the web app to choose its message, and never names a
  database. 401 carries `WWW-Authenticate: Bearer`.
- **A suspended or closed tenant is answered 403 before sign-in too**, so that its sign-in page
  can tell its staff why they cannot get in. This shows anyone that the address belongs to a
  customer who is suspended or has left; the address itself is public. The owner chose this
  over 404 before sign-in on 1 December 2026, after the review of step 7.
- **Before sign-in** the answers are `GET /api/sign-in-page` and, from P1-02 step 5, the paths of
  signing in and out ([sign-in.md](sign-in.md#the-paths-before-sign-in)). The sign-in page is
  the customer's names in Arabic
  and English and its languages, from the catalogue, with no tenant bound, so no tenant database
  can be read. Any other path or method, or the same path written differently, needs a sign-in.
  The logo is not read into the core with the rest of the catalogue: at up to 256 KiB for each
  tenant it would cost too much memory. It is kept with the sign-in pages, in the tenant's Zitadel
  instance (P1-02, [sign-in.md](sign-in.md)).
- **The place where sign-in plugs in** is `SignInCheck`, public in the `tenancy` module. For each
  request it answers no sign-in, a sign-in that is not valid, or a valid one that names one
  tenant and the account that signed in. The core's own is the session cookie of P1-02 step 5,
  re-checked every five minutes; a re-check that cannot reach the instance is a fourth answer,
  503 `sign_in_unavailable`. A request that may change something must come from a page of its own
  address (403 `wrong_origin`), because every tenant's address is the same site for a browser.
- **The binding** is made only when the sign-in names the tenant that the address leads to, and
  it lasts for the rest of that request. A sign-in that names another tenant is answered 403 and
  written to the `sa.nitasi.security` log, with both tenants' IDs, until the audit log exists
  (P1-05). The binding place is listed in `TenantBindingPlaces`, agreed by the owner on
  1 December 2026.
- **A refusal of the routing**, however Spring has wrapped it, becomes its answer: 503 when the
  tenant's database cannot be used, for that tenant only, 403 for a tenant suspended since the
  filter looked. Any other failure is left to Spring Boot's own error answer, which runs with no
  tenant bound.
- **Health is on a port of its own** (8081), which the platform reaches and the gateway never
  exposes. The public port serves tenants only, so the filter covers every request on it and
  leaves no path out; a check that skipped some paths could be got round by writing a path
  another way.
- **What the gateway must do** (P1-29) is in [known limit](#known-limits) 13.

There is no user who sees all tenants. Support access by Nitasi staff to a customer's data has to
be designed with permissions and emergency access (P1-04): asked for, limited in time, and written
to that customer's audit log.

## Carrying the tenant inside the core

- The binding is held in a Java scoped value (a final feature since Java 25). It has no setter, and
  it disappears when the work ends.
- Java lets a scoped value be bound again for the code further down. So the `tenancy` module
  keeps the value private and refuses a second binding while one is in force. No code can switch
  tenant in the middle of a request or a transaction.
- The binding does not follow work onto another thread or into a thread pool. Such work has no
  tenant and fails closed, which is the safe direction.
- Only these places may bind a tenant, and a build rule keeps it so:

  | Place | Where the tenant comes from |
  | --- | --- |
  | Web request after sign-in | The token, checked against the address |
  | Event consumer | The event's envelope |
  | Workflow activity | The workflow's input |
  | Scheduled job | A runner that runs the job once for each tenant, each in its own transaction. Designed in P1-07: modules declare jobs, which the runner in `tenancy` calls, and a build rule lists every job ([events.md](events.md#the-runner-as-designed); agreed by the owner on 14 December 2026) |
  | Tests | The test |

- **As built (step 3).** `TenantId` refuses anything but a version 7 UUID. Every module reads the
  tenant with `CurrentTenant`; with none bound, `get()` refuses. Only `TenantBinder.bind` binds
  one, and it refuses while a tenant is bound, even the same one. The build rule
  (`TenantBindingRuleTest`) names every class in the core that uses `TenantBinder` and is not in
  `TenantBindingPlaces`, which lists each place with what it binds from and why. Any use counts,
  including a reference to the function, and a lambda or object counts as the class it is written
  in. Step 7 listed the first place, the web request (`TenantFromAddress`). The second is part of
  the same place, a web request after sign-in: `TenantSignedOutSessions` binds the tenant of a
  sealed session, at an address of that same tenant, for one transaction at sign-out and at the
  session's re-check, which run before `TenantFromAddress` binds anything (sign-in.md, "Signing out
  while the instance cannot be reached"; agreed by the owner on 12 December 2026). Planted classes
  prove the rule names each way Kotlin can write a binding. The third place is the runner of
  scheduled jobs, `TenantJobRunner` (P1-07 step 2, [events.md](events.md#the-runner-as-designed);
  agreed by the owner on 14 December 2026): it runs each declared job once for each tenant that the
  catalogue lists as active, each turn in a transaction of its own with that tenant bound, and offers
  module code no way to ask for a round. A second build rule (`TenantJobsRuleTest`) names every class
  that implements `TenantJob` and is not in the list of jobs, `TenantJobs`.
- **What the build rule cannot see:** reflection, and a listed place that passes the binder on
  to other code through a function of its own. Both are left to review.
- There is no query across tenants. Work for all tenants is a loop over tenants.
- Each signed-in session also works in one facility at a time. P1-01 builds the facility and
  department data and its lookup. Choosing the working facility arrives with sign-in and the app
  shell (P1-02, P1-21).

**Connections that have no binding.** These are the only ones, and none is open to module code:

| Connection | Role | What it may touch |
| --- | --- | --- |
| The check of each tenant database when the core first connects | The core's role | PostgreSQL's own system tables and the migration history. No tenant table |
| Health check | The catalogue's reader | The catalogue and the state of the pools. It does not query tenant databases |
| Migration step | The owner role, which the running core never holds | Tables. A change to rows runs once for each tenant, with that tenant set |
| Creating a tenant | The owner role | The `tenant` table, with the new tenant set |

The event relay has none of its own: it is a job, which the runner of scheduled jobs runs once for
each tenant with that tenant bound, through the routing like every module (P1-07,
[events.md](events.md); decided by the owner on 14 December 2026).

### The routing, as built (step 5)

The core has one `DataSource`, and it is the routing. `JdbcTemplate`, `JdbcClient` and
`@Transactional` all go through it, with Spring Boot's own transaction manager, so module code
needs nothing special. The code is in `sa.nitasi.core.tenancy.routing`, which no other module can
reach.

- **No tenant, no connection.** The routing reads the bound tenant and nothing else. With none
  bound it refuses before any database is touched.
- **Only a tenant that the catalogue lists as active.** The core reads the catalogue when it
  starts and again once a minute, as its own login there, which is held to R2, R4 and R5 before
  anything is read. An unknown tenant, or one being set up, suspended or closed, gets no
  connection. A change in the catalogue takes effect at the next reading. A reading that lists no
  database at all, after one that listed some, is not used: it is far more likely the wrong
  catalogue than a cell that lost every customer, as in the migration step.
- **A pool for each database.** It opens no connection until one is needed and closes the ones
  that are not used, so an idle database costs nothing. Each core instance opens at most ten to
  one database unless set otherwise. When the catalogue lists a database under another address
  or credential, its pool is closed at once and a new one is made and checked. Work that was in
  flight on the old pool fails; such a change is made with a short stop.
- **The check of each database (R6).** Before a database's first connection is handed out, the
  core checks its own login there against R2, R4 and R5, and the database's version against this
  build. If either fails, that database is not served and its pool is closed; the other databases
  are unaffected. The core also runs this check in the background, soon after it starts and once
  a minute for a database that is not served. So a fault is logged before a tenant's work meets
  it, and a database that was put right is served again at the next round, with no restart. A
  round takes the databases one after another, so one that meets several unreachable databases
  takes longer than a minute. The check gives up on a server that stops answering.
- **Cleared before use.** Every connection is cleared with `discard all` before it is handed out,
  in a dedicated database as in a shared one: no cursor, session setting, prepared statement or
  lock of earlier work is left in the database session. What the standard interface lets code set
  in the driver itself is put back too. A connection that cannot be cleared is closed for good,
  and the work is given one other; if that fails as well, the work is refused. The clearing
  gives up on a server that stops answering. It costs one more exchange with the database for
  each transaction; P1-28 measures it.
- **The tenant is the first statement of each transaction (R7).** The connection itself sets it,
  for that transaction only, before it makes the transaction's first statement, and again for
  each later transaction.
- **No statement outside a transaction (R8).** It is refused with a clear message, before
  PostgreSQL would refuse it with an obscure one.
- **A connection serves one tenant, and only while that tenant is bound.** Kept beyond its work,
  used under another tenant's work or handed to another thread, it makes no statement.
- **The driver's own connection is not handed out.** Asked for it (`unwrap`), the routed
  connection refuses. The pool does not follow the driver's connection, so one that code kept
  would go on working after the work ended, for whichever tenant uses the connection next.
- **A build rule on how the core's code reaches a database** (`DatabaseAccessRuleTest`). The
  routing can guard the connection it hands out, not what code takes from it by hand. So the
  build fails on the calls that do so anywhere in the core outside the routing: `unwrap`, the
  connection of a statement or of the metadata, a connection taken from a `DataSource` or the
  driver by hand, and a `DataSource` or pool of the code's own. It cannot see reflection, or a
  library that does one of these itself.
- **What the routing does not follow.** It guards the connection, not what code makes from it:
  a statement, an open result, or the driver's connection reached in two steps
  ([known limit](#known-limits) 11).
- **Where the logins come from.** The catalogue names the credential of the core's login to each
  database. The secret is read from `NITASI_CREDENTIAL_<NAME>_USER` and `_PASSWORD` until the
  secrets store exists (P1-30). Every secret is read as it is written: Spring's own lookup would
  rewrite a password that held `${`, or quote it in an error. A pool keeps the login it was made
  with; how a changed secret reaches a running core is for P1-30. An address carries no
  settings: the catalogue keeps a database's address in parts, and the catalogue's own address
  is refused if anything follows the database name. Encryption is one setting for every
  connection, `NITASI_DB_SSL_MODE`. It defaults to `verify-full`, and the modes that fall back
  to no encryption are refused.
- **Health.** The core is ready once it has read the catalogue and one database has passed its
  check. A core for which none ever does holds the wrong logins or is ahead of every database,
  and must not take the place of cores that work; a cell whose catalogue lists no database yet
  is not ready either. From then on it stays ready while the catalogue is down, serving the
  tenants it knows, and while one database is not served. It never asks the platform to restart
  it because of the catalogue. The health check reads only what the core holds in memory, so it
  does not notice a served database that has since gone down: that database's tenants are
  refused when its connections fail.

A refusal is a `TenantNotServed` with its reason: catalogue not read, unknown tenant, tenant not
active, database refused, database unreachable. The web side turns each into the answer in the
table under [Finding the tenant](#finding-the-tenant) (step 7).

## What the database enforces

Every table that holds customer data follows one pattern:

```sql
create table department (
    tenant_id   uuid not null references tenant (id),
    id          uuid not null default uuidv7(),
    facility_id uuid not null,
    code        text not null,
    -- names in Arabic and English, kind, parent, active
    primary key (tenant_id, id),
    unique (tenant_id, facility_id, code),
    foreign key (tenant_id, facility_id) references facility (tenant_id, id)
);
alter table department enable row level security;
alter table department force row level security;
create policy tenant_isolation on department
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);
grant select, insert, update on department to nitasi_core;
```

### Tables

| # | Rule | Why |
| --- | --- | --- |
| T1 | `tenant_id` on every table with customer data, never empty | The policy needs it |
| T2 | It refers to the database's own `tenant` table, which the core's role can only read. The key is enforced | A database refuses rows for a tenant it does not hold, so a routing mistake cannot write into the wrong database |
| T3 | The primary key is `(tenant_id, id)`. IDs are version 7 UUIDs | Rows can move between databases without clashing. An ID reveals no count; it does contain its creation time |
| T4 | Every unique constraint, unique index and exclusion constraint includes `tenant_id` | These are checked across all tenants. Without it, a "duplicate" or "conflict" error tells one tenant what another holds |
| T5 | Every foreign key to a tenant table includes `tenant_id`, and is enforced and validated. A foreign key only refuses: no cascade, set null or set default | Foreign keys are checked across all tenants. Without `tenant_id`, a row can point at another tenant's row. When a key deletes or changes rows by itself, PostgreSQL does it as the owner with the policy off, and a trigger on those rows sees every tenant |
| T6 | Row-level security is enabled **and forced**. The one policy above applies to every role | Unforced, the table's owner sees every row |
| T7 | Any other policy is an exception. It names one role and is listed in the structure test with its reason | Policies add up. One written for "everyone" opens the table to the core's role |
| T8 | Each partition carries the whole pattern itself, and the core's role is granted the parent only. No table is partitioned by list or range on `tenant_id`, and no ID is written into a definition or a comment: a partition bound, check, default, index condition, view, trigger or function | A partition does not take over its parent's security. Read directly, it shows every tenant. Every role can read these definitions, and a tenant's ID in one would tell which tenants the database holds |
| T9 | The `tenant` table is the one exception to T1 and T3: its policy compares its own `id` | It is what the other tables refer to |
| T10 | A table that is the same for every tenant, such as a code set or the migration history, is on a short allow-list with a reason. The core's role can at most read it. Its partitions are listed with it, and no table inherits from another | Everything else must follow the pattern. A table read through its parent is guarded by the parent's policy alone, and a shared table has none |

### Roles

| # | Rule | Why |
| --- | --- | --- |
| R1 | The owner role owns the tables and runs migrations. It is not a superuser, cannot bypass row-level security or read the replication stream, and is a member of no other role. The running core never holds its credential | Forced security then binds the owner too |
| R2 | The core's role is not a superuser, cannot bypass row-level security or read the replication stream, and owns nothing. It is a member of `nitasi_core` and of no other role; `nitasi_core` cannot log in and has no powers of its own. The role holds no right on the server's own tables, functions or schemas, or on an extension's functions, beyond what a new installation gives, whether the right was given to it, to its group or to everyone; and no server setting kept from ordinary roles. It cannot create, alter or truncate anything: not a temporary table, and not a large object, the right to which is withdrawn from every role in each tenant database | Each of these is a way round the policy. Membership lends whatever the other role holds, such as the right to read files on the server. A large object is not a table, so no policy guards it |
| R3 | Rights are granted table by table to one group role, `nitasi_core`, which cannot log in. Never "all tables", never by default, never with the right to pass them on | A blanket grant reaches partitions and anything added later |
| R4 | Each database has its own login role, a member of `nitasi_core`. Only that database's own roles may connect to it, and the right to connect is given to a login, never to a group | By default every role may connect to every database on a server. Given to the group, the right would reach the login of every other database |
| R5 | Nothing is preset on a role, a database or a connection that changes what a statement means or who runs it: no tenant or other `nitasi` setting, no search path, no replica mode, no role to act as, no libraries to load. Settings that tune or log, such as time limits and memory, may be preset | A preset acts on every statement with no code asking for it. A preset tenant makes every statement succeed with no transaction and no binding. Preset replica mode switches foreign keys off. Refusing every preset would turn an operator's tuning into an outage |
| R6 | When the core first connects to a database it checks R2, R4 and R5 for its own role there. If the check fails it does not serve that database | These are settings, and a setting can be wrong |
| R7 | The tenant is set for one transaction only (`set_config(..., true)`), as the transaction's first statement | The setting is gone when the transaction ends, and it stays correct behind a connection pooler |
| R8 | Tenant data is read and written only inside a transaction | Outside one, the setting does not last from one statement to the next |

### Not allowed

The structure test fails the build on any of these in a tenant database:

- A view without `security_invoker`, a `security definer` function, or a rule on a table. Each
  acts as its owner.
- A materialized view or a foreign table. PostgreSQL cannot put row-level security on either.
- A table that inherits from another, other than a partition. Read through its parent, it is
  guarded by the parent's policy alone.
- An extension that is not listed with a reason. An extension can bring functions that read what
  the policy hides, such as the write-ahead log of the whole server.
- A sequence that a role other than the owner can use, or an identity column on a tenant table.
  Either counts across tenants. Numbers that people see, such as a file number, come from a
  counter row that belongs to the tenant.
- Large objects.

One more thing is not allowed, and the structure test cannot see it, because it happens while the
core runs: anything that outlives a transaction on a connection. A temporary table is refused by
the database (R2). A cursor held open after commit and a setting made for the session are not
refused: the next tenant on that connection would find them. Tried on PostgreSQL 18.7: a cursor
held open by B gave B's rows to A. The routing therefore clears each connection before it hands
it out (see [The routing, as built](#the-routing-as-built-step-5)). `RoutingIT` shows the leak on a
connection that is not cleared, and that the routing stops it.

### What module code has to live with

- **Indexes.** Under the policy PostgreSQL uses an index only for comparisons it trusts not to
  leak: equal, less than, greater than. Pattern match, full-text match, JSON containment and range
  overlap run after the tenant filter, row by row. A query must narrow by equality or by range
  first. Full-text search cannot use its index at all this way, so P1-20 has to solve it: by a
  reviewed search function that is a listed exception, or by a separate search engine.
- **Bulk loads** use `insert`. PostgreSQL refuses `COPY` into a table with a policy.
- **Migrations that change rows** run once for each tenant in the database, with that tenant set.
  A helper does the loop. Nothing switches the force off, except the one step below for a
  foreign key.
- **A foreign key is made together with its table,** or with a new column. Added later, once
  row-level security is forced, PostgreSQL checks the existing rows through the policy. With no
  tenant set the migration fails, even on an empty table. With a tenant set it checks that
  tenant's rows only, and still records the key as validated for all of them. Check constraints,
  not-null and unique indexes are not affected: they read every row. Tried on PostgreSQL 18.7 on
  30 November 2026. A migration that has to add one to an existing table does it the way
  decided on 1 December 2026 ([Adding a foreign key to an existing table](#adding-a-foreign-key-to-an-existing-table)),
  never with a tenant set.
- **A foreign key only refuses** (T5). To remove a record together with its lines, the code
  deletes the lines first, in the same transaction.
- **Counts and sizes come from the tables,** never from PostgreSQL's statistics, which cover
  every tenant (known limit 8).
- **No tenant's ID is written into a definition or a comment:** not into a partition bound, a
  check, a default, an index condition, a view, a trigger or a function. Every role can read
  those.

### Tried on PostgreSQL 18.7

Run on the local development database on 29 November 2026, in scratch databases that were removed
afterwards. A second, independent session repeated and extended the tests. Each line is now a
permanent test; the tests are named under each table.

**What holds:**

| Tried | Result |
| --- | --- |
| Core's role reads with no tenant: never set, or after a transaction ended; empty and filled tables | The statement fails with an error |
| As tenant A: read, update or delete tenant B's rows | Sees none, changes none |
| As tenant A: insert a row for B, or move a row to B | Refused |
| Tenant set for one transaction; then the next statement | Fails: the setting is gone |
| A row for a tenant that the database does not hold (T2) | Refused |
| Core's role: truncate, create a table, drop the policy, switch security off | All refused |
| Core's role granted the parent only, reads a partition directly (T8) | Refused |
| Core's role creates a temporary table after the right is withdrawn (R2) | Refused |
| Owner, security forced: read or change rows with no tenant; `row_security = off`; a dump | All fail. With the tenant set, the owner sees that tenant only |
| A second policy that names the relay's role (T7) | The relay reads all; the core's role still sees its tenant only |
| Lookup by equality with the policy in place | Uses the index that starts with the tenant ID |

Each line is a test in `TablePatternIT`, as the core's own login unless the line names another
role. The tests use the real tables where those serve. Where the real tables have no partition,
no second policy and no text to search, the test makes a table of the pattern for itself. Two
things differ from what was tried by hand. No real dump is run: the test asks for what a dump
asks for, `row_security = off`. And the test of the index asks for the plan with whole-table
scans switched off, so that it shows what PostgreSQL can do and not what it finds cheapest on a
small table.

**What leaks when a rule is broken:**

| Broken rule | Tried | Result |
| --- | --- | --- |
| T4 | Unique on national ID alone; A inserts an ID that B holds | "Duplicate" error, so A learns that B has this patient |
| T4 | Booking constraint without the tenant; A books a room number and time that B holds | "Conflict" error |
| T5 | Foreign key on ID alone | A links its row to B's patient |
| T5 | Foreign key marked `not enforced` | A row for a tenant the database does not hold is accepted |
| T6 | Table owner reads, security not forced | Sees every tenant |
| T7 | A second policy written for everyone | The core's role reads every tenant, with no tenant set |
| T8 | Core's role granted a partition, reads it directly | Sees every tenant, with no tenant set |
| R2 | Core's role is only a member of the owner role | It switches the force off and reads every tenant |
| R2 | Temporary table made as A, then read as B on the same connection | B reads A's rows |
| R2 | Large object made as B, then read as A by the same login | A reads it |
| T5 | Foreign key with `on delete cascade`, and a trigger on the deleted rows that leaves the tenant to the policy; A deletes a record | The trigger runs as the owner with the policy off, and changes B's rows |
| T10 | Tenant table that inherits from a shared table which the core may read | The core reads B's rows through the shared table, with no tenant set |
| R5 | A tenant preset on the role, or passed as a connection option | Reads succeed with no transaction and no binding |
| R7 | Tenant set for the session | Still set after the transaction |
| Not allowed | View or `security definer` function owned by a superuser | Shows every tenant |
| Not allowed | Materialized view built as A | B reads A's rows |
| Indexes | Full-text match and prefix match on 100,000 rows, with the policy | Whole-table scan. Without the policy both used an index |

The large object, cascade and inheritance lines were found by the independent review of step 2 and
tried on 30 November 2026.

Each line is a test in `WhatLeaksWhenARuleIsBrokenIT`, named by its rule. The test breaks the rule
in a scratch database, shows the leak, and shows that the check which guards the rule names the
break: the structure rules, or the check of the core's login. Two lines are kept elsewhere: R7 in
`RoutingIT`, and the indexes in `TablePatternIT`, which compares the plans for a table with and
without the policy, again with whole-table scans switched off. The test of the cascade line has
two triggers, found on 1 December 2026 to differ: the one that runs before each row is deleted
runs as the owner with the policy off and changes the other tenant's rows; the one that runs
after the delete runs under the policy and changes only its own tenant's. The rule does not
depend on which kind a trigger is.

The core's role can set a different tenant by itself. That is how the design works, and it is the
reason for [Known limits](#known-limits) 2 and 3.

## Where data lives

**The catalogue** (one in each cell, no patient data):

| Table | Holds |
| --- | --- |
| Tenant | ID, short name used in the address, status, the database it lives in, and what the sign-in page shows: display name in Arabic and English, logo, languages |
| Database | Dedicated or shared, its address, and the **names** of two credentials: the core's own login, and the owner role that runs its migrations. The core can read every column but the second |
| Address | Web address and the tenant it belongs to |

The catalogue holds no password. It names a credential, and the secret comes from the secrets
store (P1-30), or from environment variables on a developer machine and in the pipeline. A
dedicated database accepts one tenant only, and the catalogue enforces that. The running core can
only read the catalogue; the command that creates a tenant writes to it.

**As built (step 3).** The catalogue has its own migrations (`db/catalogue`), which the migration
step runs before the tenant databases'. Each set is refused on the other's database before it
changes anything, because the history there does not match. The tables are `tenant`,
`tenant_database` and `tenant_address`:

- A database's address is kept in parts (host, port, database name), never as a connection
  string. Its credential name may hold only lower-case letters, digits and `. _ / -`, so neither a
  password's other characters nor a connection string fits in it.
- The tenant row repeats its database's kind, and a key checks it against the database. One
  index then allows one tenant in each dedicated database. A database's kind cannot change
  under its tenants.
- A tenant ID is a version 7 UUID; the short name is one part of a web address; status is
  setting up, active, suspended or closed; languages are Arabic, English or both, the first being
  the default. A logo is PNG or WebP, at most 256 KiB, because an SVG image can carry a script.
- A web address is a full host name in lower case, with no scheme, port or path, and leads to
  one tenant.
- Keys only refuse. Nothing is deleted by itself.

The catalogue is not a tenant database: it describes every tenant, so it has no tenant column and
no row-level security. Its own rules, C1 to C5 in `CatalogueStructure`, are checked by
`CatalogueIT` against the real catalogue, with a planted fault for each. The owner role owns
everything (C1). The core's group and its logins may only read, and may not pass reading on
(C2). Everyone else holds no right (C3). No column is named for a password, key, token or
connection string (C4). No function runs as its owner and no rule sits on a table (C5). The core cannot read the name of an owner credential (C6). The
core's login there also keeps R2, R4 and R5.

The core reads the catalogue at start and refreshes it about once a minute. If the catalogue is
down, tenants already known keep working and an alert is raised. A suspension then waits until the
catalogue is back: a hospital that keeps working matters more than a suspension that is prompt.

**Each tenant database** gets these tables in P1-01:

| Table | Holds |
| --- | --- |
| Tenant | ID and legal names in Arabic and English |
| Facility | Code, names in Arabic and English, time zone, active or not |
| Department | Facility, code, names in Arabic and English, kind, optional parent department, active or not |

- Tenant status: being set up, active, suspended, closed. Only an active tenant is served.
- Facilities and departments are switched off, never deleted, because records refer to them.
- A department belongs to one facility. A central laboratory that serves several branches is a
  department of one facility that takes orders from the others.
- A department is one of eleven kinds, the list the clinical advisor gave on 1 December 2026:
  outpatient clinic, emergency, day care (bedded procedures and infusions with no overnight stay),
  ward, critical care (ICU, NICU, PICU, CCU), procedural unit (operating theatres, catheterisation
  laboratory, labour and delivery), laboratory, imaging, pharmacy, rehabilitation (physiotherapy,
  occupational and speech therapy), and administration. A kind is a category: a tenant has as
  many departments of a kind as it needs, such as registration and billing under administration.
- The department and its kind describe the hospital as it is run. They are not what a claim
  says, and nothing derives claim codes from them (the clinical advisor's advice, 1 December 2026).
  A claim's encounter class (outpatient, emergency, day case, inpatient, home care or virtual;
  [glossary.md](glossary.md)) comes from the encounter, since a day-care patient who stays
  overnight is claimed as an inpatient. A payer's
  department or service code comes from a mapping that billing and claims keep for each
  department, per payer portal, with the codes supplied by the country pack (P1-13, P3-02, P3-10,
  P7-06). A hospital can then split, merge or rename departments without breaking a claim, and a
  claim keeps the codes it was sent with.
- Numbers that an authority issues to a site, such as a licence number, belong to the country pack
  (P1-13), not to these tables.
- `outbox_event` gains `tenant_id` and the pattern.
- A tenant is created by a command that an operator runs, with the customer's setup choices.
  Screens come with the setup playbook (P6-10).

**As built (step 6).** The `organisation` module owns the facility and department tables
(tenant migration V5). Other modules read them through `OrganisationDirectory` and change them
only through `OrganisationChanges`, always for the tenant bound to the work.

- **What a facility and a department hold.** A code, unique among the tenant's facilities, or
  among one facility's departments: 1 to 20 capital Latin letters, digits and inner hyphens, so
  it reads the same on an Arabic and an English screen. Names in Arabic and English: not empty,
  at most 200 characters, no space at either end and no line break. A facility's time zone is a
  named region such as `Asia/Riyadh`, never a bare offset. A department's kind is one of the
  eleven above. The database checks each of these too, so no other way of writing can break them.
- **A parent department is in the same facility.** A key on (tenant, facility, parent) makes the
  database refuse anything else, and a department cannot be its own parent. A department's code,
  kind, facility and parent never change; only its names do. A facility's names and time zone
  may change; its code does not.
- **Switched off from the bottom up, switched on from the top down.** A facility is not switched
  off while one of its departments is on, nor a department while one under it is on. Nothing is
  added to, or switched on in, a facility or under a department that is off. Nothing is deleted:
  the core has no right to.
- **Two changes take turns.** A change to a facility's departments first locks the facility's row
  (`for no key update`, which does not hold up records of other modules that refer to it), so
  two requests at once cannot break the rules above between them.
- **Events.** Each change that changes something writes one event to `outbox_event` in the same
  transaction, so the change and its event commit together or not at all: `FacilityAdded`,
  `FacilityChanged`, `FacilitySwitchedOff`, `FacilitySwitchedOn`, `DepartmentAdded`,
  `DepartmentRenamed`, `DepartmentSwitchedOff`, `DepartmentSwitchedOn`. The aggregate is
  `Facility` or `Department` with its ID, and the payload is the record as it now stands, built
  by the database from the row itself, with `schemaVersion` 1. A change that changes nothing,
  such as switching off what is off, writes none. The relay that publishes them is P1-07; their
  schemas and the checks on them are P1-08.
- **Not built here.** Changing a department's parent, code or kind, or moving it to another
  facility: they come with the setup screens (P6-10), which will need a check against a loop of
  parents. That every tenant has a facility is the job of the command that creates a tenant
  ([step 8](#creating-a-tenant-step-8)). Choosing the facility a session works in arrives with sign-in and the app shell
  (P1-02, P1-21). No cache: a lookup is one read by key.

## Changing the databases (migrations)

- There are two sets of migrations: one for the catalogue, one for tenant databases. Every tenant
  database, dedicated or shared, runs the same set.
- The running core cannot change tables and no longer migrates at start. A separate step migrates
  every database with the owner role, before a new version of the core takes traffic. This
  changes how the core starts on a developer machine, in the tests and in the image check.
- Forced security binds the owner too. A migration that changes rows sets each tenant in turn.
- Each migration must work with the previous version of the core (P1-25 checks this), so a release
  can stop part-way without an outage.
- If one database fails to migrate, the release stops. The databases already migrated keep working.
- When the core first connects to a database it checks the version there. If it is too old, that
  tenant is not served and an alert is raised. Other tenants are unaffected.
- A new tenant database is made by running the same set from the start.

**As built (step 4).** Decided by the owner on 30 November 2026: the structure rules also run
against each production database, at migration time.

- **The catalogue is the list.** The step migrates the catalogue first, then every database that
  the catalogue lists, in a fixed order (host, port, name). A database that is not listed is never
  touched, and one that is listed cannot be forgotten. A catalogue that lists none is refused,
  because it is far more likely the wrong catalogue than a cell with no customers; a new cell says
  so with `NITASI_MIGRATE_ALLOW_NO_DATABASES=true`.
- **Each database has its own owner credential.** The catalogue names it (`owner_credential_name`),
  and it can never be the same name as the core's own login. The core cannot read that column (rule
  C6): it never holds an owner credential, so it need not know the name. The step finds the secret
  from the name: from the secrets store in production (P1-30), from `NITASI_CREDENTIAL_<NAME>_USER`
  and `_PASSWORD` on a developer machine and in the pipeline. Two names that read the same
  variables are refused before anything is migrated.
- **Inspect, migrate, inspect.** A database that already has tables is inspected first, with the
  structure rules (`TenantDatabaseStructure`, now part of the product). If it breaks one, such as
  a lock removed by hand, nothing in it is changed, the release stops and the rules it breaks are
  named. A new database has nothing to inspect, so it goes straight to the migrations. After the
  migrations every database is inspected again, which is what stops a migration that makes a
  table that leaks, and its version must be the one this build brings.
- **The first failure stops the step.** The databases before it stay migrated and keep working,
  and the ones after it are not touched. The message says which database, how many are on each
  side, and why.
- **The version check** (`SchemaVersion`) compares the newest migration in a database's record
  with the newest one that this build brings. A database that is behind, has a failed migration or
  has none is named. One that is ahead is fine, because each migration works with the previous
  version of the core. The core's role may read Flyway's record for this (tenant migration V4); the
  record holds no customer data. The migration step uses the check, and so does the core when it
  first connects to a database (step 5).
- **Registering the databases.** `register-development-databases` puts the local databases in
  the catalogue. It refuses to run unless `NITASI_REGISTER_DATABASES` names them, which production
  never sets, and it only adds rows. Making a database, and registering it in production, belongs
  to the hosting (P1-29); the command that creates a tenant (step 8, below) needs the database to
  be registered already.

### Creating a tenant (step 8)

`java -jar core.jar create-tenant --short-name=demo-clinic ...`, from the same image as the core
and the migration step, as the owner role. The running core never creates a tenant, and its own
logins cannot write the catalogue. The command is in `sa.nitasi.migrate`, outside the core's own
package, so that the core's start-up never finds it and no code in the core can call it.

| Option | Meaning |
| --- | --- |
| `--short-name` | The part of the Nitasi address before the domain: `demo-clinic` gives `demo-clinic.<base domain>`. The base domain is the cell's setting `NITASI_TENANT_BASE_DOMAIN`. `login` is kept for Nitasi's own sign-in address |
| `--name-ar`, `--name-en` | What the sign-in page shows. The legal names default to these (`--legal-name-ar`, `--legal-name-en`) |
| `--database` | The name of a database that the catalogue already lists. Choosing a dedicated or a shared one, and a server of its own or a shared one, is choosing which one |
| `--domain` | The customer's own domain, in addition to the Nitasi address. May be given more than once |
| `--languages` | `ar,en` (default), `en,ar`, `ar` or `en`. The first is the sign-in page's default |
| `--facility-code`, `--facility-name-ar`, `--facility-name-en`, `--time-zone` | The tenant's first facility. Every tenant has at least one. The time zone defaults to `Asia/Riyadh` |
| `--admin-email`, `--admin-given-name`, `--admin-family-name` | The tenant's first administrator, who gets a one-time invitation to choose a password and a second factor ([sign-in.md](sign-in.md#setting-up-a-tenant-as-built-step-3)). Required |

Options are read strictly: an unknown one, a word that is not an option, or one given twice stops
the command before it touches a database. The rules the tables hold (short name, addresses,
languages, names, facility code, time zone, the administrator's email address) are checked
first, and every problem is named, so a mistake is not found half-way.

What it does, in this order, so that nothing is half-served at any point:

1. **Before writing anything:** reads the register for the database, logs in to it as its owner
   role and checks that it is at this build's version, and refuses a short name, an address or a
   sign-in address that is taken, and a second tenant in a dedicated database.
2. **In the catalogue, in one transaction:** the tenant as `setting_up`, and its addresses, each
   with the sign-in address that belongs to it ([sign-in.md](sign-in.md#sign-in-addresses-as-built-step-2)).
   A tenant that is being set up is served nowhere; its addresses answer 404.
3. **In Zitadel:** the tenant's instance at its sign-in addresses, its settings, the core's
   application with its key, and the first administrator, whose invitation the command prints. Then,
   in the catalogue, the instance, the application and the name of its key
   ([sign-in.md](sign-in.md#setting-up-a-tenant-as-built-step-3), P1-02 step 3).
4. **In the tenant's database, in one transaction as the owner role:** its `tenant` row with the
   catalogue's ID, its first facility, and the event `FacilityAdded` for it, the same event in
   the same shape that the organisation module writes. Forced row-level security binds the owner
   too, so the tenant is set for the transaction first, as for every role (rule R7).
5. **In the catalogue:** the tenant becomes `active`. The core serves it from its next reading of
   the catalogue, within about a minute.

Three places cannot share a transaction, so the failures are handled by name:

- If step 3 fails, Zitadel keeps nothing of the tenant (the command removes a half-made instance
  itself), and the rows of step 2 are removed again.
- If step 4 fails, nothing was written there. The instance and its key are removed, and the rows of
  step 2 too. If removing the instance fails, the message names it; no address serves it.
- In both cases, if removing the rows of step 2 fails as well, the message says that the tenant is
  left as `setting_up`, which is served nowhere, and which rows to remove by hand.
- If step 5 fails, the tenant exists in all three places and is still `setting_up`. The message
  says so, and to set its status to `active` once the catalogue is reachable. A new run with the
  same short name is refused by name, so nothing is made twice.

**Not built here.** Making the database itself and its logins (P1-29); moving a tenant between
databases, joining or splitting tenants, and deleting one (not part of P1-01); and the setup
screens (P6-10). Secrets are read as they are for the migration step, from the secrets store in
production (P1-30) and from `NITASI_CREDENTIAL_<NAME>_USER` and `_PASSWORD` on a developer machine
and in the pipeline.

**Development tenants.** `create-development-tenants` makes the three synthetic tenants of a
developer machine, with made-up names: `demo-clinic-a` and `demo-clinic-b` in the shared database
and `demo-hospital-c` in the dedicated one, each with a facility `MAIN` and an instance in
Zitadel whose administrator has a made-up password, which it prints. It refuses to run unless `NITASI_REGISTER_DATABASES` names the databases, like the registration, and it leaves a
tenant that exists alone. `./gradlew createDevelopmentTenants -Plocal` runs it after `migrate`;
the addresses are `demo-clinic-a.nitasi.localhost`, which a browser resolves to the machine
itself. It is not part of `integrationTest`: the tests make their own tenants in scratch databases.

### Adding a foreign key to an existing table

Decided by the owner on 1 December 2026. In one migration, which Flyway runs as one transaction,
as the owner role:

```sql
alter table parent no force row level security;
alter table child  no force row level security;
alter table child add constraint child_parent
    foreign key (tenant_id, parent_id) references parent (tenant_id, id);
alter table parent force row level security;
alter table child  force row level security;
```

- **What it gains.** PostgreSQL checks the rows of every tenant, so the key's "validated" mark is
  true. Added with a tenant set instead, it checks that tenant's rows only and still says
  validated.
- **Why it is safe.** The force binds only the table's owner: every other role, the core's
  included, is held by the policy whether the table is forced or not. Lifting it frees the owner
  alone, for this one transaction, and the transaction holds both tables locked, so no other
  session sees them unforced. A migration that forgets to force them again is stopped by the
  inspection after the migration (T6), and the release with it.
- **What it costs.** Lifting the force locks each table completely until the transaction ends:
  the core can neither read nor write those two tables while their rows are checked. On an empty
  or small table that is milliseconds. On a large one it is a short stop for those two tables
  only, so such a migration is timed first (P1-28) and run in a quiet hour. The running
  application is otherwise unaffected.
- **Tried on PostgreSQL 18.7, 1 December 2026,** with a child row of tenant B whose parent does not
  exist. Added with tenant A set, the key was accepted and marked validated. Added this way, it was
  refused. With that row removed it was accepted, and both tables were forced again.

Nothing else lifts the force. A helper for migrations will take these steps when the first
migration needs them, with a test of its own; until then a migration writes them out as above.

## Everything outside the database

The same rule holds for every other store: **the tenant is part of every key, and it comes from the
binding, never from the request.** Each task below applies it.

| Store | Rule | Task |
| --- | --- | --- |
| Events | Every event carries the tenant, taken from the binding. A consumer binds the tenant from it. The relay reads each tenant's events with that tenant bound, as a job of the runner, never with a role of its own ([events.md](events.md)). Only the core writes the `nitasi.*` topics: a consumer acts for the tenant that an event names, so whoever may write those topics chooses it | P1-07, P1-08, P1-30 |
| Workflows | The workflow's input carries the tenant, and its ID starts with it | P1-09 |
| Files | The path starts with the tenant. A download link is issued only after a database check | P1-18 |
| Search | See "Indexes" above. A separate search engine must keep tenants apart too | P1-20 |
| Audit log | Each entry carries the tenant and is kept in that tenant's database | P1-05 |
| Sign-in | A token names exactly one tenant. Each tenant has its own Zitadel instance, and the core accepts only a token that the instance of the request's address signed ([sign-in.md](sign-in.md)) | P1-02 |
| Logs and traces | The tenant's ID on every line and span. Never patient data | P1-34 |
| Backups | A dedicated database's backups are its own. A shared database is backed up as a whole. A dump needs its own role, because the owner's is refused | P1-33 |
| Satellite services | Each message to the integration hub, AI gateway, real-time, analytics or imaging service carries the tenant, and each service keeps tenants apart in its own store | With each service |
| Cache | Keys start with the tenant | When a cache is first used |

## Dedicated and shared compared

| | Dedicated (default for hospitals) | Shared (default for small clinics) |
| --- | --- | --- |
| Barriers between customers | Its own database and login, and row-level security | Row-level security |
| Restore to a point in time | That customer alone, if it has its own PostgreSQL server. PostgreSQL restores a whole server, never one database | The whole shared database. One customer's data is copied back from a restored copy, by hand |
| Customer holds its own key | Possible, with its own server | Not possible |
| A heavy user slows others | No, with its own server | Possible. Limited by time limits on statements |
| Leaving | The database and its backups are deleted | Its rows are deleted. They stay in backups until those expire |
| Events in the event log | In the cell's Kafka, with every other customer's events, until Kafka's retention ends (30 days), whatever server or key the customer has ([events.md](events.md#kafkas-settings)) | The same |
| Cost | A database for each customer | Lowest for each clinic |

A clinic that outgrows the shared database moves to a dedicated one. Because the tables are the
same, that is a copy of its rows and a change in the catalogue. The tool for it is not part of
P1-01.

## Known limits

1. **One database barrier in a shared database.** There, row-level security is the only barrier
   between customers. The tests, the role check and the security review (P6-05) guard it.
2. **A wrong binding.** Routing and row-level security both follow the tenant that the core bound.
   If the core binds the wrong tenant, for example through a fault in the token check, the request
   acts as that tenant. This is why binding is allowed in five places only and cannot be changed
   once made.
3. **Injected SQL.** The core sets the tenant itself. Code that could run SQL of an attacker's
   choosing as the core could therefore choose another tenant in the same database. In a dedicated
   database the damage stops at that customer. In a shared database it reaches every customer in it.
   The defences are queries that always pass values as parameters, the code analysis that already
   blocks merges, the security review (P6-05) and the penetration test. `EndToEndIsolationIT`
   keeps both halves on record: from a clinic's address such SQL reads the other clinic of its
   database, and from the hospital's address it reads nobody else.
4. **The core holds every database's login.** Whoever takes over the core process reaches them
   all. Running one core for each hospital would remove this. It is not built, but the design
   allows it: an on-premise installation is exactly that.
5. **Roles that pass the policy on purpose.** A dump role reads every tenant in a database. It is
   listed, does one job, and never serves a request. The event relay has no such role: it reads
   each tenant's events with that tenant bound (P1-07, [events.md](events.md)).
6. **People with direct database access** are outside this design. Their access is limited and
   recorded by the infrastructure (P1-29, P1-30).
7. **A fault in PostgreSQL's row-level security** would affect a shared database. Security updates
   are applied by the image and dependency pipelines.
8. **What PostgreSQL's own statistics show.** In a shared database the core's login can read totals
   that cover every tenant: row counts, table sizes and the planner's estimates. It cannot list
   rows that way, but an estimate tells whether a value it names is common across the tenants:
   asked about a diagnosis that only other tenants hold, the planner answered 500 rows. Module
   code never takes a count, a size or an estimate from them, and never shows a query plan to a
   user. The tenants' IDs stay out of everything that every role can read (T8).
9. **The structure rules run when the code is built and at each migration, not between
   releases.** The build proves that the migrations produce a safe database, and the migration
   step runs the same rules against each production database before and after it migrates it
   (decided on 30 November 2026). A change that a superuser makes by hand between two releases is
   found at the next one, not at once, and the core's own check (R6) sees only what concerns its
   login. The core runs that check when it first connects to a database, and again only when it
   has to make that database's pool anew. A login that is changed while its pool is in use is
   found when the core next starts. A regular inspection between releases is not built.
10. **A foreign key added to an existing table** is checked for one tenant only if it is added
    with a tenant set. The decided way checks every tenant
    ([Adding a foreign key to an existing table](#adding-a-foreign-key-to-an-existing-table)), but
    the structure test reads only the "validated" mark and cannot tell which way was used. Review
    of each migration that adds one is the defence.
11. **What code takes from a connection by hand.** The routing refuses a connection that is used
    outside its own tenant's work, and does not hand out the driver's own. It cannot follow what
    code makes from a connection all the same:
    - A statement or an open result that code keeps where another tenant's work can reach it,
      such as a field shared by all requests. It works only while its transaction is still open,
      and answers for the tenant that made it.
    - The driver's own connection, reached in two steps through a statement or the metadata and
      kept. The pool does not close it with the work. It then answers for whichever tenant's
      transaction is on that connection. Tried on 30 November 2026: code that kept one read the
      next clinic's rows. `RoutingUnderFaultsIT` keeps that as a record.
    - A loaded record in a cache whose keys lack the tenant.

    The first two need code that manages a connection by hand. `CLAUDE.md` forbids it and a build
    rule refuses the calls in the core's own code (`DatabaseAccessRuleTest`); reflection and
    libraries are left to review. Every cache key starts with the tenant. Closing every
    connection when the work that took it ends would narrow the first further; that is not built.
12. **A server that stops answering during a tenant's own statement.** The routing limits the
    time of its own statements: the check and the clearing. It sets no limit on a module's
    statement, and none exists on the server yet, so work whose database stops answering without
    closing the connection waits until the network gives up. Time limits on statements, which
    the comparison of dedicated and shared databases counts on, are not built; they belong with
    the speed check (P1-28) and the hosting (P1-29).
13. **The core trusts the host name that reaches it.** It takes the tenant from the Host of each
    request, so whatever can reach the core's public port directly can name any address. The
    gateway and the network (P1-29) must therefore make sure that:
    - the core's public port is reachable from the gateway only, and its health port from the
      platform only;
    - the gateway passes on the host name the user's browser asked for, unchanged, and serves
      only the addresses of this cell, on a certificate for each;
    - the gateway does not let a client's own `X-Forwarded-Host` or `Forwarded` header through
      as if it were its own. The core does not read them, but a service added later might.

    Until then, the tests stand in for the gateway: they send the Host header themselves.

## How far it scales and what it costs to replace

The design adds no new product or library. It uses PostgreSQL, Spring and Java features that are
already in the build.

| Part | How far it scales | Cost to replace |
| --- | --- | --- |
| Row-level security | Lookups by equality or range cost one more indexed comparison. Pattern, full-text, JSON and overlap matches cannot use an index under it (see "Indexes"), which limits search inside PostgreSQL | Medium: weeks. All tables follow one pattern that one test checks, so the pattern can be changed mechanically |
| A database for each hospital, routed by the core | Each core instance keeps one connection pool for each database, set so that an idle pool shrinks to nothing. As built: at most ten connections to one database from one core instance, and one more exchange with the database in each transaction, for the clearing. Estimate: hundreds of databases in a cell before a connection pooler in front of PostgreSQL, or a split of the core, is needed. To be measured (P1-28) | Low to medium: about a week. Routing is one component, and the pool library (HikariCP) is named only in the routing package |
| Shared database | Limited by its size and by PostgreSQL's single writer. Before that, a second shared database is added; the catalogue already allows many. The number of clinics in each is set by measurement | Low: moving a tenant is a copy of rows |
| Catalogue | A few rows for each tenant, read into memory | Low: days |
| Scoped value | No practical limit | Low: days to move to another way of carrying the tenant |
| Rights withdrawn on the server itself (large objects, R2) | Done once for each PostgreSQL server, in `template1`, by a superuser. Decided by the owner on 1 December 2026: the rule stays, and the hosting chosen in P1-29 must allow this. A managed PostgreSQL service that cannot withdraw these rights is not used for tenant databases; PostgreSQL then runs on the cloud's own machines under our control. Until a server is set up this way, the core refuses to serve its databases (R6), so a wrong choice stops service instead of exposing data | Low: the rule can be dropped knowingly, leaving large objects to code review |

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| One shared database for everyone | Cheapest, but one barrier for hospitals too, and no restore or key for a single hospital |
| A database for every tenant, clinics included | Strongest, but as a rule for everyone it means hundreds of small databases to pay for and run. Offered as a setup choice instead |
| A PostgreSQL schema for each tenant | Every migration runs once for each schema inside one database, and switching schema by setting is easier to get wrong than a policy that the database checks on every row |
| Filtering by tenant in application code only | One forgotten filter is a leak, and nothing in the database stops it |
| The tenant in a request header | A client can set it |
| One core for each hospital | Removes limit 4, at the cost of running a core for each customer. Kept possible |

## Tests that prove it

**Structure test.** After the migrations run, it reads the database's own list of tables,
partitions, keys, constraints, indexes, policies, views, functions, sequences and grants. It fails
on what those lists show to break rules T1 to T10, R1 to R5 or the "Not allowed" list, triggers
and role settings included. A new table cannot merge without isolation. It cannot see what happens
while the core runs (see [Not allowed](#not-allowed)), nor a change made by hand in production
before the next migration (known limits 9 and 10). Planted bad objects prove the test can fail, as the scanner checks
already do. It is `TenantDatabaseStructureIT`; its rules are in `TenantDatabaseStructure`, which the
migration step also runs against each database it migrates, and the exceptions it accepts, each
with a reason, are in `TenantDatabaseExceptions`. `TablePatternIT` shows
the pattern at work on the real tables, with two synthetic clinics in one database.

**Isolation tests**, against a shared database with two synthetic tenants and a dedicated database
with a third, always as the core's own role. Each line of the list is tested where its barrier is.
Step 9 then tries each one that a request can reach again from the web address inwards.

| What is tested | Where the barrier is | From the web address inwards |
| --- | --- | --- |
| Each line of the two tables under [Tried on PostgreSQL 18.7](#tried-on-postgresql-187) | `TablePatternIT` for what holds, `WhatLeaksWhenARuleIsBrokenIT` for what leaks | For what a request can try: SQL of the test's choosing, run as each tenant through its address against the others. The leaks need a broken database, so they are shown in a scratch one only |
| No tenant bound: no connection | `RoutingIT`, `OrganisationIT` | Before sign-in, and in work that no request started |
| A second binding while one is in force: refused | `TenantBindingTest` | Tried inside a signed-in request |
| Work handed to another thread: no tenant, so no connection | `TenantBindingTest`, `RoutingIT` | A request hands its work to a platform thread, a virtual thread and the shared pool |
| One connection reused by two tenants in turn: the second finds nothing of the first | `RoutingIT` | One clinic leaves a session setting, an open cursor, a prepared statement and a lock; the other is given the same connection |
| Many requests at once for different tenants: each sees only its own rows | `RoutingIT`, `TenantFromAddressIT` | 120 requests for three tenants write and read, twelve at a time; the rows are then read in the databases themselves |
| A dedicated tenant deliberately routed to another's database: reads find nothing, writes are refused | `RoutingIT` | The hospital sent to the clinics' database, and a clinic listed in a database that does not hold it |
| Unknown address, a session of another tenant, suspended tenant: refused as in the table above | `TenantFromAddressIT`, `TenantFromAddressBeforeSignInIT` | Each refusal reaches no code and writes nothing, with real sessions in every state (P1-02 step 6) |
| A tenant created by the command | `CreateTenantIT` | Every tenant that is served is made by the command, one of them while the core runs |
| A role that breaks R2, R4 or R5: the core refuses the database | `DatabaseRoleCheckIT`, `RoutingIT` | A hospital behind a login with a preset tenant is answered 503 until the login is put right |

`RoutingIT` and `RoutingUnderFaultsIT` (step 5) work against a scratch catalogue, a shared database
with two synthetic clinics and a dedicated one with a synthetic hospital, through the same
`DataSource` and transaction manager that module code uses. The second adds what goes wrong around
the routing, with a proxy that makes a database stop answering. `TenantFromAddressIT` (step 7)
sends requests by hand, with the host names, headers and request lines that a gateway or an
attacker could send. `CreateTenantIT` (step 8) shows what the command writes and what each
failure leaves behind.

**From the web address inwards (step 9).** `EndToEndIsolationIT` starts the whole core over a cell
that the real migrations and the real command built. Every request goes the way a user's request
goes: to the core's own port with the customer's address as its host name, past the check at the
door, through the binding and the routing, as the core's own login, to tables that PostgreSQL
guards. Each request that is meant to get past the door carries a real session, signed in at the
tenant's own Zitadel instance through the core's own sign-in; until P1-02 step 6 sign-in was a
stand-in here ([sign-in.md](sign-in.md#the-tests-sign-in-for-real-as-built-step-6)).

- The core has no screens yet, so the test adds a few addresses of its own (`IsolationProbes`).
  Some call the organisation module as a screen will. The others stand for code that forgets the
  tenant or means harm: SQL of the test's choosing run as the bound tenant, work handed to
  another thread, and a second binding.
- The attempts with SQL read every table that has a `tenant_id` column, as the database itself
  lists them. A table that a later module adds is tried with no change to the test, and the test
  fails until each tenant holds a row in that table: an empty table would show nothing.
- After each test that writes, the databases are read as the superuser, past every barrier, to
  see what is really there.
- One test keeps [known limit](#known-limits) 3 on record: SQL of an attacker's choosing, run as
  the core, reads the other clinic of a shared database, and nobody from a dedicated one.
- Step 7 tests these on a cell of its own, and step 9 does not repeat them: headers that name
  another host or tenant on a signed-in request, and a tenant that is closed.

**Each guard was shown to be caught.** For every step, each guard that its pull request lists was
broken on purpose in the code, one at a time, to see a test fail. Step 9 did the same to the
merged code under the new tests, and its pull request lists what failed for each: the checks at
the door, the binding, the refusal of a statement outside a transaction, the clearing of
connections, the check of the core's login, the routing, the policy of each of the four tables,
the facility table's key to the tenant table, three rights that the core must not hold, and two
of the checks that name a broken rule. This shows that each
of those guards has a test that notices its loss. It does not show that every single test can
fail: most of the attempts that are refused for a right which the core's login lacks can fail
only if a migration, or the setup of the roles, grants that right. With the module's own tenant
filter removed and nothing else, no test fails: the policy still keeps the tenants apart, which
is what the second barrier is for.

**The two-tenant setup (step 9)** is what the database tests of each new module run over, so that
each module is tested with more than one customer present. `TwoTenantCell` is a throwaway cell
with two synthetic clinics in a shared database and a synthetic hospital in a dedicated one. The
real migrations build its databases, and the real command creates each tenant, so each has its web
address and a first facility.

- A module's test class carries `@WithTwoTenants` and asks Spring for the `TwoTenantCell`. The
  whole core is started over one cell that all such tests of a run share. A class with a cell and
  a core of its own took between 10 and 40 seconds for them on a developer machine, by how busy
  the machine was; the second class on the shared setup started in under a second.
- `tenants.clinicA.bound { ... }` runs code as that tenant.
- `tenants.assertSeenOnlyBy(clinic) { ... }` is the check of each kind of record, through the
  module's own lookup: its own clinic finds it, the other clinic and the hospital do not, and
  with no tenant bound the lookup is refused. The record is written as a clinic, because only the
  other clinic shares its database; the check refuses the hospital. It passes while either
  barrier holds, the module's own filter or the table's policy.
- `tenants.assertEachClinicReadsOnlyItsOwnRows(table, ...)` is the check of each table, past the
  module's filter: each clinic reads the whole table with no filter and must be shown its own
  rows only. Both clinics must hold a row first, or the check fails.
- `tenants.web(port)` sends a request to a tenant's address with a real session of that address:
  signed in at the tenant's own Zitadel instance through the core's own sign-in when first needed,
  and kept for the run, so that the core re-checks it at the instance every five minutes as it does
  for everyone (P1-02 step 6). `tenants.signedIn(port, tenant)` is a session of a test's own, to sign
  out or to age. A module's code that needs the account that signed in is reached this way;
  `bound { ... }` binds the tenant alone.
- The cell is shared, so a test gives what it writes a code or name of its own, counts no rows
  that it did not write, and never changes the cell itself, the tenants' first facilities
  included. A test that suspends a tenant, plants a fault, adds a database, deactivates or locks
  an account, or signs out a kept session builds a `TwoTenantCell` of its own, as
  `EndToEndIsolationIT` does.
- `OrganisationInTheApplicationIT` is the first module test written on it, and the one to copy.
  `TwoTenantsSetupIT` tests the setup itself: that each check fails when it should.
- The older tests of the tenancy and organisation modules keep their own cells (`ScratchCell`):
  they plant faults, or test a part without the whole core.

## Build order

Each step is one pull request with its own tests. P1-01 is done when step 9 has merged. All nine
steps are built.

| Step | What it delivers |
| --- | --- |
| 1 | The owner role, the group role and a login role in development and in the pipeline. Migrations become a separate step that runs as the owner; the core stops migrating at start and checks its own role. Development and the pipeline get a catalogue, a shared and a dedicated database |
| 2 | The table pattern: the `tenant` table in tenant databases, `outbox_event` brought under the pattern, and the structure test with its planted bad objects. The rules for new tables go into `CLAUDE.md` |
| 3 | The `tenancy` module: tenant ID, the binding and its refusal of a second one, the build rule on who may bind, and the catalogue with its own migrations |
| 4 | The migration step takes its list of databases from the catalogue, inspects each one before and after migrating it (decided on 30 November 2026), and the version check |
| 5 | Routing: a pool for each database, no tenant no connection, the tenant set at the start of each transaction, each connection cleared before another tenant uses it, the check of each database (R6), and health from the catalogue |
| 6 | The facility and department tables, their lookup for other modules, and their change events |
| 7 | Finding the tenant from the address, the refusals, and the place where sign-in plugs in |
| 8 | The command that creates a tenant with its setup choices, and synthetic tenants for development: two clinics in a shared database and one hospital in a dedicated one |
| 9 | The full isolation tests from end to end, and the two-tenant setup that other modules reuse |

## Not part of P1-01

- Sign-in (P1-02), and permissions inside a tenant (P1-04).
- Moving a tenant between databases or servers, joining or splitting tenants, and deleting a
  tenant that leaves.
- Keys held by the customer, and one core for each hospital.
- Setup screens (P6-10), and switching modules on for each customer.
- Rooms, beds and working hours (P2-06 and phase 4).
