# 25. Registration Mode `closed` Admits No New Federated Guests

Date: 2026-12-19

## Status

Accepted 2026-12-19 - partly implemented (see "Implementation"). Extends the
registration mode of `docs/plans/registration-mode.md` and ADR 0013.

## Context

`registration.mode` (`RegistrationSettings`, plan
`docs/plans/registration-mode.md`) decides who may create an account on a
server:

- `open`: self-registration and invitations create accounts.
- `invite`: only invitations create accounts. Any registered user may invite.
- `closed`: nobody creates an account. Existing users keep signing in.

A federated guest (ADR 0013) is not an account: decision 3 gives it a
`ForeignUserMapping` id but no home tree, root folder or settings. Still, a
guest reaches a server by the same door as a new local user:

1. A local user invites an unknown address (`POST /users/{id}/contact-requests`).
   `ContactService.invite` mints a placeholder `UserId`, files the request
   under it and mails an invitation link.
2. The invitee opens the link (`GET /invitations/{token}`). `InvitationFilter`
   redirects to `/join`, where they choose "Create an account here" or
   "I already have an account on another server".
3. On the second path, their home server mints an assertion, and
   `GuestSessionService.redeemInvitation` turns it plus the invitation token
   into a guest (amendments A2 to A4 of ADR 0013).

In mode `closed` the first two steps are refused with 403 (plan §3): an
unknown address is not invited, and an invitation link issued earlier stops
working. As a side effect, no new federated guest can arrive either. The
review of the implementation (2026-12-19, finding 2) asked whether that is
intended, and found one gap: `redeemInvitation` does not check the mode, so
a link issued before the switch to `closed` still admits a guest when the
client calls `/federation/accept` directly.

Two readings were possible:

- **Guests are not accounts.** `closed` would only stop local accounts.
  Invitations to unknown addresses stay possible, and `InvitationFilter` and
  `/join` offer only the federated path.
- **Guests are new users of this server.** They get an identity here, hold
  keys here, write into chats and folders here, and cost storage here.
  `closed` stops them like local accounts.

## Decision

### 1. `closed` stops new federated guests

In mode `closed` a server admits **no new federated guest**. The operator who
closes a server closes it to everyone who is not yet known there, local or
foreign. The modes keep their single meaning: `closed` = no new users of
this server, whatever their kind.

- Inviting an unknown address stays refused with 403, also when the
  invitee might later choose their home server. The server cannot know that
  choice at invitation time.
- `GET /invitations/{token}` and `POST /invitations/{token}/registration`
  stay refused with 403. `/join` is not reached, so the federated choice is
  not offered.
- **New:** `GuestSessionService.redeemInvitation` refuses in mode `closed`
  as well. As with local links, the mode is checked on redemption, so the
  switch acts at once on invitations issued up to 7 days earlier.

### 2. Known guests keep their access

A guest that was admitted before the switch keeps signing in:
`GuestSessionService.renew` (no invitation token, only the existing
`ForeignUserMapping`) is not affected by the mode. This mirrors "existing
users keep signing in" for local accounts. Their chats, groups and shared
folders on this server continue to work.

### 3. `invite` and `open` are unchanged

In `invite` and `open`, invitations to unknown addresses are allowed, so the
federated path on `/join` works as before. `invite` does not distinguish
between local and federated invitees.

### 4. Federation in the other direction is unaffected

Local users of a `closed` server can still be guests on other servers: their
home server mints assertions for them (`FederationUserResource`), which
creates nothing on their own server. `federation.enabled` stays a separate
switch; `closed` does not turn federation off.

## Consequences

- One rule for operators: `closed` means nobody new arrives. Federation
  needs no extra configuration to be closed as well.
- A known guest cannot be invited again by another local user while the
  server is `closed`. `ContactService.invite` looks the address up under its
  local placeholder only (see `GuestSessionService.rehome`), and that
  placeholder is not a registered account, so the request is refused with
  403 like any unknown address. Existing exchanges of the guest stay intact.
  If this matters later, `invite` can treat an address with a
  `ForeignUserMapping` as known.
- An invitee on a `closed` server sees the hint "New users cannot be invited
  on this server." on the inviter's side and, on the link routes, a 403
  (plan finding 1 covers a readable page for that).
- Re-opening the server (`invite` or `open`) makes invitations work again,
  including links that are still within their 7 days.

## Implementation

- Done: `ContactService.invite` and `InvitationFilter` refuse in `closed`
  (`RegistrationModeTest`).
- Done: `GuestSessionService.redeemInvitation` checks
  `RegistrationSettings.allowsInvitations()` and refuses with the same
  outcome as an invalid invitation. Test: an invitation token issued in
  `invite`, the mode switched to `closed`, redemption refused; `renew` of an
  existing guest still succeeds.
