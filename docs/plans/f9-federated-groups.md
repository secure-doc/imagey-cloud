# Implementierungsplan: F9 – Gruppen mit Mitgliedern auf anderen Servern

Stand: 2026-10-13 · Basis: `main` mit F8 (`95a0c79 feat: Federated chats`) · Grundlage:
ADR 0019 (Gruppen, insbesondere §7), ADR 0013 Entscheidung 8 und Amendment A4,
A8, A11, F8-Plan (`docs/plans/f8-federated-chat.md`)

> **Hinweis zum Lesen:** §1–§9 entstanden vor dem Merge von F8. §10
> („Abgleich mit der F8-Umsetzung“) hält die tatsächlichen Namen und
> Abweichungen fest und hat **Vorrang**, wo sich beide widersprechen. Ein
> Beispiel: Für den eigenen Server steht in `origin` von Nachrichten `null`,
> nicht `undefined`.

## 0. Ergebnis und Grenze

**Nach F9:**

- Der Ersteller einer Gruppe kann **jeden** Kontakt hinzufügen, auch einen auf
  einem anderen Server. Das gilt in beiden Richtungen: Der 1:1-Chat kann beim
  Ersteller oder beim Kontakt liegen.
- Ein Mitglied auf einem anderen Server sieht die Einladung im 1:1-Chat,
  **tritt bei**, liest und schreibt **Nachrichten** und sieht **Bilder und
  Profile der Mitglieder, die auf dem Server der Gruppe zu Hause sind**.
- Alle sehen ein Mitglied von einem anderen Server **mit Namen**.
- Die Klingel ist für Gruppen auf einem fremden Server durchgestrichen.

**Bewusste Grenze**, als neue Entscheidung festgehalten (§2.1):

- Mitglieder, deren Heimatserver **nicht** der Server der Gruppe ist, können
  **keine Bilder in die Gruppe teilen**.
- Ihr **Avatar** ist für die anderen nicht sichtbar, der Name schon.

Der Grund liegt im Berechtigungsmodell, nicht im Aufwand. Das Teilen in eine
Gruppe beruht auf einem Access-Path mit zwei Hops (ADR 0019 §4). Den kann nur
der Server prüfen, der **beide** Hops kennt, also nur der Server der Gruppe.
Ein Bild auf Bobs Server B ließe sich für die anderen Mitglieder nur über
einzelne Freigaben pro Leser öffnen. Genau diese O(Gruppengröße)-Lösung hat
ADR 0013 Entscheidung 8 verworfen. Die vorgesehene Lösung ist „Beiträge als
Gast auf dem Server der Gruppe“, also derselbe Mechanismus wie F10. Sie kommt
als Folge-Ticket (§8).

---

## 1. Ist-Zustand (relevant)

**Gruppen (ADR 0019, auf `main`):**

- `GroupService`:
  - `createGroup`: Gruppe als Dokument im Baum des Erstellers, zufälliger
    Gruppen-Key, atomar mit der Chatliste. Danach eigenes Profil teilen.
  - `addMember(userId, group, member)`: Metadaten-`PUT`, dann
    `shareDocument(group, member.userId, pairChatKey)` (Key-Eintrag `issuer =
    kid = M` auf dem Gruppen-Dokument), dann die Einladung als Nachricht in
    den 1:1-Chat.
  - `joinGroup(userId, ownerId, groupId, pairChatKey, …)`: Gruppen-Key über
    den eigenen Key-Eintrag laden, `GroupEntry` mit `groupKey` in die eigene
    Chatliste, eigenes Profil teilen (`issuer = owner`, `kid = groupId`).
  - `shareDocumentIntoGroup`: ein Key-Eintrag `{issuer: groupOwner, kid:
    groupId}` im Baum des Teilenden.
  - `loadGroupContent(ownerId, groupId, groupKey)` nutzt
    `documentRepository` direkt.
- `GroupMetadata`: `members: UserId[]`, `publicProfiles: Record<UserId,
  ppId>`. `GroupEntry`: `groupId, owner, name, groupKey?`.
- Nachricht `{"type":"group-invitation", groupId, owner, name}`
  (`parseMessageContent`), angezeigt über `GroupInvitationMessage`.
