# Implementierungsplan: F8 – Chat über die Servergrenze

Stand: 2026-10-13 · Basis: `main` mit F7 · Grundlage: ADR 0013 Entscheidung 7 („Sharing an image in the
chat“), Amendment A4, A8, A11, ADR 0015 §6 · Gesamtplan `docs/plans/federation.md`

## 0. Ergebnis

Alice (A) und Bob (B) sind seit F7 Kontakte. Der Chat liegt auf A, weil
Alice eingeladen hat. Nach F8:

- Beide **schreiben und lesen Nachrichten**. Bobs Client pollt A als Gast.
- Beide sehen **Name und Avatar** des anderen aus dem öffentlichen Profil,
  live und nicht nur als Snapshot.
  - Bob liest Alice' Profil auf A.
  - Alice liest Bobs Profil auf B, als Gast dort.
- Beide **teilen Bilder** in den Chat und öffnen sie in der Detailansicht und
  per Download.
  - Bobs Bild bleibt auf B, Alice' Bild bleibt auf A (ADR 0013 Entscheidung 7).
- Die **Chatliste** zeigt die letzte Aktivität fremder Chats.
- **Klingel (A8):** In Chatliste und Chat-Kopf ist sie für Chats auf einem
  fremden Server durchgestrichen, für alle anderen normal. Angezeigt wird sie
  nur, wenn Push auf dem Gerät aktiv ist.
- Die **Platzhalter aus F7 §4.7 entfallen**, außer bei Gruppen (F9) und beim
  Notification-Keyring (kein Push über Servergrenzen).

Nicht in F8: Gruppen mit fremden Mitgliedern (F9), Push über Servergrenzen.
Und Einladungen in Gruppen über einen 1:1-Chat mit einem fremden Kontakt
bleiben bis F9 ausgeblendet.

---

## 1. Ist-Zustand (relevant)

**Aus F7 (Branch `federated-invitation`, vor dem Merge noch einmal
prüfen):**

- `ContactEntry` hat neu:
  - `chatOrigin?`: der Server, auf dem der Chat liegt. Dann sind `userId` und
    `owner` IDs auf diesem Server.
  - `self?: { userId, address }`: die eigene ID dort und die gebundene
    Adresse.
  - `profileHome?: { origin, userId }`: wo das Profil des Kontakts liegt.
- Bob auf B für Alice: `userId = owner = aliceA`, `chatOrigin = A`,
  `self = { bobA, adresse }`, `pending.chatKey` bis zum ersten Laden des
  Chat-Dokuments.
- Alice auf A für Bob: `userId = bobA`, `owner = aliceA`,
  `profileHome = { B, bobB }`.
- Beim Annehmen gibt Bob sein Profil für **`aliceB`** frei. Die ID holt er
  über `registerForeignPrincipal`, sie wird aber **nicht gespeichert**
  (`ContactService.acceptForeignInvitation`).
- `rememberForeignAddresses(contacts)` (`src/federation/federationProvider.ts`)
  setzt beim Laden der Chatliste die Adressen im Provider.
- Die Platzhalter aus F7 §4.7 stehen in Chatliste, `useContactProfile`,
  `fillMissing`, Chat-Route und „Mitglied hinzufügen“.

**Bestand auf `main`:**

- `repositoriesFor(origin)` liefert `{ documents, messages, contacts }`, lokal
  oder entfernt mit Gast-Token. Der Provider erneuert bei Bedarf.
- `documentService` (`loadDocument`, `loadDocumentWithKey`, `loadKey`,
  `loadContent`, `shareDocument`, …) und `messageService`
  (`receiveDecryptedMessages`, `sendEncryptedMessage`) nutzen **fest** die
  lokalen Repository-Singletons.
- `contactService.loadChatKey(user, contact, chatsId, chatsKey)`:
  - als Besitzer: `loadDocument(user, chatId, chatsId, chatsKey)`
  - sonst: `loadDocument(contact.owner, chatId, kid = **user**, chatsKey)`
  - Fallback auf `contact.pending`, wenn `isChatNotAccessibleYet(e)`
- `ConversationView`: `isMine = m.sender === userId`. `sender` ist die vom
  **Chat-Server** gesetzte Principal-ID.
