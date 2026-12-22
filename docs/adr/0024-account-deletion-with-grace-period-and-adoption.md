# 24. Account Deletion with Grace Period and Adoption

Date: 2026-12-21

## Status

Accepted - implementation follows the tickets D1–D8 in
`docs/plans/account-deletion-and-privacy.md`.

## Context

Google Play and the GDPR require that a user can delete their account in the
app and on the web. Deleting must not destroy what other users still need:
chats, groups and shared folders live in the tree of their *owner* (ADR 0015,
ADR 0019, ADR 0022). Almost everything is end-to-end encrypted, so the server
cannot copy or re-encrypt content on behalf of anyone, and it cannot verify
the password (it only sees the device key challenge, ADR 0018).

## Decision

1. **Grace period.** A deletion request locks the account at once
   (`DELETION_SCHEDULED`) and removes sessions and push subscriptions. Data
   is purged after 30 days (`account.deletion.grace-period`, default `P30D`).
   Login stays possible and the owner can cancel explicitly with
   `DELETE /users/{userId}/deletion`. Logging in alone does not cancel.
2. **Confirmation.** `POST /users/{userId}/deletion` needs a session
   bound to an **activated** device (`403` otherwise; any session can register
   a new device and answer its challenge) whose challenge is at most 5 minutes
   old (new claim `authTime`, `401 WWW-Authenticate: reauthenticate` otherwise). The client unlocks the
   device key with the password locally before answering a fresh challenge.
   An info mail to the address in the request body is the only
   notification, because the server keeps only the HMAC (ADR 0007).
3. **Adoption.** Chats and groups owned by the deleted user are adopted by a
   counterpart (`POST /users/{callerId}/documents/{documentId}/adoption`).
   The server moves ciphertext (`metadata.enc`, `keys/`, `messages/`) to the
   caller's tree without re-encryption. Key file names and witnesses depend
   neither on owner nor on path (ADR 0009), so they stay valid. A
   `moved-to.json` marker answers `409` (second adoption) and `410` (read).
   Messages of the deleted user are kept.
4. **Shared folders and documents** are not adopted. Recipients are warned
   and can copy them during the grace period; contributions of others are
   re-attached by their client in their own root.
5. **Federated guests** have no tree on this server, so their chats are
   deleted with the account after a warning. No new federation API.
6. **Sweep.** An in-server `ScheduledExecutorService` (hourly) processes
   `index/pending-deletion/{deleteAfter}-{userId}`. The purge is idempotent
   and resumable: `PURGING` lease, blobs, e-mail index, `account.json`, index
   entry. The `Clock` is injectable.
7. **Not deleted:** data in other users' trees (their copies of contact
   exchanges, messages the deleted user wrote there, contributions). Their
   clients show "account deleted".

Storage-side retention (versioning, 30-day lifecycle) is fixed in ADR 0023;
a deleted account is therefore gone about 61 days after the request.

## Consequences

- Other users keep what they need; nothing needs a new key exchange.
- The password check is client-side only. Protection against a stolen cookie
  or an unlocked device; not against XSS or a compromised device. The info
  mail and the grace period are the mitigation.
- Guests on other servers lose chats owned on this server.
- The e-mail index entry blocks re-registration until the purge.
