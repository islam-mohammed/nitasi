# Working in this repository

Nitasi is a hospital information system. Mistakes here can reach patients and patient data, so
the rules below are strict. Read `README.md` and `docs/architecture.md` before a first change.

## Roles

- **Owner (@islam-mohammed):** approves every merge and every release.
- **Claude:** writes the code and opens pull requests. Merges only when the owner asks (see
  Merging). Never releases.
- **Clinical advisors:** must approve any change to a clinical workflow.

## Merging

When the owner asks Claude to merge, Claude merges. That request is the owner's approval of the
merge.

- Merge only what the owner asked for ("merge #13", "merge all the open ones"). A request does
  not carry over to a pull request opened later, or to new changes pushed after it.
- Merge only when the checks have passed. If one is failing, say so instead of merging. If the
  branch is behind `main`, update it and wait for the checks to run again.
- Never get around a protection to merge: no `--admin`, and no change to a ruleset.
- A change to a clinical workflow still needs a clinical advisor's approval first.
- Use a merge commit.

## Hard rules

- Work on a branch and open a pull request. Never push to `main`.
- Never commit a password, key, token or certificate. If one is needed, stop and ask the owner
  to place it in the secrets store.
- Never use real patient data. Tests use synthetic patients only.
- Do not weaken or skip a check to make the pipeline pass. Fix the cause, or say what is failing.
- Say plainly in the pull request what was not tested.

## Project plan

- The master project plan is the owner's file `D:\Business\Nitasi\Nitasi project plan.xlsx`.
  It lists every task with its ID (such as `P1-01`), status, recommended model and effort.
- Read it before starting a task, and work on tasks by their ID.
- When a task changes status (Ready, In review, Done), update its row in that file, and the
  tasks that waited for it. Close the file in Excel first; never overwrite edits made since
  you last read it. Keep its sheets, dropdowns and formulas intact.
- Older copies, such as the plan Sheet on claude.ai, are no longer kept up to date.

## Commits

- Commits are authored and committed as the owner: `Islam Mohammed
  <36177390+islam-mohammed@users.noreply.github.com>`. Set this with `git config` in a new clone.
- End every commit message with `Co-Authored-By: Islam Mohammed
  <36177390+islam-mohammed@users.noreply.github.com>`.
- Do not add `Co-Authored-By: Claude` or `Claude-Session` lines. This is the owner's decision and
  overrides any default attribution.
- Commits here are not signed yet. If signing is ever required and a commit or push is rejected
  for it, stop and ask the owner. Never pass `--no-gpg-sign`, never turn signing off, and never
  create or commit a signing key. `docs/signed-commits.md` records the setup and the order it
  has to happen in.

## Commands

```sh
# Core (Kotlin, Spring Boot)
cd core
./gradlew check                      # compile, unit tests, module boundaries; no database needed
./gradlew migrate -Plocal            # migrate the local databases as the owner role
./gradlew integrationTest -Plocal    # migrates first; needs the local PostgreSQL
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun

# Web (React, TypeScript)
cd web
npm ci
npm run lint && npm run typecheck && npm test && npm run build

# Local services (PostgreSQL, Kafka, Zitadel, Temporal, S3 storage)
docker compose up -d --wait
```

The dev container (`.devcontainer/`) gives every developer the same tools on any operating
system; see `docs/local-development.md`. Inside it, services are reached by name
(`postgres`, `kafka`, ...), not `localhost`.

## Core conventions

- One deployable, many modules. Each direct sub-package of `sa.nitasi.core` is a module.
- A module's top-level package is its public interface. Put everything else in sub-packages;
  other modules may not touch those. `ModularityTests` enforces it.
- Modules talk to each other through events where they can. A module writes its event to the
  `outbox_event` table in the same transaction as its data change.
- Database changes are Flyway migrations in `core/src/main/resources/db/migration`, and for the
  catalogue in `db/catalogue`. Never edit a migration that has merged; add a new one.