- `GroupChat.tsx`: Polling, Senden (`notify` = übrige Mitglieder),
  `SharedDocumentMessage` mit `group` (Access-Path über
  `buildGroupAccessPath`), `useGroupMemberProfiles` (Profile über
  Access-Path).
- `CreateGroupDialog` und `AddGroupMemberDialog` filtern fremde Kontakte über
  `isForeignContact` heraus (F7).

**Aus F8 (wird gerade umgesetzt, Namen laut Plan):**

- `Place { origin?, selfId }`, `placeOf`, `chatPlace`, `profilePlace`
  (`src/federation/whereabouts.ts`).
- `servicesFor(origin)` mit `documents` und `messages`, Services als Factory.
- `ContactEntry.localUserId`: die ID des Kontakts auf dem **eigenen** Server,
  wenn der 1:1-Chat woanders liegt. Wird bei Bedarf über `foreign-principals`
  nachgetragen.
- `origin` in `shared-document`, relativ zum Chat. `isMine` über `selfId`.
  `ChatBell`.
- `ensureSession(origin)`.

Vor Beginn von F9 die tatsächlichen Namen im F8-Code prüfen und diesen Plan
gegebenenfalls anpassen.

**Server:**

- Gast-Routen (F3): `GET` Dokument, Datei, Key; `GET|HEAD|POST` Nachrichten,
  auch mit `Access-Path` (CORS erlaubt den Header).
- `verifyAccess` arbeitet nur mit dem eigenen Speicher (ADR 0009).

---

## 2. Entscheidungen

### 2.1 Grenze für Mitglieder von anderen Servern (neu, ADR 0019 Amendment)

Für ein Mitglied **M**, dessen Heimatserver nicht der Server der Gruppe **G**
ist:

| Funktion | Verhalten |
|---|---|
| Beitreten, Nachrichten lesen und schreiben | ja, als Gast auf G |
| Bilder und Profile von Mitgliedern **auf G** sehen | ja, Access-Path auf G als Gast |
| Eigene Bilder in die Gruppe teilen | **nein.** Der Button ist deaktiviert, Hinweis „In Gruppen auf anderen Servern kannst du noch keine Bilder teilen“ |
| Eigenes Profil in die Gruppe teilen | **nein** (gleicher Grund). Die anderen sehen den Namen aus dem Schnappschuss (§2.2) |
| Bilder anderer Mitglieder, die **nicht** auf G zu Hause sind | gibt es nach der Regel oben nicht |

Bestehende lokale Gruppen bleiben unverändert.

### 2.2 Namens-Schnappschuss in den Gruppen-Metadaten

`GroupMetadata` bekommt ein optionales Feld:

```ts
// Display names of members whose public profile is not reachable through the group
// (their home server is not the group's, F9). Written by the owner from his ContactEntry.
memberNames?: Record<string, string>;
```

- Der Ersteller schreibt den Namen beim Hinzufügen aus seinem `ContactEntry`
  (`name`, Fallback `email`). Bei jedem weiteren `addMember` wird er
  aktualisiert. Das Gruppen-Dokument liegt ohnehin unter seiner Hoheit.
- **Anzeige-Reihenfolge** in `useGroupMemberProfiles` und `renderSender`:
  Name aus dem geladenen Profil, sonst `memberNames[id]`, sonst wie heute
  „Someone“.
- Verschlüsselt mit dem Gruppen-Key wie der Rest der Metadaten. Der Server
  sieht nichts.

### 2.3 Wo eine Gruppe liegt und wer man dort ist

`GroupEntry` bekommt dieselben Felder wie der `ContactEntry` aus F7:

```ts
chatOrigin?: string;                         // group's server, if not the own one
self?: { userId: string; address?: string }; // own UserId there (+ bound address, if known)
```

- `owner` und `members` sind IDs **auf dem Server der Gruppe**.
- Die Hilfsfunktion `chatPlace` aus F8 wird auf `{ chatOrigin?, self? }`
  verallgemeinert, damit sie für `ContactEntry` **und** `GroupEntry`
  funktioniert.
- `rememberForeignAddresses` berücksichtigt auch Gruppen mit `self.address`.

