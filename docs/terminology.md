# Terminology: holding and serving code sets

**Status: proposed on 14 December 2026, for the owner's decision. Nothing is built or installed.**
Task P1-11. It opens the longest chain in the plan: the terminology service (P1-12), the country
pack framework (P1-13), then the patient record, billing and the NPHIES claims.

A code set is a published list of codes with their meaning: a diagnosis in ICD-10-AM, a billable
service in the Saudi Billing System, a medicine in the SFDA list. Nitasi must hold the code sets
each country requires, show them to staff in Arabic and English, let staff search them, and refuse
a code that is not valid for the field, the payer and the date. This document says what that
requires, compares the ways to do it, and recommends one.

## In brief

**Recommendation: build a `terminology` module inside the core, on PostgreSQL. No terminology
server product now.** Each country pack supplies its code sets as files; the migration step loads
them into read-only tables that are the same for every customer, in each tenant database. The
module answers lookup, validation, search and value-set questions through a small Kotlin
interface, shaped like the FHIR terminology operations so that a FHIR server can stand behind it
later. SNOMED CT is the one code set that would justify a product (Snowstorm); it is not required
for anything in the plan before the hospital release, and it is left out until it is.

The reasons, in three lines:

1. The code sets Saudi Arabia requires are flat lists of tens of thousands of codes. None of the
   products loads them as they come, and none of them searches Arabic. We would write the loaders
   and the Arabic search either way.
2. Inside the core there is nothing new to run, pay for or keep current, and no second service
   that can be down while the core is up.
3. A trial on PostgreSQL 18.7 showed Arabic and English search-as-you-type over 300,000 entries
   answering in tens of milliseconds, with no extension.

## What is required

### Code sets, by country

Read on 14 December 2026 from each publisher, except where marked. Sizes are estimates unless
marked "published".

**Saudi Arabia (first):**

| Code set | Used for | Version in use | Size | Arabic text |
| --- | --- | --- | --- | --- |
| ICD-10-AM, with ACHI and the Australian Coding Standards | Diagnoses on claims | IHACPA lists Saudi Arabia with the **Tenth Edition** (Australia itself is on the 13th). The NPHIES value set names no edition: confirm with CHI | About 40,000 diagnoses and 6,000 interventions | None found |
| Saudi Billing System (SBS) | Services and procedures on claims; built on ACHI and extended by CHI | V2 mandatory since 1 June 2023 (CHI circular, as reported). V3: not checked, CHI's site could not be reached | About 8,000 codes (a 2025 journal paper, not CHI) | Not checked |
| AR-DRG | Grouping of inpatient claims | Version 9.0 under the Saudi licence | About 800 groups | None found |
| SFDA medicines list, and the NPHIES `medication-codes` code system | Medicines: registration number, trade and scientific name, strength, form, price, GTIN | Current list on sfda.gov.sa | About 9,200 medicines | **Yes**: trade names and forms on SFDA's Arabic page |
| NPHIES code systems | Every coded field of an NPHIES message: claim types, benefit categories, reasons, specialties and others | Implementation guide `nphies-fs` 1.0.0, FHIR R4, generated 3 December 2025 (the page calls itself a draft build) | **78 code systems and 82 value sets** (published), mostly short | Not checked |
| LOINC | Laboratory tests and results (needed for the health side of NPHIES and the laboratory module) | 2.83, released 19 August 2026 | Over 100,000 terms | An Arabic (Jordan) translation exists |
| SNOMED CT | Problems, findings, allergies, if a national exchange requires it | International edition; Saudi Arabia is a member since 2019 | About 370,000 concepts, over a million descriptions | Not checked |

