# Review: Nachrichten-Zeitstempel (ADR 0021), Branch `add-timestamp`

Review der nicht committeten Änderungen vom 2026-10-06.

## 1. Letzte Aktivität in der Chat-Liste wird nie aktualisiert

**Datei:** `imagey-web/src/chat/messageHooks.ts` (`useLastActivity`), verwendet von
`LastActivityLabel` in `imagey-web/src/pages/Chats.tsx`

`useLastActivity` ruft `HEAD /users/{owner}/documents/{chatId}/messages` nur einmal
pro Mount mit demselben `(ownerId, chatId)` auf und lädt danach nicht mehr nach.
`Chat.tsx` und `GroupChat.tsx` zeigen die `ChatsList` aber als Seitenleiste neben der
offenen Unterhaltung an, und diese Leiste bleibt gemountet, solange der Chat offen ist.

**Szenario:**

- Die letzte Nachricht im Chat mit Laura ist drei Tage alt, also zeigt die
  Seitenleiste dieses Datum.
- Du schickst eine Nachricht, oder eine kommt per Long-Poll an. Die Unterhaltung zeigt
  sie sofort, die Seitenleiste aber weiter das alte Datum. Bei einem bisher leeren
  Chat zeigt sie gar keins.
- Ein Label, das für „heute“ eine Uhrzeit zeigt (`formatChatListDate`), bleibt nach
  Mitternacht stehen, obwohl die Nachricht dann von gestern ist.

Erst wenn die Route neu gemountet wird (also beim Wechsel in einen anderen Chat),
stimmt die Anzeige wieder.

**Möglicher Fix:**

- Bei `appendMessage` und bei neuen Nachrichten aus `usePolling` die letzte Aktivität
  des betroffenen Chats in der Liste setzen. Der Zeitstempel ist dort schon bekannt,
  ein weiterer HEAD-Request ist also nicht nötig. Als Kanal bietet sich der vorhandene
  `registerUpdate`-Mechanismus zwischen `Chat.tsx` und `ChatsList` an, oder ein
  kleiner Context bzw. Refresh-Trigger für `useLastActivity`.
- Das Label „heute“ beim Tageswechsel neu berechnen, etwa mit einem Timer bis
  Mitternacht.
- Den Playwright-Test für die Chat-Liste so erweitern, dass er nach dem Senden das
  aktualisierte Label prüft.

## 2. Test-Fixtures nutzen Nachrichten-IDs, die es im Produktivbetrieb nicht gibt

**Dateien:**

- `imagey-server/src/main/java/cloud/imagey/domain/contact/MessageRepository.java`
  (`findLatestTimestamp`, `fetchMessages`)
- `imagey-server/src/main/java/cloud/imagey/domain/contact/MessageId.java`
  (`timestamp()`, `compareTo`)
- Fixtures: siehe Liste unten

Im Produktivbetrieb hat jede `MessageId` die Form `<epochMillis>-<UUID>`; das gilt
schon vor diesem Ticket (früher `System.currentTimeMillis()`, jetzt
`clock.instant()`). Die Reihenfolge der Nachrichten beruht genau darauf:

- `findLatestTimestamp` wählt die neueste Nachricht per `max(String::compareTo)`
  über die Dateinamen.
- `fetchMessages` filtert `sinceId` per `MessageId.compareTo`, also ebenfalls per
  String-Vergleich.

Die Test-Fixtures verwenden dagegen IDs wie `msg-123`, `msg-1` … `msg-13`,
`msg-invite`, `msg-shared`, `not-a-time-legacy`. Bei diesen IDs liefern beide
Vergleiche falsche Ergebnisse:

- Eine ID ohne Zahlen-Präfix sortiert lexikalisch hinter alle echten IDs (`m`/`n`
  sind größer als `1`). Liegt `msg-123.json` neben echten Nachrichten im selben
  Chat, meldet `HEAD …/messages` den Zeitpunkt von `msg-123` statt der neuesten
  Nachricht. Hätte `msg-123` keinen gespeicherten `timestamp`, käme gar kein
  `Last-Modified`.
- Bei `msg-2` und `msg-10` gilt `"msg-10" < "msg-2"`. Mit `sinceId=msg-2` würde
  `msg-10` also nicht als neuere Nachricht erkannt.

Die Tests prüfen damit ein Verhalten, das im Betrieb nicht vorkommt. Echte
Sortierfehler könnten sie umgekehrt verdecken.

**Vorschlag:** Die Fixtures auf produktionsnahe IDs `<epochMillis>-<UUID>`
umstellen. Bei Nachrichten, die in einer bestimmten Reihenfolge stehen müssen,
aufsteigende Millisekunden verwenden.