- Geteiltes Bild:
  - Nachricht `{"type":"shared-document", documentId, owner}`
    (`parseMessageContent`).
  - Freigabe: `documentService.shareDocument(user, doc, contactUserId,
    chatKey)` schreibt einen Key-Eintrag `issuer = kid = contactUserId`,
    verpackt mit dem Chat-Key, auf dem Server des Teilenden.
  - Anzeige: `SharedDocumentMessage`. Der Besitzer nutzt den Root-Ordner-Key,
    der andere den Chat-Key mit `kid = user`.
  - Detailansicht: `/images/:id?chat=…&owner=…` → `useResolvedDetail` →
    `documentService.loadDocument(owner, id, parentId = user, chatKey)`.
- Profil des Kontakts: `publicProfileService.loadContactProfile(user,
  contactUserId, ppId, chatKey, accessPath?, kidOverride?)`. `ppId` stammt
  aus `publicProfiles` des Chat-Dokuments bzw. `pending`.
- Letzte Aktivität: `HEAD …/messages` (`useLastActivity`).
- Gast-Rechte auf dem Server (F3): `GET` Dokument/Datei/Key,
  `GET|HEAD|POST` Nachrichten. Für Gäste gibt es 403 statt 401, das
  Gast-Token lebt 15 min.

---

## 2. Kernidee: „Wo“ und „als wer“ pro Zugriff

Jeder entfernte Zugriff braucht zwei Angaben:

- **Origin:** auf welchem Server.
- **Eigene ID dort:** als `kid` beim Laden von Keys und für `isMine`.

Das bündelt eine kleine Funktion statt verstreuter Fallunterscheidungen.

### 2.1 `src/federation/whereabouts.ts`

```ts
// Where something lives and who we are there (ADR 0013, F8).
export interface Place {
  origin?: string;   // undefined = own server
  selfId: UserId;    // own UserId on that server
}

// Own server: { origin: undefined, selfId: user }.
// Foreign server: { origin, selfId: <guest userId there> }, resolved via the guest session
// (renews if needed - the userId comes back from the redemption, see GuestSession.userId).
export async function placeOf(origin: string | undefined, user: UserId): Promise<Place>;

// The places of one contact:
export function chatPlace(contact: ContactEntry, user: UserId): Place;      // chat + messages
export async function profilePlace(contact: ContactEntry, user: UserId): Promise<Place & { owner: UserId }>;
```

- `chatPlace` gibt `{ origin: contact.chatOrigin, selfId: contact.self?.userId
  ?? user }` zurück. Das ist **synchron**, denn `self.userId` steht im Eintrag.
- `profilePlace` gibt zurück:
  - mit `profileHome`: `{ origin: profileHome.origin, owner:
    profileHome.userId, selfId: <Gast-ID dort> }`. **Async**, weil Alice'
    ID auf B (`aliceB`) nicht im Eintrag steht und aus der Gast-Session
    kommt.
  - sonst: der Chat-Ort mit `owner = contact.userId`.
- `placeOf` mit fremdem Origin: `guestSessionStore.get(origin)`. Ohne Session,
  oder wenn sie in weniger als 60 s abläuft, wird über den gecachten
  RemoteApiClient erneuert, damit es **dieselbe** single-flight-Erneuerung
  ist wie bei Requests. Dafür ist eine neue API nötig (§9.2):
  - `RemoteApiClient` bekommt `session(): Promise<GuestSession>`. Er gibt die
    gültige Session zurück oder erneuert über den bestehenden `renew()`.
  - `repositoriesFor` reicht das als `ensureSession(origin)` heraus.
  - Danach wird die `userId` aus dem Ergebnis gelesen, nicht aus einem
    älteren `get()`.

### 2.2 Services pro Server

Wie bei den Repositories (F6) werden auch die Services als Factory gebaut:

```ts
export function createDocumentService(documents: DocumentRepository) { … }
export const documentService = createDocumentService(documentRepository);

export function createMessageService(messages: MessageRepository) { … }
export const messageService = createMessageService(messageRepository);

// src/api/servicesFor.ts
export function servicesFor(origin?: string): {
  documents: DocumentService; messages: MessageService;
};
```

