# Review: F10 – Beiträge als Gast (F10a + F10b), Branch `f10-guest-contributions`

Review der nicht committeten Änderungen vom 2026-12-20, abgeglichen mit
`docs/plans/f10-guest-contributions.md`, ADR 0013 A14 und dem ADR-0019-Amendment.

**Geprüft:** Server (`DocumentResource`, `DocumentService.attachDocument`, `GuestPolicy`,
`FederationSettings`, `DocumentRepository.countDocuments`, Exception-Mapper), Frontend
(`attachDocument`, `attachCopy`, `shareDocumentIntoGroup`, `ensureProfileCopy`, `GroupChat`,
`SendMessageForm`, `ConversationView`, `SharedDocumentMessage`, `useGroupMemberProfiles`,
`parseMessageContent`, `handlePush`), Tests (Server, Contract, E2E) und Doku.

**Ausgeführt:** `npx tsc --noEmit` und `npm run lint` in `imagey-web` sind grün.
**Nicht ausgeführt:** die Maven-Builds (`imagey-web`, `imagey-server`), die Coverage-Gates
und die E2E-Suite.

## Übersicht

| # | Befund | Schwere |
|---|---|---|
| 1 | Größengrenze für Gäste greift erst, nachdem der ganze Body im Speicher liegt | Mittel |
| 2 | Ein Ordner lässt sich als „Kopie“ in eine fremde Gruppe teilen, die Kopie verrät seinen Inhalt | Mittel |
| 3 | Kontingent-Prüfung ist nicht atomar | Niedrig |
| 4 | Ausgeblendete `member-profile`-Nachrichten verschieben die „letzte Aktivität“ | Niedrig |
| 5 | Teilweise fehlgeschlagene Profil-Kopie erzeugt beim nächsten Öffnen eine weitere | Niedrig |
| 6 | Fehlermeldung „Speicher auf diesem Server ist voll“ beschreibt das Kontingent falsch | Niedrig |
| 7 | ADR 0013 A14: „fehlendes Ziel = 403“ stimmt nicht für den Besitzer | Doku |
| 8 | Testfälle aus Plan §4.3 fehlen | Tests |

Was gut gelöst ist, steht am Ende (§10).

---

## 1. Größengrenze für Gäste greift erst, nachdem der ganze Body im Speicher liegt

**Dateien:** `imagey-server/.../application/DocumentResource.java` (`uploadDocument`,
`uploadedFiles`), `imagey-server/.../domain/document/DocumentService.java`
(`requireWithinGuestLimits`)

Die 25-MiB-Grenze (`federation.guest.max-upload-bytes`) prüft
`DocumentAttachment.size()`. Zu diesem Zeitpunkt hat CXF den Multipart-Body schon
vollständig gelesen. `document` und `folder` kommen als `EncryptedContent` an, die Dateien
über `attachment.getObject(byte[].class)`, alles als `byte[]` im Heap. Eine Obergrenze für
die Request-Größe gibt es nirgends: weder ein CXF-`attachment-max-size` noch ein
Servlet-/Meecrowave-Limit noch eine Angabe im Repo für den Reverse Proxy.

Dazu kommt die Reihenfolge: Die Resource liest den Body, **bevor** `requireBelongsTo` läuft.
Auch ein Gast, der in keiner Gruppe Mitglied ist, bringt den Server also dazu, beliebig große
Bodies zu lesen.

**Warum das mit F10 relevant wird:** Vorher erreichten nur lokale, registrierte Besitzer
diesen Endpunkt. Jetzt ist `POST {self}/documents` die erste Gast-Route mit Datei-Body. Eine
Gast-Session braucht zwar eine Einladung (`GuestSessionService.redeemInvitation`), aber die
413 aus dem Plan (§2.3) soll gerade vor großen Gast-Uploads schützen, und das tut sie für den
Speicher (Blob-Store), nicht für den Heap.