### 2.4 ID eines Kontakts auf dem eigenen Server

Der Ersteller braucht für `addMember` die ID von M **auf dem Server der
Gruppe**, also auf dem eigenen:

```ts
// src/federation/whereabouts.ts
export async function localIdOf(contact: ContactEntry, user: UserId): Promise<UserId | undefined>;
```

- Kein `chatOrigin` (1:1-Chat lokal): `contact.userId`. Das ist Alice' Sicht
  auf Bob (`bobA`).
- Mit `chatOrigin` (1:1-Chat bei M): `contact.localUserId`. Fehlt es, wird es
  wie in F8 §3.1 über `foreign-principals` mit `contact.email` nachgetragen.
- Ohne beides gibt es `undefined`. Der Kontakt ist dann **nicht
  hinzufügbar**, mit Hinweis im Dialog.

Damit wird `isForeignContact` in den Gruppendialogen durch „hat eine lokale
ID oder kann eine bekommen“ ersetzt.

### 2.5 Gruppeneinladung: `origin`

```json
{"type":"group-invitation","groupId":"…","owner":"…","name":"…","origin":"https://…"}
```

- `origin` wird gesetzt, wenn der Server der Gruppe **nicht** der Server des
  1:1-Chats ist. Fall: Bob (B) lädt Alice ein, deren 1:1-Chat mit ihm auf A
  liegt. Die Gruppe liegt auf B, `owner` ist `bobB`, `origin` B.
- Gelesen wird `origin` relativ zum Chat, wie bei `shared-document` (F8
  §3.2). Die eigene Origin wird auf `undefined` normalisiert.

---

## 3. Umsetzung

### 3.1 Service-Ebene (`GroupService`)

- `loadGroupContent(ownerId, groupId, groupKey, origin?)` lädt über
  `servicesFor(origin).documents` bzw. das passende Repository.
- **`addMember`:**
  - Parameter `member.userId` = `localIdOf(contact)` (§2.4).
  - `memberNames` setzen, wenn der Kontakt ein `profileHome` hat oder
    `chatOrigin` (sein Profil liegt nicht auf G).
  - `shareDocument` unverändert lokal, denn das Gruppen-Dokument liegt beim
    Ersteller.
  - Die **Einladung** geht über `servicesFor(contact.chatOrigin).messages`
    in den 1:1-Chat, mit `origin = location.origin`, wenn `contact.chatOrigin`
    gesetzt ist (§2.5). `notify` ist die ID des Kontakts auf dem Chat-Server
    (`contact.userId`).
- **`loadGroupKey(userId, ownerId, groupId, pairChatKey, origin?)`:**
  `place = await placeOf(origin, userId)`, dann
  `servicesFor(origin).documents.loadDocument(ownerId, groupId, kid =
  place.selfId, pairChatKey)`.
- **`joinGroup(…, origin?)`:**
  - `GroupEntry` mit `chatOrigin = origin` und `self = { userId:
    place.selfId, address }`. Die Adresse kommt aus dem `ContactEntry` des
    1:1-Chats (`self.address`), wenn dessen `chatOrigin` derselbe Server ist,
    sonst bleibt sie leer (Provider-Fallback auf `identity.email`).
  - **Eigenes Profil nur teilen, wenn `origin` undefined ist** (§2.1). Für
    Mitglieder von anderen Servern entfällt der Schritt.
- **`shareDocumentIntoGroup`:** wirft `FederatedGroupShareUnsupported`, wenn die
  Gruppe einen `chatOrigin` hat. Das ist eine Absicherung, die UI deaktiviert
  den Button vorher (§3.3).

### 3.2 Einladung annehmen (`GroupInvitationMessage`, `parseMessageContent`)

- `parseMessageContent` reicht `origin` durch, gültig per `parseOrigin`, eigene
  Origin wird `undefined`. Ein ungültiger Wert wird zu Text.
- `GroupInvitationMessage` bekommt Chat-Kontext (`chatPlace` des 1:1-Chats):
  `groupOrigin = message.origin ?? chatPlace.origin`. Beim Beitreten
  `groupService.joinGroup(…, groupOrigin)` und `pairChatKey` aus dem 1:1-Chat
  wie heute.
