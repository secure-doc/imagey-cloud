# Plan: Zeitstempel in Nachrichten

Branch: `add-timestamp` · Stand: 2026-10-06

## 1. Ziel

- Jede Nachricht zeigt ihre Uhrzeit in der Bubble.
- Zwischen Nachrichten verschiedener Tage steht ein Tagestrenner
  ("Heute", "Gestern" oder das Datum).
- Die Chatliste zeigt statt des heutigen Platzhalters
  (`new Date()` in `Chats.tsx`) das Datum der letzten Nachricht, für Kontakte
  und für Gruppen.

Außerhalb des Umfangs: Lesebestätigungen, „zuletzt online“, Sortieren der
Chatliste nach Aktivität (das wäre ein kleiner Folgeschritt, sobald
§4.3 steht).

## 2. Entscheidung: Server stempelt

Den Zeitstempel setzt der **Server** beim `POST …/messages`, als Klartext neben
dem verschlüsselten Inhalt.

- Die Uhr des Servers ist vertrauenswürdig und monoton genug zum Sortieren. Die
  Uhr des Clients kann falsch gehen oder manipuliert sein.
- **Es wird kein zusätzliches Metadatum offengelegt.** `MessageId` ist schon
  heute `currentTimeMillis() + "-" + UUID`. Der Server kennt den Zeitpunkt
  also bereits, und er steht sowieso in jedem Dateinamen.
- Das Inhaltsformat (ein schlichter String plus die Präfix-Konventionen in
  `parseMessageContent.ts`) bleibt unverändert.

Die Entscheidung wird in einem kurzen **ADR 0021** festgehalten: Der
Zeitstempel ist ein Server-Metadatum im Klartext. Verworfen wurden ein
verschlüsseltes `sentAt` vom Client und beide Varianten zusammen. Ein
verschlüsseltes `sentAt` kann später ergänzt werden, etwa für einen
Offline-Versand.

### Format

Das Feld heißt `timestamp` und ist ein ISO-8601-String in UTC mit
Millisekunden, z. B. `"2026-10-06T14:03:12.481Z"`. Das passt zu
`DeviceInfo.createdAt`, ist in den gespeicherten JSON-Dateien lesbar, und
`new Date(…)` im Frontend kann es direkt verarbeiten.

### Altdaten (kein Migrationsskript, ADR 0008)

`imagey.cloud` läuft bereits, deshalb gibt es einen günstigen Fallback beim
Lesen. Fehlt `timestamp` in der gespeicherten Datei, wird es aus dem
Millisekunden-Präfix der `MessageId` abgeleitet. Jede Nachricht hat damit einen
Zeitstempel; eine ID ohne gültiges Präfix ist ein Datenfehler. Auch die
Test-Fixtures verwenden IDs der Form `<epochMillis>-<UUID>`
(`testdata.ts: messageId(n)`, `ContractTest.messageId(n)`).

## 3. Frontend (zuerst, wie in AGENTS.md vorgeschrieben)

### 3.1 Modell und Repository

- `chat/Message.ts`: `timestamp?: string` ergänzen. Das Feld ist optional,
  wegen der Altdaten aus §2.
- `MessageService.receiveDecryptedMessages`: `timestamp` an die Nachricht
  durchreichen.
- `MessageRepository.sendMessage`: Der Server antwortet künftig mit
  `201 Created`, dem `Location`-Header und dem Body
  `{ "id": …, "timestamp": … }` (§4.1). Die Funktion gibt `{ id, timestamp }`
  zurück, und `sendEncryptedMessage` übernimmt beides in die lokale `Message`.
  So zeigt die eigene Nachricht sofort die Uhrzeit des Servers. Ein
  vorläufiger `new Date()`-Wert würde von der Uhrzeit abweichen, die später
  der Long-Poll liefert.
- Neu: `messageRepository.fetchLastActivity(ownerId, chatId)` →
  `HEAD …/messages` → `Last-Modified` als `Date | undefined` (§4.3).

### 3.2 Formatierung: `chat/messageTime.ts` (neu)

- `formatMessageTime(ts, language)` gibt die Uhrzeit zurück:
  `toLocaleTimeString(language, { hour: "2-digit", minute: "2-digit" })`.
- `dayKey(ts)` gibt das lokale Datum als `YYYY-MM-DD` zurück. Danach wird
  gruppiert.
- `formatDaySeparator(ts, language, t, now = new Date())` gibt `t("Today")`,
  `t("Yesterday")` oder `toLocaleDateString(language, { dateStyle: "medium" })`
  zurück. `now` lässt sich injizieren, damit die Funktion testbar bleibt.