**Szenario:** Ein eingeladener Gast schickt einen 2-GiB-Multipart an
`POST /users/{self}/documents`. CXF puffert die Teile (über der Memory-Schwelle in
Temp-Dateien), `getObject(byte[].class)` lädt sie in den Heap, danach kommt
`OutOfMemoryError` oder eine volle Temp-Partition. Ein paar parallele Requests mit je 25 MiB
reichen nicht aus, ein großer schon.

**Möglicher Fix:**

- Eine harte Obergrenze für die Request-Größe, möglichst vor dem Parsen. Zwei Wege:
  - CXF-Bus-Property `attachment-max-size` (und `attachment-memory-threshold`) setzen.
  - In `RolesFilter` bzw. einem eigenen `ContainerRequestFilter` für Gast-Sessions den
    `Content-Length` gegen `guestMaxUploadBytes` plus etwas Spielraum prüfen (413, bevor
    der Body gelesen wird). Ohne `Content-Length` (chunked) ablehnen oder per
    begrenztem Stream lesen.
- Den Reverse Proxy der Kits (`deploy/`, `infra-i1`) mit einem passenden Body-Limit
  ausliefern (`request_body { max_size … }` in Caddy bzw. `client_max_body_size` in nginx).
  Bei der Gelegenheit prüfen, welches Limit der heutige nginx auf dem Server hat. Der
  nginx-Default von 1 MiB würde schon Bilder-Uploads abschneiden.
- Server-Test: Ein Gast-Request mit `Content-Length` über der Grenze bekommt 413, ohne dass
  die Resource aufgerufen wird.

## 2. Ein Ordner lässt sich als „Kopie“ in eine fremde Gruppe teilen

**Dateien:** `imagey-web/src/document/DocumentService.ts` (`attachCopy`),
`imagey-web/src/chat/SendMessageForm.tsx` (Dialog „Share Document“)

Der Teilen-Dialog listet **alle** Kinder des Root-Ordners
(`loadFolderChildren(userId, documentsId, …)`), also auch Ordner. In einer Gruppe auf einem
fremden Server geht jedes gewählte Dokument durch `attachCopy`. Für einen Typ außer `image`,
`file` und `publicProfile` ist `fileProperties` leer, und `attachCopy` kopiert einfach die
ganzen Metadaten:

- `FolderMetadata.documents`: Namen, IDs, `mediumImageId` und die unter dem Ordner-Key
  gewrappten `sharedKey`s der Kinder
- `FolderMetadata.sharedWith`: die UserIds der Kontakte, mit denen der Ordner geteilt ist,
  und ob sie Beiträge leisten dürfen

Die Kopie ist mit dem Gruppen-Key lesbar, also für alle Gruppenmitglieder auf G. Die
Kinder-Keys bleiben sicher, weil der Original-Ordner-Key nicht mitgeht. Namen, Struktur und
der Kreis, mit dem der Ordner geteilt ist, werden aber offengelegt. Brauchbar ist die Kopie
nicht: Die Einträge zeigen auf Dokumente auf B, die über G nicht erreichbar sind.

(In lokalen Gruppen und Chats lässt der Dialog das Teilen eines Ordners auch zu, dort mit
dem Original-Key. Das ist älter als F10 und nicht Teil dieses Reviews, gehört aber zur selben
Frage: Soll der Dialog Ordner überhaupt anbieten, seit es `shared-folder` gibt?)

**Möglicher Fix:**

- `attachCopy` nimmt nur `image`, `file` und `publicProfile` an und wirft sonst einen Fehler
  (ein `switch` mit `never`-Prüfung statt der verschachtelten Ternaries, dann fällt ein neuer
  Typ beim Kompilieren auf).
- Den Dialog in `SendMessageForm` auf teilbare Typen filtern, mindestens in Gruppen mit
  `chatOrigin`.
- Contract-Test: Ein Ordner wird in einer fremden Gruppe nicht angeboten bzw. nicht
  hochgeladen.