- Server:
  `imagey-server/src/test/resources/data/d20cf443-4f96-418f-a957-c8cbef8677c3/documents/chat-laura/messages/msg-123.json`
  umbenennen. Der gespeicherte `timestamp` sollte zum ID-Präfix passen, so wie es
  `MessageRepository.persist` schreibt.
- Frontend (Pact- und Routing-Daten): `imagey-web/tests/integration/testdata.ts`,
  `chat.test.ts`, `groups.test.ts`, `notifications.test.ts`, `errors.test.ts`,
  `document.test.ts`, `media.test.ts`, `image.test.ts`. Die IDs fließen über Pact in
  `ContractTest` ein. Die Provider-States, die Nachrichten anlegen (z. B. „a document
  has messages with timestamps“), sollten dieselben IDs verwenden.
- Am besten bündelt eine Hilfsfunktion bzw. Konstanten in `testdata.ts` die IDs
  (`messageId(epochMillis)`), damit nicht jede Testdatei eigene Literale pflegt.

### Entscheidung: Sonderbehandlung von IDs ohne Zeit-Präfix entfällt

Jede gespeicherte Nachricht hat eine ID mit Millisekunden-Präfix. Nach der
Fixture-Umstellung gilt das auch für die Testdaten. Damit ist jede Nachricht
datiert: Entweder ist ihr `timestamp` gespeichert, oder er wird aus dem
ID-Präfix abgeleitet. Der Code für undatierte Nachrichten und die zugehörigen
Tests fallen weg.

Erhalten bleibt der Fallback für Altnachrichten **mit** Präfix, aber ohne
gespeicherten `timestamp`. Die gibt es im Betrieb tatsächlich.

**Server:**

- `MessageId.timestamp()` gibt `MessageTimestamp` statt
  `Optional<MessageTimestamp>` zurück. Die Prüfung `separator <= 0` und das
  Abfangen von `NumberFormatException`/`DateTimeException` entfallen. Eine ID ohne
  gültiges Präfix ist dann ein Datenfehler und darf mit einer Exception enden.
- `MessageRepository.withTimestampFallback`: Statt `map(...).orElse(message)` setzt
  es direkt `message.withTimestamp(message.id().timestamp())`.
- `MessageRepository.findLatestTimestamp`: Das `Optional.ofNullable` um den
  Zeitstempel entfällt. Leer ist das Ergebnis nur noch bei einem Chat ohne
  Nachrichten.
- `MessageResource.lastActivity`: Der Kommentar bleibt gültig (`Last-Modified`
  fehlt nur für einen leeren Chat).

**Frontend:**

- `imagey-web/src/chat/Message.ts`: `timestamp` wird ein Pflichtfeld
  (`timestamp: string`). Der Kommentar „Missing for legacy messages …“ entfällt.
- `MessageService.ts`: `timestamp: m.timestamp ?? undefined` wird zu
  `timestamp: m.timestamp`.
- `MessageRepository.sendMessage` gibt `{ id: string; timestamp: string }` zurück.
- `ConversationView.tsx`: Die Prüfungen `m.timestamp && …` bzw.
  `messages[index - 1]?.timestamp ? … : undefined` vereinfachen sich. Das gilt für
  den Tagestrenner (der Vergleich mit der Vorgängernachricht bleibt) und für die
  Uhrzeit in der Sprechblase.

**Tests:**

- `MessageResourceTest.lastActivityWithoutTime` entfällt.
- `MessageResourceTest.legacyMessagesFallBackToTheIdPrefix`: Der Teil mit
  `not-a-time-legacy` entfällt (Nachricht, `containsExactly`-Eintrag und
  `isNull()`-Assertion). Der Fallback aus dem Präfix (`1759755792481-legacy`) wird
  weiter getestet.
- Im Frontend fallen Tests bzw. Testdaten weg, die Nachrichten ohne `timestamp`
  abdecken (z. B. Pact-Bodies ohne `timestamp`).
- Die Coverage-Gates (`mvn clean verify` in `imagey-web` und `imagey-server`, siehe
  `AGENTS.md`) müssen weiter grün sein. Durch den entfallenen Code sinkt die Zahl
  der Zweige, das sollte eher helfen.

**Dokumentation:**

- ADR 0021: Den Satz „ids without such a prefix yield no timestamp“ ersetzen durch
  „Jede Nachricht hat einen Zeitstempel“.
- `docs/plans/message-timestamps.md`, Abschnitte 4.3 und 4.4: Die Hinweise auf
  Fixtures ohne Präfix (`msg-123`) und auf `timestamp == null` anpassen.

