# Implementierungsplan: Ordner teilen (mit Sicherheitsprüfung für Beiträge)

Stand: 2026-10-15 · Basis: `main` (`c1bfb29`) · Grundlage: ADR 0004 (Entscheidung 3:
Mitglieder fügen Dokumente zu Ordnern hinzu), ADR 0009 (Witness, Access-Path), ADR 0015
(1:1-Chat-Key), ADR 0019 (Gruppen, als Vorbild für Freigabe über den Chat), ADR 0013
(Federation, für das Lesen über Servergrenzen)

Dieser Plan **ersetzt** `docs/plans/f10-0-upload-own-tree-only.md`. Die
Sicherheitsprüfung ist hier Phase 0 (§3) und schließt die Lücke, ohne Beiträge
in Ordner zu verbieten.

## Stand der Umsetzung (2026-10-15)

- **Phase 0** (Sicherheitsprüfung): umgesetzt und committet.
- **Phase 1** (lesend teilen): umgesetzt, nicht committet. Abweichungen vom Plan:
  „Mit mir geteilt“ ist eine eigene Seite `/shared` (Knopf `shared-with-me` im
  Wurzelordner) statt eines Abschnitts unter den Ordnern, damit die Wurzel
  keine zusätzliche Anfrage stellt. Nach einem Reload ist nur der geteilte
  Ordner selbst auflösbar (über das „chats“-Dokument), kein Unterordner und
  keine Detailansicht darin. `FolderEntry.owner` und das Setzen von `owner` beim
  Hochladen sind schon da, das Lesen fremder Beiträge (Access-Path über zwei
  Hops) und das Hochladen in fremde Ordner (Phase 2) nicht.
- **Phase 2** (Beiträge): umgesetzt, nicht committet. Hochladen und Ordner anlegen
  in fremden Ordnern (Access-Path über Ordner mehrerer Besitzer,
  `folderChain`), Lesen fremder Beiträge in eigenen und geteilten Ordnern,
  automatisches Öffnen von Unterordnern des Beitragenden, 403 → Meldung und
  Ausblenden von „Hinzufügen“, erneutes Teilen mit anderen Rechten übernimmt
  den Eintrag neu. Abweichung: ein 403 setzt `contributions=false` nur im
  Speicher (`FolderContext`), nicht im `SharedFolderEntry`. E2E: Bob trägt bei,
  Alice und Carol (Zwei-Hop) sehen es.
- **§6** (Federation, lesend): umgesetzt, nicht committet. Es brauchte keine
  Server-Änderung; nur der Dialog sperrt Beiträge auch für Kontakte, deren
  Heimat ein anderer Server ist (`profileHome`), nicht nur für solche mit Chat
  auf einem anderen Server. E2E (`e7-share-folder-federated`): Bob (B) liest
  Alices Ordner auf A, und Alice liest Bobs Ordner auf B, jeweils als Gast.
- ADR 0022 beschreibt Phase 1 und 2.

### Änderung nach dem Review (2026-10-16)

Das Contributions-Recht gilt **pro Empfänger** und wird am Ende des Access-Paths
(dem geteilten Ordner) geprüft, nicht mehr per Marker an jedem Ordner (§2.1,
§2.4, §3.1 und §4.1 sind insoweit überholt): `PUT/DELETE …/contributions/{grantee}`,
nur für Empfänger mit Direkt-Freigabe. Das schließt die Lücke, dass ein
read-only-Empfänger schreiben konnte, sobald ein anderer es durfte, und macht das
Öffnen von Unterordnern (und den Schalter „Unterordner öffnen“) überflüssig.
Reihenfolge beim Teilen: Freigabe → Recht → Nachricht → Eintrag. ADR 0004
(Amendment) und ADR 0022 beschreiben den neuen Stand.

## 0. Ziel

- Ein Nutzer **teilt einen eigenen Ordner** mit einem Kontakt, wahlweise
  **nur lesend** oder **mit Beiträgen**.
