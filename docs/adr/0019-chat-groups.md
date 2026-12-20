# 19. Chat Groups

Date: 2026-09-27

## Status

Proposed. Implementation plan: `docs/plans/chat-groups.md`. Builds on ADR 0004,
ADR 0009 and ADR 0015.

## Context

Chats are strictly one-to-one today (ADR 0015): a chat Document is owned by the
inviter of a contact request, its key is derived by both parties via
`ECDH(own private, other public) + HKDF`, and the non-owning party reaches it
through a key entry `{issuer = kid = invitee}` filed under the chat Document -
a direct grant (ADR 0009) that gives them the `member` role.

We want **group chats** with any number of members: shared message history,
sharing images into the group, and a per-message display of the sender.

Constraints and product decisions:

- **Only the creator manages the group** (add members, rename). This matches
  ADR 0004 decision 3: only the `owner` may `PUT` a document or file keys on
  it.
- **Only the creator's own contacts can be added.** Members need not be
  contacts of each other.
- **Joining is explicit**, via an invitation that appears in the 1:1 chat
  between creator and new member.
- **Removing members and leaving a group are out of scope** for this ADR. Key
  slots are write-once and the membership cache in `RolesFilter` is never
  invalidated (ADR 0004 decision 1), so both need their own design.
- The server must stay zero-knowledge, and the access graph at rest must stay
  hidden (ADR 0009).

The derived-key approach of ADR 0015 does not carry over: static-static ECDH
yields a secret for a *pair* of key pairs, there is no equivalent for n
parties.

## Decision

### 1. The group is a document owned by its creator

A group is a Document of type `group` in the creator's tree, a child of their
"chats" Document - like a 1:1 chat Document owned by an inviter. Its encrypted
content is

```
{ type: "group", name, owner, members: UserId[], publicProfiles: { UserId -> publicProfileId } }
```

It is created in one atomic `POST /users/{owner}/documents` together with the
updated "chats" list (a new `groups` entry, see decision 5), with a
self-issued key entry wrapped under the "chats" Document's key - exactly like
the chat Document in ADR 0015 leg 3. Its messages live at
`/users/{owner}/documents/{groupId}/messages`.

The creator learns each member's public-profile id from the metadata of the
1:1 chat with that member.

### 2. The group key is random and distributed over existing 1:1 chats

The creator generates a random AES-GCM-256 **group key**; it is the group
Document's own Document key. To add contact `M`, the creator

1. loads the 1:1 chat key shared with `M` (`contactService.loadChatKey`),
2. updates the group metadata (`members`, `publicProfiles`; `PUT` with
   `If-Match`, retried on `412`),
3. files `{ issuer: M, kid: M, sharedKey: wrap(groupKey, pairChatKey) }` under
   the group Document (`POST .../documents/{groupId}/keys`),
4. posts an invitation message into the 1:1 chat with `M`:
   `{ "type": "group-invitation", groupId, owner, name }`.

Step 3 is the existing `documentService.shareDocument` operation with the
group Document as the shared document. The entry is at the same time

- the **transport** of the group key - only the two parties of the 1:1 chat
  can unwrap it, and
- a **direct grant** (`witness(M, M)`, ADR 0009) that makes `M` a `member` of
  the group Document and its messages sub-resource.

No new handshake, no new key exchange and no server-side key sync are needed.
The key is filed before the invitation is sent, so a join never finds it
missing. A `409` on re-filing is swallowed (already added).

### 3. Joining is a client-side step

The invitation message is rendered in the 1:1 chat with a "Join" action.
Joining

1. loads the group Document from the creator's tree with the own key entry
   (`parentId = self`, `parentKey = pairChatKey`), which yields the group key,
2. adds a `GroupEntry { groupId, owner, name, groupKey }` to the own "chats"
   Document (ETag-guarded read-modify-write, like `updateContact`),
3. shares the own public profile into the group (decision 4).

Keeping `groupKey` in the entry means opening the group needs no detour
through the 1:1 chat. It is protected by the "chats" Document's encryption,
like `ContactEntry.pending.chatKey` (ADR 0015 decision 5).

Not joining leaves the key entry in place: an invited contact can technically
read the group even if they never join. This is accepted until removal exists.

### 4. Shares into a group use one key entry and an Access-Path

A document shared into a group - an image in a message, or a member's public
profile - gets **one** key entry in the sharer's tree:

```
{ issuer: groupOwner, kid: groupId, sharedKey: wrap(documentKey, groupKey) }
```

instead of one `{issuer = kid = recipient}` entry per recipient as in 1:1
chats. Readers send an `Access-Path` header

```
{ "chain": [ { doc, owner: sharer, wrappedBy: groupId },
             { doc: groupId, owner: groupOwner, wrappedBy: groupId } ] }
```

(base64url-encoded; every hop carries `wrappedBy`, the terminus hop is
self-referential like the one `buildAccessPath` emits for folder shares)

which `DocumentRepository.verifyAccess` already accepts: the first hop is
linked by the stored witness `(groupOwner, groupId)`, the second terminates in
the caller's direct grant on the group (or the caller owning it). As a result

- sharing costs one key write regardless of the group size,
- members who join later see documents shared before they joined, consistent
  with them seeing the full message history,
- revoking access to shared documents reduces to revoking group membership.

### 5. The "chats" Document lists groups next to contacts

`ChatListMetadata` gains an optional `groups: GroupEntry[]` next to
`contacts`. Being optional, existing "chats" Documents stay valid; per ADR 0008
there is no data migration anyway.

### 6. No server changes