## Nachprüfung der Umsetzung (2026-10-06)

Geprüft wurden die nicht committeten Änderungen nach Umsetzung von Finding 1, Finding 2
und der Entscheidung zu IDs ohne Zeit-Präfix. `npm run lint` und `npx tsc --noEmit`
in `imagey-web` sind grün. Die Maven-Builds und die Playwright-Tests wurden dabei
nicht ausgeführt.

### Umgesetzt

- **Finding 1, Aktualisierung der Liste:** `useLiveActivity` reicht die neueste
  Nachricht der offenen Unterhaltung als `liveActivity` an die `ChatsList` weiter,
  sowohl aus `Chat.tsx` als auch aus `GroupChat.tsx`. `LastActivityLabel` gibt
  diesem Wert Vorrang vor dem einmaligen HEAD-Ergebnis. Nach einem Chatwechsel
  kann kein veralteter Wert durchrutschen, weil `Chat` und `GroupChat` über
  `contactUserId` bzw. `groupId` als Key neu gemountet werden. Der Test „view chat
  and send message“ prüft, dass das Label in der Liste nach dem Senden mitzieht.
- **Finding 2:** Es gibt keine `msg-…`-IDs mehr. `messageId(n)` erzeugt in
  `testdata.ts` und `ContractTest` identische IDs. Nachgerechnet: `messageId(123)`
  ergibt `1791291792481`, das passt zur umbenannten Server-Fixture mit
  `2026-10-06T13:03:12.481Z`.
- **Entscheidung zu IDs ohne Präfix:** Die Sonderbehandlung ist im Server und im
  Frontend entfernt, ebenso die zugehörigen Tests. ADR 0021 und der Plan sind
  angepasst.

### Offene Punkte

#### N1. Testantworten ohne `timestamp`

`Message.timestamp` ist jetzt ein Pflichtfeld, trotzdem liefern mehrere gemockte
GET-Antworten keinen `timestamp`:

- Pact: `chat.test.ts:539`, `:755`, `:1124`; `errors.test.ts:2976`;
  `groups.test.ts:250`, `:660`, `:665`
- `page.route`-Antworten: `document.test.ts:199`, `:294`; `image.test.ts:158`;
  `media.test.ts:232`, `:322`

In diesen Tests zeigt `ConversationView` „Invalid Date“ als Uhrzeit, weil
`new Date(undefined)` ein ungültiges Datum ergibt. Der Tagestrenner zeigt ebenfalls
„Invalid Date“. Die Tests bleiben trotzdem grün, weil keiner das prüft. Das
widerspricht der Entscheidung oben, dass Testdaten ohne `timestamp` wegfallen.

**Fix:** In jeder dieser Antworten `timestamp: messageTimestamp(n)` passend zu
`messageId(n)` ergänzen. Bei Pact-Antworten den Wert in
`MatchersV3.datetime("yyyy-MM-dd'T'HH:mm:ss.SSSX", …)` einpacken.

#### N2. Kein Wechsel von „heute“ auf „gestern“ nach Mitternacht

Der Vorschlag aus Finding 1, das Label beim Tageswechsel neu zu berechnen, ist
nicht umgesetzt. Steht die App über Mitternacht offen, gilt Folgendes:

- `formatChatListDate` in der Chat-Liste zeigt weiter die Uhrzeit, obwohl die
  Nachricht jetzt von gestern ist.
- Der Tagestrenner „Today“ in `ConversationView` bleibt ebenfalls stehen.

Das ist nachrangig. Es kann umgesetzt werden, etwa mit einem Timer bis zur
nächsten lokalen Mitternacht, der ein Re-Render auslöst. Alternativ wird es
bewusst als Einschränkung hingenommen.

#### N3. Pact-Antwort auf POST passt nicht zur gesendeten ID

`sentMessageBody(id)` in `tests/integration/setup.ts` liefert unabhängig von der ID
immer `SERVER_TIMESTAMP` (`2026-10-06T14:03:12.481Z`). `messageId(1234)` kodiert
aber `2026-10-06T13:21:43.481Z`. Funktional ist das egal, weil der Wert nur ein
Pact-Beispielwert hinter einem `datetime`-Matcher ist. Es widerspricht aber der
Regel „ID-Präfix = Zeitstempel“, die die Fixtures jetzt sonst einhalten.

**Fix:** `sentMessageBody` erhält `n` (oder die Millisekunden) und bildet ID und
Zeitstempel daraus über `messageId(n)` und `messageTimestamp(n)`. Die
Erwartungen an die Uhrzeit (`/4:03|16:03/`) in „view chat and send message“
müssen dann angepasst werden.