- Der Kontakt sieht den Ordner unter „Mit mir geteilt“ und öffnet ihn samt
  Unterordnern, Bildern und Dateien. Detailansicht und Download funktionieren
  wie bei eigenen Dokumenten.
- Bei einem Ordner mit Beiträgen **lädt der Kontakt Bilder und Dateien hoch**
  und legt Unterordner an.
- **Sicherheit:** In einen fremden Baum schreibt nur, wer Mitglied eines
  Ordners ist, den sein Besitzer **ausdrücklich** für Beiträge geöffnet hat.
  Chats, Gruppen und geteilte Bilder lassen sich nicht mehr überschreiben (§1.3).

Nicht in diesem Ticket:

- Freigabe zurückziehen, Mitglied entfernen (wie bei Gruppen: Key-Slots sind
  write-once, der Membership-Cache im `RolesFilter` wird nie invalidiert)
- Ordner in **Gruppen** teilen
- Löschen von Dokumenten
- **Beiträge** von Kontakten auf anderen Servern (F10c). **Lesen** über die
  Servergrenze ist dagegen enthalten (§6), weil es fast nichts kostet.

---

## 1. Ist-Zustand

### 1.1 Was es schon gibt

- **Server:**
  - `DocumentService.uploadDocument` schreibt in zwei Bäume: das neue
    Dokument in `caller`s Baum und den neuen **Ordner-Inhalt** in
    `folderOwner`s Baum, mit ETag-Prüfung.
  - `validate` erlaubt das für Besitzer **oder Mitglied** des Ziels
    (`verifyAccess`, mit Access-Path).
  - `verifyAccess(owner, doc, caller, accessPath)` prüft direkte Grants
    (`witness(caller, caller)`) und Ketten über Ordner (ADR 0009). Die
    Kette endet entweder in einem direkten Grant oder bei `hop.owner ==
    caller`.
- **Client:**
  - `FolderContext` mit `buildAccessPath(folders, user, documentId, owner)`
    und `useAccessPath`. Die Kette entsteht aus der `parentId`-Kette, und der
    Pfad ist heute immer `undefined`, weil es keine fremden Ordner gibt.
  - `storeDocument`/`storeFolder` haben einen Parameter `accessPath` und
    nehmen `parentFolder.owner ?? userId` als `folderOwner`.
  - `errors.test.ts` hat einen Test, der den Access-Path beim 412-Retry
    durchreicht.
- **Ordner-Inhalt:** `FolderMetadata.documents: FolderEntry[]` mit
  `{documentId, name, type, mimeType?, mediumImageId?, sharedKey}`. Der
  `sharedKey` ist der Dokument-Key, verpackt mit dem Ordner-Key. Ein Kind
  lässt sich also ohne Key-Anfrage öffnen. **Ein Feld `owner` fehlt:** Es wird
  angenommen, dass jedes Kind im Baum des Ordner-Besitzers liegt.
- **Teilen in Chats** (Vorbild):
  - `documentService.shareDocument(user, doc, contactId, chatKey)` legt einen
    Key-Eintrag `{issuer = kid = contactId, sharedKey: wrap(docKey,
    chatKey)}` an. Das ist ein direkter Grant.
  - Dazu kommt die Nachricht `shared-document` im 1:1-Chat.

### 1.2 Was fehlt

- Eine Möglichkeit in der Oberfläche, einen Ordner zu teilen
- Eine Nachricht `shared-folder` und eine Liste „Mit mir geteilt“
- Einen fremden Ordner öffnen (Route, Schlüsselkette, Access-Path)
- `FolderEntry.owner` für Beiträge, die im Baum des Beitragenden liegen
- Ein Schreibrecht, das sich vom Leserecht unterscheidet (§1.3)

### 1.3 Sicherheitsbefund