- Der F8-Platzhaltertext „Gruppen mit Kontakten auf anderen Servern folgen“
  entfällt.

### 3.3 Gruppen-Chat (`GroupChat.tsx`)

- `place = chatPlace(groupEntry)`. Polling, Senden, `useLiveActivity`,
  `loadGroupContent` und `renderSender` laufen über `place.origin`.
  `isMine` vergleicht mit `place.selfId`.
- `notify` = Mitglieder ohne `place.selfId`. Mitglieder von anderen Servern
  bekommen keinen Push, wie in A8.
- `SharedDocumentMessage` mit `group`: Laden über
  `servicesFor(place.origin).documents`. Der Access-Path bleibt unverändert
  (`buildGroupAccessPath`), `kid = groupId` hängt nicht von der eigenen ID
  ab.
  - Bei `isOwner` reicht `message.owner === user` nicht mehr. Es gilt
    `place.origin === undefined && message.owner === user`. Ein Gast ist nie
    Besitzer eines Bildes auf G, weil er dort nicht teilen kann.
- **Teilen-Button:** bei `groupEntry.chatOrigin` deaktiviert, mit Hinweis
  (§2.1).
- `ChatBell` mit `GroupEntry`: durchgestrichen bei `chatOrigin`, wie in F8.
- Detailansicht aus der Gruppe: Laut ADR 0019 gibt es für Gruppen keine
  Detailansicht. Das bleibt so.

### 3.4 Profile der Mitglieder (`useGroupMemberProfiles`)

- Laden über `servicesFor(place.origin).documents` mit dem bestehenden
  Access-Path. Für Gäste ist das eine erlaubte Gast-Route.
- Fehlt ein Profil (`publicProfiles` ohne Eintrag, typisch bei Mitgliedern von
  anderen Servern) oder lässt es sich nicht laden: Name aus `memberNames`
  (§2.2).

### 3.5 Chatliste und Dialoge

- `Chats.tsx`: Gruppen mit `chatOrigin` zeigen die letzte Aktivität über
  `useLastActivity(origin, owner, groupId)`, dazu `ChatBell`.
- `CreateGroupDialog` und `AddGroupMemberDialog`: Statt `isForeignContact`
  gilt `localIdOf`-Fähigkeit (§2.4). Kontakte ohne mögliche lokale ID
  erscheinen ausgegraut, mit Tooltip „Für diesen Kontakt fehlt die
  E-Mail-Adresse“.
- `notificationKeyringService.fillMissing`: überspringt Gruppen mit
  `chatOrigin` (A8). Lokale Gruppen mit fremden Mitgliedern bleiben drin,
  der Ersteller bekommt Push für sie.

### 3.6 `isForeignContact`

Wird nur noch dort verwendet, wo es fachlich passt, oder entfällt. Bei der
Umsetzung alle Aufrufer prüfen (`git grep isForeignContact`).

---

## 4. Server

**Keine Änderung.** Alle Zugriffe sind bestehende Gast-Routen:

- Gruppen-Dokument (`member` über den direkten Grant `issuer = kid =
  M@G`), sein Key-Eintrag, Nachrichten (`GET|HEAD|POST`)
- `GET` Dokument mit `Access-Path` für geteilte Bilder und Profile lokaler
  Mitglieder

Ein Server-Test ergänzt den Fall „Gast liest ein über einen Access-Path mit
zwei Hops geteiltes Dokument eines lokalen Mitglieds“ in `GuestAccessTest`.
Das kommt dort bisher nicht vor.

---

## 5. Tests

### 5.1 Contract-Suite (`imagey-web`)

Die fremde Origin ist `https://remote.test` über `page.route`, der eigene
Server über Pact. Fixtures werden zur Laufzeit verschlüsselt.

