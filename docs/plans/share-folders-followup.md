# Implementierungsplan: Folge-Ticket zu „Ordner teilen“ (Review-Findings L, M, N)

Stand: 2026-10-16 · Basis: Branch `share-folders` (`186879c`) · Grundlage: ADR 0009
(Witness, Key-Datei-Namen), ADR 0022 (Ordner teilen, Entscheidung 6), Review
„Code-Review: Branch share-folders“, fünfte Runde

Die fünfte Review-Runde hat drei kleine Findings ergeben, die den Merge von
`share-folders` nicht blockieren. Dieses Ticket behebt sie nach dem Merge.

| # | Thema | Ebene | Aufwand |
| --- | --- | --- | --- |
| L | Jedes 403 stuft den „Shared with me“-Eintrag dauerhaft herab | Server + Frontend | mittel |
| M | Witness-Prüfung liest alle Key-Dateien eines Ordners | Server | klein |
| N | `latestContributions` wird bei jedem Render neu berechnet | Frontend | sehr klein |

## L. Ein 403 stuft den Eintrag nur bei entzogenem Recht herab

### Problem

`useContributionDenied` (`imagey-web/src/hooks/useContributionDenied.ts`) schreibt
bei **jedem** 403 auf einen Upload `contributions:false` in den
`SharedFolderEntry` des geteilten Ordners (`markReadOnly`). Der Server antwortet
aber absichtlich mit demselben 403 für „kein Mitglied“, „kein Recht“ und „gibt es
nicht“ (`DocumentService.requireFolderAccess`). Ein 403 aus einem anderen Grund
(unvollständiger oder veralteter Access-Path, Serverfehler in der Prüfung) stuft
den Eintrag also auch herab. Öffnet der Nutzer danach im Chat die neueste
Nachricht (`contributions:true`), schreibt `acceptSharedFolder` wieder `true`, und
das nächste falsche 403 wieder `false`.

### Ziel

Der Eintrag wird nur herabgestuft, wenn der Server sagt, dass genau das
Contributions-Recht fehlt. Alle anderen 403 blenden das Hinzufügen weiter nur im
Speicher aus (`FolderContext`), wie heute.

### Umsetzung

**Server**

1. `DocumentService.requireFolderAccess` unterscheidet zwei Fälle:
   - Der Beweis endet an keinem Terminus (`findTermini` leer): kein Mitglied. Weiter
     `ResourceForbiddenException` ohne Grund, wie heute.
   - Es gibt Termini, aber keiner trägt das Recht: Der Aufrufer darf den Ordner
     nachweislich lesen. Neue Ausnahme `ContributionDeniedException extends
     ResourceForbiddenException` mit festem Grund `no-contribution-right`.
2. Der Mapper (`ResourceForbiddenExceptionMapper`) gibt den Grund als JSON-Body
   zurück (`{"reason":"no-contribution-right"}`), nur für diese Unterklasse. Das
   verrät nichts Neues: Wer den Grund bekommt, hat den Lesezugriff schon bewiesen.
   Die Reihenfolge „Zugriff prüfen, dann Ordner laden“ bleibt, ein Fremder erfährt
   weiter nicht, ob der Ordner existiert.
3. ADR 0004 (Amendment) um einen Satz zum Grund ergänzen.

**Frontend**

1. `HttpError` (`imagey-web/src/document/DocumentRepository.ts`) bekommt ein
   optionales Feld `reason`, das `resolve` bei einem 403 mit JSON-Body ausliest.
   Ein Body ohne `reason` oder ohne JSON lässt es leer.
2. `useContributionDenied.handle` ruft `markReadOnly` nur bei
   `error.reason === "no-contribution-right"`. Meldung und Ausblenden im Speicher
   bleiben für jedes 403.
3. Nicht ändern: `ConversationView`/`handleOpenSharedFolder` (die neueste
   Nachricht gewinnt). Damit hat jeder Eintrag genau zwei Quellen, die beide die
   Wahrheit sagen: die neueste Nachricht des Owners und das ausdrückliche „Recht
   fehlt“ des Servers.

### Tests

| Ebene | Test |
| --- | --- |
| Pact (`share-folder-contributions.test.ts`) | Upload ohne Recht: 403 mit `reason`, Eintrag wird read-only (Inhalt des „chats“-Dokuments entschlüsselt prüfen) |
| Fehlerpfad (`share-folder-errors.test.ts`, `page.route`) | 403 ohne `reason`: Meldung und Ausblenden, aber **kein** Schreiben des „chats“-Dokuments |
| Server (`DocumentUploadTest`) | Mitglied ohne Recht: 403 mit `reason`; Nicht-Mitglied und nicht existierender Ordner: 403 ohne Body |
| ContractTest | Provider-State für die neue Interaktion (Mitglied ohne Recht) |

## M. Witness-Prüfung direkt über den Dateinamen

### Problem