`validate` prüft nur, dass der Aufrufer **Mitglied** des Ziels ist, nicht,
dass das Ziel ein Ordner ist. Der Server kann das auch nicht sehen, denn der
Inhalt ist verschlüsselt. **Jedes Mitglied eines beliebigen Dokuments kann
dessen Inhalt ersetzen:**

| Wer | Ziel | Wirkung |
|---|---|---|
| Mitglied einer Gruppe | Gruppen-Dokument | gültige gefälschte Metadaten (`members`, `publicProfiles`, `memberNames`), weil das Mitglied den Gruppen-Key hat |
| Eingeladener im 1:1-Chat | Chat-Dokument | `publicProfiles` fälschen, Datenmüll |
| Empfänger eines geteilten Bildes | Bild | Metadaten ersetzen |

Lesen und Schreiben sind heute dasselbe Recht. Das Teilen von Ordnern braucht
ohnehin ein **eigenes Schreibrecht**. Phase 0 führt es ein und schließt damit
die Lücke.

---

## 2. Entscheidungen

### 2.1 Schreibrecht: Der Besitzer öffnet einen Ordner ausdrücklich für Beiträge

- Pro Dokument gibt es eine Markierung im Klartext: **„Beiträge erlaubt“**.
  Sie liegt als eigenes Objekt neben dem Dokument,
  `{owner}/documents/{id}/contributions`, Inhalt leer. Damit verändert sie
  weder `metadata.enc` noch dessen ETag.
- **Nur der Besitzer** setzt sie: `PUT /users/{owner}/documents/{id}/contributions`
  (`owner`, Antwort 204, idempotent). Mit `DELETE` schließt er den Ordner für
  **neue** Beiträge. Vorhandene bleiben bestehen.
- **Upload in einen fremden Ordner** (`caller != folderOwner`) verlangt
  **Mitgliedschaft und Markierung**. Ohne Markierung gibt es 403 mit
  derselben Antwort wie bei Nicht-Mitgliedern.
- Chats, Gruppen und geteilte Bilder bekommen die Markierung **nie**. Kein
  Client-Pfad setzt sie für sie, und der Server lässt sie nur über diesen
  einen `owner`-Endpunkt zu. Damit ist §1.3 geschlossen.
- **Was die Markierung verrät:** dass ein Dokument ein für Beiträge
  geöffneter, geteilter Ordner ist. ADR 0009 versteckt die **Kanten** (wer mit
  wem teilt), nicht dass Knoten existieren. Das wird im ADR als bewusste
  Preisgabe vermerkt.
- **Warum nicht „beim Anlegen markieren“** (Vorschlag aus F10)? Dann wäre
  jeder Ordner, auch jeder nur lesend geteilte, für Beiträge offen. Die
  ausdrückliche Entscheidung beim Teilen trennt **lesen** von **beitragen**.

### 2.2 Bekannte Grenze geöffneter Ordner

Wer beitragen darf, schreibt den **ganzen Ordner-Inhalt** neu. Der Inhalt ist
eine verschlüsselte Liste, die nur Clients lesen, und der Server kann nicht
prüfen, ob nur ein Eintrag dazukam. Ein Mitglied könnte also auch Einträge
entfernen oder umbenennen.

Das wird **akzeptiert und dokumentiert**: „Beiträge erlauben“ heißt „gemeinsam
bearbeiten“. Die UI sagt das beim Teilen („Personen mit diesem Recht können
Inhalte hinzufügen und die Liste ändern“). Lesend geteilte Ordner sind davon
nicht betroffen.

### 2.3 Freigabe über den 1:1-Chat (wie bei Bildern)

- **Grant:** `shareDocument(owner, folder, contactId, chatKey)` legt den
  Key-Eintrag `{issuer = kid = contactId, sharedKey: wrap(folderKey,
  chatKey)}` am Ordner an. Das ist ein direkter Grant, also `member` für
  den Ordner, und über Ketten auch für alles darin.
