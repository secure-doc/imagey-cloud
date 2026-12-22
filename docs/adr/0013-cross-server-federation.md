# 13. Cross-Server Sharing via Client-Mediated Federation

Date: 2026-09-15

## Status

Accepted 2026-10-06, implemented. Amended by ADR 0015 (decision 7)
and by the implementation review below ("Amendment (2026-10-06)"), which
takes precedence where the two differ. Implementation plan:
`docs/plans/federation.md`.

## Context

`imagey.cloud` and `secure-doc.store` (and their `.cloud`/`www` variants) are
today two brand names in front of **one** backend deployment: both domains
resolve to the same server process, the same `root.path`, the same
`user-ids.json`, and the same `user.mapping.secret` (see
`secure-doc.urls`/`imagey.urls` in
`imagey-server/src/main/resources/META-INF/microprofile-config.properties`).
There is no real server boundary yet, so nothing described below exists.

The question this ADR answers: if `secure-doc.store` (or any third party
running compatible software) were a genuinely independent deployment - its
own storage root, its own `user.mapping.secret`/`document.mapping.secret`,
its own `UserId` space, its own operator - how would a user on one instance
share a contact, a chat, or a document/folder with a user on the other?

Two things make this tractable rather than a ground-up redesign:

- **The end-to-end encryption is already server-agnostic.** A document/folder
  key is wrapped asymmetrically against a recipient's `PublicKey`
  (`Main Key Pair`, ENCRYPTION.md); wrapping does not care which server
  storage the recipient's account lives in.
- **Authorization is already decoupled from account existence.**
  `RolesFilter.hasRole`/`isMember`
  (`imagey-server/src/main/java/cloud/imagey/application/authentication/RolesFilter.java`)
  tests only whether the `UserId` in the session token's `sub` claim has a
  matching grant/witness entry (`DocumentRepository.verifyAccess`, ADR 0009).
  It never checks that the `UserId` belongs to a locally-registered,
  locally-authenticatable account. `AuthenticationFilter` is the *only* place
  that ties a token to a real account
  (`userMappingService.findUserId` + `userRepository.exists`, see
  `imagey-server/src/main/java/cloud/imagey/application/authentication/AuthenticationFilter.java`).

That narrows the whole problem to one question: **how does a foreign user
obtain a valid `AUTHENTICATION`-type token for a `UserId` recognized on the
other server, without going through that server's own email-challenge
login?** Everything downstream - `RolesFilter`, the witness/Access-Path scan
(ADR 0009), `DocumentService`, the `ContactExchange` state machine
(ADR 0004) - needs no change once that token exists.

## Options considered

### Option 1 - server-to-server federation (Matrix/ActivityPub-style)

Servers call each other's APIs directly and vouch for their own users on
every request. Delivery is truly instant regardless of whether either
client is online, because the always-on server process is the delivery
agent.

Rejected for now: it requires a bilateral trust relationship between
operators (discovery, mutual authentication, allow-listing), and it means
`RolesFilter`'s trust boundary has to accept identity claims asserted by an
arbitrary partner server on every request - a materially larger attack
surface than this project's current single-operator, self-hosted-leaning
threat model (ADR 0009's threat model explicitly excludes a compromised
running server) is built for.

### Option 2 - client-mediated bridge with signed identity assertions (chosen)

No server-to-server data-plane traffic at all. A user's own client carries
signed, narrowly-scoped assertions between the two servers - the same shape
as the existing invite-link/token pattern
(`ContactService.invite`/`acceptInvitation`) already uses within one server.
Each server independently decides, per assertion, whether to trust it, by
verifying a signature against a key the *issuing* server publishes at a
well-known URL - the same trust primitive TLS/DKIM/OIDC discovery already
rely on ("I trust what this domain serves over HTTPS"), not a registered
partnership between operators.

Trade-off, discussed in depth before writing this ADR: this buys no true
real-time push. Delivery only happens when a client holding the right
credentials for *both* sides happens to be connected at the right moment.
Today's single-instance system already only offers *poll-bounded* realtime
(no WebSocket/SSE exists anywhere in the codebase; `messageHooks.ts` and
`ContactService.ts` poll) - but within one server, data is written straight
into the recipient's own tree the instant it is sent, so it is simply
sitting there, unpolled, until they connect. Across two independent
servers there is no "recipient's tree" on the sending side to sit in;
nothing moves until a client relays it. The existing invitation e-mail
(`ContactService.invite`) is exactly the right pattern to paper over this:
it is an out-of-band nudge, and the actual transfer happens lazily, next
time a client with a live bridge connects. Acceptable for contacts/document
sharing; a materially worse experience than today's chat if reused
unmodified for chat message delivery.

## Decision

Adopt Option 2. Concretely:

### 1. Federation signing key + discovery

Each server generates its own signing keypair, independent of
`user.mapping.secret`/`document.mapping.secret`, and publishes the public
half at `GET /.well-known/imagey-federation-key`. A verifying server fetches
and caches a partner domain's key the first time it sees an assertion with
that `iss`; this is the one place Option 2 still makes an outbound call to
the partner domain, but it is a rare, cacheable, one-directional read of a
public document - not a stateful integration, and not something a client can
substitute (a client-supplied key would let a malicious inviter impersonate
any domain).

