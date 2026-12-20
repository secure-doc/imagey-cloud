# Imagey Cloud Encryption Protocol

Imagey Cloud employs a strict End-to-End Encryption (E2EE) and Zero-Knowledge architecture. The server never has access to unencrypted document contents, metadata, or the encryption keys required to decrypt them. All encryption and decryption operations are performed entirely on the client side.

Below is a detailed overview of the cryptographic protocols and algorithms used.

## 1. User Identity & Key Management

An account is identified on the server by an opaque **UserId** (a random UUID assigned the first time an email address is seen), never by the address itself. The address is resolved to a UserId through a keyed-hash lookup table (`user-ids.json`, HMAC-SHA256 keyed by a runtime pepper); it is otherwise stored only inside the client-encrypted profile document. See ADR 0005-0008.

Every user identity is backed by a two-tiered asymmetric key architecture (ECDH `P-256`): a **Device Key Pair** and a **Main (User) Key Pair**.

### A. Device Key Pair (Per Device)
- **Generation:** Generated locally whenever a user sets up a new device or registers.
- **Private Key Protection:** The Private Device Key never leaves the device. It is encrypted symmetrically using **AES-GCM (256-bit)**. The symmetric key is derived from the user's password using **PBKDF2** (HMAC-SHA-256, 250,000 iterations), using the `deviceId` as the cryptographic salt. The encrypted Private Device Key is stored *locally* on the device (e.g., in `localStorage`).
- **Server Storage:** The Public Device Key is uploaded to the server.