| Datei | Fälle |
|---|---|
| `federated-groups.test.ts` | **Ersteller lokal, Mitglied Bob mit 1:1-Chat lokal** (Alice-Sicht): `addMember` mit `bobA`, `memberNames[bobA]` gesetzt, Einladung lokal ohne `origin` |
| | **Ersteller lokal, 1:1-Chat beim Mitglied** (Bob-Sicht als Ersteller): `localUserId` vorhanden → Key-Eintrag dafür; fehlt → `foreign-principals` (Pact) + nachgetragen; ohne `email` → Kontakt im Dialog ausgegraut. Einladung per `POST` an `remote.test` mit `origin` |
| | **Beitreten als Gast** (Gruppe auf `remote.test`): `loadGroupKey` mit `kid = selfId`, `GroupEntry` mit `chatOrigin`/`self`, **kein** Profil-Share |
| | **Gruppen-Chat als Gast:** Polling und Senden an `remote.test`, `isMine` über `selfId`, Bild eines lokalen Mitglieds über `remote.test` mit `Access-Path`, Teilen-Button deaktiviert, `shareDocumentIntoGroup` wirft |
| | **Namen:** Mitglied ohne Profil → Name aus `memberNames`; ohne beides → „Someone“ |
| `parseMessageContent` | `group-invitation` mit gültigem, eigenem und ungültigem `origin` |
| `groups.test.ts` (bestehend) | lokale Gruppen unverändert, insbesondere Profil-Share beim Beitreten |
| `ChatBell` | Gruppe mit `chatOrigin` → durchgestrichen |

### 5.2 E2E (`imagey-e2e/tests/f9-federated-groups.e2e.ts`)

Akteure: **Alice** und **Carol** auf A, **Bob** auf B. Alice–Bob sind
föderiert verbunden (F7-Helper, Chat auf A), Alice–Carol lokal.

**Szenario 1, Gruppe auf A:**

1. Alice gründet „Team“, fügt Carol und Bob hinzu. Beide sind im Dialog
   auswählbar.
2. Carol tritt lokal bei, Bob tritt auf B aus seinem 1:1-Chat mit Alice bei.
3. Alle drei schreiben, alle sehen alle Nachrichten. Bob sieht seine eigenen
   rechts.
4. Carol teilt ein Bild, Bob sieht es.
5. Bob sieht den Teilen-Button deaktiviert.
6. Carol sieht Bobs Nachrichten mit seinem **Namen** (aus `memberNames`).

**Szenario 2, Gruppe auf B, umgekehrte Richtung:**

1. Bob gründet „Projekt“ auf B und fügt Alice hinzu. Der 1:1-Chat liegt auf
   A, Bob braucht also `localUserId` für Alice.
2. Die Einladung erscheint in Alice' 1:1-Chat auf A mit `origin` B.
3. Alice tritt als Gast auf B bei. Nachrichten in beide Richtungen.

Bestehende E- und F-Szenarien bleiben grün.

---

## 6. Doku

- **ADR 0019, Amendment „Federated members“:** §2.1–§2.5. Die Grenze beim
  Teilen wird mit Verweis auf ADR 0013 Entscheidung 8 begründet.
- **ADR 0013, Amendment A13:** Gruppen über die Servergrenze, Verweis auf ADR
  0019. Festhalten, dass ein Access-Path nie über Servergrenzen geprüft
  wird.
- `docs/plans/federation.md`: F9 auf diesen Plan verweisen. F10 um
  „Beiträge in Gruppen als Gast“ erweitern (§8).

## 7. Reihenfolge der Commits

1. `chatPlace` verallgemeinern, `GroupEntry.chatOrigin`/`self`,
   `memberNames`, `localIdOf` (§2)
2. `GroupService` (`loadGroupContent`, `addMember`, `loadGroupKey`,
   `joinGroup`, `shareDocumentIntoGroup`) (§3.1)
3. Einladung parsen und beitreten (§3.2)
4. Gruppen-Chat, Profile, Chatliste, Dialoge, Klingel (§3.3–§3.5)
5. Server-Test `GuestAccessTest` (§4), E2E (§5.2), Doku (§6)

Workflow laut AGENTS.md: FE (Contract + Pact) → Lint/`tsc` → FE-Build → Server
→ Server-Build → E2E.

## 8. Folge-Ticket (F10 erweitert): Beiträge als Gast auf dem Server der Gruppe