- **Nachricht** in den 1:1-Chat:
  `{"type":"shared-folder","documentId","owner","name","contributions":bool,"origin"?}`.
  `origin` folgt der Logik aus F8: Es wird nur gesetzt, wenn der Ordner nicht
  auf dem Server des Chats liegt.
- **„Mit mir geteilt“:** Beim ersten Öffnen einer `shared-folder`-Nachricht
  übernimmt der Empfänger den Ordner in sein „chats“-Dokument:

  ```ts
  // ChatListMetadata
  sharedFolders?: SharedFolderEntry[];
  interface SharedFolderEntry {
    documentId: string; owner: string; name: string;
    folderKey: JsonWebKey;          // cached like GroupEntry.groupKey
    contributions: boolean;          // as told by the owner; the server decides
    chatOrigin?: string; self?: { userId: string; address?: string }; // F8 conventions
  }
  ```

  `folderKey` wird zwischengespeichert, damit das Öffnen keinen Umweg über
  den Chat braucht. Es ist durch die Verschlüsselung des „chats“-Dokuments
  geschützt.
- `contributions` im Eintrag dient **nur der Anzeige**. Ob ein Upload
  erlaubt ist, entscheidet der Server anhand der Markierung.

### 2.4 Beiträge liegen beim Beitragenden

Gemäß ADR 0004 Entscheidung 3 liegt ein neues Dokument im **Baum des
Beitragenden**. Der Key-Eintrag lautet `{issuer: folderOwner, kid: folderId,
sharedKey: wrap(docKey, folderKey)}`, im Ordner-Inhalt steht ein neuer
Eintrag.

- `FolderEntry` bekommt `owner?: string`. Fehlt er, gehört das Kind dem
  Besitzer des Ordners (alle bestehenden Einträge).
- **Lesen** eines Beitrags von C durch Leser L: Access-Path `[{doc, owner: C,
  wrappedBy: folderId}, {doc: folderId, owner: O, wrappedBy: folderId}]`. Das
  entspricht dem Muster von Gruppen (ADR 0019 §4), und `verifyAccess` kann es
  schon.
- **Unterordner von Beitragenden:** C legt im geteilten Ordner einen
  Unterordner an. Er liegt in Cs Baum. Ist der Elternordner für Beiträge
  geöffnet, **öffnet Cs Client den neuen Unterordner automatisch auch**
  (`PUT …/contributions`, C ist dessen Besitzer). Sonst könnte niemand außer
  C hineinlegen, obwohl er in einem gemeinsamen Ordner liegt.
- **Unterordner des Besitzers:** Sie werden **nicht** automatisch geöffnet.
  Beim Teilen fragt die UI „Auch Unterordner für Beiträge öffnen?“, Standard
  ja. Der Client setzt die Markierung dann für alle eigenen Unterordner
  rekursiv. Einträge anderer Besitzer werden übersprungen.

### 2.5 Wo ein Ordner liegt und wer man dort ist

- Der Schlüssel eines Kindes kommt aus dem `FolderEntry` (Ordner-Key) wie
  heute, auch für Beiträge anderer.
- Laden über `servicesFor(origin).documents.loadDocument(entry.owner ??
  folderOwner, id, …, accessPath)`.
- `FolderContext` merkt sich pro Ordner zusätzlich `owner` und `origin`,
  damit `buildAccessPath` und Uploads den richtigen Server und Besitzer
  kennen. Heute nimmt er stillschweigend „eigener Baum“ an.

---

## 3. Phase 0 – Sicherheitsprüfung (eigener Commit, zuerst, ohne neue UI)

### 3.1 Server

- **`DocumentRepository`:** `allowContributions(owner, id)`,
  `denyContributions(owner, id)`, `allowsContributions(owner, id)` über das
  Objekt `…/contributions`.