**Rotation and compromise.** Unlike the peppers (Glossary: "no default - the
server refuses to start without it, back it up"), losing this private key
is not catastrophic - it protects nothing at rest, only signs assertions
that already expire within ~60s. Losing it, or simply rotating on a
schedule, just means: generate a new keypair, publish it, done. Because
assertions are short-lived and never persisted, routine rotation needs no
JWKS-style key-ID/overlap scheme - nothing is ever in flight long enough to
outlive a key change. The only real interaction with rotation is the
verifier's cache, bounded by three knobs, no new protocol:

- **Publisher-set `Cache-Control: max-age`** on the `.well-known` response
  (default on the order of an hour); an operator can shorten it during an
  incident.
- **Verifier-enforced ceiling** on the TTL it honours regardless of what the
  publisher sends - the actual security property (a bounded exposure
  window after compromise) must not depend on the remote party being
  correctly configured.
- **Refetch-on-verification-failure**, at most once per `(domain,
  cached-key)` per a short cooldown (~1 minute) - picks up an
  unannounced/urgent rotation quickly, without reopening the
  domain-cycling cache-bypass problem decision 5 defends against (a
  garbage-signature probe is throttled the same way an unseen-domain probe
  is).

**Compromise's actual blast radius** is narrower than "any user of the
compromised server can be impersonated everywhere": decision 2's check
(assertion `sub` must match the invitation token's subject) still gates a
*first-time* invitation redemption on possessing that separately-issued,
mailed token - a stolen key alone cannot forge a fresh contact. What it
does buy an attacker is minting sessions for `ForeignUserMapping` entries
that **already exist** - impersonating an already-linked foreign contact to
read whatever was already shared with them, bounded by the cache/refetch
window above. Detecting the compromise itself (secret storage, monitoring)
is operator hygiene, out of scope here, same as for the existing peppers.

### 2. The recipient declares their home server, at accept time

The invite step needs no change at all. O invites `bob@gmail.com` exactly
as today; O's client never learns of, or has to guess, a target domain.
`ContactService.invite` mints its usual local placeholder `UserId` for the
recipient, persists the `ContactExchange(INVITED)`, and sends the existing
invitation e-mail with a link to A's own invitation page
(`https://imagey.cloud/invitations/{token}`) - e-mail is already the
universal, domain-agnostic way to reach bob regardless of which
imagey-compatible server he eventually turns out to use, so no discovery
mechanism is needed on the sending side.

The domain question surfaces only where the answer is actually known: when
bob opens the link. A's invitation page offers a second path alongside
"register here" - "I already have an account elsewhere" - and bob names his
home server (B). Proving that identity back to A, without relying on
fragile cross-origin cookies, is a redirect dance in the shape of an OAuth
authorization flow, every hop same-origin:

1. Bob, on A's page, picks B. A redirects to
   `https://secure-doc.store/federated-confirm?returnTo=https://imagey.cloud/invitations/{token}`.
2. Bob authenticates to B normally (same-origin, his regular session). B
   shows "confirm accepting an invitation from arne@imagey.cloud?".
3. On confirm, B mints a short-lived (~60s), single-use, audience-locked
   assertion and appends it to the redirect back to `returnTo`, in the URL
   **fragment** (never sent to any server, forwarded by client-side JS
   only):

   ```json
   {
     "iss": "secure-doc.store",
     "sub": "bob@gmail.com",
     "aud": "imagey.cloud",
     "exp": "<now + 60s>",
     "jti": "<nonce>"
   }
   ```
4. A's invitation page reads the assertion from the fragment and redeems it
   (see decision 4 below) - same-origin call to A.

**Security check that makes the rebind (decision 3) safe:** the invitation
`token` from the e-mail link is itself a JWT whose subject is the invited
address (`tokenService.generateInvitationToken(recipient, ONE_WEEK)`,
mirroring how `AuthenticationFilter` reads it). A only honours the redeemed
assertion if `assertion.sub` equals that address. The invitation token
remains, exactly as today, the sole bearer secret that authorizes accepting
- federation adds no new way to hijack a pending invite, and possession of
a valid federated assertion for some *other* address is not sufficient on
its own. A direct consequence: bob can only redeem federated if his account
on B is registered under the exact address O invited; a different address
on B falls back to registering locally under the invited address, same as
today.

### 3. Foreign principal, not a real account

The one new piece of state: `ForeignUserMapping`, mirroring
`UserMappingService` but keyed by `(domain, address)` instead of
`HMAC(email)`. It mints a stable local `UserId` for a foreign principal
(`bob@gmail.com` as vouched for by `secure-doc.store`) the first time A
needs to name one - in a `ContactExchange.inviter`/`invitee` slot, a key's
`issuer`, or a session token's `sub`. Crucially, **no home tree, root
folder, or Settings document is ever created for this `UserId`** - it is a
label the witness scan and `ContactExchange` machinery can reference, never
something `hasRole("owner", ...)` can meaningfully grant, since there is
nothing at that path for it to own.

The local placeholder `UserId` that `ContactService.invite` eagerly minted
at invite time (decision 2) is superseded, not reused: `ContactExchange`'s
`invitee` is rewritten to the `ForeignUserMapping` id (a plain
`contactRepository.persist` of the updated record, same as every other
state transition - no write-once constraint applies to `ContactExchange`
itself, only to key slots, ADR 0004 decision 2). Any tree already created
for the placeholder is simply orphaned.

This is deliberately not treated as a new problem needing a new mechanism:
an invitation that is never accepted *at all* already leaves the same kind
of orphaned placeholder today, and there is no cleanup for it (no
`@Scheduled` job, no account-deletion endpoint, anywhere in the codebase -
`UserMappingService` entries are permanent once minted, by the same logic).
A `ForeignUserMapping` entry is exactly analogous and equally permanent.
Federation does not regress anything here; it just adds one more way to
reach a leftover-state shape the system already accepts. If a general
reaper for unaccepted invitations / stale mappings is ever justified, it
should sweep the local and federated cases uniformly - nothing here needs a
federation-specific mechanism.

### 4. Federated session exchange (mirrors `AuthenticationFilter`)

One endpoint on A, parallel to `/authentications/{token}`, redeems a
B-signed assertion instead of decoding one of A's own magic-link tokens. It
verifies the signature against B's published key (decision 1), then:

- **First redemption (accepting an invitation):** the request also carries
  the invitation `token` from decision 2. A checks `assertion.sub` against
  the token's subject (the security check above), resolves/mints the
  `ForeignUserMapping` entry, and rebinds the pending `ContactExchange`
  (decision 3).
- **Later requests (using access already granted):** no invitation token
  involved - the `(domain, address)` pair already resolves to a stable
  `ForeignUserMapping` entry from the first redemption, so this step is a
  pure lookup.

Either way, the endpoint finishes by calling the existing
`tokenService.generateAuthenticationToken(user, ...)` for the resolved
`UserId` - with a shorter TTL than the local `ONE_HOUR` (see below). From
that point the guest is indistinguishable from a local session as far as
`RolesFilter` is concerned, and the accept call itself is just the
ordinary, unmodified `PUT {userId}/contact-requests/{contact}`
(`ContactResource.updateContactRequest` -> `ContactService.acceptInvitation`),
now authenticated as the freshly-resolved foreign `UserId`.

**Guest token TTL.** Reusing `ONE_HOUR` verbatim undersells one real
difference: this token travels as an `Authorization: Bearer` header
(decision 6), not an `HttpOnly` cookie, since it must survive being
attached cross-origin - it has to sit somewhere JavaScript can read it,
a materially larger exposure surface to XSS-class theft than a cookie a
script can never read. That is the actual argument for a shorter guest
TTL - not "A doesn't control the principal": once A has honestly verified
an assertion, the resulting token is exactly as trustworthy as a local one
for as long as it lives, and a compromised signing key is already bounded
independently (decision 1). It also does *not* help with the separate,
already-flagged `membershipCache` staleness (ADR 0004/0009) - that cache is
keyed by `(owner, document, UserId)`, not by session token, so a shorter
TTL forces a fresh *login*, not a fresh *membership check*.

Given the real risk is bearer-token theft, and renewal is cheap - the
client silently re-mints an assertion from B (a same-origin,
no-interaction call as long as the guest's B session is alive) and
redeems it at A in the background, no visible re-auth - a short,
silently-renewed TTL (on the order of 15 minutes) is the better default
for guest tokens than reusing `ONE_HOUR`.

Guests never reach any endpoint requiring `owner`, and are limited by scope
to what a `member` already needs: reading documents/keys within a granted
subtree (with an `Access-Path` header for nested content, same as any
member, ADR 0009), posting chat messages in a chat they are party to, and
the specific key-filing calls that complete the ECDH/chat-key-sync
handshake (`POST .../documents/{id}/keys`, the chat-key-sync `PUT`).

### 5. Abuse protection for the session-exchange endpoint

This is the one endpoint in the whole design that is reachable without any
prior authentication, and the `.well-known` key fetch it triggers (decision
1) is, structurally, a request to a URL an unauthenticated caller controls
(via `iss`) - the same category of risk as OIDC dynamic issuer discovery or
webhook-URL validation, and it needs the same class of mitigation:

- **Replay:** reject a reused `jti`. The replay cache only needs to cover
  the assertion's own ~60s `exp` window, so it is small and self-evicting -
  no long-lived state.
- **SSRF-hardened key fetch:** `https://` only, on the literal `iss`
  domain; resolve DNS and refuse to connect if the target IP is
  private/loopback/link-local; a short connect/read timeout and a small
  response-size cap (a public key is tiny); run off a bounded
  connection/thread pool so one hanging peer cannot exhaust A's workers.
- **Cache both outcomes.** A resolved key is cached per decision 1's
  rotation/compromise handling. A failed or unreachable lookup is *also*
  cached, briefly (seconds, not hours) - this is what makes domain-cycling
  (attacker rotates through many fake `iss` values) expensive to sustain
  rather than free.
- **Rate limiting:** an ordinary per-source-IP limit on the endpoint, plus a
  separate, tighter limit on *distinct never-seen `iss` values attempted
  per time window* (tracked globally, not per IP) - specifically to blunt
  domain-cycling against the negative-cache defense above.
- **Uniform failure shape.** Invalid signature, unknown domain, expired
  assertion, subject/invitation-token mismatch, and a non-existent
  invitation token should all fail with the same status and comparable
  timing, so the endpoint cannot be used as an oracle to probe which
  invitation tokens exist or are still pending.

None of this needs bespoke new infrastructure - it is the standard shape of
"validate before you fetch a URL supplied indirectly by an untrusted
party." The remaining open point is where exactly this lives operationally
(reused rate-limiting middleware vs. something specific to this endpoint) -
left to the implementation plan.

### 6. Two small changes to existing filters

- **Bearer fallback.** `RolesFilter.filter` currently reads only the
  `token` cookie. Cross-origin guest requests need an
  `Authorization: Bearer <token>` path added alongside it, since third-party
  cookies are unreliable across browsers (Safari ITP, Chrome's phase-out).
- **Scoped CORS**, detailed enough to matter once chat polling is in the
  picture (`messageHooks.ts`/`ContactService.ts` poll on an interval - a
  cross-origin chat means every tick is a cross-origin request):
  - Applies **only** to the `member`-reachable, Bearer-authenticated
    endpoints (documents/keys/chat messages) - never to `owner`-only
    routes, and never to the cookie-authenticated local session at all.
  - On those endpoints specifically, `Access-Control-Allow-Origin: *` with
    no `Allow-Credentials` is the right choice, not a shortcut: since the
    guest token is a bearer credential the caller must already possess and
    attach explicitly (unlike a cookie, it carries no ambient authority),
    an open origin policy adds no CSRF-style risk, and restricting it to a
    fixed set of known frontend origins would reintroduce exactly the
    pairwise-registration burden Option 2 was chosen to avoid.
  - A generous `Access-Control-Max-Age` on the preflight response (up to
    the browser's cap, ~2h in Chromium) - without it, the
    `Authorization` header makes every single poll tick a preflight *plus*
    the actual request, doubling federated chat traffic indefinitely.
  - An explicit, unauthenticated `OPTIONS` responder on these routes -
    preflight requests never carry the `Authorization` header, so it can't
    be handled by the same auth-guarded resource method.
  - The client issues these cross-origin calls with `credentials: 'omit'`
    (cookies would not apply cross-site anyway, and a wildcard origin is
    only permitted without `credentials: 'include'`).
  - A 401 mid-poll (expired guest token) triggers the silent renewal from
    decision 4 and the poll tick simply retries - no new machinery, just
    wiring the existing renewal into the polling loop's error handling.

### 7. Chat has two homes: the exchange's, and the invitee's

`ContactExchange` bookkeeping (INVITED/ACCEPTED/RECEIVED, the public keys)
permanently lives wherever `ContactService.invite` first filed it - on A,
regardless of where either party's real account ends up. The chat
*document*, per ADR 0004 decision 4, is created by the invitee as part of
accepting - and a `ForeignUserMapping` principal has no home tree to create
it in (decision 3). So for a federated pair the chat document can only be
created for real on the invitee's actual home server. If bob is the
invitee, the chat lives on B; O interacts with it as a guest there, using
exactly decisions 1/4/5/6, just with the roles reversed from how they
looked during the invitation itself (there, bob was the guest on A). Which
side ends up hosting a given chat is decided once, by who happened to be
the invitee - not by who initiated contact, and it is symmetric: if bob had
invited O instead, the chat would live on A and bob would be the guest.

**New requirement this surfaces: domain-qualified document references.**
`ContactExchange.chatId` and `publicProfileId` are plain `DocumentId`s
today, implicitly resolved in whichever tree the reader already expects. As
soon as the document they name can live on a different server than the
`ContactExchange` record naming it, that assumption breaks - a client
reading the exchange on A has no way to know it must talk to B instead. Both
fields need a domain component (default: the local server, for
backward-compatible non-federated exchanges); the client-side notion of
"where a document lives" (`DocumentMetadata.owner`, ADR 0004 consequences)
needs the same addition, so it knows which origin and which credential type
(local cookie vs. federated guest bearer) to use for a given document.

**Creation, step by step:** bob's client, holding a guest session on A
(decision 4), reads the pending exchange (`GET .../contact-requests`) to
get O's public key - unchanged, already how the local flow works. It then
creates the chat document for real on B (an ordinary local write, bob is
not a guest on his own server), generates the chat key, wraps a copy for O,
and sends the (now domain-qualified) `chatId` plus the wrapped key back to
A as the ACCEPTED update - same endpoint, same shape, one new field.

**Closing the handshake is a two-step client action, not one.**
`ContactService.confirmReceipt` today does two things in one local
transaction: record the RECEIVED status, and file O's re-wrapped chat key
under the chat document (`documentRepository.create(invitee, chatId, ...)`).
Once the chat document lives on B, A's copy of `documentRepository` simply
cannot reach it - the two things have to happen against two different
servers:

1. O's client tells A "RECEIVED" (bookkeeping only, local session,
   unchanged endpoint) - A recognizes the domain-qualified `chatId` isn't
   local and skips the key-filing step it can no longer do itself.
2. O's client separately files the re-wrapped key directly on B, as a
   guest: `POST {bob}/documents/{chatId}/keys`, the same call already
   scoped into a guest's allowed actions in decision 4. This is the first
   time O touches B at all, so B must resolve/mint its *own*
   `ForeignUserMapping` entry for O first (decision 3's mechanism, run by
   B instead of A - fully symmetric, no special-casing).

**Ongoing messages** are unaffected by any of this beyond decision 6's CORS
detail: `messageHooks.ts` keeps polling and posting exactly as today, just
against B's origin with a federated bearer session for O, silently renewed.

**Sharing an image in the chat needs no change at all.** Today's mechanism
(`SharedDocumentMessage.tsx`) already stores the shared image in the
*sharer's own* root folder and grants the other party a direct-grant key
entry wrapped under the **chat's shared key**, not a freshly negotiated
one - "the owner ... has it in their own root folder ... anyone else only
has the key entry ... wrapped with the chat's shared symmetric key". Since
the chat key is already synchronized across the federation boundary
(decision 7 above), this composes for free: O uploads to his own tree on A
(an ordinary local write) and grants bob's `ForeignUserMapping` id a
direct-grant entry wrapped under the same chat key bob already holds - pure
decisions 1-6, nothing new. Unlike folder contribution (decision 8), the
sharer here always writes into their *own* tree, never someone else's, so
the write-access problem decision 8 exists for never arises.

A subtree granted once for the whole chat, instead of one direct grant per
shared image, was considered and set aside - not merely as a "revisit if
volume grows" optimization, but because it is really just general folder
sharing (see decision 8) applied to chat attachments, and **imagey does not
have folder sharing as a shipped feature yet** (today's sharing is
per-document, via chat, exactly as read above) - `DocumentService`'s
folder-membership plumbing anticipates it (ADR 0004), but there is no
feature yet to extend. Worth reconsidering once/if it exists.

### 8. Contributing to a shared folder needs a scoped exception to decision 3

Prospective - imagey does not have folder sharing as a shipped feature yet
(decision 7's note above); `DocumentService`/ADR 0004 already have the
server-side plumbing for it (a folder's `member`, not just its `owner`, may
add documents to it), so this is worked out now for when that plumbing gets
a feature built on it, not because it is an active gap today.

**The base case - O shares a folder he owns, bob merely reads it, including
nested contents - needs nothing beyond decisions 1-6**, exactly like sharing
a single document: a direct grant, a guest session, and (for nested content)
the client-built `Access-Path` chain verified entirely against A's own
witness data (ADR 0009) - membership there was already decoupled from
account locality, so federation is free here too.

**Contributing a *new* document into somebody else's shared folder is the
one genuinely hard case**, because ADR 0004 decision 3's two-tree write
requires the contributor to own a tree to create the new document in
(`POST /users/{caller}/documents`, `DocumentService.uploadDocument`
persists into `caller`'s own tree) - and a `ForeignUserMapping` principal
has none (decision 3).

An earlier idea - store the new document on the *contributor's own* server
and reference it from the folder's (already domain-qualified, decision 7)
content listing - was considered and rejected: `Access-Path` verification
is inherently single-server, so every *other* member of the folder would
need their own separate direct grant on the contributor's server to see it,
for the folder's whole current *and future* membership. That reintroduces
exactly the O(folder size) write-amplification ADR 0009 rejected Option D
to avoid, and permanently breaks "grant the folder once, everything inside
follows" for any federated contribution.

**The better mechanism: a narrowly scoped exception to decision 3.** A
`ForeignUserMapping` principal may come to own a small number of documents
on the folder's own server (A) - but *only* the ones it directly uploads
via this flow, lazily created on first use, never a root folder, a
Settings document, or registration. `DocumentService.uploadDocument` then
runs completely unmodified: nothing in its path checks account
registration, only `RolesFilter`'s plain string-equality `owner`/`member`
checks (`RolesFilter.java`), so `documentRepository.persist(caller, ...)`
for a foreign `caller` simply creates the storage location on first write,
exactly as it would for any local user. The folder-content update still
lands in O's tree unchanged, and because the new document and its key now
live alongside the rest of the folder on the same server, every other
member - present or future - reaches it through the ordinary witness/
Access-Path machinery, with no per-member grant and no synchronization
burden. "Grant the folder once, everything inside follows" survives fully
intact, including federated contributions.

This does not weaken decision 3's actual safety property: a foreign
`UserId` still can never satisfy `owner` for anything other than the
specific documents it uploaded itself - it was never meant to prevent a
guest from owning *its own* contributions, only from being handed control
of someone else's account-rooted resources.

### What stays unchanged

`PublicKey` wrapping (ENCRYPTION.md), the full `ContactExchange` state
machine (`INVITED`/`ACCEPTED`/`RECEIVED`), chat-key sync (ADR 0004 decision
4), the witness/Access-Path membership model (ADR 0009), and the invitation
e-mail as the offline notification mechanism. `ContactExchange.inviter`/
`invitee` need no schema change - a `ForeignUserMapping`-minted `UserId` is
still just a `UserId` to every existing consumer. `chatId`/`publicProfileId`
do need one - a domain component (decision 7).

Every server that wants to federate needs the same three new pieces
(`.well-known` key publication, the `federated-confirm` redirect page, the
assertion-to-session-token exchange) and nothing operator-specific -
federating with a second or third partner needs no additional integration
work per partner.

## Consequences

- No true real-time delivery across servers; relies on the existing
  invitation e-mail (or an equivalent notification) plus lazy pull next time
  a client bridges both sides. Fine for contacts/document sharing, a
  regression if naively reused for chat.
- One new *unauthenticated-but-signature-verified* endpoint per server (the
  federated session exchange, decision 4) is new attack surface - forging a
  valid assertion needs the partner's private signing key, but the
  `.well-known` key fetch it triggers is structurally an SSRF risk
  (mitigated in decision 5).
- The positive-only, never-invalidated `membershipCache` caveat (ADR 0004,
  ADR 0009 resolved question 9) applies identically to foreign principals -
  no new revocation gap, but no improvement either.
- Purely additive: no change to any existing local flow, no data migration.
- Decision 8 (folder contribution) is prospective, not a fix for a live gap
  - imagey has no shipped folder-sharing feature yet, only per-document
    chat sharing (decision 7). It is worked out now so the mechanism is
    ready if/when that feature lands, not because anything is broken today.
- An accepted version of this ADR would need an implementation plan under
  `docs/plans/`, the way ADR 0009 has
  `docs/plans/hide-access-graph-at-rest.md`.

## Open questions

1. ~~Domain discovery.~~ Resolved: the recipient declares their own home
   server at accept time (decision 2) - the sender never needs to know or
   guess it, and no directory service is needed.
2. ~~Abuse protection~~ Resolved: replay cache, SSRF-hardened key fetch,
   positive/negative caching, and per-IP plus per-unseen-domain rate
   limiting (decision 5). Left open: exactly where this is implemented
   (shared middleware vs. endpoint-specific), for the implementation plan.
3. ~~Federation key rotation/compromise.~~ Resolved: no backup obligation
   (rotation is cheap, nothing at rest depends on the key), verifier-side
   TTL ceiling plus throttled refetch-on-failure bounds the exposure window
   after a compromise, and the actual blast radius is limited to
   impersonating *already-linked* foreign contacts, not forging new ones
   (decision 1).
4. ~~Guest session token TTL.~~ Resolved: shorter than local `ONE_HOUR`
   (~15 min), silently renewed - not because A doesn't control the
   principal (irrelevant once an assertion is honestly verified), but
   because the bearer-token transport (decision 6) is more exposed to
   XSS-class theft than an `HttpOnly` cookie. Does not touch the separate
   `membershipCache` staleness caveat (decision 4).
5. ~~Garbage collection.~~ Resolved: deliberately out of scope. The
   codebase has no account-deletion endpoint and no scheduled cleanup job
   anywhere today, so an unaccepted local invite's placeholder and a
   `UserMappingService` entry are already permanent - a `ForeignUserMapping`
   entry and a rebind-orphaned placeholder tree (decision 3) are the same
   shape of leftover state, not a new one. A future general reaper, if ever
   justified, should cover both uniformly (decision 3).

## Amendment (2026-09-23, ADR 0015)

Decision 7 is superseded in its core premise: the chat is now owned by the
**inviter**, so it always lives on the same server as the `ContactExchange`
(the inviter's home server). Consequences for this ADR:

- There is only one home per chat. The two-step "RECEIVED on A, key filed on
  B as a guest" split of `confirmReceipt` is no longer needed.
- `ContactExchange.chatId` needs no domain component. Domain qualification is
  still needed for the client-side `ContactEntry.owner` and for the
  public-profile ids in the chat metadata.
- A federated invitee accepts, confirms and chats as a guest on the inviter's
  server, using only `member`-scoped calls plus the provisional messages-only
  membership of ADR 0015 decision 4, which compares `UserId`s and therefore
  works for `ForeignUserMapping` principals unchanged.
- The "Sharing an image in the chat" paragraph of decision 7 is unaffected.

## Amendment (2026-10-06, implementation review)

Comparing this ADR with the current code before implementing it turned up six
gaps. The decisions below close them and record the open details settled in
the same review. Where they differ from the decisions above, these win.

### A1. The invitation link no longer registers on open

Today `InvitationFilter` (`GET /invitations/{token}`) creates the account and
sets the session cookie as soon as the link is opened. Decision 2 needs a
choice first ("register here" / "I already have an account elsewhere").
The filter therefore only redirects to an SPA page
(`/invitation?token=...&invited-by=...`). Registration happens after the
choice, in a separate step (`POST /invitations/{token}`). The local
invite-and-register flow is otherwise unchanged.

### A2. Accepting completes on the invitee's home server (replaces decision 2, steps 3-4)

Accepting needs the invitee's private main key (ECDH chat key, ADR 0015) and
their "chats" document. Both exist only in the client on **B's** origin,
because IndexedDB is per origin. A page on A cannot accept for bob.

The flow is reversed:

1. Bob enters his home server on A's invitation page as free text. The client
   normalizes it (no scheme or path, lower case, `https` implied).
2. The client validates it before redirecting. It fetches
   `https://<server>/users/federation/key` (A9) with a short timeout.
   If the server is unreachable, returns no valid key, or is A itself, an
   error is shown next to the input and nothing is redirected. This is a
   usability check only. The security check is the redemption on A
   (decision 4). It needs `Access-Control-Allow-Origin: *` on the key
   response.
3. A redirects to `https://B/federation/accept#invitation=<token>&from=<A>`.
   The invitation token travels in the fragment and never reaches a server.
4. Bob's client on B, logged in same-origin and holding his keys:
   - mints an assertion with `aud = A` at B (A3),
   - redeems it at A cross-origin together with the invitation token, which
     yields a guest token (A4),
   - accepts the contact request at A cross-origin, and
   - stores the `ContactEntry` (with the chat's domain) in its own "chats"
     document on B.

The redirect back to A and the forwarding of an assertion through A's page
are gone. The security check of decision 2
(`assertion.sub == invitationToken.sub`) is unchanged.

### A3. Minting an assertion

`POST /users/{me}/federation-assertions` with body `{aud, email}`:

- `@RolesAllowed("owner")`, cookie session only. A guest session cannot
  mint.
- The server stores addresses only as `HMAC(email)` (ADR 0007), so it cannot
  derive `sub` from `{me}`. The client sends its address, and the server
  checks `userMappingService.findUserId(email) == {me}` before signing. A
  mismatch fails like an unknown user (403). The address is not stored.
- Claims: `iss` (own domain), `sub` (email), `aud`, `exp` (now + 60 s),
  `jti`.
- **Any** session may mint, including sessions not bound to a device
  (ADR 0018). Access to the mailbox is already the trust anchor for accepting
  invitations and for logging in locally. Requiring a bound session would not
  draw a real boundary.

### A4. Guest sessions: own claim and an explicit allowlist (refines decisions 4 and 6)

`RolesFilter` grants `owner` whenever the token's `sub` equals the `{userId}`
in the path. A guest token for the foreign `UserId` X would therefore be
`owner` of `/users/X/...` and could create devices, documents or settings
there. Decision 4 says guests never reach `owner` endpoints, but nothing
enforces that today. From now on:

- Guest tokens carry the claim `guest = <home domain>` and live 15 minutes.
  They are accepted **only** as `Authorization: Bearer`, and a Bearer token
  without the claim is rejected. The cookie path is never used for guests,
  and `AuthenticationTokenRefreshFilter` ignores guest tokens, because
  renewal goes through a fresh assertion.
- For a guest, `RolesFilter` denies `owner`, except on this allowlist, which
  applies only to the guest's own `{userId}`:
  - `GET /users/{self}/contact-requests`
  - `PUT /users/{self}/contact-requests/{contact}` (accept, leg 2)
  - `DELETE /users/{self}/contact-requests/{contact}` (decline)
- Sending contact requests (`POST .../contact-requests`) is **not** on the
  list. A guest cannot invite anybody on A.
- Decision 8 (folder contribution) will later add
  `POST /users/{self}/documents`, restricted to folder targets.
- `member` checks are unchanged. The CORS rules of decision 6 apply to the
  `member` routes and to the allowlist above.

### A5. Rebinding moves both copies of the exchange (refines decision 3)

`ContactRepository.persist` writes each exchange twice, once into each
party's tree, each copy keyed by the *other* party's `UserId`
(`{inviter}/contact-requests/{invitee}.json` and
`{invitee}/contact-requests/{inviter}.json`). Rebinding from the placeholder
`UserId` to the `ForeignUserMapping` id therefore has to:

- write both copies under the new id, and
- delete the two copies keyed by, or stored under, the placeholder. Without
  that, the inviter would list the contact twice.

The foreign principal thus does get a minimal tree on A. It contains only its
`contact-requests` and never a root folder, settings, devices or a
registration marker. Decision 3's "no home tree" is to be read in this sense.
Keys granted to the guest still live in the owners' trees, as for any member.
Any other leftovers of the placeholder stay orphaned, as decision 3 already
accepts.

### A6. How a principal first becomes known on the other server (refines decision 4)

The inviter O needs a guest session on B to read bob's public profile and the
images bob shares into the chat (ADR 0015 §6). O holds no invitation token
for B, so decision 4's "pure lookup" would find nothing. New rule:

- `POST /users/{me}/foreign-principals` with body `{domain, address}`,
  `@RolesAllowed("owner")`, returns the `UserId` of that foreign principal,
  creating it if needed. Bob's client calls this while accepting, before it
  grants O a key on B.
- `ForeignUserMapping` entries are created **only** by redeeming an invitation
  (A) or at the explicit request of a local user (B). Redeeming an assertion
  without an invitation token is a lookup only: an unknown
  `(domain, address)` fails like any other invalid redemption
  (decision 5, uniform failure shape). A stranger cannot make a server create
  an identity for them.
- Storage mirrors `UserMappingService` (ADR 0007/0010): one object per
  mapping at `index/foreign/<HMAC(domain | address)>`, keyed with
  `user.mapping.secret`, created with `putIfAbsent`.

### A7. Configuration and local testing

- `federation.enabled` (default `false`). Without it, none of the new
  endpoints is reachable, and the invitation page offers no "account
  elsewhere" option.
- `federation.insecure-domains` (default empty). Domains for which the key
  fetch of decision 5 may use `http` and private addresses. Used only by the
  two-server E2E setup (`imagey.localhost` / `securedoc.localhost`), never in
  production.

### A8. Notifications

There is no push across servers (ADR 0020). A guest polls. The UI shows this
per chat: in the chat list and the chat header, the bell is **crossed out**
for a chat that lives on another server (`ContactEntry` domain differs from
the own domain). For groups, the group's server decides. This only affects
the guest's side. A federated 1:1 chat lives on the inviter's server
(ADR 0015), so the inviter still gets push for messages the guest posts.

### A9. Endpoint paths (replaces the `.well-known` URL of decision 1)

The key is published at **`GET /users/federation/key`**, not at
`/.well-known/imagey-federation-key`. The session exchange of decision 4 is
**`POST /users/federation/sessions`**. Every mention of the `.well-known`
key URL or key fetch above refers to this path.

- `.well-known` (RFC 8615) is a discovery convention for arbitrary third-party
  software. Only compatible servers talk to each other here, so a fixed path
  in the application's own namespace is enough.
- The JAX-RS application is mounted at `/users`, and production nginx already
  forwards `/users/*` to it while serving `/.well-known/` (ACME) from a
  static webroot. Under `/users/federation/...` no nginx rule and no
  `FrontendFilter` exception is needed. The precedent is
  `/users/push/vapid-public-key`. Literal paths take precedence over
  `{userId}`, and `UserId`s are UUIDs, so there is no collision.
- Product names stay out of protocol names (paths, claims, key-derivation
  labels).

### A10. Key format, storage and identity (refines decision 1)

- **ES256 (P-256), published as a JWK Set with exactly one key** whose `kid`
  is its RFC 7638 thumbprint. Assertions carry the `kid` in the JWS header.
  This is no JWKS-style overlap scheme: there is still only one key at a
  time. The `kid` only lets a verifier recognize an unknown key and refetch
  (within the throttle of decision 1) instead of inferring it from a failed
  signature.
- **The private key is stored encrypted in the BlobStore** (AES-256-GCM, key
  from `HKDF-SHA256(authentication.secret, "federation-signing-key")`). Stolen
  storage alone therefore cannot mint assertions, matching ADR 0009's threat
  model. There is no new secret. If `authentication.secret` changes, a new
  key pair is generated, which decision 1 already treats as cheap.
- **One identity per deployment.** A deployment serving several domains
  (`secure-doc.urls`) publishes the same key on each. Its own domains are the
  hosts (with port) of `secure-doc.urls`, and there is no separate
  `federation.domain` setting.
- **The key fetch resolves and vets the addresses itself** (custom DNS
  resolver in the HTTP client) and connects only to the vetted addresses, so
  that DNS rebinding cannot bypass decision 5's private-address check.
  A fetched key is only accepted if its `kid` equals its thumbprint, so a
  refetch for a `kid` the verifier already knows can never yield another key:
  a bad signature is never a reason to refetch.
- **The budget for first-time domains has a part per client.** The domain
  comes from an unauthenticated assertion (decision 4). Of the 30 first-time
  domains per minute, one client address may therefore use 5
  (`federation.key-fetch.new-domains-per-minute-and-client`). **Known limit:**
  several client addresses together can still use up the budget and keep real
  new partners from being resolved during that minute (known domains are not
  affected).

### A11. Invitation entry and federated accept (F7, refines A1 and A2)

- **The link opens a choice page, `/join`.** `GET /invitations/{token}` only
  checks the token and redirects to `/join#token=…&invited-by=…`. The token
  travels in the fragment, so it reaches neither a log nor a `Referer`. The
  page offers "create an account here" and, if this server federates (the
  federation key answers), "I already have an account on another server".
- **Registering is a deliberate click.** "Create an account here" is a form
  `POST /invitations/{token}/registration` answered with the session cookie and
  a `303` into the app. Opening the link - also by a mail client's link scanner -
  registers nobody.
- **The server name is checked in the browser** (normalized to an origin,
  `https` only except `*.localhost`; the federation key is fetched without
  credentials, 5 s timeout, must hold an EC key; the own server is refused)
  and the invitee is redirected to
  `https://B/federation/accept#token=…&invited-by=…&from=<origin of A>`.
- **The invitation survives a login at B.** The app stores it in
  `localStorage` (`imagey.pendingFederatedInvitation`) before anything else
  runs and removes the fragment from the URL; a login by mail link ends on a
  different URL. It is dropped after accepting, declining, cancelling, a user
  switch and after one hour (the token is a bearer secret).
- **The invitee redeems with the address the invitation went to** (chosen from
  the profile's addresses, free input as a way out) and reads the inviter's
  `contactInfo` with it. The chat key is derived with the invitee's id **at A**
  (the guest `userId`), because the inviter derives it with `request.invitee`.
- **The profile pointer travels encrypted.** The invitee's `contactInfo`
  gains `home: { origin, userId }`, so A learns where the invitee's profile
  lives only through the chat key. The server schema does not change.
- **Chat list entries** (`ContactEntry`): `chatOrigin` (where the chat lives,
  absent = own server), `self` (own id at `chatOrigin` and the address its
  mapping is bound to, fed back into the guest-token provider on every load)
  and `profileHome` (from `contactInfo.home`). Chat, messages, profiles and
  shared images across the boundary work since F8 (A12); group membership
  stay out until F9 (A13); push stays out.
- **Residual risk: the inviting server is named by the link.** Anyone can craft
  `https://B/federation/accept#…&from=https://evil.example`. If the victim
  continues, B mints an assertion for the chosen address addressed to that
  server, so it learns the address and the server of the victim. A signature
  over `from` does not help: the attacker controls the key that would verify
  it. Only a trust anchor would (a list of known servers), which a
  decentralised design does not have. The page therefore names the server
  prominently and warns before anything is sent. The assertion is bound to its
  audience (A3), so it is useless anywhere else.
- **Key-derivation labels carry no product name** (`chat-key`,
  `invitation-key`, `device-info`, `notification-keyring`), consistent with A9.

### A12. Federated chat (F8, refines decision 7 and A8)

- **Where, and who we are there.** Every access to a document or a message needs
  two things: the server to talk to and the own `UserId` on it (the `kid` when
  loading a key, the sender of own messages). The own id on a foreign server
  is the id of the guest session there (`GuestSession.userId`), obtained
  through the same single-flight renewal the requests use. For the chat it is
  part of the entry (`ContactEntry.self.userId`).
- **Messages are read and written as a guest of the chat's server.** The chat
  lives on the inviter's server; the invitee polls and posts there with the
  guest token. The sender the server stamps is the guest id, so the view tells
  own messages by that id, not by the id on the home server.
- **A document stays with its sharer.** Sharing is always a key entry on the
  sharer's server, `kid`/`issuer` = the contact's id **there**, wrapped with the
  chat key. For a contact whose chat is elsewhere that is the contact's
  `ForeignUserMapping` on the own server: `ContactEntry.localUserId`. Entries
  from before F8 do not carry it; it is looked up on first use (registering is
  idempotent) and stored. Without an address of the contact (decision 10 of
  F7) nothing can be shared into that chat.
- **`origin` in a `shared-document` message** names the server of the
  document if it is not the chat's: the sender's home when the chat is
  elsewhere. It is **relative to the reader**: absent means "on the chat's
  server", the reader's own origin means "local". It comes from the other party
  and must be a well-formed origin (https, or `*.localhost`), else the message
  is shown as text. Even then it is only followed to a server the contact is
  known to live on (`chatOrigin`, `profileHome.origin`): any other would make
  the client log in there with an address of the user.
- **Detail view and download** carry the same `origin` as query parameter
  (checked the same way, against the contact of `?chat=`), so a deep link or
  reload resolves the document again.
  A loaded document remembers its server (`origin`), so thumbnails and downloads
  reach the right one.
- **Profiles are read live.** The invitee reads the inviter's public profile
  on the chat's server (`kid` = the guest id there), the inviter reads the
  invitee's on its home server (`ContactEntry.profileHome`) as a guest of that
  server; both grants already exist since the accept.
- **The bell (A8)** is shown if push is active on the device: normal for a chat
  on the own server, struck through for a chat on another server. The
  notification keyring continues to skip such chats.
- **Guest-token lifetime is configurable** (`federation.guest-session.ttl`,
  ISO-8601, default `PT15M`) so the end-to-end test can make the renewal
  during polling actually happen. The default is the 15 minutes of A4; a value
  that is not a positive duration stops the server at startup.
- **Not in F8:** groups with members on other servers (F9, A13) and push across
  servers.

### A13. Federated groups (F9, refines decision 7 and A11)

- **A group lives on one server** (its owner's); members from another server
  are guests there, with the own id on it from the guest session
  (`GroupEntry.self`). Details: ADR 0019, amendment of 2026-10-13.
- **An access path is never checked across servers.** It names documents of one
  server and is verified there, against witnesses only that server holds. A
  member from another server therefore cannot share the original into the
  group (the document would stay on their server, out of reach of the check);
  since A14 the member attaches a copy on the group's server instead (decision
  8, F10).
- **The member id is the id on the group's server.** For a contact whose chat
  lives elsewhere it is their `ForeignUserMapping` on the own server
  (`localUserId`), looked up with their address as for shares (A12).
- **`origin` in a `group-invitation`** has the semantics of A12 and the same
  check against the servers the contact is known to live on.
- **Not in F9:** push across servers and contributions of foreign members.

### A14. Guest contributions to groups (F10, refines decision 8 and A13)

Implementation plan: `docs/plans/f10-guest-contributions.md`.

- **Attaching.** `POST /users/{self}/documents` without `folder`, `folderOwner`
  and `folderId` attaches a document to the caller's own tree: document, files
  and the one key entry `{issuer, kid}`; nothing is written to another tree.
  The key entry names the document it belongs to (a group). It is accepted only
  if the caller owns that document or holds a direct grant on it. The target's
  settings document never counts for anyone but its owner (the owner can plant a
  grant in its key slot). For anyone but the owner, a missing target and a
  missing membership both answer `403`, so the call does not disclose which
  documents exist; the owner learns only about its own tree and gets `404` for a
  missing target. `folderOwner` or `folderId` without a `folder` part (or the
  other way round) is a `400`.
- **The allowlist grows by exactly this route.** A guest is `owner` of
  `POST {self}/documents`, and the resource refuses every folder variant for a
  guest (`403`). `PUT {self}/documents/{id}`, `PUT …/files/{cid}` and
  `POST …/keys` stay closed for guests on purpose: a `PUT` on a document creates
  a missing one, and none of the three checks membership or the limits below, so
  a guest could fill the server through them.
- **Limits for guests**: `federation.guest.max-upload-bytes` (default 25 MiB per
  upload, document and files together, `413`) and `federation.guest.max-documents`
  (default 500 documents in the guest's tree, `409`). Local users have none. The
  size is capped before the body is read: CXF parses a multipart body before any
  JAX-RS filter runs and has no limit of its own, so `GuestBodyLimitFilter` (a
  servlet filter on `/users/*`) answers a request with a bearer header whose
  `Content-Length` exceeds the limit plus 1 MiB of framing with `413`, and a
  multipart one without `Content-Length` with `411`. A client that is still
  sending may see the connection closed instead of the status (browsers send
  `Content-Length` for form data). The
  reverse proxy of a deployment should carry a body limit as well. The document
  count is checked before the write, not atomically: parallel uploads at
  `max - 1` can overshoot by the number of requests, which the size limit
  bounds; the limit is soft. A
  guest who stays a member can use up their quota; deleting and removing is
  missing from the groups anyway (ADR 0019).
- **Copy with a new key.** A guest shares an image as a copy: the client reads
  the original, creates a new id, a new document key and new file ids, and
  attaches the copy with the key entry wrapped with the group key. Whoever knows
  the key of a copy learns nothing about the original. A guest never changes
  what was attached.
- **Reads need the chain.** The guest's own copy lies in a tree the guest does
  not own as a user of that server, so it is read with the same Access-Path as
  everybody else's (also by the guest).
- **Not covered:** contributions to shared folders of another server (F10c).

### Consequences of this amendment

- One new endpoint on the home server (A3) and one more owner-scoped endpoint
  (A6), in addition to the three pieces listed under "What stays unchanged".
- `RolesFilter` gains a guest mode. This is the only change to the
  authorization model, and it only narrows what a token may do.
- The local invitation flow changes shape (A1): one more redirect and one
  more request. No stored data changes.


## Amendment (2026-10-15, folder sharing)

Reading a folder of a contact on another server needs no new server code (the
guest session and the Access-Path of A4/A13 suffice, ADR 0022). Contributions
from a guest (F10c) build on ADR 0022 and the `contributions` marker of the ADR
0004 amendment.