Löst §2.1 auf. Ein Mitglied von einem anderen Server legt Bild und Profil
**auf dem Server der Gruppe** ab, im eigenen minimalen Baum dort (ADR 0013
Entscheidung 8, „scoped exception“). Dann funktioniert der Access-Path wie
bei lokalen Mitgliedern.

Offene Fragen dafür:

1. Der Upload ist heute „atomar in einen Ordner“
   (`POST /users/{caller}/documents` mit Ordner-Metadaten). Ein Gast hat auf
   G keinen Ordner. Wohin hängt das Dokument? Das Gruppen-Dokument selbst
   darf es nicht sein, weil Mitglieder dessen Metadaten sonst
   überschreiben könnten.
2. Die Allowlist für Gäste muss um diesen Upload erweitert werden.
3. Speicherplatz und Missbrauch: Ein Gast belegt Speicher auf einem Server,
   auf dem er kein Konto hat.

Das passt zu F10 (Beiträge in fremde Ordner) und wird dort gemeinsam
entschieden.

## 9. Offene Punkte für die Umsetzung

1. **F8-Namen:** `whereabouts.ts`, `servicesFor`, `localUserId`, `ChatBell`,
   `ensureSession`. Nach dem Merge von F8 mit diesem Plan abgleichen.
2. **Adresse im `GroupEntry` (§3.1 `joinGroup`):** Reicht der Fallback auf
   `identity.email`, wenn das Mitglied mit dem Server der Gruppe keinen
   1:1-Chat hat? Im E2E-Szenario 1 stimmt das, Bob hat seinen Chat mit Alice
   auf A.
3. **Szenario 2:** Bob muss als Ersteller Alice' ID auf B kennen. F8 trägt
   `localUserId` nach, braucht dafür aber Alice' Adresse (`contact.email`).
   Prüfen, ob sie im Eintrag steht. Sie stammt aus der `contactInfo` der
   Einladung (F7, Entscheidung 10).

## 10. Abgleich mit der F8-Umsetzung (2026-10-13)

Die tatsächlichen Namen und Abweichungen aus `c4ddb3e`. Sie haben Vorrang vor
den Annahmen in §1–§9.

- **`src/federation/whereabouts.ts`:**
  - `Place { origin?, selfId }`, `placeOf(origin, user)` (Gast-Session über
    `repositoriesFor(origin).session()`)
  - `chatPlace(contact, user)` und `profilePlace(contact, user)`
  - **neu:** `foreignOriginsOf(contact)`. Eine Nachricht (`origin`) oder eine
    Detailseite (`?origin=`) darf nur auf Server zeigen, die zum Kontakt
    gehören (`chatOrigin`, `profileHome.origin`). Sonst wird sie abgelehnt
    (ADR 0013 A12).
  - **F9:** Diese Prüfung um die Gruppe erweitern. Für Gruppennachrichten
    und Einladungen zählt der `chatOrigin` der Gruppe bzw. des 1:1-Chats.
    `chatPlace` wird für `GroupEntry` verallgemeinert (§2.3), und
    `foreignOriginsOf` bekommt eine Variante für Gruppen.
- **`src/api/servicesFor.ts`:** `servicesFor(origin)` → `{ documents, messages }`
  über `createDocumentService(repositories.documents, server)` und
  `createMessageService`. `loadGroupContent` (§3.1) sollte
  `servicesFor(origin).documents` nutzen oder `repositoriesFor(origin).documents`.
- **`localUserId`:**
  - Wird beim Annehmen gesetzt (`ContactService` ~393) und beim ersten Teilen
    nachgetragen (`ContactService` ~691–706, `registerForeignPrincipal`).
  - Diese Logik ist die Grundlage für `localIdOf` (§2.4). Am besten wird die
    Hilfsfunktion aus `ContactService` herausgezogen und wiederverwendet,
    statt sie nachzubauen.
  - `Chat.tsx` ~442 deaktiviert das Teilen bei `chatOrigin && !localUserId &&
    !email`. Dieselbe Bedingung gilt für den Gruppendialog.
- **`parseMessageContent`:** `shared-document.origin` ist `null` für den
  eigenen Server, sonst die geprüfte Origin. Für `group-invitation.origin`
  (§2.5) dieselbe Funktion (`parseDocumentOrigin`) verwenden und dieselbe
  Semantik übernehmen (**`null`**, nicht `undefined`).