## 3. Kontingent-Prüfung ist nicht atomar

**Datei:** `imagey-server/.../domain/document/DocumentService.java`
(`requireWithinGuestLimits`)

`countDocuments(caller) >= guestMaxDocuments` und das spätere `persist` sind getrennte
Schritte. N parallele Anhänge bei Stand `max - 1` kommen alle durch, der Gast landet bei
`max - 1 + N`. Die Wirkung ist begrenzt (pro Request höchstens 25 MiB, wenn §1 gelöst ist,
und der Gast muss Mitglied sein). Die Grenze ist also eher weich.

**Möglicher Fix:** als bekannte Unschärfe im ADR vermerken, oder pro Gast über
`StripedLock` (wie beim Ordner-Lock) serialisieren. Für eine Grenze dieser Art ist der Vermerk
vermutlich genug.

## 4. Ausgeblendete `member-profile`-Nachrichten verschieben die „letzte Aktivität“

**Dateien:** `imagey-web/src/chat/messageHooks.ts` (`useLiveActivity`, `useLastActivity`),
`imagey-web/src/pages/GroupChat.tsx`

`ConversationView` filtert `member-profile` aus. Die Chat-Liste sieht die Nachricht aber
weiter:

- `useLiveActivity(groupId, messages)` nimmt den Zeitstempel der letzten Nachricht, auch
  einer ausgeblendeten.
- `useLastActivity` liest `HEAD …/messages` (`Last-Modified`), und der Server kennt die
  Nachrichtentypen nicht.

**Szenario:** Bob (Gast von B) öffnet die Gruppe „Team“ nach einer Profiländerung. Bei
Alice und Carol springt die Gruppe in der Chat-Liste auf „heute, 14:03“, in der
Unterhaltung ist aber keine neue Nachricht zu sehen. Mit dem Plan, die Liste nach letzter
Aktivität zu sortieren, rutscht die Gruppe nach oben.

**Möglicher Fix:** `useLiveActivity` bekommt die gefilterten Nachrichten (der Filter
gehört dann in einen kleinen gemeinsamen Helper `isVisibleMessage`, den auch
`ConversationView` nutzt). Für `useLastActivity` gibt es ohne Serveränderung keinen sauberen
Weg. Das sollte als bekannte Lücke ins ADR-0019-Amendment, weil Profiländerungen selten sind.

## 5. Teilweise fehlgeschlagene Profil-Kopie erzeugt beim nächsten Öffnen eine weitere

**Datei:** `imagey-web/src/contact/GroupService.ts` (`ensureProfileCopy`)

Die Reihenfolge ist: Kopie anhängen → `member-profile` posten → `profileCopy` per
`updateChatList` merken. Schlägt einer der beiden letzten Schritte fehl (Netz weg, Gast-Session
abgelaufen, 412-Retries erschöpft), setzt `GroupChat` den Ref zurück. Beim nächsten Öffnen
entsteht eine **neue** Kopie, die alte bleibt liegen und zählt auf das Kontingent (§2.3).
Dasselbe gilt, wenn zwei Geräte des Gastes die Gruppe gleichzeitig zum ersten Mal öffnen.

Das ist selten und wegen Löschen-gibt-es-noch-nicht im Plan schon als Lücke akzeptiert. Mit
wenig Aufwand ließe es sich aber verkleinern.

**Möglicher Fix:** `profileCopy` direkt nach dem Anhängen mit einem Status merken
(`{ documentId, revision, announced: false }`) und beim nächsten Öffnen nur die Nachricht
nachholen, statt neu zu kopieren. Alternativ: das Ergebnis von `ensureProfileCopy` (die neue
Liste) an `ChatsList` weitergeben. Heute wird es verworfen, und `chatsDocumentInfo` behält die
alte Revision, bis die Liste neu geladen wird.

## 6. Fehlermeldung „Speicher auf diesem Server ist voll“ beschreibt das Kontingent falsch