- Das Muster ist dasselbe wie in F6 Schritt 1: Die Singletons bleiben, und
  keine bestehende Aufrufstelle muss sich ändern. Ein **eigener Commit ohne
  Verhaltensänderung**, nachgewiesen über eine unveränderte Pact-Datei.
- `servicesFor` cacht pro Origin auf Basis von `repositoriesFor`.
- Interne Aufrufe zwischen den Service-Funktionen (z. B. `loadContent` →
  `fetchAndDecryptContent`) bekommen das Repository durchgereicht, statt das
  Singleton zu verwenden.

---

## 3. Datenmodell-Ergänzung

### 3.1 `ContactEntry.localUserId`

```ts
// The contact's UserId on THIS server, if it differs from `userId` (federated contact whose
// chat lives elsewhere: the ForeignUserMapping here). Grantee for documents we share into the
// chat - they stay on our server.
localUserId?: string;
```

- **Bob** braucht `aliceB` bei jedem Bild, das er teilt, denn das Bild bleibt
  auf B, und der Key-Eintrag ist für `aliceB`.
- **Setzen** (§9.3):
  - In `acceptForeignInvitation` gibt es das Ergebnis von
    `registerForeignPrincipal` schon als `profileGrantee`. F8 reicht es über
    `AcceptContext` bis in den `ContactEntry` durch
    (`makePlaceholderContactEntry` bzw. das Objekt mit `chatOrigin`/`self`).
  - **Für Einträge ohne das Feld** (angenommen vor F8): beim ersten Teilen
    `registerForeignPrincipal(user, host(chatOrigin), contact.email)` aufrufen
    (idempotent) und im Eintrag nachtragen.
  - Fehlt `contact.email`, gibt es kein Teilen in diesen Chat. Der Button ist
    dann deaktiviert, mit Hinweis „Für diesen Kontakt ist Teilen nicht
    möglich“. Das ist die Einschränkung aus F7, Entscheidung 10.
- Alice braucht kein solches Feld. Ihr Chat ist lokal, und Bob hat auf A die
  ID `bobA`, also `contact.userId`.

### 3.2 Nachricht „geteiltes Dokument“: `origin`

```json
{"type":"shared-document","documentId":"…","owner":"…","origin":"https://securedoc.example"}
```

- Wird `origin` gesetzt, liegt das Dokument auf einem **anderen Server als
  der Chat**. `owner` ist dann eine ID auf diesem Server.
- Fehlt `origin`, liegt das Dokument auf dem Server des Chats. Das gilt für
  alle bestehenden Nachrichten.
- **Interpretation immer relativ zum Chat.** Für Bob ist „Server des Chats“
  `chatOrigin` (A), für Alice der eigene Server (A).
- `parseMessageContent` reicht `origin` durch, wenn es eine gültige Origin ist
  (`parseOrigin`). Ein ungültiger Wert lässt die Nachricht als Text
  erscheinen, wie bei kaputtem JSON heute.

Wer setzt `origin`:

| Teilender | Chat liegt | Dokument liegt | `owner` | `origin` |
|---|---|---|---|---|
| Alice | A (eigener) | A | `aliceA` | – |
| Bob | A (fremd) | B (eigener) | `bobB` | `location.origin` von B |

---

## 4. Umsetzung nach Bereichen

### 4.1 Chat-Key (`contactService.loadChatKey`)

- Nimmt den `chatPlace` und lädt über
  `servicesFor(place.origin).documents.loadDocument(contact.owner, chatId,
  **place.selfId**, chatsKey)`. Den Zweig für den Besitzer gibt es weiterhin
  nur lokal.
- **`isChatNotAccessibleYet` deckt 403 schon ab** (§9.1). Solange Alice den
  Chat noch nicht angelegt hat, bekommt Bob als Gast 403 und fällt auf
  `pending.chatKey` zurück, ohne Änderung. Ein Contract-Test hält den
  Gast-Fall fest.

### 4.2 Nachrichten (`Chat.tsx`, `messageHooks.ts`, `SendMessageForm`)

- `usePolling(owner, chatId, …)` bekommt den `origin` und nutzt
  `servicesFor(origin).messages`. Long-Poll (`Prefer: wait`) und Erneuern
  bei 401 übernimmt der RemoteApiClient (F6). Die CORS-Header sind seit F6
  freigegeben.