- **`ChatBell`** liegt in `src/notification/ChatBell.tsx` und bekommt
  `chatOrigin`. Für Gruppen den `GroupEntry.chatOrigin` übergeben.
- **Unverändert bis F9:**
  - `isForeignContact` (`src/contact/foreignContact.ts`) in
    `CreateGroupDialog` und `AddGroupMemberDialog` wird durch §2.4 ersetzt.
  - `NotificationKeyringService` ~165 überspringt `contact.chatOrigin`. Für
    Gruppen mit `chatOrigin` dort ebenfalls überspringen (§3.5).
  - `rememberForeignAddresses` (`federationProvider.ts`) kennt nur Kontakte.
    Gruppen mit `self.address` ergänzen.
- **Erledigt durch F8:** Offener Punkt §9.1 (F8-Namen) ist hiermit geklärt.

### 10.1 §9.2 und §9.3 geklärt

- **§9.2 Adresse beim Beitreten:**
  - `federationGuestTokenProvider.redeem` nimmt die gemerkte Adresse für den
    Server, sonst `identity().email`. Fehlt beides, gibt es
    `FederationUnavailableError`.
  - Das ist **dasselbe Verhalten wie in F8** beim Laden eines Profils auf
    einem fremden Server und genügt.
  - Szenario 1: Bob hat über seinen 1:1-Chat auf A schon eine gemerkte
    Adresse.
  - Szenario 2: Alice nutzt auf B ihre `identity.email`. Ihr Mapping auf B
    hat Bob mit der Adresse aus ihrer Einladungs-`contactInfo` angelegt. Das
    ist ihre `ownEmail` beim Einladen und in der Regel dieselbe.
  - **Bekannte Einschränkung:** Weichen die beiden ab, scheitert das
    Beitreten mit 401. Die UI zeigt dann den Fehlerzustand von
    `GroupInvitationMessage` („Retry“). Keine Änderung in F9.
  - `GroupEntry.self.address` wird nur gesetzt, wenn sie bekannt ist.
- **§9.3 Alice' Adresse bei Bob:**
  - Bobs `ContactEntry` für Alice entsteht beim Annehmen aus
    `readInvitationInfo`. `makePlaceholderContactEntry` übernimmt
    `info.email`, wenn Alice beim Einladen eine Adresse hatte.
  - Damit kann `localIdOf` (§2.4) `localUserId` nachtragen. Ohne Adresse ist
    Alice im Gruppendialog ausgegraut, wie geplant.


## 11. Umsetzung (2026-10-13)

Umgesetzt wie geplant; die Abweichungen von §1–§10:

- **`localIdOf`** liegt als `contactService.localIdOf` in `ContactService.ts`
  (nicht in `whereabouts.ts`), damit `resolveShareGrantee` und die Dialoge
  dieselbe Logik nutzen. Er **speichert nichts** (Registrieren ist idempotent);
  nur `resolveShareGrantee` trägt `localUserId` nach. So schreiben die
  Gruppendialoge nicht parallel ins Chats-Dokument.
- **`src/contact/groupMember.ts`** (neu): `isAddableToGroup`, `knownMemberId`
  und `memberOf` (alles, was `addMember` über einen Kontakt wissen muss).
  `isForeignContact` entfällt, `foreignContact.ts` ist gelöscht.
- **`memberNames`** wird gesetzt, wenn der Kontakt `chatOrigin` oder
  `profileHome` hat; dann entfällt `publicProfileId`. Die Anzeige-Reihenfolge
  (Profil, Schnappschuss, „Unknown member“) steht in `GroupChat.memberLabel`,
  nicht im Hook.
- **`joinGroup`** nimmt `origin` und `address`; für eine Gruppe auf einem
  fremden Server wird das eigene Profil weder geladen noch geteilt
  (`publicProfile` ist dann `undefined`).
- **Einladung:** `origin` wird nur gesetzt, wenn der 1:1-Chat auf einem anderen
  Server liegt (`window.location.origin`). Beim Beitreten wird sie gegen
  `chatOrigin` und `foreignOriginsOf` geprüft; sonst schlägt der Beitritt fehl
  („Retry“) und der Server wird nicht kontaktiert.