- **`DocumentResource`:** `PUT` und `DELETE
  /users/{userId}/documents/{documentId}/contributions`, `@RolesAllowed("owner")`.
  Das Dokument muss existieren (404). Gäste: Die Route steht **nicht** auf
  der Allowlist.
- **`DocumentService.validate`:**

  ```java
  if (!caller.equals(folderOwner)) {
      // ADR 0004 amendment: membership grants reading, not writing
      if (!documentRepository.allowsContributions(folderOwner, folderId)
          || !documentRepository.verifyAccess(folderOwner, folderId, caller, accessPath)) {
          throw new ResourceForbiddenException("Not allowed to add to " + folderId.id() + ".");
      }
  }
  ```

  Die Reihenfolge der Prüfungen so ordnen, dass ein Fremder keine Existenz
  ablesen kann. Für `caller != folderOwner` kommt die 403 **vor** einer
  möglichen 404 für den Ordner, mit gleicher Antwort für „nicht Mitglied“,
  „nicht geöffnet“ und „existiert nicht“.
- **`RolesFilter`-Cache:** Die Membership-Entscheidung wird pro (owner, doc,
  caller) gecacht und kennt keinen Access-Path (Memory zu F9). Die neue
  Prüfung liest die Markierung **ungecacht**. So wirkt ein `DELETE` sofort
  für neue Beiträge.

### 3.2 Tests Phase 0 (Server)

| Test | Erwartet |
|---|---|
| `memberUploadsIntoSharedFolder` | **ohne** Markierung → 403, Ordner-Inhalt unverändert; **mit** Markierung → 201 wie bisher |
| Mitglied einer Gruppe lädt mit `folderId = groupId` hoch | 403, Gruppen-Inhalt unverändert |
| Eingeladener lädt mit `folderId = chatId` hoch | 403 |
| Empfänger eines geteilten Bildes lädt mit `folderId = imageId` hoch | 403 |
| Fremder, Ordner existiert nicht | 403 (kein Existenz-Orakel) |
| `PUT …/contributions` durch Nicht-Besitzer (Mitglied) | 401 bzw. 403 laut `RolesFilter` |
| `PUT` dann `DELETE` | Upload danach 403, vorhandene Beiträge bleiben lesbar |
| Mitglied über Access-Path in einen geöffneten Unterordner | 201 |
| Gast (Bearer) `PUT …/contributions` | 403 |

### 3.3 Client Phase 0

Keine sichtbare Änderung. Der vorbereitete Pfad für Uploads in fremde Ordner
bleibt bestehen, er wird in Phase 2 genutzt.

---

## 4. Phase 1 – Lesend teilen

### 4.1 Teilen (Besitzer)

- **Einstieg:** Im Ordner (Aktionsleiste) und auf der Ordner-Kachel (Menü) gibt
  es „Teilen“. Den Root-Ordner kann man **nicht** teilen. Begründung: Das wäre
  „alles teilen“, und der Root-Ordner hängt am Settings-Dokument (ADR 0001).
- **Dialog „Ordner teilen“:**
  - Kontaktauswahl (Liste aus dem „chats“-Dokument)
  - Schalter „Darf Inhalte hinzufügen“ (aus = lesend)
  - Hinweis zu §2.2, wenn der Schalter an ist
- **`folderShareService.shareFolder(user, folder, contact, contributions,
  includeSubfolders)`:**
  1. Chat-Key mit dem Kontakt laden (`contactService.loadChatKey`).
  2. Bei Beiträgen: `PUT …/contributions` am Ordner und, falls gewählt,
     rekursiv an allen **eigenen** Unterordnern (§2.4).
  3. `shareDocument(user, folder, grantee, chatKey)`. `grantee` ist die ID
     des Kontakts auf dem eigenen Server (`contactService.localIdOf`, F9).
     Ein 409 bedeutet „schon geteilt“ und gilt als Erfolg.
  4. Nachricht `shared-folder` in den 1:1-Chat (`servicesFor(chatOrigin)`
     wie in F8).