**Datei:** `imagey-web/src/chat/SendMessageForm.tsx` (`shareErrorMessage`)

Die 409 beim Anhängen bedeutet „dein Kontingent als Gast ist erschöpft“, nicht „der Server
ist voll“. Die Meldung legt nahe, dass auch andere nichts mehr teilen können und der Betreiber
etwas tun muss. Außerdem wird jede 409 in jedem Chat so übersetzt. Heute kommt dort praktisch
keine andere 409 an (`storeSharedKey` schluckt die 409 für doppelte Key-Einträge), aber die
Zuordnung ist fragil.

**Möglicher Fix:** Text wie „Dein Speicher auf diesem Server ist voll“ bzw. „Du kannst in
dieser Gruppe keine weiteren Dateien teilen“, und die 409-Zuordnung nur anwenden, wenn
`share` angehängt hat (z. B. eine eigene Fehlerklasse `GuestQuotaExceeded` in
`attachCopy` werfen).

## 7. ADR 0013 A14: „fehlendes Ziel = 403“ stimmt nicht für den Besitzer

**Datei:** `docs/adr/0013-cross-server-federation.md` (A14)

A14 schreibt „A missing target and a missing membership both answer `403`“. Der Code
(`requireBelongsTo`) und der Test `ownerAttachesDocument` geben dem **Besitzer** für ein
fehlendes eigenes Ziel 404. Das ist richtig (er erfährt nur etwas über den eigenen Baum), der
ADR sollte es aber so sagen. Der Halbsatz „or the attach variant with a folder target, is a
`400`“ ist missverständlich formuliert. Gemeint ist: `folderOwner`/`folderId` ohne `folder`-Teil.

## 8. Testfälle aus Plan §4.3 fehlen

Gegenüber der Tabelle in §4.3 fehlen in der Contract-Suite:

- **Zweite Gruppe auf demselben Server → eigene Kopie** (§2.5, „eine Kopie pro Gruppe“)
- **Teilen schlägt in einem lokalen 1:1-Chat bzw. einer lokalen Gruppe fehl** →
  allgemeine Meldung, keine Nachricht gepostet, nächstes Senden blendet die Meldung aus
  (`chat.test.ts` / `groups.test.ts` über `page.route`). Abgedeckt ist das nur in der
  fremden Gruppe (`federated-groups.test.ts`).
- **`parseMessageContent` mit ungültiger `member-profile`-`documentId`** → wird als Text
  gelesen
- **Anzeige-Reihenfolge**: `publicProfiles` gewinnt gegen eine Profil-Kopie desselben
  Mitglieds (das ist der Fall, der eine Namensfälschung durch ein lokales Mitglied verhindert)

Die Server-Tests decken die Tabelle aus §3.4 vollständig ab, die E2E-Szenarien §5.1 bis §5.4
ebenfalls. Ob das Contract- und das kombinierte Coverage-Gate halten, ist ungeprüft (Maven
nicht ausgeführt).

---

## 9. Nachprüfung (2026-12-20)

Geprüft wurde der Stand nach dem Einbau der Befunde, noch nicht committet.

**Ausgeführt:** `npx tsc --noEmit` und `npm run lint` in `imagey-web` sind grün.
`GuestAccessTest` (21), `DocumentUploadTest` (39) und `GuestPolicyTest` (7) in
`imagey-server` sind grün. **Nicht ausgeführt:** die vollständigen Maven-Builds mit
`ContractTest`, Checkstyle und Coverage-Gates, die Playwright-Contract-Suite und die E2E-Suite.