- `formatChatListDate(ts, language, now)`: heute die Uhrzeit, sonst das Datum,
  wie in gängigen Messengern.
- In `translation/locales/{de,en}.json` kommen die Keys `Today` und
  `Yesterday` dazu. Danach den i18next-Extract laufen lassen.

### 3.3 `ConversationView.tsx`

- Beim `messages.map` den `dayKey` der vorherigen Nachricht mitführen. Wechselt
  er, kommt vor die Bubble ein Trenner, z. B. `<div className="center-align">`
  mit einem `chip`-Label. Nachrichten ohne `timestamp` erzeugen keinen Trenner.
- In jeder Bubble steht unter dem Inhalt `<small className="right-align">`
  mit der Uhrzeit, im Stil von BeerCSS und mit gedämpfter Opazität. Das gilt
  auch für `SharedDocumentMessage` und Einladungen.
- Für die Barrierefreiheit wird die Uhrzeit in ein
  `<time dateTime={timestamp}>` gesetzt. Tests können dann über
  `locator("time")` prüfen.

### 3.4 Chatliste: `pages/Chats.tsx`

- Kleiner Hook `useLastActivity(owner, chatId)` (in `chat/messageHooks.ts`):
  einmalig `fetchLastActivity` beim Mount. Bei einem Fehler oder ohne
  Nachrichten ist das Ergebnis `undefined`, und es wird kein Label gezeigt.
- Wegen der Hook-Regeln wird der Listeneintrag eines Kontakts in eine eigene
  Komponente `ContactListItem` ausgelagert. Das Gleiche gilt für den
  Gruppeneintrag, Schlüssel ist `(group.owner, group.groupId)`.
- Der Platzhalter `new Date().toLocaleDateString(...)` entfällt.
- N Kontakte erzeugen N `HEAD`-Requests. Bei der heutigen Größe ist das
  vertretbar. Wird es zu viel, ersetzt man die Requests später durch einen
  Batch-Endpunkt (siehe §7).

### 3.5 Tests (Playwright + Pact)

- `chat.test.ts`, „receive messages“: Die Antwort enthält
  `timestamp: MatchersV3.datetime("yyyy-MM-dd'T'HH:mm:ss.SSSX", "2026-10-06T14:03:12.481Z")`.
  Der Test setzt `page.clock.setFixedTime(...)` und prüft:
  - die angezeigte Uhrzeit,
  - den Trenner „Today“.
  Ein zweiter Datensatz mit Vortags- und Altdatum deckt die Zweige
  „Yesterday“ und „Datum“ ab.
- „send a message“: Die 201-Antwort bekommt den JSON-Body
  `{ id, timestamp }`. Der Test prüft, dass die Uhrzeit sofort an der eigenen
  Bubble steht.
- Nachricht ohne `timestamp` (Altdaten): Es gibt keinen Trenner und keine
  Uhrzeit. Dieser Zweig ist für das 89-%-Branch-Gate nötig.
- Chatliste:
  - Pact-Interaktion `HEAD …/chat-laura/messages` mit `Last-Modified`.
  - Für den Fall „keine Nachrichten“ eine Interaktion mit `200` ohne
    `Last-Modified`.
  - Den Fehlerpfad nicht über Pact abdecken, sondern über `page.route`
    (siehe Memory „error-path tests“).
  - Für die Gruppe ein entsprechender `HEAD` in `groups.test.ts`.
- Achtung beim Race mit `runningPactRequests`: Die neuen `HEAD`-Requests laufen
  parallel zum Laden der Chatliste. Vor dem Poll auf `waitForResponse` warten
  (siehe Memory „runningPactRequests race“).
- `testdata.ts`: `messages: { id; content; timestamp? }`.
- Danach `npm run lint`, `npx tsc --noEmit` und `mvn clean verify` in
  `imagey-web`.

## 4. Backend

### 4.1 Domain und Speicherung

- `Message` bekommt die Komponente
  `@JsonbProperty("timestamp") @JsonbTypeAdapter(...) Instant timestamp`.
  Alternativ ein eigener Wert-Record `MessageTimestamp` mit Adapter auf einen
  ISO-String, analog zu `MessageId`.
  - Der `@JsonbCreator` muss das neue Feld nullable annehmen.
  - Achtung, Johnzon-Gotcha: Jedes Record-Feld braucht seinen Adapter, sonst
    fällt es beim (De-)Serialisieren still weg (siehe Memory ADR 0016).
- Den Zeitpunkt nur einmal erzeugen und für beides verwenden: für die `MessageId`
  und für `timestamp`. Dazu bekommt `MessageId` einen Konstruktor
  `MessageId(Instant)`, und `persist` macht
  `Instant now = clock.instant()` → `new MessageId(now)`, `timestamp = now`.
  Für Tests wird eine `java.time.Clock` als CDI-Producer injizierbar gemacht,
  falls es noch keinen gibt.