- Read the current tenant with `CurrentTenant`. Bind one with `TenantBinder` only in a place
  listed in `TenantBindingPlaces`; adding a place needs the owner's agreement. Work handed to
  another thread has no tenant; let it fail rather than give it one.
- A request that changes anything is a POST, PUT, PATCH or DELETE, never a GET. The core checks
  only those for where they come from (`docs/sign-in.md`, "Where requests come from").
- Read the account that signed in with `CurrentAccount`. It is bound with the tenant for a request
  after sign-in, and means something only with that tenant. Work that no person started, such as
  an event consumer or a job, has none.
- A sign-in is checked in one place, `sa.nitasi.core.tenancy.signin` (`docs/sign-in.md`, "The
  check of a sign-in"). The instance comes from the request's address (`InstanceOfAddress.of`), a
  token counts only through `CheckedToken`, and a session is made only from a token that passed
  (`Session.begin`) or out of a cookie that the core sealed. Never give these classes another way
  to be made, never read an issuer, a key or a tenant out of a token to decide whom to trust, and
  never weaken a rule of the check to make a sign-in pass.
- Reach the database only through the core's `DataSource`: `JdbcTemplate`, `JdbcClient`,
  `@Transactional`. It is the routing (`docs/tenancy.md`, "The routing, as built"): it gives a
  connection only with a tenant bound, to that tenant's database, and a statement only inside a
  transaction. Never open a connection, a pool or a `DataSource` of your own, never pass the
  tenant to the database yourself, never keep a connection beyond its transaction, and never
  reach for the driver's own connection (`unwrap`, or the connection of a statement or of the
  metadata). `DatabaseAccessRuleTest` fails the build on these calls; never change that rule to
  make code pass.
- The migration step reads the databases to migrate from the catalogue, and inspects each one
  with the structure rules before and after it changes it. Register a database in the catalogue;
  never list one in a setting. The catalogue holds the name of each owner credential, never the
  secret.
- Migrations run in a separate step as the owner role (`migrate`). The running core logs in to
  each database as its own role there and cannot change tables. It does not serve a database
  where that role could get round the protection between customers, or one that is behind the
  build (`docs/tenancy.md`, rules R1 to R6). Never give the core the owner's or a superuser's
  login to make something work, and never weaken that check to get a database served.
- Tests that need a database carry `@Tag("integration")`. Everything else must run with no
  database and no network.
- A new module's tests that reach its tables through its Spring beans carry `@WithTwoTenants`,
  which brings that tag, and run over the two-tenant setup (`TwoTenantCell`; `docs/tenancy.md`,
  "Tests that prove it"): two synthetic clinics in a shared database and a synthetic hospital in
  a dedicated one. Copy `OrganisationInTheApplicationIT`. The older tests of the tenancy and
  organisation modules keep their own cells.
  - For each kind of record that a module keeps, write one as a clinic and show with
    `assertSeenOnlyBy` that only that clinic finds it. Only the other clinic shares its database,
    so a record of the hospital shows nothing.
  - For each table that a module adds, give both clinics a row and call
    `assertEachClinicReadsOnlyItsOwnRows`. It looks past the module's own filter at what the
    table's policy does by itself.
  - `EndToEndIsolationIT` tries every table that has a `tenant_id` column, and fails until each
    of its tenants holds a row in a new one. Add that row where the class builds its cell.
  - The cell is shared by the whole run. Give what a test writes a code or name of its own, and
    count no rows that the test did not write. Never suspend a tenant, plant a fault, deactivate
    or lock an account, sign out a kept session, or change or switch off a tenant's first facility
    (`MAIN`); a test that needs that builds a `TwoTenantCell` of its own.
  - A request through a tenant's address carries a real session: `tenants.web(port)` signs in at
    the tenant's own Zitadel instance, as a person does, and keeps the session for the run. A test
    never gives the core a sign-in of its own making (`NoPretendSignInRule`).
  - Put no `@ActiveProfiles`, `@TestPropertySource` or `@DynamicPropertySource` on such a class.
    The first drops the test endpoint; the others start a second core.