`DocumentRepository.anyWitnessMatches` liest seit `186879c` über `witnessesOf`
**alle** Key-Dateien eines Ordners, bevor es abgleicht; der frühere Abbruch beim
ersten Treffer ist weg. Die öffentliche Einzelabfrage `hasDirectGrant` legt
jedes Mal einen frischen Cache an und hat nichts davon. Betroffen sind jeder
Post in `MessageService` und jeder Cache-Miss in `RolesFilter.isMember`
(`verifyAccess`). Bei einem Dokument mit 50 Freigaben sind das 50 Blob-Reads statt
im Schnitt etwa 25.

### Ziel

Jede Witness-Frage kostet genau einen Blob-Read, unabhängig von der Zahl der
Freigaben.

### Umsetzung

Beide Fragen, die die Prüfung stellt, kennen den `kid` und damit den Namen der
einzigen Datei, die sie beantworten kann (ADR 0009: Datei-Name =
`KeyFileCrypto.fileName(documentId, kid)`, pro `kid` write-once):

| Frage | issuer | kid | Datei |
| --- | --- | --- | --- |
| Direkt-Freigabe für den Aufrufer (`hasDirectGrant`, `isTerminus`) | Aufrufer | Aufrufer | `fileName(doc, caller)` |
| Hop verlinkt mit dem nächsten (`isLinkedByWitness`) | `next.owner` | `next.doc` | `fileName(current.doc, next.doc)` |

1. Neue private Methode `witnessMatches(User owner, DocumentId doc, String issuerId,
   String kidId)`: liest **eine** Datei
   `join(keysFolder(owner, doc), keyFileCrypto.fileName(doc.id(), kidId))` über
   `readStoredKeyFile` und prüft deren Witness gegen `(issuerId, kidId)`. Fehlt die
   Datei oder ist sie unlesbar: `false`.
2. `anyWitnessMatches`, `witnessesOf`, den `Witness`-Record und den Cache in
   `walk`/`followChain`/`isTerminus` entfernen; alle Aufrufer nutzen
   `witnessMatches`.
3. **Vorbedingung prüfen:** Alle Key-Dateien müssen unter dem Hash-Namen liegen.
   Die Fixture-Migration zu ADR 0009 lief; für Produktivdaten mit einem kleinen
   Skript (oder einem Log beim Start) sicherstellen, dass kein `keys/`-Ordner Dateien
   mit anderem Namen enthält. Gibt es noch welche, werden sie vorher migriert, nicht
   per Fallback-Scan unterstützt.

Der Witness bleibt die eigentliche Prüfung: Der Dateiname allein beweist nur den
`kid`, erst der Witness bindet den `issuer`.

### Tests

| Ebene | Test |
| --- | --- |
| Server (`DocumentRepositoryTest` o. ä.) | Direkt-Freigabe und Verlinkung werden mit genau einem `get` pro Frage beantwortet (Blob-Store-Spy) |
| Server | Datei unter dem richtigen Namen, aber Witness mit anderem `issuer`: `false` (z. B. Gruppenfreigabe `issuer=owner, kid=groupId` ist keine Direkt-Freigabe für ein Mitglied) |
| Server | Bestehende Tests zu `verifyAccess`, `findTermini` und `DocumentUploadTest` bleiben unverändert grün |

## N. `latestContributions` memoisieren

### Problem

`ConversationView` (`imagey-web/src/chat/ConversationView.tsx`) baut die Map der
neuesten Rechte pro Ordner bei jedem Render neu und parst dafür jede Nachricht;
die Liste parst danach jede Nachricht ein zweites Mal.

### Umsetzung

- Die Map mit `useMemo(() => …, [messages])` berechnen.
- Optional: `parseMessageContent` pro Nachricht einmal in einem memoisierten Array
  (`useMemo` über `messages`) ablegen und sowohl für die Map als auch für das
  Rendern benutzen.

### Tests

Keine neuen; die bestehenden Tests zu „die neueste Nachricht bestimmt den
Eintrag“ (`share-folder-dialog.test.ts`) decken das Verhalten ab.

## Reihenfolge (nach AGENTS.md)

1. **Frontend** L (Teil Frontend) und N, dazu die Pact- und Fehlerpfad-Tests aus L.
2. `npm run lint` und `npx tsc --noEmit` in `imagey-web`.
3. `mvn clean verify` in `imagey-web` (Contract-Gate, Pact-Dateien).
4. **Backend** L (Teil Server) und M mit ihren Tests, gegen die neuen Pacts.
5. `mvn clean verify` in `imagey-server` (Tests, Coverage, Checkstyle).
6. E2E (`mvn verify -pl imagey-e2e -am -DskipTests -DskipE2E=false`) einmal
   durchlaufen lassen; neue E2E-Tests braucht keines der drei Findings, denn alle
   betreffen einen Nutzer auf einem Gerät.

## Offen

- Ein Cache der Witness-Prüfung über mehrere Anfragen ist mit M nicht mehr nötig.
- Das Entziehen des Rechts ohne erneutes Teilen (eigene UI für `DELETE
  …/contributions/{grantee}`) bleibt außerhalb, wie in Entscheidung 10.1 von
  `share-folders.md` festgelegt.