- **Access-Path** in Gruppen auf einem fremden Server: `group.selfId` (eigene ID
  dort) statt der eigenen ID hier, sonst würde der erste Hop als „eigenes
  Dokument“ gelten.
- **Klingel** jetzt auch in `GroupChat` (Aktionsleiste) und in der Gruppenliste;
  durchgestrichen bei `chatOrigin`.
- **Tests:** `tests/integration/federated-groups.test.ts` (Beitreten als Gast,
  Mitglied von A hinzufügen, fremder Ursprung in der Einladung),
  `federation-contacts.test.ts` angepasst, `GuestAccessTest` (zwei Hops),
  `imagey-e2e/tests/f9-federated-groups.e2e.ts` (beide Szenarien). Die E2E-Tests
  senden die erste Nachricht mit Wiederholung: Die Konversationsansicht wird
  beim Laden der Gruppe neu aufgebaut und verwirft die Eingabe.
- **Review (2026-10-13):** `localIdOf` ist von `resolveShareGrantee` aufgerufen
  (nur dieses speichert); der Gruppendialog schlägt die lokalen IDs fremder
  Kontakte nach, um Mitglieder zu filtern; `memberOf` bricht vor dem Schreiben
  ab, wenn `chatOrigin` ohne `self` vorliegt.
- **Adresse in der Einladung:** `group-invitation.address` (nur wenn der Chat
  nicht auf dem Server der Gruppe liegt) ist `contact.email` des Einladenden.
  `handleJoinGroup` wählt: Adresse des Chats (gleicher Server), sonst die der
  Einladung, sonst die des Kontos; `joinGroup` merkt sie vor dem ersten Zugriff
  (`rememberAddress`). Das E2E-Szenario mit Zweitadresse entfällt (die Stack-
  Konten haben eine Adresse); es deckt `federated-groups.test.ts` mit einem
  Stub ab, der A die Adressen unterscheiden lässt. Offen: Der Provider kennt
  nur eine Adresse je Server; ein bereits gültiges Session mit der alten
  Adresse wird durch `rememberAddress` nicht verworfen.
- **Review, zweite Runde:** Pro Server kennt der Gast-Client eine Adresse und
  eine Session. Kurzfristig: `addressInUse`/`forgetAddress` am Provider;
  `joinGroup` lehnt mit `OtherAddressInUseError` ab, wenn der Account dort schon
  unter einer anderen Adresse bekannt ist (Hinweis in der Einladung), merkt die
  Einladungsadresse sonst nur bis zum Fehlschlag von `loadGroupKey`;
  `rememberForeignAddresses` lässt Kontakte vor Gruppen gewinnen. Der
  Hinzufügen-Dialog schlägt nichts mehr beim Öffnen nach, sondern prüft beim
  Hinzufügen und überspringt vorhandene Mitglieder. Offen (eigenes Ticket):
  Sessions und Adressen pro Server und Adresse. Der Zweig „Adresse nach
  Fehlschlag wieder vergessen“ hat keinen Test (der Provider ist in der UI nicht
  erreichbar).
- **Review, dritte Runde:** `forgetAddress` verwirft auch die Session, die mit der
  Adresse entstanden ist (sie stammt immer aus diesem Beitritt, weil gemerkt nur
  wird, wenn nichts in Gebrauch war). Adress-Fallback beim Beitritt: Chat,
  Einladung, `addressInUse`, Konto. Bei `OtherAddressInUseError` kein „Retry“,
  dafür ein Hinweis, was zu tun ist. Der Hinzufügen-Dialog meldet „Bereits
  Mitglied: …“, statt still zu überspringen. Test für den Rollback (Gruppenschlüssel
  beim ersten Beitritt 403). **Bewusst nicht umgesetzt:** eine Prüfung beim Annehmen
  einer Kontakteinladung gegen die Gruppenadresse (würde F7 ändern, eine
  Produktentscheidung) und `localUserId` im Dialog zu speichern; beides gehört
  zum Ticket „Sessions und Adressen pro Server und Adresse“.