- `ConversationView` bekommt `selfId` statt `userId` für `isMine`. Bei Bob ist
  das `bobA`, weil A ihn als Absender einträgt. **Ohne das erscheinen Bobs
  eigene Nachrichten als fremd.**
- **Senden:** `servicesFor(origin).messages.sendEncryptedMessage(owner,
  chatId, …, notify)`. `notify` bleibt die ID des Kontakts auf dem Chat-Server
  (`contact.userId`). Für Alice → `bobA` gibt es keine Geräte, also keinen
  Push, wie A8 es vorsieht. Für Bob → `aliceA` gibt es Push über A.
- `useLiveActivity` und `useLastActivity` übernehmen denselben `origin`.

### 4.3 Profil des Kontakts (`useContactProfile`, `loadContactProfile`)

- `loadContactProfile` bekommt einen `Place` mit `owner`:
  `servicesFor(place.origin).documents.loadDocument(place.owner, ppId,
  kid = place.selfId, chatKey, …)`. Avatar über `loadContent` desselben
  Services.
- `ppId` kommt wie heute aus `publicProfiles[contact.userId]`.
  - **Achtung:** Für Alice zeigt die Map den Schlüssel `bobA` auf Bobs
    `ppId`. Das Dokument liegt aber unter `bobB` auf B. Deshalb nimmt
    `profilePlace` `owner = profileHome.userId`.
- Den Snapshot-Abgleich (`updateContactProfileSnapshot`) gibt es wieder für
  alle Kontakte. Der F7-Platzhalter entfällt.
- Bob liest Alice' Profil auf A mit `kid = bobA`. Alice hat ihr Profil in
  Leg 3 an `bobA` freigegeben. Alice liest Bobs Profil auf B mit `kid =
  aliceB`, der Freigabe beim Annehmen. Beides funktioniert ohne
  Server-Änderung.

### 4.4 Bilder teilen (`Chat.tsx`, Pfad bei `documentService.shareDocument`)

- **Empfänger der Freigabe:** `contact.chatOrigin ? contact.localUserId
  : contact.userId`. Fehlt `localUserId`, wird es wie in §3.1 nachgetragen.
- Die Freigabe läuft immer **lokal** (`documentService.shareDocument(user,
  doc, grantee, chatKey)`), denn das Dokument bleibt beim Teilenden.
- Nachricht: `owner = user` (eigene ID auf dem eigenen Server). Dazu `origin =
  location.origin`, wenn der Chat fremd ist (§3.2).

### 4.5 Bilder anzeigen (`SharedDocumentMessage`)

Aus der geparsten Nachricht und dem Chat:

```
docOrigin = message.origin ?? chatPlace.origin       // undefined = own server
isOwner   = docOrigin === undefined && message.owner === user
```

- **Eigenes Bild:** wie heute über den Root-Ordner-Key. Bob erkennt sein Bild
  an `origin === location.origin`, also lokal, und `owner === bobB`. Dafür
  wird `origin` beim Parsen auf `undefined` normalisiert, wenn es die eigene
  Origin ist.
- **Bild des Kontakts:** `place = await placeOf(docOrigin, user)`, dann
  `servicesFor(docOrigin).documents.loadDocument(message.owner, documentId,
  kid = place.selfId, chatKey)`.
  - Alice liest Bobs Bild auf B mit `kid = aliceB`.
  - Bob liest Alice' Bild auf A mit `kid = bobA`.
- Navigation zur Detailansicht: `/images/:id?chat=…&owner=…&origin=…`, wobei
  `origin` nur bei fremdem Dokument gesetzt wird.

### 4.6 Detailansicht und Download (`useResolvedDetail`, `Image.tsx`, `Media.tsx`, `useDownloadAction`)

- Der Query-Parameter `origin` wird gelesen und mit `parseOrigin` geprüft.
  Bei ungültigem Wert ist das Dokument nicht auflösbar, wie bei fehlendem
  `owner` heute.
- `useResolvedDetail` lädt über `servicesFor(origin).documents` mit `kid =
  (await placeOf(origin, user)).selfId`. Den Chat-Key liefert wie heute
  `useChatKey(chat)`.
- `DetailInfo` bekommt `origin?`, damit Download und Inhalt (`loadContent`)
  denselben Service nutzen. Nach einem Reload kommt er aus der URL.