Each customer also has lists that belong to it alone: its service and price list mapped to SBS,
its laboratory catalogue mapped to LOINC, its favourites, and any codes of its own. Those are not
code sets in this sense; see [What belongs to one customer](#what-belongs-to-one-customer).

**Egypt (pilot):** the code sets that the Universal Health Insurance Authority requires on a
claim were **not found**: uhia.gov.eg publishes its benefit package by name only. WHO's ICD-10 and
ICD-11 are free for commercial software if the codes are not changed, and WHO serves ICD-11
(release 2026-01) in Arabic. SNOMED CT is **paid** in Egypt (not a member): a fee for each system,
and special permission for a hosted service. This needs the product manager before the pilot.

**United Arab Emirates (third):** ICD-10-CM (about 74,000 codes; FY2027 in force from
1 October 2026), CPT, HCPCS and the dental codes, the Dubai Drug Code and Abu Dhabi's drug list,
DRG in Abu Dhabi. CPT carries a royalty for each user (see [Licences](#licences)). SNOMED CT is
free there (a member since 2021).

**Roughly how large:** the Saudi pack, with LOINC and two versions of each code set kept side by
side, is about 300,000 to 400,000 entries (estimate). SNOMED CT alone would be larger than all the
others together.

### What the system must do with them

| Need | Who asks | Note |
| --- | --- | --- |
| Is this code valid for this field, this payer and this date? | Every module that stores a code; the claims gateway before it sends; AI suggestions (P1-12) | NPHIES rejects a claim with a code that is not in force on the date of service. Validation must use the version in force on that date, not today's |
| What is this code called, in Arabic and English? | Every screen | The record keeps the text it was shown with, so it reads the same after a code set changes |
| Find a code by typing part of its name, in Arabic or English, or part of the code | Coders, doctors, the desk | As fast as typing: an answer within about 100 ms |
| Which codes make up this list (value set)? | Drop-down lists; claim rules | Most NPHIES value sets are short. A value set over a whole code set is searched, never listed whole |
| What does this code map to? | SBS to ACHI, a customer's service to SBS, later ICD-10-AM to SNOMED CT | |
| Which code sets and versions are loaded? | The migration step; support | |

## Where the code sets live

### Same for every customer

The national and international code sets are **the same for every customer** in a country, and
hold nothing that belongs to one customer. They follow rule T10 of [tenancy.md](tenancy.md#tables):
a table that is the same for every tenant has no tenant column and no row-level security, is
listed in `TenantDatabaseExceptions` with a reason, and the core's role can only read it. Adding
the terminology tables to that list needs the owner's agreement, as the list says.

This also matters for search. The trial below showed that under the tenant policy PostgreSQL
cannot use a text-search index, and reads every row; on a shared table it can. Code sets are the
largest thing anyone searches by name, so keeping them out of the tenant pattern is what makes
search fast.

### What belongs to one customer

A customer's own service and price list, laboratory catalogue, favourites, local codes and payer
mappings belong to that customer. They live in that customer's tables, in the module that owns
them (billing, laboratory, the terminology module for local codes), and follow the full table
pattern. They refer to a national code by its system, version and code as text, not by a foreign
key, so an old version can be retired without touching customer rows. A customer's lists are small
(thousands of rows), so the slower search under the policy is acceptable there; measured in P1-12.

### One copy per cell, held in each tenant database

One cell serves one country, so the code sets are one set per cell: there is no terminology
server per customer, and no server at all. Physically, the loaded tables are copied into **each
tenant database**, shared and dedicated alike. That reuses the routing exactly as built (the core
reaches a database only with a tenant bound, [tenancy.md](tenancy.md#the-routing-as-built-step-5));
a separate terminology database for the cell would need a second way into the database without a
tenant, which is a change to that rule.

The cost is storage and load time in each database: from the trial, about 160 MB for 300,000
entries with their indexes, so a few hundred MB for the Saudi pack (estimate). With 50 databases in
a cell that is about 15 GB, and a load at each new version. If SNOMED CT or the number of databases
makes that too much, the code sets move to one database for the cell, which the owner would decide
then ([What would change the recommendation](#what-would-change-the-recommendation)).

## How a country pack loads a code set

1. **The pack names each code set and version:** its system address (the FHIR URI, such as
   NPHIES's), the version, the date from which it is in force, and where its file is. The rules for
   a pack are P1-13's.
2. **Licensed files are never in the repository.** They are kept in the cell's object storage in
   the Kingdom, readable by the migration step only, and named by the pack. Free files (NPHIES
   packages, LOINC, WHO ICD) are kept the same way, for one path.
3. **The migration step loads them,** as the owner role, after the tables are migrated: into every
   database the catalogue lists, inside one transaction for each code set version, with `insert`.
   A version that is already loaded is skipped. One loader for each file format: FHIR packages
   (NPHIES, and any code set published that way), IHACPA's files, CHI's SBS file, SFDA's list,
   LOINC's tables. Each loader turns its file into the same shape: code system, version, code,
   display in English and Arabic, status, parent, and maps.
4. **Versions sit side by side.** A new version is a new set of rows; the old one stays until no
   open record or claim needs it, then a later release removes it. Validation picks the version in
   force on the date of the event, which NPHIES requires.
5. **The step checks what it loaded,** as it checks the schema version: every database must hold
   the versions the pack lists, with the same count of codes. A database that does not stops the
   release, as a failed migration does.

## Arabic display and search

No product in the comparison documents Arabic search, and none of the Saudi billing code sets has
official Arabic text except the SFDA list. So:

- Each entry carries an English and an Arabic display. Where the publisher gives no Arabic, the
  Arabic display is empty and the screen shows the English one; a translation that we write would
  be a change to a licensed code set, and is the owner's question for each licence.
- Search folds the spellings people type differently: hamza forms of alef, `ة` and `ه`, `ى` and
  `ي`, diacritics and tatweel, and indexes each word with and without the article `ال`. The code
  itself is searchable by its start.

**Trial, 14 December 2026, on PostgreSQL 18.7** in a throwaway container, removed afterwards.
300,000 synthetic entries in five code systems, each with an Arabic and an English display:

| Tried | Result |
| --- | --- |
| Size with a text-search index and a code index | 160 MB |
| Typeahead, three Arabic word starts (`التهاب الرئ المزمن`), one code system | Used the index; 17 ms |
| Typeahead, two English word starts (`frac lung`) | Used the index; 13 ms |
| Code start (`C00123`) | Used the code index; under 1 ms |
| `الأمعاء` and `الامعاء` | Same 24,996 hits |
| `رئة` against the entry `الرئة`, with the article also indexed without `ال` | Found; not found without that |
| PostgreSQL's built-in Arabic stemmer | Present. It matched a plural to its singular, but also changed `الرئوي` to `ريو`. Not used for typeahead; P1-12 tests it on real code-set text before using it for whole-word search |
| The same table under the tenant policy | Read every row instead of using the index |

The folding needs **no extension**: PostgreSQL's built-in `simple` text search and a function of
our own, applied when loading and when searching. Times are on a developer machine with a warm
cache; P1-28 measures them on the cell's hardware.

## When something is down

| What | What the core does | What the person at the desk sees |
| --- | --- | --- |
| A separate terminology server (if one were chosen) | Cannot validate or search; would have to hold claims and accept codes as unchecked | Search box empty or failing; "cannot check this code" |
| **Recommended design**: there is no separate service | Terminology fails only when that tenant's database fails, and then everything for that tenant fails with it, as today | Nothing new |
| A code set or version missing from a database (the load failed or was skipped) | The release stops before the core takes traffic (step 5 above). If it happens anyway, validation answers "code set not loaded", never "valid" | "This list is not available; support has been told". A claim is held, not sent. Free text in a clinical note is still saved, marked not coded |

A code is never accepted as valid because the check could not run.

## Licences

The licensed Saudi files (task P3-01, which the owner is obtaining) can be loaded by the design
above; what each licence allows a hosted, many-customer product is the open question.

| Code set | What the licence asks, as read today | The owner's question |
| --- | --- | --- |
| ICD-10-AM, ACHI, ACS, AR-DRG | IHACPA holds a licence with Saudi Arabia (Tenth Edition, AR-DRG 9.0) and marks the country as needing **commercial authorisation for software distributors**. A 2011 Ministry of Health notice names CCHI (now CHI) as the only body that grants coding licences under that agreement | Ask IHACPA (Classification.Licensing@ihacpa.gov.au) and CHI: may a hosted product keep one copy per country and show it to many customers; does a copy inside a customer's dedicated database count as giving it to that customer; the fee. For scale only: IHACPA's price list for Australia is $11,250 for a developer licence and $2,000 for each code list; it may not apply abroad |
| SBS | Not checked: CHI's site could not be reached. Built on ACHI, so the IHACPA terms likely reach it | The file and its terms from CHI, with P3-01 |
| SFDA medicines | No licence found, and no bulk file offered; NPHIES's `medication-codes` names SFDA as owner | How a vendor gets the file, and on what terms |
| NPHIES code systems | Free to read and download | None |
| LOINC | Free for commercial use. Keep the notices, do not change the content; a translation must be reported to Regenstrief and its rights go to them | None. Arabic text we write for LOINC would become Regenstrief's |
| SNOMED CT | Free in Saudi Arabia and the UAE through an affiliate licence from the national release centre. Paid in Egypt, with special permission for a hosted service | Only if SNOMED CT is adopted |
| WHO ICD-10 and ICD-11 (Egypt) | Free for commercial software if the codes are unchanged and WHO is cited | None |
| CPT (UAE) | The AMA charges each product: for 2027, **US$18.50 per user per year** and a US$1,050 annual fee. CPT may not be used to train AI | A cost to run in the UAE, priced into that market |

## The candidates

Three kinds, as the architecture requires: what we have, built inside the core, and the products.
Versions and licences read on 14 December 2026 from each project's own site, GitHub releases or
registry.

| | **A. Pack files read into memory** (what we have) | **B. `terminology` module on PostgreSQL** (built inside the core) | **C. HAPI FHIR JPA server** | **D. Snowstorm** | **E. Ontoserver** |
| --- | --- | --- | --- | --- | --- |
| What it is | Each core copy reads the pack's files at start and keeps them in memory | Tables in each tenant database, loaded by the migration step; a Kotlin interface | Open-source FHIR server with a terminology part | SNOMED International's terminology server | CSIRO's terminology server |
| Version | n/a | n/a (PostgreSQL 18 already in use) | 9.0.1, 10 December 2026; 2 to 4 releases a month across several lines | 12.0.1, 10 December 2026; every 3 to 4 months | 6.32.3, 8 December 2026; every 2 to 4 weeks |
| Licence | n/a | n/a | Apache 2.0 | Apache 2.0; needs Elasticsearch 9.5.5 or later, under the Elastic Licence, SSPL or AGPL | Proprietary; price on request, per instance |
| Saudi code sets as they come | No (loaders to write) | No (loaders to write) | No: loads SNOMED CT, LOINC, ICD-10, ICD-10-CM; not ICD-10-AM, SBS or SFDA | No: SNOMED CT natively; LOINC and ICD-10 through HAPI's tool | No: SNOMED CT, LOINC, FHIR code systems; ICD-10-AM not named |
| Arabic search | Our own, in memory | Our own; tried, works | Not documented; no Arabic analyser set up | Not set up (character folding configured for six European languages) | Not mentioned |
| SNOMED CT logic (hierarchy, ECL) | No | Hierarchy by a parent column; no ECL | Partly; ECL not documented | **Full ECL 2.0, editions, history** | Yes, with ECL |
| Runs as | Part of the core | Part of the core | A service and its own database in each cell; memory not published | Snowstorm (2 GB minimum) and Elasticsearch (4 GB minimum); 8 GB or more advised | A service and PostgreSQL; 4 CPU, 8 GB advised |
| Down on its own | No | No | Yes | Yes | Yes |
| How far it scales | Every core copy holds every code set: hundreds of MB of memory each, reloaded at each start | Lookup by code: an index read, effectively unlimited. Typeahead: tens of ms over 300,000 entries (measured, small machine); SNOMED CT's size untested | Not published; large expansions reported slow until pre-expanded | Built for national SNOMED CT servers | Vendor: under 100 ms for most SNOMED CT searches |
| Cost to replace it later | Low | **Medium, weeks:** write a client behind the same interface and point the loaders at it. Records keep system, version and code as text, so they do not change | Medium to high: FHIR client code and its loaders | Medium | Medium, and a contract |
| Cost to run | None | No licence; a few hundred MB in each database; the loaders to keep current | A service per cell, its database and upgrades | Two services per cell, 8 GB+, Elasticsearch upgrades, Elastic's licence | Licence (not published), a service per cell |

The others, in a line each:

- **Snowstorm Lite 3.0.0** (Apache 2.0): one SNOMED CT edition only; its own README says it is not
  suitable as a national server.
- **Open Concept Lab 2.3.300** (MPL 2.0): Python, Elasticsearch and Redis beside it; no `$subsumes`;
  built for managing dictionaries, a second stack for one job.
- **TermX 3.4.0** (MIT, Kodality): small vendor, irregular releases, no security policy, needs
  Snowstorm for SNOMED CT anyway.
- **Firely Server, Smile CDR, Aidbox**: commercial, prices not published (Aidbox from US$1,900 a
  month, its terminology part priced on request); each a whole FHIR server for one part of it.
- **Medplum 5.2.19** (Apache 2.0): a whole FHIR platform in TypeScript; terminology is a small part.
- **HL7's tx.fhir.org**: a public service for building and testing FHIR guides, outside the Kingdom,
  no promise of uptime. Never for production.

## Recommendation

**B: a `terminology` module in the core, on PostgreSQL, loaded by the country packs.**

- **Fit.** It meets every need in the table above for Saudi Arabia, Egypt and the UAE except
  SNOMED CT's logic, which nothing in the plan needs before the hospital release.
- **Why not the others.** A: every core copy would carry every code set in memory and rebuild its
  search at each start. C: a second service and database in each cell that still needs our loaders
  and our Arabic search, and is reported slow on large value sets. D: the right tool for SNOMED CT,
  but two services, 8 GB and Elastic's licence for a code set we do not yet need. E: the strongest
  product, but a licence with no published price, from a vendor whose home market is Australia,
  for the same gap in Arabic and Saudi loaders.
- **How far it scales.** Lookup and validation are an index read in the database the request
  already uses. Typeahead measured at tens of milliseconds over 300,000 entries. Storage is a few
  hundred MB in each tenant database (estimate); P1-28 measures both on the cell.
- **Cost to replace.** Medium, weeks: other modules see only the module's interface, and records
  hold codes as text. Putting a FHIR server behind it later means a client and new loader targets,
  not a change to the modules.
- **Cost to run.** No software licence and nothing new to run. Storage in each database, a load at
  each new version, and the loaders to keep up when a publisher changes its file. The code-set
  licences are a cost whichever option is chosen.
- **What it means for the business.** Nothing new to pay for or operate in each country. Arabic
  search of codes, which no product offers, is ours and can be shown in a sale. The licence
  questions above are the real risk to the Saudi timeline, not the technology: P3-01 should start
  now.

### The decisions for the owner

1. **The choice:** B, a module in the core, with no terminology server product for now.
2. **The exception:** the terminology tables in `TenantDatabaseExceptions` under rule T10, as the
   same for every customer, readable by the core only.
3. **Licences:** ask IHACPA and CHI the questions above, with P3-01, before the Saudi pack (P3-02)
   loads anything.

### What would change the recommendation

- **SNOMED CT becomes required** for a release in the plan (for example by the Unified Health
  Record), with value sets defined by its hierarchy. Then Snowstorm is added for SNOMED CT alone,
  behind the same interface, and the owner decides on it then.
- **An outside party must call our terminology over FHIR.** Then a FHIR face is added to the
  module, or a server is put behind it.
- **The licence forbids a copy in each customer's database.** Then the code sets move to one
  database for the cell, read without a tenant, which changes the routing rule and is the owner's
  decision.
- **Measurement on the cell** shows typeahead well over 100 ms, or the copies too large.

## What this leads to

For the project manager; the rows are not changed by this task.

- **P1-12, Terminology service:** builds option B. Its description should name: the module and
  its interface (validate, look up, search, expand, translate); the shared tables and their entry
  in `TenantDatabaseExceptions`; a loader for FHIR packages first (NPHIES, which is free and can be
  built and tested now); the load and check in the migration step; Arabic folding, with the
  built-in stemmer tested on real text; tests in the two-tenant setup that show the shared tables
  are readable and unwritable by the core. Size M still fits.
- **P1-13, Country pack framework:** a pack declares its code sets (system, version, date in force,
  file in object storage); it does not hold licensed files in the repository.
- **New, owner (with P3-01):** the licence questions for IHACPA and CHI above, and how a vendor
  gets the SFDA file.
- **New, product manager (before the Egypt pilot):** which code sets UHIA requires on a claim.
- **P1-28 (performance):** add the measurement of typeahead and storage per database.
- **Later, if SNOMED CT is required:** a task to compare and add a SNOMED CT server behind the
  module.

## Not checked

- The current SBS version, its file and licence (CHI's site could not be reached).
- UHIA's code sets for Egypt.
- Arabic text in ICD-10-AM, SBS, the UAE drug lists and SNOMED CT's Saudi edition, if any.
- The memory HAPI FHIR needs; it is not published.
- The trial used synthetic text, not a real code set; P1-12 repeats it with the NPHIES package.
