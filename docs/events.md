# Events: the outbox relay

**Status: design, 14 December 2026. Task P1-07. Built in steps 2 to 4; each section says what was
built where it differs or adds.**
Reviewed by the system architect on 14 December 2026, and changed for what the review found. The
owner decided the open points the same day ([Decisions of the owner](#decisions-of-the-owner)).
Built in four steps ([Build order](#build-order)).

Every change that a module makes is announced to the rest of the system as an event: a facility
added, an order placed, a result signed. Charge capture, the integration hub for NPHIES and ZATCA,
automation and the AI gateway all act on these announcements. The relay carries them out of each
customer's database to Kafka, the event log that the rest of the system reads. It must lose none,
keep the events of one record in the order they happened, and never let one customer's events
pass as another's.

## Terms

| Term | Meaning |
| --- | --- |
| Event | One row of `outbox_event`: what happened to one record, written by a module in the same transaction as the change itself |
| Record | What an event is about, such as one facility: its kind (`aggregate_type`, such as `Facility`) and its ID (`aggregate_id`) |
| Outbox | The table `outbox_event` in each tenant database. Under the table pattern, like every tenant table ([tenancy.md](tenancy.md)) |
| Relay | The code in the core that reads each tenant's outbox and publishes its events to Kafka |
| Job | Work that no person started, done once for each tenant in turn, such as the relay. Declared by a module, run by the runner in `tenancy` |
| Topic, partition | Kafka keeps events in topics, each split into partitions. Inside one partition Kafka keeps the order in which events arrived |
| Key | A label on each event in Kafka. Events with the same key go to the same partition, so they stay in order |
| Consumer | Code that reads events from Kafka and acts on them. None exists yet (P1-15) |
| Duplicate | The same event (the same ID) delivered more than once |

## What it promises

1. **No event is lost.** Every event that a module commits reaches Kafka, however long Kafka or
   the customer's database is down. It stays in the outbox until Kafka has confirmed it, and the
   database refuses to delete it before then.
2. **Order for each record.** The events of one record reach Kafka in the order they were
   written, and a consumer reads them in that order. A duplicate may come later; the first copy of
   each event comes in order.
3. **No crossing.** An event is read and published only while its own tenant is bound, and it
   carries that tenant. The database refuses to show the relay any other tenant's rows.
4. **Duplicates can happen.** An event may reach Kafka twice, for example when the core stops
   between Kafka's confirmation and the database's. Every consumer must cope (see
   [What a consumer must do](#what-a-consumer-must-do)).

Not promised: an order between different records, exactly-once delivery, or a fixed delay. An
event normally reaches Kafka within about a second.

## The design in brief

1. The relay is a new module, `events` (`sa.nitasi.core.events`), with the relay itself inside it
   in `events.relay`.
2. A runner in the `tenancy` module runs the jobs that modules declare. On a schedule of its own for
   each tenant database, it takes the tenants that the catalogue lists as active there and runs the
   job's work once for each, in a transaction of its own with that tenant bound. It is the place
   `SCHEDULED_JOB_RUNNER` that the design already names
   ([tenancy.md](tenancy.md#carrying-the-tenant-inside-the-core)). No module can ask it to run
   anything; a build rule lists every job. The relay is the first job.
3. In each tenant's turn the relay locks that tenant's oldest unpublished events, up to 100, sends
   them to Kafka in waves, marks each event as published once Kafka has confirmed it, and the
   runner commits. Kafka is never asked to hold an event that the database has not committed, and
   the database never marks an event that Kafka has not confirmed.
4. Each kind of record has its own topic (`nitasi.facility`). The key is the tenant and the
   record's ID, so one record's events share a partition.
5. Published events are kept for 7 days and then deleted by the relay. The database refuses to
   delete an event that is not published.

## Where the relay lives

**A module of its own, `events`.** The plan already treats events as a module (P1-07, P1-08), and
the event catalogue, its contract tests (P1-08) and the subscriptions that consumers use (P1-15)
will belong to it. Its top-level package is its public interface and holds nothing yet; the relay
is in `events.relay`, which no other module can reach. `ModularityTests` lists the new module.

**The runner lives in `tenancy`,** because only `tenancy` can read the catalogue and because the
place that binds a tenant is the protection itself. A module declares a job by implementing
`TenantJob`, public in `sa.nitasi.core.tenancy`; the runner is in `tenancy.jobs`. The place where a
consumer binds the tenant of an event (`EVENT_CONSUMER`, P1-15) belongs in `tenancy` too, so that
`events` never binds one.

Not inside `organisation`, which only writes events, and not inside `tenancy.routing`, which hands
out connections and should not also decide what runs.

## How it reaches each customer's rows

Work that no request started has no tenant, so it gets no connection (barrier 3). The relay must
read every tenant's outbox, so something has to bind each tenant in turn. There are three ways.
The owner chose A on 14 December 2026 ([Decisions of the owner](#decisions-of-the-owner)).

| | How | What it risks |
| --- | --- | --- |
| **A. A runner in `tenancy` that runs declared jobs (chosen)** | A new place that binds a tenant, of the kind the design already names (`SCHEDULED_JOB_RUNNER`). Modules declare jobs; the runner schedules and calls them. It takes the tenants from the catalogue, never from a job, and binds each one for one transaction. A build rule lists every job with its reason | A fault in the runner could bind the wrong tenant for one transaction of a job (known limit 2 of [tenancy.md](tenancy.md#known-limits)). A job is one object for every tenant, so what it keeps in memory between turns could carry one tenant's data into another's turn; each listed job is reviewed for that |
| B. The relay binds by itself | The relay class is the place, and `tenancy` gives it the list of active tenants | The same risk as A, and every later job needs a place of its own, each reviewed. The list of tenants is open to module code |
| C. A role for the relay that reads every tenant | A login in each database with a second policy on `outbox_event` (an exception under rule T7), and a connection that bypasses the routing | No binding, but a role that crosses tenants on purpose (known limit 5), a new login and secret per database, exceptions in `TenantDatabaseExceptions` and the database access rule, and the tenant of each event comes from a column read across tenants instead of from a binding. A fault in the relay could publish one clinic's event under another's name |

A keeps the relay behind the same barriers as every module: the routing gives it the database of
the bound tenant only, and row-level security shows it that tenant's rows only. It adds one
reviewed place, and no later job adds another; each later job adds a line to the list of jobs.

### The runner, as designed

- **Jobs are declared, never called.** A module declares a job as a Spring bean that implements
  `TenantJob`. The runner finds the jobs when the core starts and runs them. There is no way for
  module code to ask the runner for a round, so no request and no other thread can use it to reach
  other tenants. A build rule (`TenantJobsRuleTest`) names every class in the core that implements
  `TenantJob` and is not in the list of jobs (`TenantJobs`), which gives each with its reason, as
  `TenantBindingPlaces` lists the places that bind.
- **A schedule of its own for each database.** For each job, the runner keeps one schedule for each
  tenant database that has active tenants, and starts one for a database that gets its first. A
  round takes the active tenants of one database; after each round the job says how long that
  database pauses before its next, never less than 20 ms. A database that is slow, or stops
  answering, delays its own rounds and nobody else's.
- **Tenants come from the catalogue,** from the core's latest reading, read again for each round,
  and only those listed as active. A job names no tenant and cannot choose one.
- **One transaction for each turn,** with the tenant bound for that transaction only. The binding
  ends with the transaction, whether the work returns or fails. Each turn runs on a thread started
  for it, so nothing a turn leaves in a thread-local, such as a logging context, reaches the next
  tenant's turn.
- **What a job is told.** Before each round of a database, with no tenant bound, the job may prepare
  (`beforeRound`). After a turn it is asked whether the tenant has more to do (`hasMore`), and
  whether the turn met something that the rest of the round would meet too, such as Kafka not
  answering (`endsRound`). After the round it is told what happened in each turn and says how long
  to pause (`afterRound`). Inside a turn it reads the tenant with `CurrentTenant`, as module code of
  a request does. Rounds of different databases run side by side, so a job is called from several
  threads at once.
- **Every copy of the core runs every job, for every tenant, at the same time.** A job must keep two
  copies from doing the same work twice where that matters; the relay does it with row locks.
- **Tenants of one database one after another,** so a job holds at most one connection to each
  database from each copy of the core, out of the ten that the routing allows. They are taken in a
  new random order each round, so that two copies of the core rarely start on the same tenant.
- **A busy tenant gets more turns.** When a job says that a tenant has more to do, the runner gives
  it another turn, a new transaction each time, for up to half a second, then goes on to the next
  tenant of that database. A tenant with a backlog drains without the job polling every other
  tenant each time.
- **A database that cannot be reached** leaves the rest of its tenants for that round, so that each
  does not wait for the connection to time out. A turn that ends the round (`endsRound`) leaves the
  rest of that database's tenants for its next round.
- **A failure stays with its tenant.** Whatever one tenant's turn throws, an error included, rolls
  back that turn's transaction only; the job is told, and does its own logging, because it knows
  what is expected. Whatever a job throws before or after a round, or when asked about a turn, is
  logged and the rounds go on: a job whose rounds had stopped would never run again.
- **Stopping.** When the core stops, the runner starts no more rounds or turns and waits up to 10
  seconds for the turns under way, inside the platform's 30 seconds of grace. Spring stops it before
  the routing closes its pools and before the relay's producer is closed. A turn cut short commits
  nothing it had not marked, and those events are sent again by the next copy: duplicates, by
  design, never a loss.

The build rule (`TenantBindingRuleTest`) then lists the runner as the third place in the core, with
its reason. The relay itself never uses `TenantBinder`.

**As built (step 2).** A job implements `TenantJob` (`sa.nitasi.core.tenancy`): `forTenant` is the
turn; `hasMore` asks for another turn and `endsRound` ends the round; `beforeRound` and
`afterRound` come before and after each round of a database, and `afterRound` returns that
database's pause. What each turn ended as is a `TenantTurn`: done, not served, failed or skipped.
The runner is `TenantJobRunner` in `tenancy.jobs`, listed in `TenantBindingPlaces` as
`SCHEDULED_JOB_RUNNER`. It finds the jobs among the core's beans when it starts, and none is
required. For each job a watcher looks at the catalogue once a second and starts a schedule, a
virtual thread, for each database with active tenants that has none; a schedule ends when its
database has no active tenant left.

The tenants of every round come from the catalogue that the core reads, and a build rule in
`TenantJobRunnerTest`, which reads the compiled core, holds each way round it:

- outside the tests, no class but `JobsConfiguration` names the runner's class at all: no other
  code makes a runner, by its constructor, a factory or a lambda, or hands the class to Spring to
  make one (`registerBean`, `createBean`); `JobsConfiguration` makes it from the routing's own
  catalogue, and no code names `JobsConfiguration` itself, so none calls its bean method, makes it,
  or brings it into a Spring context of its own (`@Import`) for a second runner: Spring finds it by
  scanning; the runner is final, so no subclass can take its place, and its catalogue is a private,
  final field;
- a round reads its database's active tenants from that catalogue itself, and no method that code
  outside the runner may call takes a tenant or a collection of anything.

The tests run a round of each database by hand (`roundOfEachDatabase`), with a runner of their own.
The runner refuses it once it has started its schedules, so a job never has two rounds of one
database at once; and since in the core only Spring makes a runner, and starts it at once, no code
there can call it.

What the rule cannot see is a runner made from a class or package name written as a string, rather
than from the class: by reflection, as a Spring bean defined by that name, or by a Spring scan of the
package `sa.nitasi.core.tenancy.jobs` given as a string. It is a known limit of this binding
place. The module rule (`ModularityTests`) keeps other modules from naming `tenancy.jobs` in their
code, but a string can name it from anywhere in the core, so review of every change is the defence,
as for what the rule of the places that bind cannot see ([tenancy.md](tenancy.md#carrying-the-tenant-inside-the-core)).

The list of jobs is `TenantJobs`, empty until the relay (step 4), and `TenantJobsRuleTest` names
any class in the core that implements `TenantJob` and is not listed, proven on planted jobs written
as a class, an object, an object inside a function and a subclass. `TenantJobRunnerTest` shows the
rules of the runner without a database, the schedules included; `TenantJobRunnerIT` shows a turn's
binding, transaction and rows over a scratch cell, a database that cannot be reached, and one that
stops answering while the others go on.

## One tenant's turn

Inside the transaction that the runner opened, with the tenant bound:

1. Limits for this transaction only: each statement 30 seconds, and the database closes the
   session if the transaction sits idle for 60 seconds. Set for the transaction, they end with it,
   leave nothing on the connection, and bind the relay alone, not every module that shares the
   core's login.
2. Lock the oldest unpublished events, leaving out the kinds and the records that Kafka refused in
   the last minute ([When Kafka refuses an event](#when-kafka-refuses-an-event)):

   ```sql
   select id, aggregate_type, aggregate_id, event_type, payload::text, occurred_at
     from outbox_event
    where tenant_id = :tenant and published_at is null
    order by id
    limit 100
      for update nowait
   ```

   If another copy of the core holds them, PostgreSQL refuses at once (`nowait`), and this copy
   leaves the tenant for the next round. Writers are not held up: they only insert new rows.
3. Check that every row belongs to the bound tenant. The policy already ensures it; the check makes
   a broken policy stop the relay instead of publishing.
4. If clearing is due, clear old published events, whether events are waiting or not (see
   [Marking and clearing](#marking-and-clearing)). It comes before anything is sent, so that a
   clearing that fails rolls back no mark of an event that Kafka has confirmed.
5. Send them to Kafka in waves (see [Order](#order)). After each wave, mark the events that Kafka
   confirmed: `update outbox_event set published_at = now() where tenant_id = :tenant and id in
   (:confirmed)`. Marking as it goes also keeps the transaction from sitting idle while Kafka is
   slow. No wave starts after 20 seconds; what is left waits for the next turn. A wave has a limit
   of its own: none of its sends starts after the send timeout (10 seconds) from its first, its
   answers are waited for two seconds more, and if some went unanswered the cluster is asked, for at
   most seven ([When Kafka is down](#when-kafka-is-down)). The rest of a wave that runs out of time
   waits for the next turn.
6. The runner commits. If the commit fails, the events stay unpublished and are sent again: a
   duplicate, never a loss.

If the batch was full and every event was confirmed, the turn tells the runner that the tenant has
more to do.

So a turn holds its events' rows locked for about 47 seconds at most while Kafka is slow: the last
wave starts by 20 seconds, and takes about 27 at most, as a send that starts just before the
wave's limit can still wait the whole send timeout to learn where its topic is or for room in the
producer, and the cluster may then be asked for seven. That is still under the 60 seconds that
the transaction may sit idle, since each wave ends with a statement. The locks hold up nobody who
writes an event, as writers only insert; they hold up a migration that changes the table (known
limit 10).

## Topic, key and what an event looks like in Kafka

| Part | Value | Why |
| --- | --- | --- |
| Topic | `nitasi.` and the kind of record in lower case, a hyphen between words: `Facility` gives `nitasi.facility`, `LabOrder` gives `nitasi.lab-order` | A consumer subscribes to the kinds it needs, and a topic can have its own retention and its own readers |
| Key | `<tenant ID>:<record ID>` | The same record always has the same key, so its events share a partition and keep their order. The tenant is part of it so that two tenants' records never share a key, even if a module uses codes as record IDs |
| Value | The payload as the module wrote it, JSON in UTF-8 | Its shape and version are P1-08's |
| Headers | [CloudEvents 1.0](https://github.com/cloudevents/spec/blob/v1.0.2/cloudevents/bindings/kafka-protocol-binding.md), binary mode: `ce_specversion` `1.0`, `ce_id` the event's ID, `ce_source` `/nitasi/core`, `ce_type` the event type (`FacilityAdded`), `ce_subject` the record's ID, `ce_time` when it happened, `content-type` `application/json`, and two of our own: `ce_nitasitenant` the tenant, `ce_nitasiaggregate` the kind of record | An open standard, so that any consumer and any tool reads the envelope without our code. The tenant comes from the binding, never from the row, and travels with every event, where a consumer binds it from (the place `EVENT_CONSUMER`) |

- **Left to P1-08.** The rule that makes a topic's name is one function, which the event catalogue
  may replace with the names it lists. `ce_type` may still gain a prefix in reverse-domain form,
  as CloudEvents recommends, and `ce_dataschema` comes with the schemas, before P1-15.
- **Only the core writes `nitasi.*` topics.** A consumer binds the tenant from `ce_nitasitenant`, so
  whoever may write these topics chooses the tenant a consumer acts for. The core's relay is the
  only writer; the integration hub and the other services publish under prefixes of their own
  (P1-30 sets the Kafka principals and their rights).
- **Topics are made by the platform, not by the core** (P1-29), before the release that brings a new
  kind, with the settings under [Kafka's settings](#kafkas-settings). The local Kafka makes a topic
  when it is first used.
- **The number of partitions of a topic never changes once it is used.** Kafka would then send a
  key to another partition, and a record's events could be read out of order across the change.
  A topic that needs more is replaced, not widened.

## Order

Three things together keep a record's events in order:

1. **The writer.** The event is written in the same transaction as the change to the record's row.
   Two changes to one record then take turns at that row's lock, and the later one's event is
   written later. Its ID, a version 7 UUID that PostgreSQL makes when the row is written, is
   then the higher one. The relay reads in ID order. It does not read in `occurred_at` order: that
   is when the transaction started, and a transaction that started first can commit second. The
   organisation module already writes its events this way. A module whose event is not about a
   row it changes must lock the record's row first. Nothing checks this rule yet; see known limit 1.
2. **One copy at a time for each tenant.** The `nowait` lock lets only one copy of the core publish
   a tenant's events at once, and it holds them until Kafka has confirmed and the database has
   committed. The next copy starts after that commit, from the first event still unpublished.
   `skip locked` would let a second copy publish later events of the same record first.
3. **Waves.** The relay sends the first unpublished event of each record in the batch together, waits
   for Kafka to confirm all of them, then sends the second of each, and so on. The next event of a
   record is sent only when the one before it is confirmed. If one is refused, the rest of that
   record's events stay for later, and other records go on. Sending everything at once would be
   faster, but a refused event could then be overtaken by the next one of the same record, which
   Kafka would keep. Most batches hold one event for each record, so they take one wave.

However the producer retries, a send expires, or a copy that timed out lands late, the first copy of
each event in a partition comes after the first copy of the event before it.

## What a consumer must do

Built in P1-15; the rules start here.

- **Skip an event already handled.** Keep the IDs of the events handled, for each tenant, in a table
  under the table pattern, and write the ID in the same transaction as the work the event caused.
  An event whose ID is there is skipped. Keep the IDs at least as long as Kafka keeps events (30
  days), because a consumer that is reset to an earlier point reads them all again.
- **A duplicate can arrive at any later point.** After a failure the relay sends again from the first
  event that is not marked, so a record's events can arrive as `e1 e2 e1 e2 e3`; a send that timed
  out and landed later gives `e1 e2 e3 e2`. Skipping the ones already handled leaves `e1 e2 e3`
  either way. A consumer that applies each event as it comes, without skipping, would go back to an
  older state.
- **Bind the tenant from the envelope** (`ce_nitasitenant`), at the place `EVENT_CONSUMER`, and
  never from the payload.
- **Read within Kafka's retention.** A consumer that is stopped longer than its topic keeps events
  loses the ones that expired. The platform alerts on a consumer that falls behind (P1-29, P1-34).

P1-08 should consider a sequence number for each record, kept on the record's row and raised under
its lock. It would take the lock that rule 1 of [Order](#order) asks for, take the clock out of the
order, and let a consumer skip duplicates by record instead of keeping every event's ID.

## When Kafka is down

- **A send that goes unanswered** within 10 seconds makes the relay ask the cluster itself for its
  topics, for at most five seconds. If the topic is not there, only that kind is refused
  ([below](#when-kafka-refuses-an-event)). If Kafka confirmed other events of the same wave, Kafka is
  there and the one it did not take met trouble of its own partition: its record is held back for a
  minute, as for an event Kafka refuses, and the turn goes on. Otherwise Kafka is unavailable,
  whether the cluster answers or not: the tenant's turn marks what was confirmed and nothing else,
  and ends its database's round, so that the other tenants of that database send nothing. That
  database then waits twice as long as before its next round, at most a minute; each database finds
  Kafka back for itself. The relay logs once when Kafka becomes unavailable and once when it is
  back.
- **A send that fails as it is handed over, in a way that counts as Kafka unavailable, stops its
  wave,** as one does that waited the whole send timeout to learn where its topic is: the events
  after it are not sent, since each would wait as long, and they wait for the next turn. An event
  refused on the spot, such as one too large, does not stop the wave.
- **A broken producer is made again.** A producer that breaks, for instance when the broker no
  longer knows its sequence of sends, is replaced by a new one for the next wave. Only the one that
  broke is replaced, and it is closed with time for the sends of other rounds still in flight on it
  to end. Their failure, which comes from the old producer, does not mark the new one.
- **The core keeps working.** Modules keep writing events, which wait in each tenant's outbox. Nothing
  is lost. Readiness and liveness leave the relay out: patients are served while events wait.
- **Health.** The relay's health, `eventRelay`, is down while Kafka is unavailable, and up again once
  Kafka confirms an event or, in a round with nothing to send, the cluster answers; such a round
  asks at most every 10 seconds from each copy of the core. The overall health on the management
  port (`/actuator/health`) counts it, so it shows down too; readiness and liveness do not. Spring
  Boot shows a health's details only where the endpoint is set to show them, and the core does not
  set it: the details below are there for P1-34, which decides who may read them.
- **The core starts without Kafka,** and the relay connects when Kafka is there. A core that needed
  Kafka to start would stop serving patients because of an event log.
- **What waits grows.** By estimate, an outbox row is about one kilobyte, so a hospital that writes
  100,000 events a day holds about 100 MB more for each day Kafka is down, on top of the 700 MB of
  the week's published events that it keeps ([Marking and clearing](#marking-and-clearing)). To be
  measured (P1-28).

## When Kafka refuses an event

The two causes that can be known in advance are refused when the event is written, so they never
reach the outbox (tenant migration V7): a kind of record that is not a name in letters and digits
starting with a capital, and a payload larger than 512 KiB, half of what Kafka accepts by default.

What remains is handled so that it holds back as little as it must:

- **A kind whose topic does not exist,** or that the core may not write. When a send of an event
  fails and the cluster answers that the topic is not there, the kind is refused: its events wait,
  and for the next minute every turn leaves that kind out of its read, so other kinds go on. Then it
  is tried again, so the events go once the platform has made the topic. Logged by each copy at most
  once an hour.
- **One event that Kafka refuses for itself,** or that Kafka does not take while it takes the others
  of its wave. Its record is held: its later events wait behind it, and for the next minute that
  tenant's turns leave the record out of their read, so it cannot fill the batch and hold back the
  tenant's other records. Then it is tried again. Logged when it is first refused, and again once a
  day while it still is, naming the event and its record, never its payload.
- **One partition that takes no writes,** met in a wave where Kafka confirmed nothing, such as a wave
  of one event, cannot be told from Kafka down: the turn ends its database's round and that
  database backs off. The order of tenants in a round changes each round, so the others still get
  turns, but fewer while it lasts (known limit 3).
- **Health shows it.** The relay's health details give the age of the oldest unpublished event it
  has seen, the number of records held and the kinds refused, naming no tenant. P1-34 alerts on
  them. An operator acts; a dead-letter topic is not built.

## When one customer's database is down

Its tenants are skipped while it is not served, and the routing logs it once. The other databases
are worked side by side and are not held up. Its events wait in its own database and are sent when
it is served again.

A database server that stops answering in the middle of a turn is different: the statement limit is
kept by the server, so a silent server cancels nothing, and the tenant databases' connections have
no limit of their own on the network ([known limit 12 of tenancy.md](tenancy.md#known-limits)).
The turn then waits until the network gives up, minutes or longer. That database's schedule waits
with it, and the other databases' schedules go on, so only its own tenants wait.

## Marking and clearing

- **Marked** with the database's time in `published_at`, in the same transaction, only for events
  that Kafka confirmed, after each wave.
- **Cleared** by the relay: events published more than 7 days ago are deleted, a thousand at a time,
  at the start of a turn, before it sends, whether events are waiting or not; a busy tenant always has
  something waiting. A turn that deleted fewer than a thousand leaves the tenant alone for an hour
  from that copy of the core; one that deleted a full thousand leaves more for the next turn, a
  second or less later. A clearing that fails, such as one that meets the statement limit, fails its
  turn before anything is sent, and that copy does not try it again for an hour, so the tenant's
  events go in the next turn. They are kept that long so that an event can be looked at, or sent
  again by hand, after a consumer or Kafka lost it. Sending again by hand is not built.
- **What clearing keeps up with.** A hospital that writes 100,000 events a day keeps about 700,000
  published events, about 700 MB by the estimate above, and has some 4,000 to delete each hour.
  One turn's delete of a thousand rows, found by the primary key, takes tens of milliseconds by
  estimate. When many become due at once, such as the 700,000 events that a week's outage of Kafka
  held back, a week after they went, a turn a second clears them in about twelve minutes. Before
  this, clearing at most a thousand an hour, a busy tenant's outbox would have grown without end.
  To be measured (P1-28).
- **Rights** (tenant migration V7): the core's role may change `published_at` and nothing else of
  an event, and may delete events. It still cannot change an event's payload, type or record
  (`TablePatternIT`, `EndToEndIsolationIT`). Row-level security keeps both to the bound tenant.
- **Guards in the database** (the same migration): a trigger refuses to delete an event that is not
  published, or one published less than an hour ago; to mark an event at any time but the moment of
  marking; and to change `published_at` once it is set. The core may write an event's tenant, kind,
  record, type and payload, and not its mark, ID or time, which the database gives it. So no code
  of the core can lose an event by deleting it, by marking and deleting it in one go, by marking it
  as published long ago so that the relay clears it unsent, or by writing it as sent already; nor
  hide one that was sent by marking it again. The trigger's function runs as the caller, under the
  policy, like any statement. The structure rules allow it: they refuse a function that runs as its
  owner, and look in the text of a function only for a tenant's ID.
- **What the guards do not stop.** Code of the core can still mark an unsent event of its own tenant
  at the moment of marking; it is then never sent (known limit 5). The owner role, which only the
  migration step holds, can still empty the table (`truncate`) or switch the trigger off, as it owns
  them; review of each migration is the defence there.
- **Indexes** (the same migration): an index on `(tenant_id, id)` of the unpublished events, which
  the relay reads, in place of the one on `occurred_at` that V1 made and that nothing uses. Clearing
  narrows by the primary key: an ID made at a moment is the lowest ID of that moment, so "made
  before" is a range of the key. `TablePatternIT` shows that the relay's read uses the new index
  under the policy.

The core's role is one role for every module, so any module's code could still mark an event of its
own tenant that was not sent; only the relay does, and review is the defence (known limit 5).

**As built (step 3).** Tenant migration V7 (`V7__outbox_relay_rights_and_guards.sql`) holds all of
this: the index `outbox_event_unpublished` in place of V1's, the checks
`outbox_event_kind_is_a_name` and `outbox_event_payload_at_most_512_kib`, the right to change
`published_at` and to delete, the right to insert narrowed to five columns, and the trigger
`outbox_event_keeps_what_was_sent`, whose function no role may call by itself. The trigger refuses
with `restrict_violation`, when a row is deleted or its mark changed, for the owner role as for the
core. `TablePatternIT` shows each right and each refusal, and that the relay's read uses the index
under the policy; `EndToEndIsolationIT` tries marking and deleting another tenant's events from
every address. Four tests that wrote events of a made-up kind in lower case now write `Synthetic`,
and one that wrote an event with an ID of its own does it as the owner role.

V7 validates its checks while it holds the table locked, and builds its index in one go, which is
harmless before there is a customer. A later migration of the outbox, on a table with years of
events, adds a check as `not valid` and validates it apart, and builds an index `concurrently`, in a
migration of its own that Flyway runs outside a transaction.

## Several copies of the core

Every copy runs the relay. For each tenant, the `nowait` lock lets one copy publish at a time; the
others skip that tenant for that round. A copy that stops in the middle of a turn loses its
transaction, so what it had not marked stays unpublished and another copy sends it: a duplicate, in
order. Each copy has its own Kafka producer. The copies do not need to know of each other.

Each time two copies meet on one tenant, PostgreSQL logs the refused lock as an error, with the
statement. A small table with one row for each tenant, taken with `skip locked`, would avoid that
line in the log; it is not worth a table now.

A copy that left a held record out of its read, while another copy did not, can work the same
tenant at the same time as that copy, on other records: the `nowait` lock then keeps each record to
one copy at a time, which is what the order needs.

## The relay, as built (step 4)

- **Where.** The module `events` (`sa.nitasi.core.events`), with nothing public yet. In
  `events.relay`: `OutboxRelay`, the job, listed in `TenantJobs`; `InOrder`, the waves;
  `KafkaEventLog` with `Topics`, the only code that names Kafka; `EventSettings`; and the health
  indicator `eventRelay`.
- **The turn** is [One tenant's turn](#one-tenants-turn), with the marking done after each wave.
  `hasMore` gives a tenant whose full batch was all confirmed another turn at once, and `endsRound`
  ends a database's round when a turn finds Kafka unavailable. After a database's round the relay
  pauses that database one second, none while a tenant still has more, or twice the last pause, from
  a second up to a minute, while Kafka is unavailable.
- **Kafka unavailable or refusing.** When sends go unanswered, `KafkaEventLog` asks the cluster for
  its topics (Kafka's admin client, one more object of the same library). An event whose kind has
  no topic comes back refused for its kind; an event not sent because one before it went unanswered,
  or because its wave ran out of time, waits for the next turn; an event that went unanswered while
  others of its wave were confirmed comes back refused for its record. A refused kind is left out of
  every tenant's reads for a minute, and a refused record out of its tenant's reads. A kind is
  logged at most once an hour, and a refused event once a day, naming the event or the kind, never
  a payload. The log remembers which producer broke and replaces that one only.
- **Health.** After Kafka was unavailable, a round of a database with nothing to send asks the
  cluster whether it answers, at most every 10 seconds from each copy, and the health is up again
  when it does.
- **What it keeps between turns,** for every tenant in one object: the kinds refused, and for each
  tenant the records held, since when its oldest waiting event waits, and when its outbox was last
  cleared; and when each refused event was last logged, forgotten after a day. IDs, kinds and times
  only. The rounds of different databases call it at once, so all of it is in concurrent maps,
  atomic counters and volatile fields, and the line that says Kafka is down or back is written by
  one thread at a time.
- **Settings.** `NITASI_KAFKA_BOOTSTRAP` (no default) and `NITASI_KAFKA_SECURITY_PROTOCOL`
  (`SSL` by default) in `application.yaml`; the local profile and `-Plocal` give `localhost:9092`
  and `PLAINTEXT`. Kafka's client logs at `warn`, and its connection warnings, which repeat each
  second while Kafka is down, only at `error`.
- **Tests.** Without a database: `InOrderTest`, `TopicsTest`, `EventSettingsTest` (the least time
  kept matches the trigger of V7), and `KafkaEventLogTest`, which gives `KafkaEventLog` Kafka's own
  `MockProducer` and a stand-in for the cluster's list of topics: how each failure is read, asking
  the cluster, a wave stopped by an unanswered send or by its time limit, the record held when
  others of its wave went, a broken producer replaced once and only that one, closing while sends
  are pending with a stand-in producer that fails them from its own thread as Kafka's does, and the
  producer's settings. `OutboxRelayIT` over a scratch cell with a stand-in for Kafka (`StandInLog`),
  the clearing of a busy outbox, clearing before the turn sends, and the health after an outage
  included; `OutboxRelayInTheApplicationIT` through the running core and the local Kafka.
- **Not tested.** Against a real Kafka, only the way that works: an outage, a partition without a
  leader, a topic that does not exist (the local Kafka makes one when it is first used), a producer
  that breaks, and asking a real cluster for its topics are shown with `MockProducer` and stand-ins
  only, so how Kafka's client really fails in each case rests on its documentation. `SSL` is not
  tried: the local Kafka and the pipeline use `PLAINTEXT`. The limits of a turn's transaction (30
  seconds a statement, 60 idle) are set and not shown to end a turn. The health is read from its
  indicator, not through the endpoint. Stopping the core while sends are pending is shown only with
  the stand-in producer, not with Kafka's own client, and a clearing that fails is not made to fail
  in a test. How long clearing and a backlog take is an estimate.

## Settings

| Setting | From | Default |
| --- | --- | --- |
| `nitasi.events.kafka-bootstrap` | `NITASI_KAFKA_BOOTSTRAP`: Kafka's addresses, such as `kafka:19092` | None: a core without it does not start |
| `nitasi.events.kafka-security-protocol` | `NITASI_KAFKA_SECURITY_PROTOCOL`: `SSL` or `PLAINTEXT` | `SSL`. Only a developer machine and the pipeline say `PLAINTEXT`, as with the database's `sslmode` |
| `nitasi.events.relay-every` | | 1 second between rounds when nothing is waiting |
| `nitasi.events.relay-batch` | | 100 events for each turn |
| `nitasi.events.send-timeout` | | 10 seconds for Kafka to confirm a wave |
| `nitasi.events.keep-published-for` | | 7 days |

The producer's own settings are fixed in the code, not open to a setting: every replica that must
hold an event confirms it (`acks=all`); the producer is idempotent, so a send that it repeats by
itself is written once; at most five requests are in flight, which Kafka keeps in order for an
idempotent producer; it waits 5 ms to fill a request; a send counts as failed after the send
timeout (`delivery.timeout.ms`), each request after half of it (`request.timeout.ms`), and a send
waits at most the send timeout to learn where a topic is (`max.block.ms`). Events are not
compressed. How the core proves itself to Kafka (SASL or certificates) and who may read and write
which topic come with the secrets store and the hosting (P1-29, P1-30).

## Kafka's settings

For the cell (P1-29 sets them; the owner accepted those marked on 14 December 2026):

| Setting | Value | Why |
| --- | --- | --- |
| Kafka itself | Apache Kafka run by us, or Oracle's "OCI Streaming with Apache Kafka". Never Oracle's classic OCI Streaming | Classic OCI Streaming has no idempotent producer, which the order depends on (Oracle's comparison of the two) |
| Brokers, replication factor | 3 brokers, every topic on 3 | A confirmed event survives the loss of a broker |
| `min.insync.replicas` | 2 | With `acks=all`, a confirmation means two brokers hold the event |
| `unclean.leader.election.enable` | `false` | A broker that is behind never becomes leader and drops confirmed events |
| `auto.create.topics.enable` | `false` | Topics are made with these settings, never by accident |
| Partitions for each topic | 12 by default, set for each kind in P1-08's catalogue. **Owner** | Enough for twelve consumers of one kind to work side by side; it never changes later (see above) |
| Retention | 30 days. **Owner** | How long a consumer may be stopped before it loses events, and how far back a new consumer can start |
| `message.max.bytes` | 1 MB, the default | The outbox refuses a payload over 512 KiB |

**Every customer of a cell shares one event log.** A customer with a dedicated database on a server
of its own, holding its own key, still has its events in the cell's Kafka with every other
customer's, and a customer that leaves keeps its events there until the retention ends. This is
added to [Dedicated and shared compared](tenancy.md#dedicated-and-shared-compared).

## How far it scales and what it costs to replace

The numbers are estimates, to be measured (P1-28).

| Part | How far it scales | Cost to replace |
| --- | --- | --- |
| Kafka's own client library, `kafka-clients` 4.4 (new dependency; the version Spring Boot 4.2 manages, the same as the local Kafka). It brings three compression libraries with native code (zstd-jni, lz4-java, snappy-java), which the relay does not use; lz4-java and snappy-java are raised to versions without known vulnerabilities in `core/build.gradle.kts` until kafka-clients brings them | One producer for each copy of the core, shared by all threads. A producer sends hundreds of thousands of small events a second; the relay needs far less | Low: it is named in one class of the relay. Any Kafka-protocol log with an idempotent producer works with it unchanged. Another kind of log means a new class of a few hundred lines |
| Polling each tenant's outbox | Each copy reads each active tenant's outbox once a second when it is idle: five or six exchanges with the database (clearing the connection, the tenant, the limits, the read, the commit, the pool's check), about a millisecond of its time. 300 clinics and 3 copies make about 900 small transactions a second, most of them on the one server of the shared database. Beyond that, the copy that commits an event can wake the relay for its tenant at once and the others poll less often | Low: the runner and the relay are two classes |
| Draining a backlog | A tenant with more to do gets turns for half a second at a time: about 1,000 events a second for each database by estimate | |
| The runner | Databases side by side, one connection each; hundreds of databases for each copy. Each schedule reads the whole latest reading of the catalogue before each round, so the cost of those readings grows with databases times tenants: microseconds at hundreds of tenants, far below a round's transactions. A reading grouped by database once, when the catalogue is read, would replace it if it ever counts | Low: one class |

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Reading PostgreSQL's change stream (Debezium) | It needs a role that reads the replication stream, which rules R1 and R2 forbid because it shows every tenant, and a Kafka Connect cluster to run |
| Spring Modulith's event publication and externalization | Its table has no tenant and is read with no tenant bound, so it fails the table pattern and the routing; it publishes from the thread that committed |
| Sending to Kafka from the module, after the commit | An event is lost when the core stops between the commit and the send |
| A Kafka transaction for each batch | Every event of a batch would arrive or none, but every consumer must then read with `isolation.level=read_committed` or see events that were withdrawn, out of order. Waves keep the order with no rule for consumers |
| `skip locked` instead of `nowait` | A second copy would publish later events of a record while the first still holds earlier ones |
| `LISTEN` and `NOTIFY` to wake the relay | A listener stays on the connection after the transaction (forbidden), and channels are shared by every tenant in a database |
| A runner that any module may call | It would run every tenant's work for whoever called it, from any thread, and the build rule cannot see who calls a listed place |
| One topic for every event | Simpler, but every consumer reads everything, and no topic can later be closed to a reader that may not see that kind of record |
| A topic for each tenant | The strongest separation in Kafka, but thousands of topics, and every consumer has to follow new tenants |
| A relay role that reads every tenant (C above) | See [How it reaches each customer's rows](#how-it-reaches-each-customers-rows) |

## Known limits

1. **Order rests on the writer and on the server's clock.** It holds when a module changes the
   record's row in the event's transaction, and nothing checks that a module does (see
   [Order](#order)). PostgreSQL keeps version 7 IDs increasing within one connection only; across
   connections they follow the database server's clock. If that clock were set back while one record
   changed twice within the step, or a database failed over to the secondary site's server, whose
   clock may differ, two events of one record could leave in the wrong order. A sequence number for
   each record (P1-08) would remove this.
2. **Duplicates.** Each consumer must skip events it has handled.
3. **An event that Kafka refuses** holds back the later events of its record, and a missing topic
   holds back its kind, until an operator acts. Other records and kinds go on. A partition that
   takes no writes is told apart from Kafka down only when Kafka confirms other events of the same
   wave; when it confirms none, as in a wave of one event, the turn takes Kafka for down, and that
   database's tenants get fewer turns, a round a minute at the least, until the partition takes
   writes again. If Kafka goes down in the middle of a wave, after confirming some of it, the rest
   is held back for a minute as refused rather than taken for Kafka down: it waits a minute longer,
   and the next turn finds Kafka down.
4. **Polling.** The cost grows with the number of tenants, not with the number of events.
5. **One role for every module.** Any module's code could mark an event of its own tenant that was
   not sent. The database refuses to delete an unpublished event or to change a mark; review keeps
   marking to the relay.
6. **Kafka's retention.** An event that expires in Kafka before a consumer reads it is gone for that
   consumer; the outbox keeps it 7 days.
7. **A suspended or closed tenant's events wait.** The runner takes active tenants only. A suspended
   tenant's events are sent when it is active again; a closed tenant's never are, so a tenant should
   be closed only once its outbox is empty (left open, below). A tool that moves a tenant
   between databases must copy its outbox with each event's mark.
8. **A silent database server** holds its own tenants' turns until the network gives up
   ([When one customer's database is down](#when-one-customers-database-is-down)).
9. **Events can outlive their rows.** After a failover that loses the last moments of a database, or
   a restore to an earlier point, Kafka may hold events whose changes the database no longer has.
   The plans for failover and restore (P6-03, P1-33) must allow for it.
10. **A migration of the outbox waits behind a slow turn.** A turn holds its events' rows for about
    47 seconds at most while Kafka is slow ([One tenant's turn](#one-tenants-turn)). A migration that
    changes `outbox_event` takes a lock that waits for that turn to end, and while it waits every
    module's insert of an event waits behind it, so writing an event can take that long. The
    migration step sets no `lock_timeout`; a migration that changes the outbox sets one for itself
    (`set local lock_timeout = '5s'`) and is run again if it gives up.
11. **The health's details are hidden.** Spring Boot does not show them until the endpoint is set to,
    and the core does not set it yet; only the status shows. P1-34 decides who may read them.

## Tests that prove it

| What | Test |
| --- | --- |
| Each declared job's work runs once for each active tenant, with its own tenant bound, in a transaction; a tenant that is not active is not run; a failure stays with its tenant; a database that is down or stops answering delays only its own rounds; a busy tenant gets more turns; stopping waits a bounded time | `TenantJobRunnerTest`, with no database; `TenantJobRunnerIT`, over a scratch cell |
| Only listed jobs exist, and only the listed places bind a tenant | `TenantJobsRuleTest`, `TenantBindingRuleTest` |
| Waves: the next event of a record only after the one before is confirmed; a refused event holds back its record only; Kafka unavailable stops the turn and keeps what was confirmed | `InOrderTest`, with no database |
| How Kafka's answers are read: Kafka down, a kind or an event refused, a missing topic, a record held when others of its wave went; a wave's time limit; a broken producer replaced once, and only that one; closing while sends are pending waits for nothing for ever; the producer's settings | `KafkaEventLogTest`, with Kafka's `MockProducer` and no network |
| A busy outbox is cleared in the turns that send, before they send, a thousand at a time until none is due; nothing unpublished is cleared; the health is up again after an outage on a quiet night; a refused event is logged once a day | `OutboxRelayIT` |
| A duplicate is possible and a loss is not: a commit that fails after Kafka confirmed sends again; Kafka down marks nothing and the events go once it is back; a refused event or a missing topic holds back its record or kind and nothing else; the relay reads by ID, not by when the transaction started | `OutboxRelayIT`, over a scratch cell with a stand-in for Kafka that fails on demand |
| Two copies of the relay on one tenant publish each record in order | `OutboxRelayIT` |
| One clinic's events never reach another's: through the running core and a real Kafka, each event carries its own tenant, and each tenant's events are published from its own database | `OutboxRelayInTheApplicationIT`, `@WithTwoTenants` |
| Order for each record through a real Kafka | `OutboxRelayInTheApplicationIT` |
| The core may mark and delete its own tenant's events, never another's; it cannot change an event, delete one that is not published, or change a mark; the outbox refuses a kind that is not a name and a payload over 512 KiB; the relay's read uses its index under the policy | `TablePatternIT`, `EndToEndIsolationIT` |

Each guard that a pull request lists is broken once in the code to see a test fail.

## Decisions of the owner

Decided on 14 December 2026, each as the architect and the team leader recommended:

1. **The place that binds a tenant:** A, a runner in `tenancy` that runs declared jobs, with the list
   of jobs as a build rule. Not B (the relay binds by itself) or C (a relay role that reads every
   tenant). The runner is added to `TenantBindingPlaces` in step 2.
2. **The new dependency:** `org.apache.kafka:kafka-clients` 4.4.0, Kafka's own client, at the version
   Spring Boot manages. Spring's wrapper (`spring-kafka`) is not needed for a producer; the
   consumers of P1-15 may choose it later.
3. **The core's new rights on `outbox_event`:** change `published_at`, and delete, with the trigger
   that refuses deleting an unpublished event and changing a mark.
4. **Kafka's settings** that are marked above: 12 partitions for each kind by default, and 30 days'
   retention, accepting that events, which will hold patient data, sit in a log shared by every
   customer of the cell.

Still open, for when closing a tenant is built: close a tenant only once its outbox is empty (known
limit 7).

## Build order

The architect's review found the whole too large for one review, and each of the first three
decisions stands on its own. So P1-07 is built in four pull requests:

| Step | What it delivers |
| --- | --- |
| 1 | This design, and the matching lines in [tenancy.md](tenancy.md) and [architecture.md](architecture.md) |
| 2 | The runner of declared jobs in `tenancy`, its place in `TenantBindingPlaces`, and the list of jobs with its build rule (`TenantJobRunnerTest`, `TenantJobRunnerIT`, `TenantJobsRuleTest`) |
| 3 | Tenant migration V7: the rights, the index, the checks on what is written, and the trigger, with the changes to `TablePatternIT` and `EndToEndIsolationIT` |
| 4 | The `events` module and the relay, the Kafka client, and the relay's tests. Kafka must first be in the pipeline's core job, the release manager's change |

Steps 2 and 3 touch different files and can be built side by side; step 4 needs both.

## Not part of P1-07

- The event catalogue, schemas and contract tests (P1-08): topics' names and partitions for each
  kind, the form of `ce_type`, a sequence number for each record.
- Consumers and subscriptions (P1-15), Temporal (P1-09).
- Sending an event again by hand, and a dead-letter topic.
- Waking the relay at once when an event is committed.
- How the core proves itself to Kafka, and who may read and write which topic (P1-29, P1-30).
- Alerts on the oldest waiting event, held records and consumers that fall behind (P1-34).
- Kafka in the pipeline: the core job and the image check need Kafka's settings, and the core job a
  Kafka service, for the integration tests. That is the release manager's change to
  `.github/workflows/ci.yml` and `images.yml`, and it merges before step 4.