### B. Main / User Key Pair (Per User)
- **Generation:** Generated once when the user registers their first device. This is the primary identity key used to share documents with other users.
- **Private Key Protection:** The Private Main Key is encrypted using an ECDH key agreement. Specifically, it is encrypted via **AES-GCM** using a shared secret derived from the *Private Device Key* of the encrypting device and the *Public Device Key* of the target device. 
- **Server Storage:** The server stores the Public Main Key and the *Encrypted* Private Main Key (which is specifically encrypted for the user's authorized devices).

### C. Authentication / Login Flow
1. The user enters their password on their device.
2. The device derives the symmetric key via PBKDF2 and decrypts its local **Private Device Key**.
3. The device fetches the **Encrypted Private Main Key** from the server.
4. Using its Private Device Key, it derives the ECDH shared secret to decrypt the **Private Main Key**.
5. The decrypted Private Main Key is then kept in memory to encrypt and decrypt document shares.

### D. Adding a New Device (Activation)
When the user logs in from a *new* device, it must be activated by an *existing* unlocked device:
1. The new device generates a Device Key-Pair and stores the password-encrypted Private Device Key locally. It uploads its Public Device Key.
2. The user uses an existing unlocked device to view pending devices.
3. The unlocked device fetches the new device's Public Device Key.
4. The unlocked device encrypts the Private Main Key using the new device's Public Device Key.
5. The newly encrypted Private Main Key is uploaded to the backend, tied to the new device ID.
6. The new device can now fetch this blob and decrypt it using its own Private Device Key.

## 2. Document Encryption

Documents and their associated metadata are encrypted using symmetric cryptography for performance and size efficiency.

- **Symmetric Key Generation:** When a user uploads a new document, the client generates a unique, random **AES-GCM (256-bit)** symmetric key (the "Document Key").
- **Content Encryption:** All document assets (the main image, the small preview, and the thumbnail) are independently encrypted using the Document Key. A random 12-byte Initialization Vector (IV) is generated for each asset and prepended to the resulting ciphertext.
- **Metadata Encryption:** The document's metadata (a JSON object) is also serialized into bytes and encrypted using the same Document Key and a random 12-byte IV. The resulting ciphertext is Base64-encoded and stored as an `encryptedData` string.
- **Server Storage:** The server receives and stores the completely opaque encrypted binaries and the Base64 metadata string. It does not know the true file types, sizes, or names.

## 3. Key Sharing & Document Access

To allow users (including the owner themselves on different devices) to read a document, the symmetric Document Key must be securely distributed to them.

- **Key Wrapping:** A document's Document Key is wrapped by the key of its *parent*: the folder it lives in (Root-Folder Key, sub-folder key, …), or — when shared into a chat — the chat's key. Folder/chat keys are wrapped symmetrically (**AES-GCM**, random 12-byte IV prepended); a key handed to another user's account is wrapped via **ECDH** (sender's Private Key + recipient's Public Key).
- **Server Storage (ADR 0009):** Each wrapped key is one JSON file `documents/{documentId}/keys/{H}.json` where the file name `H = base64url(HMAC(K_name, documentId || kid))` is a function of *both* endpoints, and the content is `{salt, witness, sharedKey}` — no plaintext `issuer` / `kid`. `witness = base64(HMAC(K_witness, salt || issuer || kid))` with a fresh per-file `salt`; `K_name` / `K_witness` derive from the runtime pepper `document.mapping.secret`. `issuer` is the **UserId** of the account whose wrapping key it is; `kid` is the parent document's id (folder/chat), `"0"` (a document's own self key), or a recipient's **UserId**. An offline reader without the pepper cannot join child to parent or group siblings; with the pepper they can only guess-test 122-bit UUIDs. Slots are **write-once** (`POST .../keys`, create-only): re-filing an occupied slot with a *different* `sharedKey` is a `409` (the `salt` / `witness` differ on every write, so only `sharedKey` is compared).
- **Roles:** The server knows only two roles. The **owner** is the account in the URL path. A **member** is an account with a *direct grant* on the document — a key file whose `witness` matches the self-referential `(caller, caller)` pair, which is how every folder / chat / recipient share is filed — or, for a document reached transitively *through* a shared folder, an account that supplies a valid **`Access-Path`** header: a chain of `{doc, owner, wrappedBy}` hops, each verified against the stored witnesses, terminating either in a direct grant or in a hop the caller owns. `MAX_HOPS = 32`; a malformed / oversize header is `400`, a well-formed chain with no terminus is `403`. A member may read the document and its files; only the owner may `PUT`. A member may `POST` a new document into a folder in another user's tree only if the owner gave *that member* the right to contribute to the shared folder the member's Access-Path ends at (a plaintext **contributions marker** named like the member's key file, `PUT .../contributions/{grantee}`, owner only; ADR 0004 amendment) — the right covers everything below that folder; the document lands in *their* tree, the folder's content update in the folder owner's. Without it membership grants reading only, so members of a chat, group or shared image cannot overwrite it. Sharing a folder with a contact is a direct grant on it plus a `shared-folder` chat message (ADR 0022).
- **Individual Encryption:** A key wrapped via ECDH is unique to the sender–recipient pair, so it must be wrapped individually for every account granted direct (non-folder) access.

## 4. Document Decryption

When an authorized user wants to access a document:

1. **Fetch Encrypted Data:** The client fetches the encrypted document metadata and the wrapped key (`GET documents/{id}/keys/{kid}`, response `{ sharedKey }` — the client already knows `kid` and tracks the owner). For a document reached through a contact's shared folder it sends the `Access-Path` chain header it built while walking down from the Root-Folder.
2. **Obtain the Wrapping Key:** If the key was wrapped by a folder/chat key, the client already holds that key (it walked down from the Root-Folder). If it was ECDH-wrapped for this account, the client derives the shared secret from its own **Private Key** and the issuer's **Public Key**.
3. **Unwrap Document Key:** The client decrypts the `sharedKey` via **AES-GCM**, recovering the symmetric Document Key.
4. **Decrypt Content:** Finally, the client uses the Document Key to decrypt the Base64 metadata JSON and the actual document binaries for display. Content lives in the owner's namespace, which the client tracks separately from the key's `issuer`.

## 5. Contact Requests and Chat

Contacts and chats are, like everything else the user owns, also
represented as an encrypted `Document`: each user has a "chats" Document
(referenced from their Settings document, alongside the root document
folder and the profile) whose decrypted content is a
`contacts: { userId, chatId, owner, pending? }[]` array instead of a
dedicated `/users/{id}/contacts` listing endpoint. `owner` is the party that
owns the chat Document - always the **inviter** (ADR 0015) - and is needed to
know where to find it and its key later (step 4). Next to `contacts` it holds
an optional `groups` array for group chats (see §6).

A **chat's key is derived, never transported** (ADR 0015). Both parties
compute it independently from their main key pairs:

```
chatKey = HKDF-SHA-256(
    ikm  = ECDH(ownPrivateMainKey, otherPublicMainKey),
    salt = <empty>,
    info = "chat-key" 0x00 chatId 0x00 inviterUserId 0x00 inviteeUserId)
  -> AES-GCM-256 (extractable, stored as JWK)
```

The chat key *is* the chat Document's own Document key. Each party needs the
derivation only once: they immediately wrap the result under their *own*
"chats" Document key, and that key entry, filed under the chat Document in the
owner's tree with themselves as `issuer`, is what they use from then on. The
owner files theirs when creating the chat; the invitee's is handed to the
server with the acceptance and **filed by the server** once the owner has
created the chat (step 3). Both parties always reach the chat - messages and
in-chat shared documents - through the owner's namespace (`Contact.owner`).

Contact requests are tracked separately, as a transient handshake record -
they are not the durable contact list; once the handshake completes
(`RECEIVED`) they are no longer listed for either side.

1. **Send Request:** User A (the inviter) generates a fresh `chatId` and
   sends a contact request via `POST /users/{A-userId}/contact-requests`
   with `{ invitee: B's email, inviterEmail: A's email, publicKey: A's
   public main key, publicProfileId, chatId }`. The server rejects a
   `chatId` that already names a document in A's tree (`409`), resolves
   (or mints) B's **UserId** so the pending request can be filed in B's
   tree straight away, and stores it with status `INVITED`. `inviterEmail`
   is used only to name A in the invitation mail sent to a not-yet-registered
   B and is not stored. A's public main key is kept on the request itself,
   so accepting it never needs a separate public-key fetch. If B has no
   account yet, the server emails B an `/invitations/{token}` link (`token`
   carries B's email as subject); following it opens a choice page
   (`/join`, the token in the fragment). If B chooses to register here, a
   form `POST /invitations/{token}/registration` makes `InvitationFilter`
   mint B's UserId and redirect into the SPA with `?email=B&userId=<B's
   UserId>&inviter=<A's UserId>`, and accepting the request is the last step
   of B's registration (see `RegistrationDialog` /
   `AuthenticationService.register`). A B with an account on another server
   accepts there instead (ADR 0013 A11): the `contactInfo` B sends back then
   also carries `home: { origin, userId }`, where B's profile lives.
2. **Accept Request:** User B (the invitee) fetches their pending requests
   via `GET /users/{B-userId}/contact-requests` and accepts, or - if B just
   registered via an invite link as described above - accepts as the last
   step of registration instead. Accepting:
   - Derives `chatKey` from B's private and A's public main key.
   - Appends `{ userId: A, chatId, owner: A, pending: { chatKey,
     publicProfiles } }` to B's own "chats" Document (`PUT`, guarded by its
     ETag). The `pending` part lets B use the chat before A has created it.
   - Shares B's public profile into the chat (a key entry wrapped with
     `chatKey`).
   - Sends `PUT /users/{B}/contact-requests/{A}` with `{ inviter: A,
     invitee: B, status: "ACCEPTED", publicKey: B's public main key,
     publicProfileId, sharedKey: <chatKey wrapped under B's "chats" key> }`.
     The server moves the request to `ACCEPTED` and overwrites `publicKey`
     with B's, so A can derive the same chat key. `sharedKey` is opaque to A
     and the server.

   From now on B can already read and post messages at
   `/users/{A}/documents/{chatId}/messages`: the server grants the invitee of
   an `ACCEPTED` exchange naming exactly this `(A, chatId)` a **provisional**
   `member` role for the messages sub-resource only - never for the chat
   document, its keys or files, and never cached, since a decline can still
   withdraw it.