- `media`-Route (Video/Audio aus Chat) und Download: gleicher Weg.

### 4.7 Chatliste (`Chats.tsx`)

- Letzte Aktivität über `useLastActivity(origin, owner, chatId)` für alle
  Kontakte. Der F7-Platzhalter entfällt.
- Avatar über den Snapshot wie bisher. Aktuell gehalten wird er beim Öffnen
  des Chats (§4.3).
- **Klingel (§4.8)** pro Eintrag.
- Fehler bei fremden Servern (nicht erreichbar, 403) betreffen nur die
  Zeile: kein Datum, Warnung im Log, kein Fehler-Banner für die ganze
  Liste.

### 4.8 Klingel (A8)

- Neue Komponente `ChatBell({ contact | group })`:
  - nichts, wenn `pushSubscriptionService.isEnabled()` falsch ist (das gibt
    es schon und wird in Settings genutzt)
  - durchgestrichen (`notifications_off`), wenn `contact.chatOrigin` gesetzt
    ist (bei Gruppen der Server der Gruppe, F9). Tooltip und `aria-label`:
    „Keine Benachrichtigungen für Chats auf {host}“.
  - sonst normal (`notifications`), ohne Tooltip
- Eingebaut in eine Zeile der Chatliste und in den Chat-Kopf (`AppBar` bzw.
  Titelbereich von `Chat.tsx`).
- i18n für Tooltip und `aria-label`.

### 4.9 Was bis F9 bzw. dauerhaft ausgeblendet bleibt

| Stelle | F8 |
|---|---|
| `notificationKeyringService.fillMissing` | bleibt bei Einträgen mit `chatOrigin` übersprungen (A8) |
| „Mitglied hinzufügen“, Gruppe gründen mit fremdem Kontakt, Gruppeneinladung über einen fremden 1:1-Chat | bleibt ausgeblendet (F9) |
| `GroupInvitationMessage` in einem fremden 1:1-Chat | Text „Gruppen mit Kontakten auf anderen Servern folgen“ statt Beitreten-Button (F9) |

---

## 5. Server

**Keine fachlichen Änderungen.** Alle Zugriffe nutzen Gast-Routen aus F3:

- `GET` Dokument, Datei und Key
- `GET`, `HEAD` und `POST` Nachrichten

Die vorläufige Chat-Mitgliedschaft (ADR 0015) gilt für Gäste unverändert.

**Eine Konfigurationsmöglichkeit für den E2E-Test:** Die Laufzeit des
Gast-Tokens wird einstellbar
(`federation.guest-session.ttl`, Default `PT15M` im `@ConfigProperty`,
`TokenService.generateGuestToken` liest sie aus `FederationSettings`). In der
E2E-Compose wird sie auf **20 s** gesetzt, damit Erneuern während des
Pollings wirklich vorkommt (§6.3). Ein Server-Test prüft den Default und den
gesetzten Wert.

---

## 6. Tests

### 6.1 Commit 1: Services als Factory (ohne Verhaltensänderung)

- Pact-Datei inhaltlich unverändert gegenüber `main`, `ContractTest` grün.

### 6.2 Contract-Suite (`imagey-web`)

Die fremde Origin ist `https://remote.test`, angesprochen über `page.route`
wie in F6 und F7. Die Fixtures werden zur Laufzeit mit den Hilfen aus
`setup.ts` verschlüsselt. Der eigene Server läuft wie bisher über Pact.