- **Schon lesend geteilt und jetzt mit Beiträgen:** Erneut teilen setzt nur
  die Markierung und schickt eine neue Nachricht mit `contributions: true`.
  Der Grant existiert bereits.

### 4.2 Annehmen und Öffnen (Empfänger)

- `parseMessageContent`: Typ `shared-folder`. `origin` wie in F8
  (`parseDocumentOrigin`, `null` = eigener Server).
- **`SharedFolderMessage`:** Kachel mit Name und Öffnen-Button.
  - Beim ersten Öffnen: Ordner über `servicesFor(origin)` mit `kid =
    place.selfId` und dem Chat-Key laden. So kommt man an den Ordner-Key.
  - Dann einen `SharedFolderEntry` per ETag-geschütztem Read-Modify-Write in
    das eigene „chats“-Dokument schreiben (wie `joinGroup`).
  - Navigation zu `/documents/:id?owner=…&origin=…`.
- **„Mit mir geteilt“** auf der Dokumente-Seite: ein eigener Abschnitt unter
  den eigenen Ordnern mit allen `sharedFolders`.
- **Route `/documents/:documentId`:** Mit `owner` (und `origin`) wird ein
  fremder Ordner geladen.
  - Schlüssel: für den geteilten Ordner selbst aus dem `SharedFolderEntry`,
    für Unterordner aus dem `FolderEntry` des Elternordners. Das ist die
    vorhandene `FolderContext`-Kette.
  - `FolderContext.registerParentFolder` bekommt `owner`/`origin` (§2.5).
    `buildAccessPath` erzeugt die Kette bis zum geteilten Ordner, dessen
    direkter Grant der Endpunkt ist.
  - Reload über einen Deep-Link: Der Ordner wird aus `sharedFolders`
    aufgelöst. Ein Unterordner ohne bekannte Kette ist nach einem Reload
    nicht auflösbar, Hinweis „Bitte über den geteilten Ordner öffnen“. Das
    entspricht dem heutigen Verhalten bei Bildern aus Unterordnern.
- **Kinder anzeigen und öffnen:** Bild, Datei, Medien, Detailansicht und
  Download laufen über `owner = entry.owner ?? folderOwner`, `origin`, den
  Access-Path und den Schlüssel aus dem Eintrag. `useResolvedDetail` und
  `DetailInfo` haben `owner`/`origin`/`accessPath` schon (F8). Sie werden für
  Ordner-Pfade (`?folder=…`) erweitert.

### 4.3 Besitzer-Sicht

- Ordner-Kachel und Ordner-Kopf zeigen ein „Geteilt“-Symbol, wenn der Ordner
  geteilt ist. Das merkt sich der Client beim Teilen, als Liste
  `sharedWith` im **Ordner-Inhalt** (verschlüsselt): `{contactUserId,
  contributions}[]`. So weiß auch ein anderes Gerät des Besitzers davon.
- Keine Verwaltung („Freigaben ansehen, entfernen“) in diesem Ticket.

---

## 5. Phase 2 – Beiträge

### 5.1 Upload in einen fremden Ordner

- `UploadButton` und „Ordner anlegen“ sind sichtbar, wenn
  `SharedFolderEntry.contributions` gilt. Nur zur Anzeige, der Server
  entscheidet.
- `storeDocument(user, file, parentFolder, parentKey, accessPath)` schickt
  `folderOwner = parentFolder.owner`, `origin` und den Access-Path aus
  `FolderContext`.
- **Neuer Ordner-Eintrag:** `{…, owner: user}` (§2.4).
- Key: `{issuer: folderOwner, kid: folderId, sharedKey: wrap(docKey,
  folderKey)}`. Das prüft `validate` schon.
- **412-Retry:** wie heute. Den Access-Path-Fall deckt der vorhandene Test in
  `errors.test.ts` (~1598) ab.
