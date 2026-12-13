# Sign-in: who may act for a customer

**Status: design of 2 December 2026, built step by step. Steps 1 to 8 are built, each with an "as
built" part below: the core signs people in and serves tenant data to a session it sealed, every
test that reaches tenant data signs in for real, and the web app takes people through it. See
[Build order](#build-order).**
Task P1-02. The owner chose Zitadel as the identity server on 1 December 2026, and accepted the
recommendation on each open point on 2 December 2026. Both are recorded under
[Choosing the identity server](#choosing-the-identity-server) and [Decisions](#decisions).

[tenancy.md](tenancy.md) keeps customers apart once the core knows which customer a request
belongs to. This document is about how the core comes to know it: who the person is, and which
customer they act for. A mistake here binds the wrong tenant, and a wrong binding defeats both
barriers between customers ([known limit 2](tenancy.md#known-limits) of tenancy.md). So the check
of a sign-in is the most sensitive code in this task, and the design keeps it small, strict and
tested from every side.

## Terms

| Term | Meaning |
| --- | --- |
| Identity server | The service that holds staff accounts, asks for passwords and second factors, and tells the core who signed in. Here: Zitadel, self-hosted |
| Instance | Zitadel's word for one separate identity server inside one installation: its own accounts, settings, signing keys and address. Each tenant has one |
| Sign-in address | The web address of a tenant's instance, where its sign-in pages are, for example `demo-clinic.login.nitasi.sa` |
| Issuer | The name an instance signs its tokens with. In Zitadel it is the sign-in address the request came in on |
| Token | A statement signed by an instance: who signed in, for which application, until when |
| Session | What the core gives the browser after a sign-in, so that the person need not sign in for every request |
| Sealed cookie | A cookie whose content the core has encrypted and signed with its own key: the browser carries it but can neither read nor change it |
| Re-check | The core asking the instance again, every few minutes, whether the session may go on |

## The design in brief

1. **Each tenant has its own Zitadel instance.** Its accounts belong to that tenant alone, as the
   owner required on 29 November 2026 (an account belongs to one tenant).
2. **The address chooses the instance, never the token.** The core finds the tenant from the
   request's host name, as built in P1-01, and the catalogue says which sign-in address belongs to
   that tenant. A token counts only if that instance signed it. Nothing written inside a token can
   make the core trust another instance.
3. **The core holds the session.** After a sign-in the browser carries only a sealed cookie, bound
   to the one address, that no script in the page can read. Tokens never reach the browser.
4. **The session is short and re-checked.** Every five minutes the core asks the instance whether
   the person may go on. A deactivated account or an ended session loses access within that time.
   A suspended tenant is refused at once, by the check P1-01 built.
5. **Customers never use Zitadel's own administration.** Nitasi sets up each instance through its
   own command, and users are added through Nitasi's own command, later its own screens.
6. **The core never binds a tenant to sign someone in.** The sign-in itself reads no tenant
   database. A tenant is bound only after a valid session names the same tenant as the address,
   exactly as `TenantFromAddress` does today.

## Choosing the identity server

The owner chose **self-hosted Zitadel v4** on 1 December 2026, in place of the Keycloak that the
architecture first named. Four were compared, from each project's own documentation, code and
security advisories, read on 1 December 2026:

| | Keycloak 26.8 | Zitadel 4.21 | Ory Kratos and Hydra (open source) | Authelia 4.39 |
| --- | --- | --- | --- | --- |
| Many customers in one installation | Yes: realms, or organisations in one realm | Yes: instances, or organisations in one instance | No: "intended for single-tenant use only"; multi-tenancy needs Ory's paid licence | No tenant concept |
| A customer's own corporate sign-in | Yes | Yes, per organisation | Paid licence only | Not released |
| Memory | About 1.25 GB per copy (vendor sizing guide) | About 512 MB per copy, plus a separate sign-in container; the vendor sizes its database generously | Not published | Not published |
| Arabic sign-in pages | Translated, and laid out right to left | Translated, but laid out left to right | No pages: you build them | Translated |
| Licence | Apache 2.0 | AGPL-3.0 since version 3 (March 2025) | Apache 2.0 | Apache 2.0 |
| Security advisories on GitHub, December 2025 to November 2026 | 1 critical, 12 high (Keycloak publishes many more through Red Hat) | 8 critical, 35 high | | |
| Releases | About monthly | About every 4 or 5 days; fixes go to the newest line only | | |

Ory and Authelia do not meet the needs. Claude recommended Keycloak, because several of Zitadel's
advisories crossed from one organisation or instance to another. The owner weighed that and chose
Zitadel: it is built for one product serving many customer organisations, it keeps every change as
an event, it is lighter, and it runs on the PostgreSQL we already operate. The risks are taken on
knowingly, each with its answer:

| Risk | Answer |
| --- | --- |
| Flaws that cross organisations or instances | An instance for each customer ([decision 1](#decisions)); the newest patch only ([decision 10](#decisions)); customers have no access to Zitadel's administration ([decision 6](#decisions)); its administration paths are never public; OAuth token exchange, which had such a flaw in June 2026, stays switched off |
| A flaw that reaches the whole installation, such as GHSA-qx3g-qf45-rmvq (1 December 2026, fixed in 4.20.8), where an organisation account could make itself administrator of every instance | The same answers. The account it needs is one that only Nitasi's own command holds. [Known limit](#known-limits) 1 |
| Sign-in pages left to right in Arabic | Step 8 adds right-to-left layout ([decision 4](#decisions)) |
| AGPL-3.0 | A lawyer confirms before production ([decision 11](#decisions)) |
| Frequent releases | A patch policy ([decision 10](#decisions)) |

## Decisions

Settled by the owner on 2 December 2026, each as recommended.

| # | Question | Decided | Why, and what it costs |
| --- | --- | --- | --- |
| 1 | How customers are laid out in Zitadel | **One instance for each tenant** | Each tenant then has its own issuer, signing keys and accounts, so an account belongs to one tenant by construction and a token signed for one tenant cannot be taken for another's. The alternative, one instance with an organisation for each tenant, shares one issuer, lets one account belong to several organisations, and puts every customer behind the boundary where this year's flaws were. Cost: each instance's settings are set once, by the setup command; nothing per month |
| 2 | The sign-in address | **Its own address for each tenant**, such as `demo-clinic.login.nitasi.sa`. A tenant's own domain gets a sign-in address under that domain | Zitadel's paths stay off the customer's main address, and the gateway can expose exactly the sign-in paths. Keeping each sign-in address in the same site as its main address lets the session cookie refuse requests from other sites. Cost: one more certificate rule (P1-29) |
| 3 | Where the browser keeps the session | **The core holds it; the browser carries a sealed cookie** | A script slipped into a page cannot carry a sign-in away to use elsewhere. Spring's own session store cannot be used: its tables carry no tenant and delete in cascades, and it reaches the database on threads with no tenant. The sealed cookie needs no store at all. Cost: more code in step 4, and one key in the secrets store |
| 4 | Arabic sign-in pages | **Zitadel's own sign-in pages, with right-to-left layout and Nitasi's colours added, and the change offered back to Zitadel** | Zitadel's tested flows for passwords, passkeys, second factors and recovery codes stay theirs. Writing our own pages would mean writing those flows ourselves. Cost: our copy follows each Zitadel update until Zitadel takes the change |
| 5 | How a new tenant's first user comes to exist | **The setup command creates the tenant's first administrator and prints a one-time invitation link**, which the person setting up the customer hands over securely, until an email service exists. At the first sign-in they set a password and a second factor | Nobody else ever knows the password. Zitadel sends no email when it creates an instance, so the command asks it for the invitation itself |
| 6 | Who manages users afterwards | **Never the customer through Zitadel's administration.** Nitasi's own command adds users until Nitasi's user screens arrive (P1-04, P6-10) | Zitadel's administration is where the installation-wide flaw of 1 December 2026 sits |
| 7 | Second factor and password | **A second factor for everyone** (a passkey or an authenticator app, with recovery codes). **Passwords of at least 12 characters, with no forced change.** **Lockout after 10 failed attempts**, unlocked by Nitasi's command for now. **A session lasts at most 12 hours (one shift), and ends after 30 minutes without use** | Health data needs more than a password. Forced changes lead to weaker passwords. Returning after 30 minutes away is quick with a passkey |
| 8 | A tenant suspended while its staff are signed in | **Refused at once**, as today: the core checks the tenant's status on every request, and a suspended tenant is answered 403 within about a minute of the change. **Suspending also blocks the tenant's instance**, so nobody can sign in again | There is no command that suspends a tenant yet. Whichever task builds it adds the block |
| 9 | Zitadel's own database | **Its own database, on the catalogue's server, never on a server that holds tenant data.** We create the database and its login ourselves, so only that login may connect (rule R4) | Zitadel must own its database, because it changes its own tables while it runs; no other role needs or gets anything there. Cost: none beyond the catalogue's server. Production is set up in P1-29 |
| 10 | Keeping Zitadel up to date | **Critical fixes in production within 2 days, high within 7, everything else monthly** | Each is a release the owner approves: a few more approvals a month than with Keycloak |
| 11 | AGPL-3.0 | **A lawyer confirms before production** that running Zitadel unchanged as a separate service places no duty on us, and looks at our copy of the sign-in pages, which is a change | Zitadel says use without change "doesn't trigger reciprocal requirements". It does not hold up the build |
| 12 | What P1-02 leaves to others | See [Not part of P1-02](#not-part-of-p1-02) | |

## How a sign-in works

1. A member of staff opens `demo-clinic.nitasi.sa`. The web app asks the core for the sign-in
   page (`GET /api/sign-in-page`, as built in P1-01) and shows the customer's name.
2. "Sign in" sends the browser to the core: `GET /api/sign-in/start`. The core finds the tenant
   from the address, reads from the catalogue the sign-in address that belongs to that address, and
   sends the browser there with a standard OpenID Connect request: authorisation code, with PKCE,
   a `state` and a `nonce`. It keeps what it needs to check the answer in a short-lived sealed
   cookie.
3. The tenant's instance asks for the password and the second factor, on its own pages, in Arabic
   or English.
4. The instance sends the browser back to `GET /api/sign-in/callback` on the same address, with a
   one-time code.
5. The core exchanges the code at the same instance, proving itself with a key rather than a shared
   password (`private_key_jwt`), and checks what comes back ([The check of a sign-in](#the-check-of-a-sign-in)).
   Zitadel makes that key for the core's application in each instance, so the core holds one key
   for each tenant.
6. The core seals a session into a cookie and sends the browser back into the web app.
7. Every later request carries that cookie. `SignInCheck` opens it, and `TenantFromAddress` binds
   the tenant only if it names the tenant of the address, as it does today.

Steps 2, 4 and 5 run with no tenant bound and read no tenant database. The paths answered before
sign-in grow from one to three: the sign-in page, the start and the callback. `TenantFromAddress`
still answers every other path 401 without a session, and still answers an unknown address 404 and
a suspended tenant 403 before any of them.

## The check of a sign-in

This is the code that decides which tenant a request acts for. It is built in step 4, reviewed by a
fresh session, and every rule below has a test that fails when the rule is removed.

**At the callback, the token from the instance counts only if:**

- the instance to ask was chosen from the request's address through the catalogue, and the token was
  fetched from that instance alone;
- it is signed with a key of that instance, fetched from that instance's own key list; a key of
  another instance does not count, even one that Nitasi also runs;
- its issuer is exactly that instance's sign-in address. The core compares; it never uses the
  issuer written in the token to choose whom to trust. (Spring's `JwtIssuerAuthenticationManagerResolver`
  reads the issuer from the token first, so it is not used.)
- it is meant for the core's own application in that instance (its audience), and carries the
  `nonce` the core sent;
- it is in date, with at most a minute's difference between clocks;
- it is signed with an algorithm on a short list the core names. A token that says "no signature",
  or that is signed with a shared secret, is refused.

**The session cookie** holds the tenant's ID, the account's ID in the instance, the instance's
session ID, when it was made, when it was last re-checked, when it must end, and the refresh token
the re-check uses. It is encrypted and signed with the core's session key (authenticated
encryption). It is bound to the one address that issued it, sent only over HTTPS, never to other
sites, and no script can read it. Two keys are accepted at any time, so the key can be changed
without signing everyone out.

**For each request, `SignInCheck` answers:**

| The request carries | Answer |
| --- | --- |
| No session cookie | `None`: 401, as today |
| A cookie that does not open with the core's key, has been changed, or has passed its end | `Invalid`: 401 |
| A good cookie | `Valid(tenant)`, with the tenant written in it. `TenantFromAddress` then binds that tenant only if the address leads to it; otherwise 403 and a security event, as today |

The cookie is never sent to another address, so the comparison in `TenantFromAddress` is a second
line behind the cookie's own binding to its address. Both stay.

**Who signed in.** The account's ID is offered to modules for the length of the request, the way
the tenant is. Permissions (P1-04) and the audit log (P1-05) use it. P1-02 keeps no table of users;
the accounts live in the instance.

**Other clients.** The mobile app and integrations will send a token rather than a cookie. They are
not part of P1-02; when they come, they are checked by the same rules against the same instance.

### The check of a sign-in, as built (step 4)

The check and the sealed session are in `sa.nitasi.core.tenancy.signin`, inside the tenancy module.
They read no database and make no network call. Step 5 puts them to use, fetches the tokens and key
lists, and adds two rules to the check (13 and 14 below):
[Sign-in at the core, as built (step 5)](#sign-in-at-the-core-as-built-step-5).

**One chain from the address to the session.** Each of these can be made in the ways listed and in
no other, so a session's tenant always leads back to an address that the catalogue lists:

| Class | The only ways to get one | What that guarantees |
| --- | --- | --- |
| `InstanceOfAddress` | From the request's address, through the catalogue | The instance, its issuer and the core's application come from the address. There is none for an address that the catalogue does not list, a tenant that is not active, an address with no sign-in address, or a tenant with no application |
| `InstanceKeys` | From the key list that the instance of an address answered | A key list says which instance it was read from, and the check refuses it for any other |
| `CheckedToken` | From a token that passed the check, at the callback or at a re-check. It says which of the two it passed | Its tenant is the tenant of the address. No token names a tenant |
| `Seal.Opened` | From a sealed text that a key of a `Seal` opens, for the purpose it was sealed for. What it holds cannot be changed: each reading is a copy | Whoever holds one knows that a key of that seal sealed this content, and as what. That is the core's key when the seal is the core's: code in the module that makes a `Seal` with a key of its own can open what it sealed by hand. No type closes that inside one module; it has to be written on purpose |
| `Session` | To begin: from a `CheckedToken` of a sign-in. To go on: from a `CheckedToken` of that session's re-check. Either only while that token lasts. From a cookie: out of a `Seal.Opened` that was sealed as a session, and nothing but a `Session` is ever sealed as one, only for an address of its own tenant | The tenant in a session is the tenant of the address that was signed in at. No session is read from bytes that did not come out of a seal |

**The rules for a token**, in the order in which they are checked. Each refusal has a reason of its
own (`TokenAnswer.Why`), for the security log and never for the browser, and each rule has a test
that fails when the rule is removed.

1. It is written as a signed token: three parts, each in the one exact form of base64url (no
   padding, no other characters, no loose bits), at most 16 KiB, with a header that is one JSON
   object in UTF-8 and names no extension that a reader must understand (`crit`). JSON in UTF-16
   or UTF-32, or after a byte-order mark, is refused here and wherever the check reads JSON.
2. Its algorithm is on the core's list, which holds RS256 alone. "No signature" in any spelling, a
   shared secret (HS256 and the like) and every other algorithm are refused. The algorithm that
   checks the signature is written in the code for each name on the list; it is never taken from
   the token.
3. The key list at hand was read from the instance of the address.
4. That list holds a key of the name that the token gives. A key, or the address of a key, written
   into the token itself is never read.
5. That key signed exactly these characters.
6. Only now is the content read: one JSON object in UTF-8, with each name once.
7. Its issuer is the instance of the address, character for character.
8. It lists the core's application as an audience. If it says for which application it was issued
   (`azp`), that is the core's; and a token that lists several audiences must say so. Zitadel lists
   the application and its project, and names the application.
9. At the callback, it carries the nonce that the core sent. At a re-check, the session belongs to
   the tenant of the address and is not over, and the token is for the same account and the same
   session of the instance as the session. Zitadel repeats the nonce in the tokens of a re-check,
   but the cookie does not keep it.
10. It is in date: not expired, not issued in the future, not marked as valid only later, each with
    one minute allowed between clocks. A token that does not say is not in date.
11. It shows that two factors were checked ([decision 7](#decisions)): Zitadel lists what it
    checked (`amr`) and marks a sign-in with a passkey, or with two of password, authenticator app,
    security key and recovery code, as `mfa`. This rule is not in the design above; it was added
    for what step 4 found, [below](#found-in-step-4-who-enforces-the-second-factor). What it lets
    through and what it refuses, from the second review and Zitadel's code (`internal/api/oidc/amr.go`
    at v4.21.0), not yet tried:
    - A sign-in through a customer's own corporate sign-in, if an instance is ever set up to send
      people there, is refused unless the person also gives a second factor at Zitadel. Zitadel
      counts it as one factor and writes nothing for it into `amr`.
    - "Two factors" is Zitadel's count of methods, not of kinds. Two one-time codes with no
      password, such as an authenticator code and a code sent by email, count as two
      (`["otp", "mfa"]`). A recovery code is one more one-time code.
    - A passkey counts as two factors by itself; a security key alone counts as one. None of these,
      nor a new user's first sign-in, has been seen in a real token. They belong in the browser
      tests of steps 5 and 6.
12. It names an account (`sub`) and the instance's session (`sid`), which signing out must end.
13. (Step 5; checked right after rule 10.) It was issued after the core asked for it: at the
    callback, after the core sent this browser to sign in; at a re-check, after the core sent the
    refresh token. One minute is allowed between clocks. A token of the same session kept from
    earlier is not the instance's answer now ([point 4](#points-for-step-5)).
14. (Step 5; at the callback only, right after rule 13.) The person proved who they are after this
    sign-in began: `auth_time`, with the minute allowed, and not in the future. A session of the
    instance that the browser still holds does not sign anyone in by itself
    ([point 3](#points-for-step-5)).

**What a checked token is good for.** A token that passed the check begins a session, or keeps one
going, while it lasts: until its end and the minute allowed between clocks. After that the token is
refused by `Session.begin` and gives no next session at `Session.rechecked`. One answer of the
instance keeps a session going once, at the time it was given; it is not kept and used again later.

**The key list of an instance** keeps only a key that can sign such a token: an RSA key of 2048 to
8192 bits, with a name, meant for signing, and for RS256 or for no algorithm in particular. Any
other key is left out, so a token signed with it finds no key. A list that is not a key list, holds
no such key, names two keys alike or is longer than 64 KiB is refused as a whole.

**The sealed cookie.**

- *Sealing* is AES-256 in GCM mode, the JDK's own, with a fresh random nonce for each seal. What a
  seal is for and the address it was made at are signed with the content without being part of it.
  A cookie that was altered or cut short, sealed with a key that is no longer accepted, made for
  another address, or sealed for another purpose does not open, and nothing tells these apart.
  A session is sealed only for an address of its own tenant: the seal takes the address as the
  `InstanceOfAddress` that the catalogue led to, never as text, and refuses one of another tenant.
- *Two keys* are accepted, and one of them seals. To change the key, every copy of the core is
  first told to accept the new key as well, then to seal with it while still accepting the old one;
  a shift later the old one is dropped.
- *Opening trusts no one to have kept the rules when sealing.* What opens must hold, in UTF-8 JSON,
  exactly the members of a session, a tenant ID, and times that a session has: re-checked between
  its making and its end, and an end at most 12 hours after its making. Otherwise it is refused,
  which only a holder of a session key can bring about.
- *A session is over* at its end, or 30 minutes after its last re-check. A session in use is
  re-checked every 5 minutes, so one that has gone 30 minutes without has not been used. The core
  ends it without asking the instance. A session that is over stays over: it is not re-checked,
  and a re-check whose answer comes after the end gives no next session.
- *A session dated ahead of the clock is not opened.* If its last re-check lies more than a minute
  in the future, a copy of the core with a wrong clock sealed it, or a holder of a session key
  did. Such a session would outlast both limits. It has a reason of its own (`DATED_AHEAD`), worth
  an alarm. A re-check never moves a session's last re-check backwards.
- *The cookie* is `__Host-nitasi-session`, with `Path=/; HttpOnly; SameSite=Strict; Secure` and
  never a `Domain`. A browser sends such a cookie only to the very address that set it, over HTTPS,
  and lets no other address set one of that name. Where the tenants' addresses are plain HTTP, which
  is a developer machine and the pipeline, it is `nitasi-session` without `Secure`. A request that
  carries two session cookies is refused.
- *The address* that a cookie must have been sealed for is the request's own host, read with the
  same code that finds the tenant (`TenantFromAddress.addressOf`).

**Choices made while building**, which the owner may change:

- The list of algorithms holds RS256 alone, which is what Zitadel signs with unless an instance's
  keys are changed. The setup command never changes them. If Zitadel's default changed, sign-in
  would stop until the list grew.
- A session is bound to the one address it was made at, so a tenant's Nitasi address and its own
  domain have separate sessions: a person signed in at one signs in again at the other.
- A token that names no session of the instance is refused, at the callback and at a re-check.
- The 12 hours and the 30 minutes come from the same constants as the lifetimes that the setup
  command gives each instance (`SignInInstances`), so the two cannot drift apart.
- `SameSite=Strict`. The sign-in address is in the same site as the address ([decision 2](#decisions)),
  so the way back from the sign-in pages still carries the cookie.
- A token must show two factors (rule 11), because Zitadel's token endpoint does not insist on a
  second factor by itself. This one adds to the approved design. Asked whether to keep it, the
  owner left the choice to the builder on 2 December 2026, and it stays: it is one rule, and without
  it [decision 7](#decisions) rests on the sign-in pages alone.

**Tried against a real Zitadel, by hand.** Real sign-ins at the local Zitadel 4.21 were put through
the check on 2 December 2026, with the Session API in place of a browser. They are not tests in the
repository, because every test of this step runs without a network; the tests against a real
Zitadel belong to steps 5 and 6. The token of a sign-in with a password and an authenticator code
passed, and so did the token of its re-check, which repeats the nonce and the instance's session.
Zitadel's access token, which is signed with the same key, is refused as the token of a sign-in. A
session with Zitadel's real refresh token (310 characters, replaced at every re-check) is about 700
characters sealed, far below what a cookie holds.

#### Found in step 4: who enforces the second factor

Zitadel's sign-in pages ask for the password and the second factor. Zitadel's token endpoint does
not check that they did. The pages prove themselves to Zitadel with a System API key of their own
(`login-client`), and with that key the local Zitadel 4.21 did all of this:

| What was asked, with the sign-in pages' key | What Zitadel did | What the token says was checked (`amr`) |
| --- | --- | --- |
| A sign-in for an account, with no password at all | Issued a token | Nothing |
| The password alone, in an instance that requires a second factor | Issued a token | `pwd` |
| An authenticator code alone | Issued a token | `otp` |
| The password and an authenticator code | Issued a token | `pwd`, `otp`, `mfa` |
| To set up an authenticator app for an account, without that account's owner | Did it | |

So the second factor of [decision 7](#decisions) is enforced by the sign-in pages alone, and step 8
makes our own copy of those pages. Rule 11 puts a second line in the core: a fault in the pages, or
in our copy, that lets a person in with one factor or none is refused by the check. It does not
stop someone who holds the pages' key, who can set up a factor of their own; that is
[known limit 11](#known-limits).

#### Reviewed by fresh sessions

Two sessions that did not write this step reviewed it on 2 December 2026, as the design asks, and
one of them looked again at the answers. Neither found a way for a token, a key list or a cookie of
one tenant to count at another tenant's address. What they found was put right in the same pull
request:

- A session could be read from any bytes, and anything could be sealed as one. Now a session is
  read only out of a `Seal.Opened`, only a `Session` is sealed as one, and only for an address of
  its own tenant. What a `Seal.Opened` holds can no longer be changed after the opening.
- A session dated in the future opened and outlived both limits.
- A session that was over could be re-checked back to life, and a re-check at the 12-hour end
  failed instead of answering.
- A `CheckedToken` did not say which check it had passed, and could be used at any time after it
  ended: a re-check's token kept a session going long after, and a sign-in's token began one hours
  later.
- JSON in UTF-16 or UTF-32 was read as well as UTF-8, while the code said that each thing is read
  one way only. Now only UTF-8 is read.
- Three rules had no test: a token that names no key, a date too large for any clock (which
  stopped the check with an error), and `amr` written as an object instead of a list.

The rest is in the list below.

#### Points for step 5

Step 4 did not settle these. Step 5 settled each, as the last lines of each point say; the details
are in [Sign-in at the core, as built (step 5)](#sign-in-at-the-core-as-built-step-5).

1. **Other tenants' addresses are the same site.** Every tenant's address under the Nitasi domain
   is in the same site as every other, so `SameSite=Strict` does not stop a page at one tenant's
   address from sending a request to another's with that other's cookie. The pages there are all
   Nitasi's own, but a request that changes anything should still be checked for where it comes
   from (its `Origin`).
   **Settled in step 5:** every request but GET, HEAD and OPTIONS must carry the origin of the
   address itself, or `Sec-Fetch-Site: same-origin`; otherwise 403 `wrong_origin`.
2. **The issuer follows the host.** Zitadel names an instance's issuer after the host that the
   request came in on. Inside the cell the core must reach Zitadel so that this is the sign-in
   address, port included, or the issuer will not match.
   **Settled in step 5:** the core sends Zitadel the sign-in address and the host of the issuer
   that it expects in Zitadel's two headers, and asks the instance how it names itself before it
   uses the instance's keys: an instance that names itself otherwise is not used.
3. **A sign-in comes back with nothing asked** (from both reviews; read in Zitadel's code, not yet
   tried). Step 3 lets Zitadel's own session count a password and a second factor as checked for
   12 hours. Zitadel's sign-in pages at v4.21.0, the version in use and the base of our copy, send a
   sign-in request that asks for nothing in particular (no `prompt`) to a session that the browser
   already has, and straight back to the callback, with no page shown
   (`apps/login/src/lib/server/flow-initiation.ts`, `handleOIDCFlowInitiation`). On a shared ward
   workstation the next person would then be signed in as the nurse who left, and the core's 30
   minutes would mean little. Asking Zitadel to sign the person in afresh (`prompt=login`) does not
   hold by itself: it travels through the browser, and whoever is at the keyboard can take it out
   of the address. What holds is a rule in the check on when the person last proved who they are
   (`auth_time`), which the check does not read today. **So step 5 changes the check**
   (`CheckedToken.atCallback`), and its reviewer should know that. How recent a proof must be is
   the owner's decision. Shorter lifetimes in the instance help, and close nothing alone. To try:
   sign in at the local Zitadel, start a second sign-in in the same browser, and see whether
   anything is asked.
   **Settled in step 5:** tried with the real Zitadel 4.21 and its Session API (not yet in a
   browser): Zitadel issues a token for a session of the instance that checked the person minutes
   before, even for a request that asked `prompt=login`, and writes the time of that session's last
   check as `auth_time`. So the core asks for `prompt=login`, and the check at the callback refuses
   a token whose `auth_time` is earlier than the moment the core sent this browser to sign in, with
   the minute allowed between clocks (`NOT_PROVED_NOW`). How recent: "since this sign-in began",
   which needs no number. The owner may choose otherwise. Because of the minute allowed, a session
   of the instance that checked the person within the minute before "Sign in" is still taken; at a
   shared workstation that is the person who signed in a moment ago.
4. **A re-check takes any token of the session that is in date** (from the review), even the token
   of the sign-in itself for the five minutes that it lasts, and nothing marks a token as the
   token of a sign-in rather than another token of the same instance. Zitadel's access token is
   refused today for what it lacks (for whom it was issued, the factors that were checked, the
   instance's session), not because it says what it is. Step 5 gets
   the token straight from the instance, so nobody else can choose it; it should still ask for a
   token issued just now (`iat`), and decide this together with what two requests do that both
   find a re-check due.
   **Settled in step 5:** a token counts only if it was issued after the core asked for it, with
   the minute allowed between clocks: at the callback, after the sign-in began; at a re-check,
   after the core sent the refresh token (`ISSUED_BEFORE_ASKED`). Two requests that find a re-check
   due at once: see [the re-check](#the-re-check-as-built).
5. **One key seals two kinds of cookie** (from the review). The 2^32 seals of a session key count
   every seal, and the cookie of a sign-in under way is sealed as often as a stranger asks for
   `/api/sign-in/start`. Step 5 must limit that rate, or give that purpose a key of its own.
   **Settled in step 5:** nothing is sealed with the session key itself any more. Each purpose has
   a key of its own derived from it (HKDF-SHA256), and the key of the sign-ins under way changes
   every hour by itself, so a stranger's starts use up neither the sessions' key nor, short of a
   million requests a second, their own.
6. **Where the catalogue comes from.** `InstanceOfAddress.of` takes any reading of the catalogue
   and any address as text. The reading has a public constructor, which the tests of P1-01 use, so
   closing it means changing the routing's code and its tests; that was left out of this step.
   Step 5 passes the routing's own reading and the request's own address
   (`TenantFromAddress.addressOf`), and nothing else.
   **Settled in step 5:** it does, in the one place that asks (`SignInFlow.instanceOf`).

## Session life

| Event | What happens |
| --- | --- |
| Every 5 minutes of a session's use | On the next request the core re-checks: it uses the refresh token at the tenant's instance, checks the new tokens by the same rules, and seals the cookie again. If the instance refuses, the session ends and the request is answered 401 |
| 30 minutes without use | The session has ended. The web app sends the person to sign in again, which is quick with a passkey |
| 12 hours after sign-in | The session has ended, whatever its use |
| The person signs out | The core clears the cookie and ends the session at the instance too. If the instance cannot be reached then, the session stays refused in the tenant's database and the instance is told once it answers ([below](#signing-out-while-the-instance-cannot-be-reached)) |
| An account is deactivated or locked | Refused at the next re-check, so within 5 minutes. Tried for a deactivated account in step 5, and for a locked one in step 6 |
| The instance's session is ended there by other means than Nitasi's sign-out | **Not seen by the core** (found in step 5): Zitadel goes on refreshing. [Known limit 12](#known-limits) |
| The tenant is suspended or closed | Refused on the next request after the core's next reading of the catalogue, so within about a minute, whatever the session ([decision 8](#decisions)) |
| The instance cannot be reached | No one can sign in, and a session cannot pass its next re-check, so signed-in staff are refused within 5 minutes (503, `sign_in_unavailable`). The session is kept, and goes on if the instance answers again before 30 minutes without a re-check have ended it. The core fails closed. Tried against the real Zitadel in step 6. [Known limit](#known-limits) 5 |

Zitadel's own lifetimes are set on each instance by the setup command to match: access and ID
tokens 5 minutes (Zitadel's default is 12 hours), refresh tokens 30 minutes without use and 12
hours in all. OpenID Connect back-channel logout, by which the instance would tell the core at once
that a session ended, is not built: it would need a store of ended sessions, and the 5-minute
re-check covers it. Two requests of one session that both find a re-check due must not sign the
person out: step 5 has one of them ask and the others wait for its answer
([the re-check, as built](#the-re-check-as-built)).

## Sign-in at the core, as built (step 5)

From step 5 the core signs people in, and serves a tenant's data to a session that it sealed after
a sign-in at that tenant's own instance. `NoSignInYet` is gone: the core's `SignInCheck` is
`SignInFlow.check` in `sa.nitasi.core.tenancy.signin`, which puts step 4's check and sealed
session to use. Nothing in it binds a tenant or reads a tenant's database; the instance of a
request always comes from the request's own address through the routing's own reading of the
catalogue, and nothing else.

### The paths before sign-in

`TenantFromAddress` answers these with no tenant bound, after it has refused an unknown address
(404) and a tenant that is not active (403; sign-out excepted), and only for the method and the exact path below. Any
other method, or the path written any other way, needs a sign-in like every other path.

| Request | What the core does |
| --- | --- |
| `GET /api/sign-in-page` | The customer's names and languages, from the catalogue (P1-01) |
| `GET /api/sign-in/start` | Sends the browser (303) to the instance of its address: the authorisation code flow, scope `openid offline_access`, PKCE (S256), a `state`, a `nonce`, and `prompt=login`, and `ui_locales` when the web app passes `lang=ar` or `lang=en`. What the callback needs is sealed into the cookie of a sign-in under way, `__Host-nitasi-sign-in` (`nitasi-sign-in` on plain HTTP), for 10 minutes. An address with no sign-in is sent to `/?sign-in=unavailable` |
| `GET /api/sign-in/callback` | Checks the answer ([below](#the-callback)), seals the session into `__Host-nitasi-session` for 30 minutes, and sends the browser to `/`. Otherwise to `/?sign-in=failed`, or `/?sign-in=unavailable` when the instance could not be asked. The cookie of the sign-in under way is taken away either way: it is good for one answer |
| `POST /api/sign-out` | Signs the person out at the core and at the instance ([below](#sign-out)), and answers 204, with or without a session |

What the web app is told, for step 7: `/?sign-in=failed` (the sign-in did not count; try again),
`/?sign-in=unavailable` (sign-in cannot be reached now), and for every other path 401
`sign_in_required` (no session, or one that ended), 503 `sign_in_unavailable` (the session's
re-check was due and the instance could not be asked; the session is kept), and 403
`wrong_origin` (below). Why a sign-in was refused goes to the `sa.nitasi.security` log, never to
the browser.

### The callback

In this order, each refusal with a reason of its own in the security log:

1. The browser carries one cookie of a sign-in under way, which opens at this address, was begun
   at most 10 minutes ago, and holds the `state` that the request carries (compared in constant
   time). A sign-in under way at one address does not count at another.
2. The request names no error of the instance, and carries one code.
3. The core exchanges the code at the instance of the address, with the PKCE verifier from the
   cookie and its own key ([below](#reaching-zitadel)).
4. The ID token passes step 4's check, and two more rules that step 5 adds to it: it was issued
   after this sign-in began (`ISSUED_BEFORE_ASKED`), and the person proved who they are after it
   began (`NOT_PROVED_NOW`, on `auth_time`), each with the minute allowed between clocks. A token
   that names a key the list at hand does not hold sends the core for the key list once more.
5. `Session.begin`, sealed for the address, in a cookie that lasts as long as the session can go
   unused. A refused token's refresh token is withdrawn at the instance: nobody else holds it.

### Reaching Zitadel

The core reaches every instance inside the cell, at `NITASI_ZITADEL_API_URL`, never through the
gateway, and names the instance with Zitadel's two headers: `x-zitadel-instance-host`, the
sign-in address that the catalogue gave, and `x-zitadel-public-host`, the host of the issuer that
the core expects (with the port on a developer machine). Zitadel then names the instance exactly as
`NITASI_SIGN_IN_ORIGIN` says ([point 2](#points-for-step-5)). Before it uses an instance's keys the
core asks the instance how it names itself (`/.well-known/openid-configuration`), and an instance
that answers anything else is not used. This shows that Zitadel took the headers as meant, so that
the issuer of its tokens will match; Zitadel builds that name from the header the core sent, so it
does not show by itself which instance answered. That rests on what does: the instance is chosen by
the sign-in address from the catalogue, the core proves itself with that instance's own application
key, and every token must name that application.

- *Key lists* (`/oauth/v2/keys`) are kept for an hour for each issuer and application, and read
  again sooner, at most once a minute, when a token names a key that the list does not hold.
- *The core proves itself* with its key for that instance (`private_key_jwt`): a statement signed
  with RS256, issued by and about the core's application, for the instance's issuer alone, good for
  one minute, with a random `jti`. The key is read from the secrets store
  (`NITASI_SIGN_IN_KEYS_DIR/<name>.json`, under the name that the catalogue records), only if it is
  Zitadel's key file for the very application that the catalogue names; a name from the catalogue
  is only ever a file name there.
- *Answers* are read up to 64 KiB, within 10 seconds. A refusal of the code or of the refresh token
  (400 with `invalid_grant`, or `invalid_request`, which is what Zitadel 4.21 answers for a refresh
  token used already and for an account that is not active) is a refusal. Anything else (another
  error, the core's own key refused, Zitadel in trouble, no answer) is "could not be asked", which
  signs nobody in and signs nobody out.
- Once the instance has answered with tokens, the old refresh token is used up. If the answer then
  cannot be checked, or does not pass, the new refresh token is withdrawn at once: nobody else holds
  it, and it must keep nothing going.

### The re-check, as built

- A session is re-checked when 5 minutes have passed since its last re-check, as long as the
  instance's tokens last. Until then the core does not ask the instance.
- The core sends the refresh token to the instance of the address. The ID token that comes back
  must pass the check of a re-check, and have been issued after the core asked. The session then
  goes on with the instance's new refresh token, sealed into a new cookie.
- If the instance refuses (a refresh token withdrawn or used already, an account deactivated: tried,
  Zitadel answers `Errors.User.NotActive`), the session ends: the cookie is taken away and the
  request answered 401.
- If the instance cannot be asked, the request is answered 503 `sign_in_unavailable` and the
  session is kept, so that the person goes on once the instance answers again, unless 30 minutes
  without a re-check have ended the session by then. The core fails closed either way.
- **Two requests that find a re-check due at once.** The refresh token is good for one re-check
  (found in step 4). So in each copy of the core, one request asks the instance and the others of
  the same session wait for its answer, and the answer is kept for a minute for a request that left
  the browser with the old cookie before the new one arrived. A request that takes its turn just
  after another has finished takes that answer too, and an answer that moved a session on is never
  replaced by an ending, except by signing out. Nobody is signed out because another request of
  their own was first. Across several copies of the core this does not hold: a request
  that reaches another copy with the old cookie is answered 401 ([known limit 13](#known-limits)).

### Sign-out

`POST /api/sign-out`, from a page of the address itself, takes the session cookie away and answers
204, at a suspended or closed tenant's address too. If the request carried a session of an active
tenant, the core also, from inside the cell: waits for a re-check of it that is under way and ends
the session that it gave instead; holds the session's turn meanwhile, so that a re-check that starts
now waits and then finds it ended; asks the instance once more for an ID token, which names the
instance's own session; ends that session (`/oidc/v1/end_session`, with the token as
`id_token_hint` in a form, never in an address), so that the sign-in pages ask again; and withdraws
the refresh token (`/oauth/v2/revoke`). Both are needed: Zitadel 4.21 goes on refreshing after its
session has ended (found in step 5). The copy of the core that signed the person out refuses the
cookie of each of these sessions at once, for six minutes, which covers a cookie that left the
browser before the sign-out and one that a racing re-check gave. At any other copy such a cookie
keeps its session until its next re-check, which the instance then refuses: at most 5 minutes
([known limit 4](#known-limits)).

### Signing out while the instance cannot be reached

Built after step 6, to close what was known limit 14; the owner chose on 12 December 2026 to keep
the record in each tenant's own database. Until the instance is told of a sign-out, it still takes
the session's refresh token, so a copy of the cookie taken before the sign-out would go on at its
next re-check. So when the instance cannot be told (it does not answer, or refuses to withdraw the
token), the core:

- **Keeps the sign-out in the tenant's database**, in `signed_out_session`: for every session of the
  chain that sign-out followed, the hash of the instance's issuer and the refresh token, the same
  key that the re-checks use, never the token itself, until the session would be over anyway (30
  minutes after its last re-check or 12 hours after the sign-in, whichever comes first, and a minute
  more for clocks that differ). A refused copy never re-checks again, so it can never outlast that.
  The table follows the pattern of every tenant table; the core may read, add and delete rows, and
  deletes a tenant's rows that are over when that tenant next records one.
- **Looks there at every re-check**, before it asks the instance. A session found there is ended
  (401, cookie taken away) without asking whether it may go on. Every copy of the core finds it, and
  so does one that has just started. If the tenant's database cannot be read, the re-check is
  answered 503 `sign_in_unavailable` and the cookie kept, as when the instance does not answer.
- **Tells the instance** as soon as it answers: the copy of the core that signed the person out tries
  again every 20 seconds, from memory, until the instance's session is ended and the refresh token
  withdrawn, or the session would be over; and any copy that finds a recorded sign-out at a re-check
  tells the instance with the refresh token that the cookie carried. After a restart only the
  second is left; an unused refresh token is dropped by the instance itself after 30 minutes, and
  the record keeps every copy of the cookie away from it until then.

Sign-out and the re-check run before the request's tenant is bound, so `TenantSignedOutSessions`
binds the session's tenant itself, for one transaction, and only at an address of that same tenant.
It is the second place listed in `TenantBindingPlaces`, agreed by the owner on 12 December 2026.

Two limits remain. At a copy of the core that did not sign the person out, a copy of the cookie
keeps its session until its re-check is due, at most 5 minutes after the sign-out, the same as when
the instance is told ([known limit 4](#known-limits)); looking in the database at every request
instead of every re-check would cost one query per request. And a suspended or closed tenant's
database is refused by the routing, so a sign-out there while the instance cannot be reached is
kept in the memory of one copy of the core only; that tenant's staff are refused at its address
anyway until it is active again.

### Where requests come from

Every tenant's address under the Nitasi domain is the same site for a browser, so the cookie's
`SameSite=Strict` would not stop a page at one tenant's address from sending a request that
changes something to another's, with that other's cookie ([point 1](#points-for-step-5)).
`TenantFromAddress` therefore answers 403 `wrong_origin` to every request but GET, HEAD and
OPTIONS, sign-out included, unless it carries exactly one `Origin`, which is the address's own
(`NITASI_TENANT_ORIGIN`), or, without one, `Sec-Fetch-Site: same-origin`. Browsers send both with
such requests; a request with neither is taken to come from elsewhere. GET, HEAD and OPTIONS are not
checked, so **a module's GET must change nothing** (CLAUDE.md says so); the core gives no CORS
headers, so another page cannot read the answers of GET.

### Who signed in, for modules

`CurrentAccount.get()` gives the account that signed in (`AccountId`, its ID in the tenant's
instance) for the length of a request, the way `CurrentTenant` gives the tenant. Both are bound
together by `TenantBinder.bind(tenant, account, work)`, in `TenantFromAddress` only, and neither
can be bound again further down. An account ID means something only with its tenant. Work that no
person started, such as an event consumer or a scheduled job, has none, and `CurrentAccount.get()`
refuses there. Permissions (P1-04) and the audit log (P1-05) take it from here.

### The session key and the other settings

| Setting | What it is | Developer machine and pipeline |
| --- | --- | --- |
| `NITASI_ZITADEL_API_URL` | Zitadel inside the cell | `http://localhost:8181` (`http://zitadel:8080` in the dev container) |
| `NITASI_SIGN_IN_ORIGIN`, `NITASI_TENANT_ORIGIN` | As for the setup command. The second also decides whether the cookies are `__Host-` and `Secure` | `http://{host}:8180`, `http://{host}:8080` |
| `NITASI_SIGN_IN_KEYS_DIR` | Where the secrets store keeps the core's key for each instance | `local/generated/sign-in-keys` |
| `NITASI_SESSION_KEY` | 32 random bytes in base64. Never in a file of the repository | Made for the machine by the `zitadel-keys` container into `local/generated/core-secrets`, which the `local` profile reads; made up for each run by the tests |
| `NITASI_SESSION_KEY_ALSO_ACCEPTED` | While the key is being changed, the other one | Unset |

None has a default: a core without them does not start. Until the secrets store exists (P1-30),
they come from the environment, as the databases' passwords do. Nothing is sealed with the session
key itself: each purpose has a key of its own derived from it with HKDF-SHA256 (RFC 5869), the
session's, and the key of the sign-ins under way, which changes every hour
([point 5](#points-for-step-5)).

### Found in step 5, with the real Zitadel 4.21

Tried through Zitadel's Session API with the sign-in pages' key, as step 4 did; not yet in a browser.

| What was tried | What Zitadel did |
| --- | --- |
| A sign-in request with `prompt=login`, given a session of the instance that checked the person seconds before | Issued a token. The request shows `prompt` and a `maxAge` of 0, but the token endpoint does not hold to them; `auth_time` is the time of the session's last check |
| Ending the instance's session from inside the cell, with the ID token as `id_token_hint` | Ended it (the Session API no longer finds it), and answered with the way back for a browser |
| Refreshing after that | **Still issued new tokens**, and their access tokens are active. Only withdrawing the refresh token (`/oauth/v2/revoke`) stopped it |
| A refresh token used a second time | Refused (400, `Errors.OIDCSession.RefreshTokenInvalid`). The newer refresh token goes on |
| A refresh after the account was deactivated | Refused (400, `invalid_request`, `Errors.User.NotActive`); after it was reactivated, accepted again |
| Deactivating and locking an account with the sign-in pages' key | Done, for any account ([known limit 11](#known-limits)) |

### Tests

- **Without a network** (`SignInFlowTest`, `ZitadelInstanceCallsTest`, and step 4's tests with the
  two new rules): the start, every rule of the callback, the re-check and its timing, six requests
  that find the re-check due at once, sign-out, the instance not answering, and how the core asks
  Zitadel, against instances that the test stands in for.
- **Against the real Zitadel** (`SignInAtTheCoreIT`, on a cell of its own, with the core exactly as
  it is built but for a test endpoint): a sign-in at each tenant's own address, with the account seen
  by module code; a session refused at another tenant's address, and a code of clinic A's instance
  at clinic B's callback; the re-check after five minutes, four requests at once and a late one; a
  deactivated account; sign-out at the core and at the instance; 30 minutes without use and 12
  hours; a suspended tenant; a sign-in that comes back with nothing asked; the callback's own
  rules; where a request comes from. A session as it would be minutes or hours later is sealed by
  hand with the cell's session key, with the real refresh token in it.
- Each guard that step 5 adds was broken on purpose, one at a time, and a test failed for each; the
  pull request lists them.

**Not tested in step 5:** a real browser on the instance's own sign-in pages (step 6), so neither a
passkey, nor what the pages show for `prompt=login`, nor the `SameSite=Strict` cookie of a sign-in
under way on the way back from the sign-in address; a locked account; the instance unreachable
against the real Zitadel (the tests without a network cover it); several copies of the core;
HTTPS, so neither `__Host-` nor `Secure` in a browser. Step 6 closed the locked account and the
unreachable instance ([below](#the-tests-sign-in-for-real-as-built-step-6)); the browser checks
belong to step 7, which checked `prompt=login` and the cookie on the way back
([below](#found-in-a-real-browser-step-7)).

### The tests sign in for real, as built (step 6)

From step 6 no test gives the core a sign-in of its own making. The stand-in that P1-01 used
(`testSignIn`, `INVALID_TEST_SIGN_IN`, `TestSignInConfiguration` and the `address-test` profile,
by which a header named the tenant) is gone. Every test that starts the core runs it as it is
built, with at most a test endpoint (`test-endpoint`), and reaches a tenant's data only with a
session that the core sealed after a sign-in at that tenant's own Zitadel instance.

**How a test signs in.** Without a browser, as step 5 did: the test does what Zitadel's sign-in
pages do with their own key (`login-client`), checking the synthetic first administrator's
password and authenticator code through the Session API, and what a browser does with the core's
answers: `GET /api/sign-in/start`, the instance's authorisation request, the callback with its
code. The core exchanges the code at the instance and checks the token by every rule, as for a
person. `SignInPagesInTests` (one for the run) and `BrowserAt` in `SignInInTests.kt` hold this.

- **Kept sessions.** Zitadel takes each authenticator code once, and a code lasts 30 seconds, so a
  second sign-in of the same account can wait up to 30 seconds. `TwoTenantCell.web(port)` therefore
  signs each address in once and keeps its session for the run, as a person's browser does
  (`KeptSessions`). The core re-checks each kept session at the real instance every five minutes of
  use, and the test's browser keeps the new cookie. A kept session is signed in afresh only when 25
  minutes have passed since the core last gave it a cookie, before the core's own 30 minutes would
  end it. A request that carries a session to another address, which no browser does, keeps
  nothing of the answer.
- **One check, several sessions.** A sign-in counts only if the person proved who they are after it
  began, with a minute allowed between clocks (rule 14). So one check of the person at the instance
  signs in every browser whose sign-in starts within that minute; the tests that need several
  sessions of one account sign them in that way.
- **Each authenticator is set up while its tenant is made** (`TwoTenantCell.createTenant`), so
  that the first sign-in does not wait for a code the setup used.
- **A session as it would be later** (30 minutes unused, 12 hours old, due for its re-check) is
  the real session, with the instance's real refresh token, sealed again by hand with the cell's
  session key with its times moved back (`TwoTenantCell.asIfEarlier`), as step 5 did. Only its
  times are not real.
- **A session that only a holder of the session key could make** (known limit 3): another
  tenant's real session sealed for this address (`TwoTenantCell.sealedForAnotherAddress`). It is
  how the tests reach the door's own comparison of the tenants (`wrong_tenant`), which a real
  session can no longer reach: a real session does not open at another address.
- **The build rule** `NoPretendSignInRule` names any test class through which Spring could be given
  a sign-in check of the test's own: a component or configuration, a `@Bean` method or a hook
  into the making of a context that refers to `SignInCheck` or `SignIn`, or a field that replaces
  the check with a mock or a test bean. Planted examples show that it names each.
- **Module code that needs the account** that signed in is reached through the address with a real
  session. `SyntheticTenant.bound { ... }` binds the tenant alone, in the test's own process, as
  the module tests always did; it binds no account.

**What changed in the P1-01 tests.** `EndToEndIsolationIT`, `TenantFromAddressIT`,
`TwoTenantsSetupIT` and every `@WithTwoTenants` test now sign in for real. A tenant that they
need to go wrong is made whole by the command first, with its instance, so that its staff can sign
in, and only then sent astray in the catalogue: the clinic listed in a database that does not hold
it, the clinic whose database cannot be reached, the clinic still being set up. A session of
another tenant, carried to an address, is now answered 401 (`sign_in_required`): it does not open
there. The 403 `wrong_tenant` stays behind it, and is reached by the cookie above that only a
holder of the session key could make. `TenantFromAddressIT` also signs in at the hospital's own
domain, at the instance's sign-in address under that domain: the first real sign-in at an own
domain, and that session does not open at the hospital's Nitasi address, nor the other way round.

**New attempts across tenants with real sessions** (`EndToEndIsolationIT`, "a real session reaches
no other tenant in any state"). Seven sessions of clinic A, each signed in for real, are tried at
clinic A's own address, at clinic B's (the same database), at the hospital's (another database)
and at an address that leads nowhere, with a read and with a write; each refusal reaches no code
and writes nothing, and the databases are read afterwards past every barrier:

| Clinic A's session | At clinic A's address | At clinic B's and the hospital's | Nowhere |
| --- | --- | --- | --- |
| Live | Served | 401 | 404 |
| Signed out (a copy of the cookie taken before) | 401 at once | 401 | 404 |
| 30 minutes without use | 401 | 401 | 404 |
| 12 hours after its sign-in | 401 | 401 | 404 |
| Its account deactivated at the instance | Served until its re-check is due (known limit 4), then 401 | 401 | 404 |
| Its account locked at the instance | Served until its re-check is due, then 401 | 401 | 404 |
| Its tenant suspended | 403 `tenant_not_active` | 401 | 404 |

**Gaps of step 5 closed without a browser** (`SignInAtTheCoreIT`). The core's calls to Zitadel go
through a relay that the test can cut (`ZitadelRelay`), a stand-in for the network inside the cell,
so that the real Zitadel stays up for everything else on the machine:

- *A locked account.* Locked at the instance during a session: the session goes on until its
  re-check is due, and is then ended (401, cookie taken away); the instance refuses the refresh
  token of a locked account. Carried to the hospital's address, the session does not open.
  Unlocked, the person signs in again.
- *Zitadel unreachable.* A session not yet due for its re-check goes on; one that is due is
  answered 503 `sign_in_unavailable` with its cookie kept; a new sign-in starts but its callback
  sends the browser to `/?sign-in=unavailable`. Once Zitadel answers again, the same cookie is
  re-checked and goes on, with a new refresh token and the same session of the instance.
- *Signing out while Zitadel is unreachable* takes the cookie away and this copy of the core
  refuses a copy of it at once; but the instance was never told, and its refresh token still
  worked afterwards (known limit 14, closed since: [Signing out while the instance cannot be
  reached](#signing-out-while-the-instance-cannot-be-reached)).

**Run time.** Each cell now signs its tenants in at Zitadel, and `TenantFromAddressIT` builds a
cell with five instances where it had none. What this added to the whole suite is in the pull
request. The whole run, not only the making of each cell, now needs Zitadel up: the kept sessions
are re-checked there every five minutes.

**Not tested in step 6:** a real browser on the sign-in pages, so a passkey, what the pages show
for `prompt=login`, and `SameSite` on the way back (step 7); sessions older than the run by real
waiting rather than by times moved back; several copies of the core; HTTPS.

## The web app's sign-in journey, as built (step 7)

From step 7 the web app is the sign-in journey: the customer's name, "Sign in", back signed in,
sign out, and a calm screen for each way it can go wrong. It is in `web/src/signIn/`: `core.ts`
asks the core, `journey.ts` decides the screen, `screens.tsx` draws it. Every word is in
`web/src/i18n.ts`, in Arabic and in English. Until the app shell exists (P1-21) it is the whole
web app.

### What the web app asks

| Request | Answered | The web app shows |
| --- | --- | --- |
| `GET /api/sign-in-page` | Before sign-in, from the catalogue | The customer's name in the language shown, or in the other if that one is empty, or "Nitasi" if the catalogue has neither |
| `GET /api/signed-in` | After sign-in only (new in step 7) | 200: signed in, as that account. 401: the sign-in screen. 503: the session is kept but its check could not be made. 403 `tenant_not_active`: the customer is paused |
| `GET /api/sign-in/start?lang=ar` or `en` | Before sign-in | "Sign in" is a plain navigation there, in the language shown; the core sends the browser on to the customer's sign-in pages |
| `POST /api/sign-out` | With or without a session | 204: the signed-out screen. Anything else, or no answer: "Sign-out did not complete", still signed in |

`GET /api/signed-in` (`SignedInController`, in `sa.nitasi.core.tenancy.web`) is the one change
to the core. It answers `{"account": "<ID>"}`, never to be kept (`Cache-Control: no-store`), from
`CurrentAccount`, and reads no tenant database. The filter answers it like every path after
sign-in. The person's name lives in the tenant's instance, and the ID token the core keeps carries
only the account's ID (scope `openid offline_access`), so the signed-in screen shows the account's
ID for now. Showing the person's name needs the `profile` scope and a name in the sealed session,
or a call to the instance; it waits for P1-04, which decides what the app shows of a person.

### The screens

| Screen | When | What it says, and what to do next |
| --- | --- | --- |
| Loading | Until both answers are in | A card of placeholders, and "Loading…" for a screen reader |
| Sign in | 401 | "Sign in to" the customer's name, that the sign-in happens on the organisation's own page with a password and a second factor, and "Sign in" |
| Sign-in did not complete (warning) | `/?sign-in=failed` | Try again; if it keeps happening, the administrator. "Sign in again" |
| Sign-in cannot be reached (warning) | `/?sign-in=unavailable` | Try again in a few minutes. "Sign in again" |
| Your session ended (notice) | 401 in a tab that was signed in | Why a session ends (30 minutes without use, 12 hours after sign-in), and "Sign in again" |
| You signed out (success) | After sign-out | Close the page or sign in again |
| Signed in | 200 | "Signed in" with a tick, the customer's name, the account, how long a session lasts, and "Sign out" |
| Sign-out did not complete (warning) | Sign-out answered anything but 204 | Still signed in; try again |
| Sign-in cannot be reached, session kept (warning) | 503 `sign_in_unavailable` | Try again in a moment. "Try again" asks the core again |
| Paused | 403 `tenant_not_active` | The organisation's access is paused; contact the administrator. No button |
| No organisation at this address | 404 | Check the address, or use the organisation's link. No button |
| Nitasi cannot be reached | No answer, or one the web app does not expect, such as 503 `tenant_unavailable` | Check the network, or try again in a few minutes. "Try again" |

- The core's reason on the way back (`?sign-in=…`) is read once and taken off the address, so a
  reload does not say it again.
- **A session that ended is told apart from none** by a mark that the tab keeps
  (`sessionStorage`, `nitasi.signed-in`) while it is signed in. It holds nothing secret. Where the
  browser keeps nothing, the plain sign-in screen shows instead.
- **The web app does not ask on a timer.** Each question counts as use and would keep an idle
  session going past its 30 minutes. It asks again when the person comes back to the tab
  (`visibilitychange`), so they see at once that their session ended.
- The language the person chose is kept in the browser (`localStorage`, `nitasi.language`), so it
  holds across the way to the sign-in pages and back, and is passed on as `lang`.
- A button whose action runs says so ("Opening the sign-in page…", "Signing out…") and cannot be
  pressed twice. Coming back from the sign-in pages with the browser's Back button lets "Sign in" be
  pressed again.
- Arabic first, right to left; the account's ID is set left to right inside it. Every status has an
  icon and words as well as its colour. Touch targets are at least 44 px (the Button primitive).
  The shadcn/ui Card and Skeleton were added for the screens, brought to the tokens.

### On a developer machine

The web app's development server stands where the cell's gateway will (P1-29): on port 8080 at
every tenant's address, passing `/api` on to the core, which the `local` profile moves to port
8090 ([local-development.md](local-development.md#the-web-app)). The page and the core then share
one origin, which the session cookie and the check of where a request comes from need, and the way
back from the sign-in pages, registered at port 8080 by `create-tenant`, reaches the core. In a
cell, the gateway sends a tenant's `/api` paths to the core and everything else to the web app's
image, on the same host.

### Tests

- `web/src/App.test.tsx`: every screen above, each in Arabic and in English, with the core stood in
  for by `fetch`: what is shown, the address "Sign in" goes to, that sign-out is a POST, that a
  failed sign-out keeps the person signed in, that the reason is taken off the address, the return
  to the tab, trying again, the keyboard, and a browser that keeps nothing.
- `SignedInControllerTest`: the answer, `no-store`, and a refusal where nobody signed in.
- The app's tests render it under React's `StrictMode`, as `main.tsx` does. It runs the first
  effects twice in development, which once lost the reason a sign-in came back with (found in the
  browser, below).

### Found in a real browser, step 7

Checked on 12 December 2026 in the desktop app's browser (Chromium) against the local core,
Zitadel 4.21 and its login app, at a synthetic tenant's address
(`demo-clinic-d.nitasi.localhost:8080`, made with `create-tenant` and an invitation):

- **A first administrator's enrolment through the invitation works.** The link opens "Verify user"
  with the code filled in; then the choice of password or passkey, the password, and a second
  factor that cannot be skipped (authenticator app or security key). An authenticator app was set
  up; Zitadel then asked for a code from it before "Welcome", so the first sign-in shows two
  factors too.
- **The `SameSite=Strict` cookie of a sign-in under way survives the way back.** The sign-in
  address (`*.login.nitasi.localhost`) is in the same site as the tenant's address, as decision 2
  intends, so the browser sent the cookie with the callback, and the core let the sign-in count.
  A callback with a made-up `state` came back to `/?sign-in=failed`.
- **`prompt=login` asks for everything again.** With a Zitadel session a minute old from the
  enrolment, the pages still asked for the username, the password and a code from the
  authenticator app. No "choose an account" step appeared.
- **The language: Zitadel's own choice wins over `ui_locales`.** The core sends `ui_locales=ar` or
  `en` (checked). The first sign-in showed Zitadel's pages in Arabic. Once English had been chosen
  on Zitadel's pages, every later sign-in showed them in English, also when the web app asked for
  Arabic. A person who switches language on Zitadel's pages keeps that choice there. Worth knowing
  for P1-04 or a later look at the login app's settings; the web app's own pages follow the
  person's choice in Nitasi.
- The journey, in Arabic and in English: the sign-in screen, "Sign in", back signed in with the
  customer's name and the account, sign-out (204, then 401 with `no-store`), and "Your session
  ended" when the person comes back to the tab after the session ended at the core (ended there by
  a sign-out the page did not know of, in place of 30 minutes' wait). Light and dark, desktop and
  phone width (375 px, nothing wider than the screen), and "Sign out" by keyboard with a visible
  focus ring.
- **One fault, fixed:** the reason on the way back (`/?sign-in=failed`) was taken off the address
  and then lost, because `StrictMode` loads twice in development and the second load showed the
  plain screen. The reason is now kept until the person acts, and the tests run under
  `StrictMode`.

**Not tested in step 7:** a passkey (the desktop app's browser would hand it to Windows Hello,
which needs the person at the machine); a session that ends by itself after 30 minutes or 12 hours
(the core's tests cover the limits; the web app was shown an ended session as above); a locked
account; `/?sign-in=unavailable` from a Zitadel that is really down (the screen is tested with a
stand-in); a suspended tenant after sign-in in a browser (before sign-in it was checked); Safari and
Firefox; a screen reader; HTTPS, so neither `__Host-` nor `Secure` in a browser; the cell's gateway,
which does not exist yet (P1-29).

## Sign-in addresses, as built (step 2)

The catalogue's `tenant_address` table keeps, beside each web address, the sign-in address that
belongs to it (`sign_in_host`, migration `V3__sign_in_address.sql`). `create-tenant` derives it;
nobody types it:

| Web address | Its sign-in address |
| --- | --- |
| The Nitasi address, `demo-clinic.nitasi.sa` | `demo-clinic.login.nitasi.sa` |
| A customer's own domain, `his-hospital.example` | `login.his-hospital.example` |

Each pair is in the same site, as [decision 2](#decisions) needs. `login.nitasi.sa` itself is
kept for Nitasi's own staff, so the command refuses the short name `login`, and refuses an own
domain that is `login.nitasi.sa` or ends in it. It also refuses a name that is taken either way
round: an address that is another address's sign-in address, or a sign-in address that is an
address already, in this tenant or another. Otherwise one customer's sign-in address could lead to
another customer's pages. The table holds what it can by itself: the same address rule as `host`,
a sign-in address is never its own row's address, and each sign-in address belongs to one address.

The core reads the sign-in addresses with the rest of the catalogue, about once a minute, and finds
the one for a request's address with `CatalogueSnapshot.signInAddressOf`. An address with none,
such as one made before this step, cannot be signed in to. `create-development-tenants` gives the
synthetic tenants of an older developer machine theirs when it next runs.

The core's application ID in each instance was planned for this step. It is kept in step 3
instead, which makes the application and so has the ID to keep; a column with nothing to fill it
would prove nothing.

## Setting up a tenant

`create-tenant` ([tenancy.md, "Creating a tenant"](tenancy.md#creating-a-tenant-step-8)) gains the
tenant's instance. It talks to Zitadel's System API with a key that only the command holds; the
running core never holds it.

1. Before writing anything: the checks it already makes, and that the sign-in address is free.
2. In the catalogue, as today: the tenant as `setting_up`, its addresses, and the sign-in address
   that belongs to each address (built in step 2, [above](#sign-in-addresses-as-built-step-2)).
3. **In Zitadel:** the instance, with its sign-in address as its domain; its settings
   ([below](#settings-of-every-instance)); the core's application in it; the tenant's first
   administrator, and the one-time invitation link that the command prints ([decision 5](#decisions)).
   The application's ID goes into the catalogue. The application's key, which Zitadel makes and
   shows only once, goes into the secrets store under a name that the catalogue records, never the
   key itself, as for the databases' owner credentials today.
4. In the tenant's database, as today: its `tenant` row and first facility.
5. In the catalogue, as today: the tenant becomes `active`.

A tenant still being set up is served nowhere, so a failure part-way leaves nothing open. As today,
each failure is handled by name: what was made in Zitadel is removed again, and if that fails too the
message says which instance is left, served by no address, and how to remove it.

`create-development-tenants` gives each of the three synthetic tenants an instance, with made-up
users whose passwords it makes up and prints; none is written into the repository. The tests make
their own instances and users in the cell they build, as they make their own tenants today.

The tenant's logo is kept in its instance's branding, with the sign-in pages, and set by the
command. The core never loads it, so the cost that kept it out of the catalogue's reading in P1-01
does not arise.

### Settings of every instance

Set by the command, the same for every tenant, from one place in the code:

| Setting | Value |
| --- | --- |
| Second factor | Required for every account: passkey, authenticator app (TOTP) or security key, with recovery codes. No codes by SMS or email |
| Password | At least 12 characters; no forced change |
| Lockout | After 10 failed password or code attempts; unlocked by Nitasi's command |
| Lifetimes | As under [Session life](#session-life) |
| Languages | The tenant's languages from the catalogue, its first as the default |
| Registration | Off: no one creates their own account |
| Token exchange | Off. Zitadel 4 no longer lets it be switched off for an instance (the setting is gone), so the core's application is not given the grant, and the command checks that no one may act as another person (impersonation is off) |
| Branding | Nitasi's colours, read from the web app's design tokens, light and dark, and the tenant's logo ([step 8](#the-sign-in-pages-right-to-left-and-in-nitasis-colours-as-built-step-8)) |
| Corporate sign-in | None. Connected for a customer when one asks, in its instance only |

### Setting up a tenant, as built (step 3)

`create-tenant` takes three more options, all required: `--admin-email`, `--admin-given-name` and
`--admin-family-name`, the tenant's first administrator. Its steps are those listed
[above](#setting-up-a-tenant), with these details:

- **Its own key, its own user.** The command proves itself to Zitadel's System API with a key of
  its own (`nitasi-setup`). That user may make and remove instances and give them domains, and
  nothing inside them: every instance's own interfaces refuse its token. Inside a new instance, the
  command acts as a machine user that Zitadel makes with the instance, with a token that expires
  within the hour. The sign-in pages have a System API user of their own (`login-client`), which may
  do what signing in needs in every instance.
- **The instance.** Its domain is the sign-in address of the Nitasi address, and each own domain's
  sign-in address is added to it. Zitadel also gives every instance a domain of its own making under
  Zitadel's address, from the instance's name. The command names it `tenant.<short name>`, with a
  dot, so that this domain can never be a tenant's sign-in address, which has a single label there.
- **Its settings** are those of the table above, set in one place (`SignInInstances.configure`),
  then read back: if one is not as the table says, the command stops and removes the instance.
- **The core's application** uses the authorisation code flow only, proves itself with a key
  (`private_key_jwt`), never a shared secret, and sends people back only to
  `/api/sign-in/callback` at each of the tenant's addresses. These are written out in full and matched
  exactly. Zitadel takes plain-HTTP return addresses only in its development mode, so that mode is
  on where the tenants' addresses are plain HTTP (developer machines, the pipeline) and off where
  they are HTTPS. Zitadel makes the key and shows it once. The command writes it into the secrets store as `sign-in-<short name>`, readable by its
  owner alone where the file system allows, and the catalogue records the instance, the
  application's client ID and that name (`V4__sign_in_instance.sql`), never the key. The core reads
  the client ID and the name with the rest of the catalogue. Until the cell's secrets store exists
  (P1-29), the store is a directory (`NITASI_SIGN_IN_KEYS_DIR`).
- **The first administrator** is `admin` in the instance's organisation, with the email address
  given. The command prints a one-time invitation link, valid for 72 hours, by which they choose a
  password and a second factor; the person running the command hands it over securely. The link is
  never logged or kept. The synthetic tenants of a developer machine get a made-up password instead,
  printed by `create-development-tenants`; none is written into the repository.
- **If something fails**, what was made is removed again, and the message says so: the instance
  and its key if the tenant's database or the catalogue refuses, and the catalogue's rows if Zitadel
  refuses or cannot be reached. If removing fails too, the message names the instance that is left,
  served by no address. A key already in the store under the tenant's name stops the command before
  it writes anything, so that nothing is overwritten.

The command's settings:

| Setting | What it is | Developer machine and pipeline |
| --- | --- | --- |
| `NITASI_ZITADEL_API_URL` | Zitadel inside the cell, past the gateway | `http://localhost:8181` (`http://zitadel:8080` in the dev container) |
| `NITASI_ZITADEL_AUDIENCE` | Zitadel's own external address, which its System API tokens name | `http://login.nitasi.localhost:8180` |
| `NITASI_ZITADEL_SYSTEM_USER`, `NITASI_ZITADEL_SYSTEM_KEY_FILE` | The command's System API user, and its private key in PKCS#8 PEM form | `nitasi-setup`, its key made by `zitadel-keys` into `local/generated/zitadel` |
| `NITASI_SIGN_IN_ORIGIN`, `NITASI_TENANT_ORIGIN` | How a sign-in address and a tenant's address are reached: `https://{host}` in production | `http://{host}:8180`, `http://{host}:8080` |
| `NITASI_SIGN_IN_KEYS_DIR` | Where each tenant's application key is put | `local/generated/sign-in-keys` |

### The sign-in pages, right to left and in Nitasi's colours, as built (step 8)

Zitadel's sign-in pages (Login V2) are Zitadel's own, with one change that is ours
([decision 4](#decisions)): a patch kept in `sign-in-pages/`, with its own README that says how to
bring it up to date with each release, and the text to offer it back to Zitadel. At the time of
writing Zitadel has two open pull requests on the same subject (#12654, one file; #12081, 176 files),
neither merged; ours builds on the first.

- **Right to left.** The pages' `<html>` takes `lang` and `dir` from the active language: Arabic
  (and Persian, Hebrew, Urdu) read right to left, every other language as before. The active language
  is the one the person's browser asks for, when the instance allows it, and otherwise the instance's
  first language, so an instance whose first language is Arabic opens in Arabic, right to left.
  Spacing, alignment and positions use the logical classes (`ms-`, `pe-`, `text-start`, `end-`,
  `rtl:space-x-reverse`), so each mirrors by itself.
- **Names, codes, numbers and addresses stay left to right.** Every text field is laid out left to
  right and sits at the reading start of the line, so an email address, a code or a password reads as
  it is written; the signed-in name, the authenticator URI and the address bar carry `dir="ltr"`.
- **Colours.** Set in each instance's branding by `SignInInstances.configure`, and read back there:
  the primary, page, text and warning colours, light and dark, are `primary`, `canvas`, `ink` and
  `critical` of `web/src/styles.css`. The file is copied into the command by the build
  (`processResources`); no colour is written in the Kotlin code, and a test reads the file its own
  way and compares. The theme follows the person's device (`THEME_MODE_AUTO`). Zitadel builds the
  rest of the palette (hover, borders) from these four.
- **The logo.** `create-tenant` takes `--logo=<file>`, a PNG, JPEG or SVG of at most 512 KB, and
  uploads it as the instance's light and dark logo. A tenant without one shows none. The logo is
  served by the instance at its own sign-in address (`/assets/v1/…`), so the gateway must pass that
  path as well as the sign-in pages (P1-29).
- **A password meter and calm rules.** Where a password is chosen: a four-segment meter with a word
  (weak, fair, good, strong), and the rules as a list that shows a dashed circle until a rule is met
  and then a check. There is no red cross before the person has typed.
- **Calm notices.** An error is a soft panel with an icon, an accent on the reading-start edge and the
  message in ordinary text; a notice is the same in the information colour. Colour never stands alone.
- **Two logos on every page.** The customer's, from the instance's branding, and Nitasi's, with a
  tidy placeholder where the customer's is missing. (Nitasi's mark is a stand-in until the brand has one.)
- **A way back** on the Accounts page; the pages that ask for something already carry a Back button.
- **Their colours** are `--nitasi-*` CSS variables that `sign-in-pages/tokens.mjs` writes from
  `web/src/styles.css` at build, so these pages too hold no colour of their own.
- **How it is built.** `compose.yaml` builds `sign-in-pages/Dockerfile` (about four minutes the
  first time): the release's source at a pinned commit, the patch, Zitadel's own build, inside the
  release's own image.

**What this does not do.** The pages' font has no Arabic letters, so the browser draws Arabic in its
own face; the choice of an Arabic face belongs to the design system (P1-22). A tenant's logo cannot
yet be changed after setup, except through Zitadel's own console, which customers never reach
([decision 6](#decisions)). Zitadel's own tests of the pages are not run by our build.

## Zitadel itself

| Part | As decided |
| --- | --- |
| What runs | Zitadel and its sign-in pages, two containers at the same version, the newest v4 patch |
| Its database | Its own, on the catalogue's server ([decision 9](#decisions)); we create the database and its login, then Zitadel's own setup fills it |
| Its master key | 32 bytes, from the secrets store (P1-30). On a developer machine and in the pipeline, a value marked local-only, as the local database passwords are |
| What the gateway exposes | For each sign-in address: the sign-in pages and the OpenID Connect paths only. Never the System, Admin or Management APIs. The core reaches what it needs inside the cell |
| Host names | Zitadel chooses the instance from the request's host, as the core chooses the tenant. The gateway must pass the browser's host on unchanged and drop any `Forwarded` or `X-Forwarded-Host` header a client sent, as [known limit 13](tenancy.md#known-limits) of tenancy.md already requires for the core. Zitadel's sign-in pages go further: they take the instance from `X-Zitadel-Instance-Host` or `X-Zitadel-Forward-Host` before the host itself (`apps/login/src/lib/server/host.ts` at v4.21.0), so the gateway drops every `X-Zitadel-` header a client sent as well. Found in step 1; the local proxy does the same |
| Health | Zitadel's own health paths, on the platform's side only |
| Its events | Sign-ins, failures and second-factor checks are recorded by Zitadel in each instance. P1-02 copies sign-ins and refusals into the core's `sa.nitasi.security` log; the audit log (P1-05) takes them over |

**The version in use is v4.22.0, since 13 December 2026** (v4.21.0 before). That release changes
no file of the sign-in pages, of the packages they use or of the protocol definitions: `apps/login`,
`packages` and `proto` are the same trees at both tags, so `nitasi.patch` applies unchanged and the
pages we build are the same. Its 17 changed files are metrics, the handling of a password change
and a permission query. What this document records as tried with Zitadel 4.21 was not tried again
by hand; the tests that sign in for real ran against 4.22 in the pipeline.

## Known limits

1. **A flaw in Zitadel that reaches the whole installation reaches every tenant's accounts.** An
   instance for each tenant stops flaws inside one instance; it cannot stop one that reaches the
   System API. The answers are those under [Choosing the identity server](#choosing-the-identity-server).
   The core's own check is unaffected: a token still counts only if the instance of the address
   signed it. But an attacker who controls the installation can make such a token.
2. **The setup command's System API key reaches every instance.** It cannot act inside one, but
   it can remove any instance or give it a domain. It is kept in the secrets store, used by the
   command only, and never held by the running core.
3. **The session key reaches every tenant.** Whoever holds it could seal a session naming any
   tenant. Such a cookie is still refused at any address other than its tenant's. The key is kept in
   the secrets store, held by the core alone, and can be changed without signing everyone out. It
   joins [known limit 4](tenancy.md#known-limits) of tenancy.md: whoever takes over the core
   process holds it, and every tenant's application key with it.
4. **Up to 5 minutes' delay.** An account deactivated keeps working until the session's next
   re-check. So does a copy of a session cookie taken before its person signed out, at any copy of
   the core but the one that signed them out: signing out withdraws the refresh token at the
   instance, which refuses the copy at its next re-check.
5. **Zitadel is needed to work.** If it cannot be reached, no one signs in, and signed-in staff are
   refused within 5 minutes. Zitadel runs with several copies (P1-29), and the hospital's
   procedures for working without the system (downtime procedures) cover the rest.
6. **Our copy of the sign-in pages** (`sign-in-pages/`, [step 8](#the-sign-in-pages-right-to-left-and-in-nitasis-colours-as-built-step-8))
   lags each Zitadel release by the time it takes to bring it up to date, until Zitadel takes the change. A security release of the pages is brought over within
   the times of [decision 10](#decisions).
7. **AGPL-3.0**, until a lawyer has confirmed ([decision 11](#decisions)).
8. **The core's application keys do not expire, and nothing changes them yet.** Zitadel allows an
   end date; changing a key without stopping sign-in needs the core to hold two at once, which
   comes with the secrets store (P1-29).
9. **Administering staff later needs its own way in.** The command's machine user in each instance
   stops working within the hour. Adding and removing staff (P1-04) will need its own access to
   each instance.
10. **Zitadel needs some seconds to know a new instance** (found in step 3). Until then its newer
    call to add a domain (`AddCustomDomain`) answers success, does not give the instance the domain,
    and keeps the domain taken even after the instance is removed. The command waits until the new
    instance answers, then uses the older System API call, which refuses an instance it does not
    know and whose domains are freed with the instance. Zitadel's searches lag the same way, which
    the tests allow for.
11. **The sign-in pages' key can sign anyone in** (found in step 4,
    [above](#found-in-step-4-who-enforces-the-second-factor)). Zitadel trusts its sign-in pages to
    have asked for the password and the second factor. Whoever holds the key with which the pages
    prove themselves (`login-client`) can have a token issued for any account of any tenant, and
    can set up a second factor for it. The core's check asks every token to show two factors, which
    catches a fault in the pages but not a holder of that key. With the same key, any account can
    also be deactivated, reactivated and locked (found in step 5). The key is kept in the secrets
    store (P1-30) and held by the sign-in pages alone; the hosting (P1-29) must keep Zitadel's
    Session and User APIs away from everything but those pages.
12. **A session ended at the instance by other means goes on at the core** (found in step 5).
    Zitadel 4.21 goes on refreshing a sign-in after its session of the instance has ended, so the
    core's re-check does not see it. Nitasi's own sign-out withdraws the refresh token as well, and
    a deactivated account is refused within 5 minutes; but a session ended through Zitadel's own
    console, which customers never reach ([decision 6](#decisions)), lasts at the core until its
    30 minutes without use or its 12 hours. When P1-04 builds the administration of users, removing
    someone's access must deactivate the account, or withdraw their refresh tokens, not only end
    their sessions.
13. **Several copies of the core and the re-check.** A refresh token is good for one re-check. Within
    one copy of the core, requests of one session that find a re-check due at once share one
    answer. Across copies they do not: a request that reaches a second copy with the cookie that
    the first copy has just replaced is refused (401), and the web app sends the person to sign in.
    Until the gateway sends each session's requests to one copy (P1-29), or the copies share the
    answers, a cell with several copies of the core will sometimes ask someone to sign in again.
14. **Closed on 12 December 2026.** Signing out while the instance could not be reached did not
    reach the instance (found in step 6): after six minutes a copy of the cookie taken before the
    sign-out was re-checked like any other session and went on. The sign-out is now kept in the
    tenant's database until the instance is told or the session would be over anyway ([Signing out
    while the instance cannot be reached](#signing-out-while-the-instance-cannot-be-reached)).

## How far it scales and what it costs to replace

| Part | How far it scales | Cost to replace |
| --- | --- | --- |
| Zitadel | Instances are rows in one installation, not processes: a new tenant adds no memory. Zitadel's sizing: about 512 MB and under one core per copy, and for its database about one core per 100 requests a second, with 4 cores for the peaks of password checks. Staff sign in a few times a shift, and the re-check is one request per person every 5 minutes, so a cell of a few thousand staff is far below that. Zitadel documents no limit on the number of instances; to be measured (P1-28) | Medium: weeks. The core speaks only standard OpenID Connect. Zitadel's own parts are the setup command's calls and our copy of the sign-in pages. Accounts would move by a new sign-up of each user, because second factors cannot be copied |
| Our copy of the sign-in pages | The release's own stateless server with a patch that changes what it draws, not how much it serves: more copies are added behind the gateway, about 512 MB and under one core each (Zitadel's sizing). An extra image to build and scan: about 4 minutes uncached, needing GitHub and npm | Low: days. Drop the patch if Zitadel takes it ([sign-in-pages/README.md](../sign-in-pages/README.md)); replacing the pages themselves means writing the sign-in flows (decision 4) |
| Sealed cookie sessions | No store, so nothing to scale: any copy of the core opens any cookie. The one exception is a sign-out that the instance could not be told of: a row in the tenant's database that counts for at most 31 minutes and goes at that tenant's next such sign-out, read at each re-check of that tenant's sessions, one indexed query every 5 minutes for each person at work. A cookie is limited to about 4 KB, enough for what it holds: a session is about 700 characters sealed. One key should seal no more than 2^32 cookies, which is NIST's limit for AES-GCM with random nonces (SP 800-38D). A session is sealed again every 5 minutes of use, so 5,000 staff at work around the clock reach that with the sessions' key in about eight years; the session key is changed far more often. The cookie of a sign-in under way has its own key, which changes every hour (step 5). The one thing a copy of the core keeps in memory is the answers of the last minute's re-checks, a few hundred bytes for each session that re-checked; with several copies the gateway should send a session's requests to one copy ([known limit 13](#known-limits)). No new technology: the JDK's own cipher, key derivation (HKDF, JDK 25) and signature check, its HTTP client, and the JSON reader that Spring Boot brings | Low: days. A store can be put behind `SignInCheck` without changing the rest |

## Tests that prove it

- **The check of a sign-in, without a network** (step 4): tokens made in the test with keys of the
  test's own, against each rule: another instance's key, an issuer that differs by one character or
  a final slash, another audience, a missing or wrong `nonce`, out of date, "no signature", a shared
  secret, an altered payload. A cookie altered, cut short, sealed with an old key no longer accepted,
  past its end. Each rule is removed in turn to see a test fail.
- **Against a real Zitadel** (steps 3 to 6), on a developer machine and in the pipeline: a full
  sign-in through the instance's own pages; a token of clinic A's instance sent to the callback of
  clinic B's address; clinic A's cookie sent to clinic B's address and to the hospital's; an account
  deactivated during a session; a session ended at the instance; a tenant suspended during a
  session; the instance stopped during a session.
- **The P1-01 tests with real sign-in** (step 6, [as built](#the-tests-sign-in-for-real-as-built-step-6)):
  `testSignIn`, `INVALID_TEST_SIGN_IN` and `TestSignInConfiguration` are gone, and
  `EndToEndIsolationIT`, `TenantFromAddressIT` and every `@WithTwoTenants` test sign in for real,
  through the same setup that each module's tests use.
- **Signing out while the instance cannot be reached** ([as built](#signing-out-while-the-instance-cannot-be-reached)):
  without a network (`SignInFlowTest`), a copy of the cookie stays refused after the six minutes of
  memory, by another copy of the core and by one just started, the instance is told once it answers,
  and nothing is kept past the session's end; against the real Zitadel (`SignInAtTheCoreIT`), the
  sign-out is in the tenant's database and the instance's session is ended at the core's next turn,
  and a second core that signed the person out and was then stopped leaves the copy refused here,
  where this core tells the instance; and over the two-tenant setup (`SignedOutSessionsIT`), each
  tenant finds its own sign-outs only.
- **The setup command** (step 3): every failure part-way leaves no instance served and no tenant
  open, as `CreateTenantIT` shows for the catalogue and the database today. Each instance has the
  settings of the table above, read back from Zitadel.
- **The screens** (steps 7 and 8): in Arabic and in English; right to left in Arabic. For the sign-in
  pages (step 8), `CreateTenantIT` asks the real pages for an Arabic-first and an English-first
  instance, with and without the browser's own language, and reads the colours and the logo back
  from Zitadel as the pages read them; `BrandColoursTest` holds the colours to `styles.css`.

## Build order

Each step is one pull request with its own tests. Until step 5, the core answers "no sign-in" to
every request as it does today, so no step leaves it less safe. Steps 7 and 8 can run alongside
steps 5 and 6.

| Step | What it delivers | Needs | Model, effort |
| --- | --- | --- | --- |
| 1 | Zitadel and its sign-in pages replace Keycloak on developer machines and in the pipeline, with Zitadel's own database and a local-only master key | | Opus 5.5, medium |
| 2 | The catalogue keeps each address's sign-in address; the core reads them with the catalogue. (The core's application ID, first planned here, moved to step 3) | 1 | Opus 5.5, high |
| 3 | `create-tenant` creates the tenant's instance, its settings, the core's application and the first administrator's invitation, and keeps the application's ID in the catalogue; synthetic tenants get instances and made-up users | 2 | Opus 5.5, high |
| 4 | The check of a sign-in and the sealed session, not yet in use. Reviewed by a fresh session | 2 | Fable 5.2, extra high |
| 5 | Sign-in and sign-out at the core, the re-check, and the account's ID for modules. The real `SignInCheck` replaces `NoSignInYet`: from here the core serves tenant data. Reviewed by a fresh session | 3, 4 | Opus 5.5, high |
| 6 | The pretend sign-in of the tests goes; every test signs in for real; new attempts across tenants with real sessions | 5 | Opus 5.5, high |
| 7 | The web app's sign-in journey: the customer's name, sign in, back signed in, sign out, session ended. In Arabic and English | 5 | Opus 5.5, medium |
| 8 | Zitadel's sign-in pages right to left in Arabic, in Nitasi's colours, and the change offered back to Zitadel | 3 | Sonnet 5.5, medium |

As in P1-01, each guard that a step adds is broken on purpose, one at a time, to see a test fail,
and the pull request lists what failed for each.

## Not part of P1-02

- Permissions inside a tenant, emergency access, and support access by Nitasi staff (P1-04).
- The audit log (P1-05). Until it exists, sign-ins and refusals go to the `sa.nitasi.security` log.
- The app shell: navigation, layout, and choosing the working facility after sign-in (P1-21).
- Screens for managing users (P1-04, P6-10). Until then, Nitasi's own command.
- A command to suspend a tenant. Whichever task builds it also blocks the tenant's instance.
- Connecting a customer's own corporate sign-in. The design allows it, in that customer's instance
  only; it is built when the first customer asks.
- Patients signing in, and the mobile app.
- OpenID Connect back-channel logout ([Session life](#session-life)).

## What P1-02 needs from other tasks

- **Hosting (P1-29):** the sign-in addresses and their certificates; Zitadel's database on the
  catalogue's server; Zitadel with several copies; a gateway that passes the host on unchanged,
  drops client `Forwarded`, `X-Forwarded-Host` and `X-Zitadel-` headers, and exposes only the
  sign-in paths of Zitadel; the core reaching Zitadel inside the cell (`NITASI_ZITADEL_API_URL`);
  and, with several copies of the core, each session's requests sent to one copy
  ([known limit 13](#known-limits)).
- **Secrets store (P1-30):** Zitadel's master key, the setup command's System API key, the session
  key, and for each tenant the key with which the core proves itself to that tenant's instance,
  written there by the setup command.
- **A domain (P0-12):** `nitasi.sa`, under which the addresses and sign-in addresses live.

Until these exist, P1-02 is complete and tested on developer machines and in the pipeline, but not
in production.