3. **Create the Chat:** User A polls `GET /users/{A}/contact-requests` and
   finds the request now `ACCEPTED`. A derives `chatKey` from A's private and
   B's public main key, creates the chat Document (`{ type: "chat",
   publicProfiles }`) as a child of A's own "chats" Document together with
   the contact entry `{ userId: B, chatId, owner: A }` (one atomic multipart
   `POST /users/{A}/documents`, self-issued key entry wrapped under the
   "chats" Document's key), shares A's public profile into the chat, and
   confirms via `PUT /users/{A}/contact-requests/{B}` with `{ inviter: A,
   invitee: B, status: "RECEIVED" }`. The server requires the chat Document
   to exist (`409` otherwise), files B's `sharedKey` under it
   (`documents/{chatId}/keys/{B}`, issuer `B`) - this grants B the regular
   `member` role from then on - and marks the request `RECEIVED`. A retry
   after a failed confirm finds the contact already in A's "chats" Document
   and skips the creation.
4. **Loading the Chat Key (either side, any time after):** To open a chat,
   a user looks up the matching `Contact` entry in their own decrypted
   "chats" Document, then fetches their key entry from the owner's tree -
   `keys/{chatId's parent}` if they own the chat, `keys/{self}` if not - and
   unwraps it symmetrically with their own "chats" Document key. No ECDH is
   involved at open time. While the chat Document is not accessible yet
   (`401`/`403`/`404` - any other failure is reported as an error), the
   invitee falls back to the contact's `pending` part; as soon as the chat
   Document has loaded, the client removes `pending` from the "chats"
   Document.
5. **Decline:** `DELETE /users/{B}/contact-requests/{A}` marks the request
   `DENIED` (from any status, which also ends a provisional membership).

## 6. Chat Groups

A group chat (ADR 0019) is a Document of type `group` owned by its
**creator**, a child of the creator's "chats" Document, with the decrypted
content `{ type: "group", name, owner, members, publicProfiles }`. Its
messages live at `/users/{owner}/documents/{groupId}/messages`. Only the
creator changes the group (metadata `PUT`, key entries), and only the
creator's own contacts can be added.

A **group key is random and transported** - an ECDH-derived key like a 1:1
chat's only exists for a pair of key pairs. The creator generates an
**AES-GCM-256** key; it is the group Document's own Document key. The creator
files it for themselves like any child of the "chats" Document (self-issued
entry wrapped under the "chats" Document's key), and for every member over the
**1:1 chat** they share:

1. **Create:** The creator uploads the group Document together with the
   updated "chats" list (a new `groups` entry) in one atomic
   `POST /users/{owner}/documents`.
2. **Add a member:** For contact `M` the creator loads the 1:1 chat key
   (§5 step 4), adds `M` to `members` / `publicProfiles` (`PUT` guarded by the
   ETag), files `{ issuer: M, kid: M, sharedKey: wrap(groupKey, pairChatKey) }`
   under the group Document (`POST .../documents/{groupId}/keys`) and then
   posts `{ "type": "group-invitation", groupId, owner, name }` as a message
   into the 1:1 chat with `M`. The key entry both carries the group key -
   only the two parties of that 1:1 chat can unwrap it - and is a direct grant
   (witness `(M, M)`) that makes `M` a `member` of the group Document and its
   messages.
3. **Join:** `M` opens the invitation, loads the group Document from the
   creator's tree with their own key entry (unwrapping it with the 1:1 chat
   key), and appends `{ groupId, owner, name, groupKey }` to their own "chats"
   Document's `groups` - so later opens need no detour through the 1:1 chat.
   `M` then shares their public profile into the group (step 5). An invited
   contact who never joins can technically still read the group, since their
   key entry stays in place.
4. **Messages** are encrypted with the group key, exactly like 1:1 chat
   messages; the server-stamped `sender` identifies the author.
5. **Sharing into a group** (an image, or a member's public profile) files
   **one** key entry on the shared document, in the sharer's tree:
   `{ issuer: groupOwner, kid: groupId, sharedKey: wrap(documentKey, groupKey) }`
   instead of one entry per recipient. Other members read it with the
   `Access-Path` chain `[{ doc, owner: sharer, wrappedBy: groupId }, { doc: groupId,
   owner: groupOwner, wrappedBy: groupId }]` (self-referential terminus hop),
   which ends in their direct grant on the group (or in
   the creator owning it). Members who join later can therefore read documents
   shared before they joined, like the message history.

**Sharing into a chat across servers** (ADR 0013 A12): the document stays on
the server of the sharer, and so does the key entry: `{ issuer: C, kid: C,
sharedKey: wrap(documentKey, chatKey) }` where `C` is the contact's id *on the
sharer's server* (for a contact whose account is elsewhere, its foreign-principal
mapping there), not the id on the chat's server. The reader loads the document
from the sharer's server as a guest, with their own guest id there as `kid`.
The message says where the document lives (`origin`) when that is not the
chat's server.

**Sharing into a group on another server** (ADR 0013 A14): the sharer is a guest
there and has no tree for the original to stay in, so the client makes a **copy**:
a new document id, a new random document key and new file ids, everything
re-encrypted, attached to the sharer's own tree on the group's server with the one
key entry `{ issuer: groupOwner, kid: groupId, sharedKey: wrap(newKey, groupKey) }`.
The key of the original is never disclosed. A member's public profile is copied the
same way, once per group (ADR 0019 amendment).

The server sees no difference between a group and a 1:1 chat; no additional
endpoints or roles exist. Removing members and leaving a group are not
supported yet: they need deletable key entries, invalidation of the
membership cache and a group key rotation (future ADR).

## Cryptographic Primitives Summary

- **Asymmetric Cryptography:** ECDH (Elliptic Curve Diffie-Hellman) with curve `P-256`.
- **Symmetric Cryptography:** AES-GCM with 256-bit keys and 12-byte random IVs.
- **Key Derivation (Password):** PBKDF2 with HMAC-SHA-256, 250,000 iterations.
- **Key Derivation (Chat):** ECDH (`P-256`) + HKDF-SHA-256 bound to chat id and both UserIds (ADR 0015).
- **Group Key:** random AES-GCM-256, wrapped per member with the 1:1 chat key (ADR 0019).
- **Key Formatting:** JSON Web Key (JWK).