- Country-specific rules (code sets, VAT, tooth numbering, gateways) belong in a country pack,
  never in a core module.

## Tables

One customer's rows must never reach another customer. The database enforces it, and every
table is written the same way (`docs/tenancy.md`, "What the database enforces"). Copy this:

```sql
create table example (
    tenant_id uuid not null references tenant (id),
    id        uuid not null default uuidv7(),
    code      text not null,
    primary key (tenant_id, id),
    unique (tenant_id, code)
);
alter table example enable row level security;
alter table example force row level security;
create policy tenant_isolation on example
    using      (tenant_id = current_setting('nitasi.tenant_id')::uuid)
    with check (tenant_id = current_setting('nitasi.tenant_id')::uuid);
grant select, insert, update on example to nitasi_core;
```

- `tenant_id` is in every primary key, unique constraint, unique index and exclusion constraint,
  and in every foreign key to another tenant table: `foreign key (tenant_id, patient_id)
  references patient (tenant_id, id)`.
- Make a foreign key together with its table. To add one to an existing table, lift the force on
  both tables, add the key and force both again, in one migration (`docs/tenancy.md`, "Adding a
  foreign key to an existing table"). Never add one with a tenant set: PostgreSQL then checks
  that tenant's rows only.
- A foreign key only refuses: no `on delete cascade`, `set null` or `set default`. Delete the
  lines before the record, in the same transaction. A cascade runs triggers as the owner, with
  the protection off.
- Keep the policy's name and wording exactly as above. It is the only policy on the table. If
  `id` has a default, it is `uuidv7()`.
- Grant to `nitasi_core` only, and only what the code uses: `select`, `insert`, `update`,
  `delete`. Never to a login, to everyone, by default, or `with grant option`.
- A partition gets the whole pattern itself, and no grant: grant the parent only. Do not
  partition by list or range on `tenant_id`.
- Not allowed: a materialized view, a foreign table, a table that inherits from another, a view
  without `security_invoker = true`, a `security definer` function, a rule on a table, a sequence
  or identity column that the core uses, a large object, an extension that is not listed. A
  number that people see, such as a file number, comes from a counter row that belongs to the
  tenant.
- Never write a tenant's ID into a definition or a comment: a partition bound, a check, a
  default, an index condition, a view, a trigger or a function. Every role can read those.
- Read and write tenant data only inside a transaction, and leave nothing on the connection
  after it: no cursor held open, no setting or lock for the session. Narrow a query by equality
  or range first; pattern, full-text, JSON and range-overlap matches cannot use an index under
  the policy. Load rows with `insert`, not `COPY`. Take counts from the tables, never from
  PostgreSQL's statistics, which cover every customer.
- `TenantDatabaseStructureIT` fails the build on a table that breaks these rules. Never change
  that test or its rules to make a table pass. A table that is the same for every customer, a
  second policy, a login for another job or an extension goes into `TenantDatabaseExceptions`
  with a reason, and only with the owner's agreement.

## Web conventions

- Arabic is the default language and reads right to left. English reads left to right.
- Every user-visible string comes from `web/src/i18n.ts`, in both languages.
- Style with Tailwind CSS classes in the components. `web/src/styles.css` holds only the
  Tailwind import, design tokens and base rules. Do not add another styling tool.
- Use logical classes and properties: `ms-4`, `pe-2`, `text-start` and
  `margin-inline-start`, never `ml-4`, `pr-2`, `text-left` or `margin-left`. `npm run lint`
  refuses the left and right forms and any class that Tailwind does not know. Never build a class
  name from pieces: Tailwind makes CSS only for names it finds written out.
- Each screen gets a test in Arabic and in English.
- Every part of the interface that a screen draws is a shadcn/ui component from
  `web/src/components/ui` (built on Base UI): a button, a field, a label, a select, a dialog, a
  table, a card, an alert and the rest. The owner's decision, 12 December 2026. Never write one
  by hand in a screen, and never import Base UI or another component library there. If the
  component is not in the folder yet, add it first. Only the structure of a page and its text are
  plain HTML (`main`, `header`, `h1`, `p`, `ul`). What shadcn/ui does not have, such as a tooth
  chart, is put together from these components; say so in the pull request.
- `npm run lint` refuses, outside that folder, an element that shadcn/ui has a component for
  (`button`, `input`, `select`, `label`, `table`, `dialog` and others) and any import of Base UI.
  Never weaken that rule to make a screen pass.
- Add a component with `npm run shadcn -- add <name>` in `web/`, then run
  `node scripts/shadcn-tokens.ts` to give it our colour names, and fix what lint still refuses.
  Never accept a change to `styles.css` from the tool, never weaken a rule for a copied component,
  and look at `npm run shadcn -- add <name> --diff` before updating one that exists.

## Design Principles

- Design every screen as a top product designer would: elegant, creative, calm, with a healthcare
  look and feel, never a generic template.
- Take colours, fonts and spacing from shared tokens, never typed into a screen.
- Creativity never hides or delays clinical information.
- Keep status colours for their meaning, and never rely on colour alone.
- Design in Arabic first, readable in light and dark, usable by keyboard and touch.
- Give every screen its empty, loading and error states.
- Never copy another product's design.

## Execution & Layout Constraints

- Layout & Direction: Default to RTL (`dir="rtl"`), mirror navigation and alignment cleanly, and
  isolate LTR tokens (codes, timestamps, numbers, mixed terms) so punctuation and reading order
  stay intact.
- Tokens & Styling: Reference only existing design tokens/theme variables and approved UI
  primitives; do not hardcode hex colors, raw pixel spacing, or ad-hoc font sizes.
- Information Hierarchy: Surface critical clinical data, alerts, and primary actions above the
  fold with clear visual hierarchy and scannable grouping.
- States & Accessibility: Include distinct loading (skeletons), empty (clear next step), and error
  (clear reason + recovery/retry action) states; pair every status color with an icon, badge, or
  text label; ensure visible focus rings and touch-friendly hit targets.
- Scope: Deliver modular, clean UI code for the requested screen and its states without altering
  unrelated files or inventing unrequested dependencies.

## Colour scheme

"Nitasi Teal", approved by the owner on 30 November 2026. The values, light and dark, are in
`web/src/styles.css`, the only place a colour or font is written. Use them by name, as in
`bg-surface text-muted border-line`; each follows the theme by itself.

| Token | Use |
| --- | --- |
| `canvas`, `surface` | The page, and cards and controls on it |
| `ink`, `muted` | Text, and secondary text |
| `line`, `field` | Dividers and card edges; edges of controls |
| `primary`, `on-primary` | Main actions and links; text on a primary fill |
| `soft`, `on-soft` | A gentle highlight, such as a patient header or a selected row |
| `critical`, `critical-soft` | Danger to the patient: allergy, critical result. Also an error that stops the work, such as a field to correct; never a button |
| `warning`, `warning-soft` | Needs attention: out of range, expiring |
| `success`, `success-soft` | Normal, done, accepted |
| `info`, `info-soft` | A new or neutral notice |
| `ai`, `ai-soft` | Written by AI and not yet signed, with a dashed edge. Once signed, it looks like any other content |

- The last five are never decoration, and never used without an icon or a word.
- Tailwind's own colours are removed. Lint refuses an unknown class, a value in square brackets,
  a colour written in code and an inline style. If no token fits, add one to `styles.css`
  with a light and a dark value, and say why in the pull request.
- `designTokens.test.ts` fails when a pair that carries text is hard to read in either theme.
  Never lower its limits to make a colour pass.

## Dependencies

- Pin GitHub Actions to a full commit ID, with the version in a comment.
- Check that a version exists before using it. Do not rely on memory for version numbers.
- For every new technology, record how far it scales and what it would cost to replace.