| # | Status | Umsetzung |
|---|---|---|
| 1 | **erledigt, ein Rest** | `GuestBodyLimitFilter` (Servlet-Filter auf `/users/*`, läuft vor CXF): Gast-Requests mit `Content-Length` über Grenze + 1 MiB → 413, Multipart ohne `Content-Length` → 411. Drei Server-Tests über rohe Sockets. ADR A14 empfiehlt ein Body-Limit im Reverse Proxy. Rest siehe 9.1 |
| 2 | **erledigt (Befund war zum Teil falsch)** | `attachCopy` nimmt über `copyableFileProperties` nur noch `image`, `file` und `publicProfile` an und wirft sonst. **Korrektur:** Der Teilen-Dialog hat nie Ordner angeboten, denn `loadFolderChildren` filtert `type === "folder"` schon heraus. Der beschriebene Weg über die Oberfläche war also nicht möglich. Die neue Prüfung ist eine zusätzliche Absicherung |
| 3 | **erledigt (dokumentiert)** | ADR A14: „the limit is soft“, mit Begründung. Kein Lock, das war die vorgeschlagene leichtere Variante |
| 4 | **erledigt** | `isVisibleMessage` in `parseMessageContent.ts`, genutzt von `ConversationView` und `useLiveActivity`. `HEAD …/messages` ist im ADR-0019-Amendment als bekannte Lücke vermerkt |
| 5 | **erledigt** | `profileCopy.announced`: Die Kopie wird vor der Nachricht gemerkt (`announced: false`), beim nächsten Öffnen wird nur die Nachricht nachgeholt. Test „a copy that was attached but not announced …“. Das Ergebnis von `ensureProfileCopy` verwirft `GroupChat` weiterhin. Unkritisch, weil die Route per `key={groupId}` neu gemountet wird und `ChatsList` dabei neu lädt |
| 6 | **erledigt** | `GuestQuotaExceeded` wird nur von `attachCopy` bei 409 geworfen. Neuer Text „You cannot share more files in this group“ / DE in beiden Locales |
| 7 | **erledigt** | A14 nennt die 404 für den Besitzer. Der Satz zum 400-Fall ist umformuliert |
| 8 | **größtenteils erledigt** | Neu: `publicProfiles` gewinnt gegen eine Kopie, ungültige `member-profile`-ID wird Text, fehlgeschlagenes Teilen im 1:1-Chat (`federated-chat.test.ts`, Fehler beim Key-Eintrag auf dem eigenen Server), jedes Teilen erzeugt eine eigene Kopie. **Fehlt weiter:** „zweite Gruppe auf demselben Server → eigene Profil-Kopie“ (§2.5) |

### 9.1 Rest zu Befund 1: Die 413 aus dem Servlet-Filter hat keine CORS-Header

**Datei:** `imagey-server/.../application/authentication/GuestBodyLimitFilter.java`

Die CORS-Header setzt `CorsFilter`, ein JAX-RS-`ContainerResponseFilter`. Eine Antwort, die
`GuestBodyLimitFilter` schon auf Servlet-Ebene schreibt, erreicht JAX-RS nie und trägt deshalb
kein `Access-Control-Allow-Origin`. Gast-Requests sind immer Cross-Origin. Der Browser gibt dem
Client dann keinen Status, sondern einen `TypeError` („Failed to fetch“). Dazu kommt das
`Connection: close`, oft noch während des Uploads.

**Szenario:** Bob teilt ein 40-MiB-Video in Alices Gruppe auf A. A antwortet mit 413 aus dem
Filter, Bobs Browser meldet einen Netzwerkfehler, und `SendMessageForm` zeigt „Das Teilen ist
fehlgeschlagen“ statt „Die Datei ist zu groß für diese Gruppe“. Die passende Meldung erscheint
nur im schmalen Bereich zwischen 25 und 26 MiB, wo die 413 aus `DocumentService` kommt. Der
Contract-Test „a copy that A refuses as too large …“ fängt das nicht, weil `page.route` die 413
direkt liefert.

Die Sicherheitswirkung des Filters ist davon nicht berührt.

**Möglicher Fix (einer davon):**

- Im Filter für Gast-Requests die Gast-CORS-Header selbst setzen (dieselben wie
  `CorsFilter.addGuestHeaders`, am besten über eine gemeinsame Hilfsmethode).