- **403** (Ordner geschlossen oder Recht entzogen): Meldung „Du kannst in
  diesen Ordner nichts mehr hinzufügen“. `SharedFolderEntry.contributions`
  wird auf `false` gesetzt.
- **Unterordner anlegen:** `storeFolder` wie oben, danach `PUT
  …/contributions` am **neuen** Ordner (eigener Baum, §2.4).

### 5.2 Anzeige von Beiträgen

- Kinder mit `owner != folderOwner` werden aus dem Baum des Beitragenden
  geladen. Für Leser geschieht das über den Access-Path mit zwei Hops, für
  den Beitragenden selbst als Besitzer.
- Optional „von {Name}“ an der Kachel. Den Namen gibt es nur, wenn der
  Beitragende ein Kontakt ist. Sonst nichts anzeigen.

---

## 6. Federation (nur lesen)

Teilen mit einem Kontakt auf einem anderen Server funktioniert mit den
Bausteinen aus F8 und F9 ohne Server-Änderung:

- **Grant** an `localIdOf(contact)`, also die ID des Kontakts auf dem Server
  des Ordners.
- **Lesen als Gast:** `GET` Dokument, Datei, Key mit Access-Path. Das sind
  Gast-Routen, und `Access-Path` ist in den CORS-Headern erlaubt.
- **Beiträge von Gästen** bleiben verboten. `POST {self}/documents` steht
  nicht auf der Allowlist. Der Dialog zeigt den Schalter für Beiträge bei
  fremden Kontakten deshalb **deaktiviert**, mit Hinweis. Das kommt mit F10c.

§6 ist Teil dieses Tickets (§10.4).

---

## 7. Tests

### 7.1 Contract-Suite (`imagey-web`)

Ein Nutzer, ein Gerät. Die Gegenseite kommt aus Fixtures, die zur Laufzeit
verschlüsselt werden.

| Datei | Fälle |
|---|---|
| `share-folder.test.ts` | Teilen lesend: Grant (`POST …/keys` mit `kid = contact`), Nachricht `shared-folder`, **kein** `PUT …/contributions`. Teilen mit Beiträgen: `PUT` am Ordner und an eigenen Unterordnern (fremde übersprungen). Erneut teilen (409 auf Keys) → Erfolg. Root-Ordner nicht teilbar. |
| | Empfänger: `shared-folder` öffnen → `SharedFolderEntry` geschrieben → Ordner mit Kindern; Unterordner mit Access-Path; Bild aus Unterordner in der Detailansicht und nach Reload; Beitrag eines Dritten (`entry.owner`) mit Access-Path über zwei Hops |
| | Beiträge: Upload in fremden Ordner mit `folderOwner`, Access-Path, `owner` im neuen Eintrag; Unterordner anlegen + `PUT …/contributions`; 403 → Meldung + `contributions=false`; 412 → Retry |
| `parseMessageContent` | `shared-folder` gültig, ungültig, mit und ohne `origin` |
| `errors.test.ts` | vorhandener Access-Path-Retry bleibt |

### 7.2 Server

Phase 0 laut §3.2. Dazu Ende-zu-Ende über die API in `DocumentUploadTest`:
Besitzer öffnet → Mitglied lädt hoch → Leser liest über den Access-Path.

### 7.3 E2E (`imagey-e2e/tests/e7-share-folder.e2e.ts`)

Es geht um mehrere Nutzer, deshalb E2E laut AGENTS.md:

1. Alice und Bob sind Kontakte (E2-Helper). Alice legt „Urlaub“ mit einem
   Bild und dem Unterordner „Tag 1“ mit einem Bild an.
2. Alice teilt „Urlaub“ **lesend** mit Bob. Bob öffnet die Nachricht, sieht
   den Ordner unter „Mit mir geteilt“, öffnet „Tag 1“ und das Bild in der
   Detailansicht und lädt es herunter (Bytes vergleichen). Der Upload-Button
   fehlt.