- `MessageRepository.persist` schreibt `timestamp` in die JSON-Datei.
- `fetchMessage` und `fetchMessages` nutzen den Fallback aus §2:
  `timestamp == null` → aus dem Id-Präfix ableiten.

### 4.2 `MessageResource.sendMessage`

- Antwort: `Response.created(location).entity(new SentMessage(id, timestamp))`
  mit dem Typ `APPLICATION_JSON`. Der Typ `SentMessage` ist ein kleiner Record,
  damit `channel` und `sender` nicht unnötig zurückkommen.
- Der Long-Poll (`onMessageSent`) liefert die `Message` bereits mit `timestamp`
  aus.

### 4.3 Neuer Endpunkt: `HEAD …/messages` (letzte Aktivität)

- `@HEAD @RolesAllowed({"owner","member"})` im selben Resource: liefert
  `200` und `Last-Modified` aus dem `timestamp` der neuesten Nachricht. Ohne
  Nachrichten liefert er `200` ohne den Header.
- `MessageRepository.findLatestTimestamp(owner, chatId)`: Die Keys sind nach
  Id sortiert, also chronologisch. Gelesen wird nur die letzte Datei.
  - Die Datei wird gelesen, weil der Zeitstempel dort steht (Altdaten:
    Id-Präfix).
- Die Zugriffsprüfung ist dieselbe wie bei `GET`, über `RolesFilter`. Es wird
  keine neue Information offengelegt, denn ein Mitglied kann dasselbe über
  `GET` sehen.
- `Last-Modified` hat nur Sekundenauflösung. Für eine Datumsanzeige reicht das.

### 4.4 Tests und Fixtures

- `MessageResourceTest`:
  - `timestamp` im POST-Body und im GET.
  - Fallback aus dem Id-Präfix.
  - `HEAD` mit und ohne Nachrichten.
- Fixture `…/chat-laura/messages/<millis>-<uuid>.json` (Nachricht 123):
  `timestamp` ergänzen, damit die
  ContractTest-Antwort zum Pact-Matcher passt. Den Fallback-Fall deckt eine
  eigene Unit-Test-Fixture ab.
- `ContractTest` mit den frisch gebauten Pacts von `imagey-web` laufen lassen
  (`mvn clean install` in `imagey-web`, siehe AGENTS.md und Memory
  „contract-test pacts“).
- Ggf. braucht der ContractTest einen Provider-State für die
  `HEAD`-Interaktionen „Chat ohne Nachrichten“ (`chat-mary` ist schon leer).
- `mvn clean verify` in `imagey-server`: Tests, Coverage, Checkstyle.

## 5. Reihenfolge

1. ADR 0021 (kurz).
2. FE: Modell, Repository und `messageTime.ts`.
3. FE: `ConversationView` (Uhrzeit + Trenner), dann Tests und Pacts.
4. FE: Chatliste (`HEAD`, `ContactListItem`/Gruppeneintrag), dann Tests und
   Pacts.
5. FE: Lint, `tsc`, `mvn clean verify` (`imagey-web`).
6. BE: `Message`/`MessageId`/`Clock`, Repository, Resource (POST-Body, `HEAD`),
   dann Fixtures und `MessageResourceTest`.
7. BE: `mvn clean verify` (`imagey-server`) mit `ContractTest`.
8. Manuell prüfen mit `docker compose up -d`: zwei Browser chatten lassen und
   Uhrzeit, Trenner und Chatliste kontrollieren.

## 6. Risiken

- **Branch-Coverage-Gate (89 %):** Die Zweige „Heute“, „Gestern“, „Datum“,
  „kein Timestamp“ und „Fehler bei `HEAD`“ brauchen jeweils einen Test.
  Deshalb wird `now` injiziert und `page.clock` verwendet.
- **Zeitzone in Tests:** Playwright läuft in der lokalen Zeitzone. Deshalb in
  `playwright.config.js` `timezoneId: "Europe/Berlin"` setzen oder im Test
  fixieren, sonst kippt der Tageswechsel je nach Maschine.
- **Pact und `HEAD`:** pact-js v3 unterstützt `HEAD`. Den Body leer lassen.

## 7. Spätere Erweiterungen

- Chatliste nach letzter Aktivität sortieren.
- Batch-Endpunkt für die letzte Aktivität mehrerer Chats, falls die
  N-`HEAD`-Requests stören.
- Verschlüsseltes, vom Sender signiertes `sentAt` für einen Offline-Versand.