| Datei | Fälle |
|---|---|
| `federated-chat.test.ts` | **Bob-Sicht** (Chat fremd): Nachrichten pollen von `remote.test` mit Bearer und `Prefer`; eigene Nachrichten (Absender `bobA`) rechts, fremde links; Senden `POST` an `remote.test` mit `Notify: aliceA`; Chat-Key aus Chat-Dokument mit `kid = bobA`; vor Anlegen des Chats → 403 → `pending.chatKey` wird verwendet; danach `pending` entfernt (`dropPendingChatKey`) |
| | **Alice-Sicht** (Chat lokal, Kontakt fremd): Profil von `remote.test` mit `owner = bobB`, `kid = aliceB` (aus der Gast-Session); Snapshot-Abgleich schreibt Name und Avatar in den `ContactEntry` |
| | **Bilder:** Bob teilt → lokale Freigabe `kid = aliceB` (`localUserId`), Nachricht mit `origin`. Bob ohne `localUserId` → `foreign-principals` (Pact) → Feld nachgetragen. Ohne `email` → Teilen deaktiviert. Alice sieht Bobs Bild über `remote.test` (`kid = aliceB`). Bob sieht Alice' Bild über `chatOrigin` (`kid = bobA`). Bob sieht sein eigenes Bild lokal über den Root-Ordner-Key. |
| | **Detailansicht** mit `origin`-Parameter, auch nach Reload; ungültiger `origin` → „Kein Bild gefunden“; Download |
| | **Fehler:** fremder Server nicht erreichbar → Fehlermeldung im Chat (nicht im ganzen App-Layout); 403 beim Bild → Platzhalter wie heute |
| `parseMessageContent` (bestehende Tests erweitern) | `origin` gültig, eigene Origin → `undefined`, ungültig → Text |
| `chats.test.ts` | letzte Aktivität für einen fremden Chat (`HEAD` an `remote.test`); Fehler bei einer Zeile lässt die Liste stehen |
| `ChatBell` (in `chats.test.ts` und `chat.test.ts`) | Push aus → keine Klingel; Push an + lokaler Chat → normal; Push an + `chatOrigin` → durchgestrichen mit `aria-label` |
| F7-Platzhalter-Tests | werden durch die echten Fälle oben ersetzt bzw. gelöscht |

### 6.3 E2E (`imagey-e2e/tests/f8-federated-chat.e2e.ts`)

Aufbau mit den F7-Bausteinen: Alice auf A, Bob auf B, verbunden über die
föderierte Einladung (der Helper aus F7 wird wiederverwendet). Dann, **nur
über die Oberfläche**:

1. **Nachricht vor Anlegen des Chats:** Bob schreibt direkt nach dem Annehmen,
   noch bevor Alice die Annahme abgeholt hat. Das ist die vorläufige
   Mitgliedschaft (ADR 0015 §4) über die Servergrenze.
2. Alice öffnet die Chatliste (Leg 3) und den Chat, sieht Bobs Nachricht und
   antwortet. Bob sieht die Antwort (Polling).
3. **Profil:** Bob setzt Anzeigenamen und Avatar. Alice öffnet den Chat und
   sieht beides. Umgekehrt genauso.
4. **Bilder:** Bob teilt ein Bild, Alice öffnet es in der Detailansicht und
   lädt es herunter (Bytes vergleichen). Umgekehrt genauso.
5. **Reload:** Beide laden neu. Verlauf, Profile und Bilder bleiben
   erreichbar. Damit ist geprüft, dass die Adresse gespeichert ist und die
   Gast-Session neu entsteht.
6. **Ablauf des Gast-Tokens:** Mit TTL 20 s (§5) wartet der Test etwa 25 s,
   schickt dann eine Nachricht von beiden Seiten, und sie kommt an.
7. **Klingel:** Push lässt sich in E2E nicht aktivieren (keine VAPID-Keys im
   Compose), also keine Klingel. Dieser Punkt bleibt Contract-only. Das wird
   im Test kommentiert.

Bestehende Szenarien E0–E6 und F7 müssen unverändert grün bleiben.

---

## 7. Reihenfolge der Commits

1. `refactor: Services take a repository` (§2.2, ohne Verhaltensänderung)
2. `ContactEntry.localUserId` + Nachtragen (§3.1), `placeOf`/`chatPlace`/`profilePlace` (§2.1)
3. Chat-Key, Nachrichten, `isMine` (§4.1, §4.2)
4. Profil (§4.3)
5. Bilder teilen, anzeigen, Detailansicht, Download (§3.2, §4.4–§4.6)
6. Chatliste und Klingel (§4.7, §4.8), F7-Platzhalter entfernen (§4.9)
7. Server: Laufzeit des Gast-Tokens einstellbar (§5), E2E

Workflow laut AGENTS.md: FE (Contract + Pact) → Lint/`tsc` → FE-Build → Server
→ Server-Build → E2E.

## 8. Doku