3. Alice teilt „Urlaub“ **mit Beiträgen**. Bob lädt ein Bild in „Tag 1“ hoch.
   Alice sieht es in „Tag 1“.
4. Carol (Kontakt von Alice, nicht von Bob) bekommt „Urlaub“ lesend und sieht
   **Bobs** Bild. Das ist der Access-Path über zwei Hops für einen Beitrag.
5. Reload bei Bob: „Mit mir geteilt“ bleibt.
6. **Federation:** Dave auf B bekommt „Urlaub“ lesend und
   sieht beide Bilder. Der Schalter für Beiträge ist deaktiviert.

Der Sicherheitsfall aus §1.3 ist über die UI nicht erreichbar. Er bleibt bei
den Server-Tests.

---

## 8. Doku

- **ADR 0004, Amendment:** Entscheidung 3 wird präzisiert. Mitgliedschaft gibt
  Leserecht, Schreibrecht in fremde Ordner gibt es nur mit der Markierung des
  Besitzers (§2.1). Befund §1.3 als Begründung, §2.2 als bekannte Grenze.
- **Neues ADR 0022 „Folder sharing“:**
  - Freigabe über den 1:1-Chat
  - `shared-folder`-Nachricht
  - `sharedFolders` im „chats“-Dokument
  - `FolderEntry.owner`
  - Unterordner und Markierung
  - Root-Ordner nicht teilbar
  - Lesen über die Servergrenze
- **ADR 0009:** Die Markierung `contributions` liegt im Klartext (§2.1).
- **ADR 0013:** Hinweis, dass F10c (Beiträge von Gästen) auf diesem ADR
  aufsetzt.
- `ENCRYPTION.md`, `docs/glossary.md`: „Contributions“, „Shared folder“.
- `docs/plans/f10-0-upload-own-tree-only.md`: als **ersetzt** markieren.
- `docs/plans/f10-guest-contributions.md`: F10-0 verweist auf Phase 0 dieses
  Plans. F10c setzt hierauf auf.

## 9. Reihenfolge

1. **Phase 0:** `fix: Require the owner's consent for contributions to a folder`
   (Server + Tests). Kann sofort und allein gemergt werden.
2. **Phase 1:** lesend teilen, inklusive `FolderContext` mit `owner`/`origin`,
   „Mit mir geteilt“ und E2E Schritte 1–2 und 5.
3. **Phase 2:** Beiträge, `FolderEntry.owner`, E2E Schritte 3–4.
4. **§6 Federation lesen** (Pflicht, §10.4): E2E Schritt 6.

Workflow laut AGENTS.md: FE (Contract + Pact) → Lint/`tsc` → FE-Build
(Contract-Gate) → Server → Server-Build → E2E (kombiniertes Gate).

## 10. Entscheidungen (2026-10-15)

1. **Kein „Teilen beenden“** in diesem Ticket, auch nicht als reines
   Schließen für neue Beiträge. `DELETE …/contributions` bleibt eine reine
   Server-Fähigkeit (Phase 0, getestet), ohne UI.
2. **Ordner in Gruppen teilen** ist ein **Folge-Ticket**, analog zu Bildern
   in Gruppen (Key-Eintrag `{issuer: groupOwner, kid: groupId}` am Ordner).
3. **„Mit mir geteilt“ wird nur über die Chat-Nachricht befüllt.** Einen
   Abgleich über alle Chats gibt es nicht. Erst wenn der Empfänger eine
   `shared-folder`-Nachricht öffnet, erscheint der Ordner in der Liste.
4. **§6 (Federation, nur lesen) gehört in dieses Ticket.** Der Kontaktdialog
   bietet auch Kontakte auf anderen Servern an. Der Schalter für Beiträge ist
   bei ihnen deaktiviert, mit Hinweis. E2E Schritt 6 ist Pflicht.