Everything above uses existing endpoints and authorization rules: the group
Document and its messages are reached via a direct grant, shared documents via
an Access-Path, and all writes are `owner` writes into the writer's own tree
(group metadata and key entries by the creator; shares by the sharer; the
"chats" Document by its owner). `MessageService` accepts messages because the
group Document exists. The server cannot tell a group from a 1:1 chat.

### 7. Federation

The group lives on the creator's server; the creator is always a local
account. Members may be guests (ADR 0013) - they only need `member`-scoped
calls: reading the group Document, reading and posting messages, and
Access-Path reads. Documents a federated member shares into the group stay on
that member's server, as for 1:1 chats today.

## Consequences

- Group chats without new server code, new roles, new endpoints or a new
  handshake; the authorization model of ADR 0004/0009 covers them.
- The group key is transported (wrapped under a 1:1 chat key), unlike the
  derived 1:1 chat key. Security is equivalent: anyone able to open the 1:1
  chat can open the group, and neither has forward secrecy.
- Adding a member requires the creator's client to be online; messaging and
  sharing do not.
- A member can only add contacts to a group they own. Other members appear by
  their public profile, or as an unknown member while their profile is not
  shared yet.
- The access graph at rest gains group edges (`{issuer = member}` under the
  group, `{issuer = groupOwner, kid = groupId}` under shared documents); they
  are hidden by the salted witnesses of ADR 0009 like every other edge.
- Invited but not (yet) joined contacts can read the group.
- **Not covered, needs a follow-up ADR:** removing members and leaving. This
  requires deleting key entries (slots are write-once today), invalidating the
  `RolesFilter` membership cache (never invalidated today, ADR 0004), and
  rotating the group key (key epochs, messages tagged with their epoch) so
  removed members cannot read new content. Transferring or deleting a group
  and member admin rights are also left open.

## Amendment (2026-10-13, F9): federated members

Refines decision 7. Implementation plan: `docs/plans/f9-federated-groups.md`.

- **Every contact can be added**, also one on another server, in both
  directions: the 1:1 chat that carries the invitation may live at the creator
  or at the contact. The member id in the group is the contact's id **on the
  group's server** (`ContactEntry.userId` for a local contact,
  `ContactEntry.localUserId` otherwise, looked up with the contact's address
  like a share grantee).
- **The group's server is part of the entry.** `GroupEntry` carries
  `chatOrigin` (absent = own server) and `self` (own id there and the address
  its mapping is bound to, if known), as `ContactEntry` does. A member from
  another server reads and writes the group as a guest.
- **The invitation says where the group is** (`origin`, relative to the reader
  like in a `shared-document`) if that is not the server of the 1:1 chat. It
  is only followed to a server the contact is known to live on. It also
  carries `address`, the address the inviter registered the member under on
  the group's server (the guest session there is bound to it); the reader
  remembers it before the first access and keeps it in `GroupEntry.self`. A
  malformed address is dropped, then the account's own is used. The assertion
  endpoint only signs addresses the user owns, so a foreign one ends in a 403.
- **Names travel in the group.** `GroupMetadata.memberNames` is the owner's
  snapshot of the display names of members whose public profile is not
  reachable through the group. The display order is: loaded profile, snapshot,
  "Unknown member". It is encrypted with the group key like the rest.
- **Deliberate limit:** a member whose home server is not the group's server
  cannot share images or a profile into the group, and so has no avatar there.
  The access path of a share has two hops (document under the sharer, group
  under the owner); only the server that holds both can check it. Reading
  stays possible for everything on the group's server. The way out is
  contributing as a guest on the group's server (ADR 0013 decision 8, F10).
  The button is disabled with a hint; `shareDocumentIntoGroup` refuses.
- **Push** across servers stays out (ADR 0013 A8): the bell of such a group is
  struck through and the notification keyring skips it.

## Amendment (2026-12-20, F10): contributions of members from other servers

Lifts the limit of the F9 amendment for groups. Implementation plan:
`docs/plans/f10-guest-contributions.md`, protocol: ADR 0013 A14.

- **Images** are shared as a **copy** with a new key in the guest's own tree on
  the group's server, with the key entry `{issuer: groupOwner, kid: groupId}`.
  The message names the copy (`owner` = the own id on the group's server) and
  carries no `origin`.
- **Profile copy, one per group.** On opening a group on another server the
  client attaches a copy of the own public profile (name, avatar) if none exists
  yet or the profile changed since (`GroupEntry.profileCopy {documentId,
  revision, announced?}`, revision = ETag of the public profile). The copy is
  remembered **before** it is announced (`announced: false`), so a failed
  announcement is made up for at the next opening instead of attaching another
  copy. It announces the copy with
  a message `{"type":"member-profile","documentId"}` without push (empty
  `notify`). The conversation hides these messages; the reader assigns one to its
  **sender** (set by the server, not forgeable), loads it from the sender's tree
  and lets the newest one of a sender count. A changed profile gets a **new**
  copy; the old one stays (a guest cannot delete; known gap, solved with a later
  deletion of own documents).
- **Display order of a member:** public profile in the group, then profile copy,
  then `memberNames`, then "Unknown member".
- **Known gap:** the announcement is a message, so the server counts it as
  activity: `HEAD …/messages` (`Last-Modified`) moves the group up in other
  members' chat lists after a profile change. The open conversation and its live
  activity ignore it (`isVisibleMessage`); a clean answer would need the server
  to know the message type.
- **Errors when sharing** (413 too large, "you cannot share more files in this
  group" for the guest's quota, anything else) are shown in every chat, not only
  in federated groups. Only an image or file is copied: `attachCopy` refuses
  every other type (a folder would disclose its structure and who it is shared
  with); the share dialog does not list folders anyway.
- `FederatedGroupShareUnsupported` and the disabled button are gone.