- **ADR 0013, Amendment A12 „Federated chat“:**
  - `origin` in geteilten Nachrichten, relativ zum Chat
  - `ContactEntry.localUserId`
  - `isMine` über die eigene ID auf dem Chat-Server
  - Klingel nur auf der Gast-Seite (bestätigt A8)
- `ENCRYPTION.md` §5 (Teilen in den Chat): Freigabe immer auf dem Server des
  Teilenden, `kid` = ID des Kontakts **dort**.
- `docs/plans/federation.md`: F8 auf diesen Plan verweisen.

## 9. Geklärte Punkte (2026-10-13, nach F7)

### 9.1 `isChatNotAccessibleYet`

`ContactService.ts`: `DocumentLoadError` mit `HttpError` **401, 403 oder 404**.
Der 403 für Gäste ist also schon abgedeckt. §4.1 braucht keine Änderung an der
Funktion, nur den Test für den Gast-Fall.

### 9.2 `GuestSession.userId` beim Erneuern

- `RemoteApiClient.renew()` schreibt `store.set({ ...session, origin })` mit
  der Session vom Provider. Der Provider übernimmt `userId` aus der Antwort
  von `POST /users/federation/sessions`.
- Eine Erneuerung, die vor einem Benutzerwechsel begonnen hat, wird über
  `guestSessionStore.generation()` verworfen.
- Die `userId` ist also **zuverlässig aktuell**. Allerdings gibt es bisher
  **keine öffentliche Methode**, um eine Session sicherzustellen, ohne einen
  Request zu schicken. `renew` ist intern im RemoteApiClient. Deshalb kommt
  `session()` bzw. `ensureSession(origin)` neu dazu (§2.1). Tests: vorhandene
  Session wird geliefert; abgelaufene wird erneuert; parallel mit einem
  Request gibt es genau eine Erneuerung; nach `clear()` keine alte `userId`.

### 9.3 `localUserId`

- F7 speichert `aliceB` **nicht**. `acceptForeignInvitation` holt es per
  `registerForeignPrincipal` als `profileGrantee` und gibt es nur an
  `shareDocument` (Profil) weiter. Es wird nur aufgerufen, wenn die Adresse
  von Alice bekannt ist (`inviter.email`).
- F8 speichert es (§3.1) und trägt es bei älteren Einträgen beim ersten
  Teilen nach.

### 9.4 Platzhalter aus F7: tatsächliche Stellen

F7 hat die Platzhalter anders verteilt als in F7 §4.7 geplant. F8 ersetzt diese
Stellen:

| Stelle (F7) | F8 |
|---|---|
| `Chat.tsx` ~227: `if (contact.chatOrigin) return;` vor `setChat`/`loadChatKey` | entfernen, Chat-Key und Nachrichten über `chatPlace` (§4.1, §4.2) |
| `Chat.tsx` ~329: Hinweis „Chats with contacts on other servers will follow shortly.“ | entfernen, inklusive i18n-Schlüssel |
| `Chats.tsx` ~543: `LastActivityLabel` nur bei `!contact.chatOrigin` | für alle Kontakte, mit `origin` (§4.7) |
| `NotificationKeyringService.ts` ~165: überspringt `chatOrigin` | **bleibt** (A8) |
| `contact/foreignContact.ts` `isForeignContact` (`chatOrigin` **oder** `profileHome`) in `AddGroupMemberDialog` und `CreateGroupDialog` | **bleibt** bis F9 |
| `useContactProfile` | **kein** Platzhalter in F7. Auf Alice' Seite (Chat lokal, `profileHome` gesetzt) lädt es heute Bobs Profil lokal unter `bobA`, scheitert und zeigt den Snapshot. F8 lädt über `profilePlace` (§4.3). |

Für Alice' Seite ist das eine Lücke, die F8 schließt. Ihr Chat mit Bob
funktioniert schon heute **lokal**: Chat und Nachrichten liegen auf A, und
Bob postet dort als Gast. Nur Bobs Profil und seine geteilten Bilder sind
für sie noch nicht erreichbar.

### 9.5 Basis-Branch

F7 ist als `81ec848` auf `federated-invitation` committet, aber noch nicht auf
`main`. F8 startet **nach dem Merge** von F7 auf einem neuen Branch von `main`.
Muss es früher losgehen, dann von `federated-invitation` aus, mit Rebase nach
dem Merge.