- Oder im Client vor dem Upload prüfen: Ist die Summe der verschlüsselten Teile größer als
  25 MiB, gleich die Meldung „zu groß“ zeigen. Das spart auch den nutzlosen Upload. Die Grenze
  ist dann aber an zwei Stellen gepflegt, oder der Server veröffentlicht sie (z. B. im
  Federation-Key-Dokument).

### 9.2 Kleinigkeiten

- `GuestBodyLimitFilter`: `contentType.toLowerCase()` ohne `Locale.ROOT`. Unter türkischer
  Locale wird aus `MULTIPART/…` „multıpart“, und der 411-Zweig greift nicht. Die Größengrenze
  über `Content-Length` greift trotzdem.
- Chunked Bodies **ohne** Multipart (JSON an `POST …/messages`, `PUT …/contact-requests/…`)
  lässt der Filter ohne Grenze durch. Das war vor F10 schon so und betrifft kleine JSON-Routen,
  passt aber zur selben Frage wie das Proxy-Limit.
- Der `default`-Zweig in `copyableFileProperties` ist über die Oberfläche nicht erreichbar
  (der Dialog zeigt keine Ordner). Das kann eine Branch-Lücke im Contract-Gate ergeben, wenn
  der Zweig nicht von woanders getestet wird. Mit dem Maven-Build von `imagey-web` prüfen.

### 9.3 Zweite Nachprüfung (2026-12-20, Commit c69475b)

- **CORS-Lücke (§9.1): behoben.** `GuestBodyLimitFilter.refuse` setzt `CorsFilter.GUEST_HEADERS` (gemeinsame Konstante mit `CorsFilter`). `GuestAccessTest` prüft `Access-Control-Allow-Origin: *` auf der 413.
- **`Locale.ROOT`: behoben.**
- **Fehlender Test „zweite Gruppe → eigene Profil-Kopie“: ergänzt** (`federated-groups.test.ts`, „a copy made for another group does not count: every group gets its own“).
- Bewusst offen bleiben: das weiche Kontingent (§3), die `HEAD`-Lücke bei der letzten Aktivität (ADR 0019) und ungedeckelte chunked JSON-Bodies (schon vor F10 so).

## 10. Was gut gelöst ist

- **Gast-Allowlist minimal:** Nur `POST {self}/documents` kommt dazu. `PUT` auf Dokumente
  und Dateien und `POST …/keys` bleiben zu, und `GuestPolicyTest` und
  `guestCannotUseTheOtherDocumentWrites` sichern das ab.
- **Keine Existenz-Orakel:** Fehlende Mitgliedschaft und fehlendes Ziel geben für Fremde
  dieselbe 403. Die Grenzen werden erst **nach** der Mitgliedschaft geprüft, ein Fremder
  erfährt also nichts über das Kontingent.
- **Einstellungsdokument abgefangen:** `kid == issuer` zählt nur für den Besitzer, damit
  der Key-Slot, den der Besitzer für jeden belegen kann, kein Weg zum Anhängen ist.
- **Nichts im fremden Baum:** `attachDocument` schreibt nur in den Baum des Aufrufers, und
  ein Test prüft das.
- **Kopie mit neuem Key und neuen Datei-IDs**, `revision` und `origin` werden entfernt. Der
  Contract-Test prüft, dass sich die Kopie nicht mit dem Original-Key entschlüsseln lässt.
- **`member-profile` wird dem vom Server gesetzten Absender zugeordnet** und im Baum des
  Absenders geladen, ein Mitglied kann also nur auf eigene Dokumente zeigen.
  `loadContactProfile` verlangt `type === "publicProfile"`, ein anderes Dokument ergibt kein
  Profil.
- **Abweichung `proveOwn`** im Plan begründet und in ADR und Test (`guestAttachesDocumentToGroup`
  liest die eigene Kopie mit Access-Path) nachgezogen.
- Typprüfung und Lint sind grün.
