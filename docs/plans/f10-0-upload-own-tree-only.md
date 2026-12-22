# Implementierungsplan: F10-0 – Uploads nur in den eigenen Baum

> **ERSETZT (2026-10-15)** durch `docs/plans/share-folders.md`. Die
> Sicherheitsprüfung ist dort Phase 0: Beiträge in fremde Ordner nur mit der
> ausdrücklichen Markierung des Besitzers, statt sie ganz zu verbieten. Dieser
> Plan bleibt nur als Variante, falls das Teilen von Ordnern zurückgestellt
> wird.

Stand: 2026-10-15 · eigenständiges Ticket, vor F10a/b · Basis: `main` (`c1bfb29`)
· Grundlage: ADR 0004 Entscheidung 3 („a folder's member, not just its owner, may add
documents to it“), ADR 0009, ADR 0019

## 1. Befund

`POST /users/{caller}/documents` (`DocumentService.uploadDocument`) schreibt in
**zwei** Bäume:

- das neue Dokument in `caller`s Baum
- den neuen **Inhalt des Ziel-„Ordners“** (`folder`-Teil) in `folderOwner`s
  Baum

`validate` → `requireFolderAccess` erlaubt das, wenn `caller` Besitzer **oder
Mitglied** des Ziels ist (`verifyAccess`). Ob das Ziel ein Ordner ist, prüft es
nicht, und der Server kann das auch nicht, denn der Inhalt ist verschlüsselt.

**Folge:** Jedes Mitglied eines beliebigen Dokuments kann dessen Inhalt
ersetzen.

| Wer | Was | Wirkung |
|---|---|---|
| Mitglied einer Gruppe | Upload mit `folderId = groupId` | ersetzt die Gruppen-Metadaten. Mit dem Gruppen-Key, den jedes Mitglied hat, sind sie **gültig**: `members`, `publicProfiles`, `memberNames` (Namen fälschen) oder Datenmüll |
| Eingeladener eines 1:1-Chats | Upload mit `folderId = chatId` | ersetzt das Chat-Dokument (`publicProfiles`) |
| Empfänger eines geteilten Bildes | Upload mit `folderId = imageId` | ersetzt die Metadaten des Bildes |
| Gast (F3) | heute nicht möglich, weil `POST {self}/documents` nicht auf der Allowlist steht | – |

Die Bedingung „`key.issuer == folderOwner`, `key.kid == folderId`“ schützt
nicht: Der Angreifer wählt diese Werte selbst. Der neue Key-Eintrag landet in
seinem **eigenen** Baum.

## 2. Entscheidung

**Ein Upload schreibt nur noch in den Baum des Aufrufers:
`folderOwner` muss `caller` sein.**

- **Keine Abwärtskompatibilität nötig:** Das Teilen von Ordnern ist nicht
  implementiert. Der Branch `share-folders` enthält keine Commits über `main`
  hinaus. Kein Ablauf in der Oberfläche lädt in einen fremden Baum hoch:
  - `createGroup` und `receiveContactRequest` laden in den eigenen
    „chats“-Ordner.
  - `publicProfileService` lädt ins eigene Profil.
  - `storeDocument` verwendet `parentFolder.owner ?? userId`. Ein fremder
    `owner` kommt nur über das Durchsuchen geteilter Ordner zustande, und
    das gibt es nicht.
- **Kein Ersatz-Mechanismus jetzt:** Wie andere später in fremde Ordner
  beitragen dürfen, entscheidet das Ticket für das Teilen von Ordnern bzw.
  F10c. Ein möglicher Weg ist eine Klartext-Markierung „Container“ beim
  Anlegen von Ordnern, siehe `docs/plans/f10-guest-contributions.md` (alter
  §2.1). Bis dahin gibt es keine Schreibrechte für Mitglieder.
- **Teilen in Chats und Gruppen ist nicht betroffen:**
  - 1:1-Chat und Gruppe teilen über `POST {owner}/documents/{id}/keys`.
    Das ist `owner`-only, also ein Key-Eintrag am **eigenen** Dokument.
  - Nachrichten über `POST …/messages` (Mitglied). Damit lässt sich nur eine
    Nachricht hinzufügen, nichts ersetzen.

ADR 0004 Entscheidung 3 wird damit **teilweise zurückgenommen**: Nur der
Besitzer fügt Dokumente zu einem Ordner hinzu. Das kommt als Amendment in
ADR 0004 (§5).

## 3. Umsetzung

### 3.1 Server

- **`DocumentService.validate`:** `requireFolderAccess` wird ersetzt durch

  ```java
  if (!caller.equals(folderOwner)) {
      throw new ResourceForbiddenException("Documents can only be added to own folders.");
  }
  ```

  Die Reihenfolge der übrigen Prüfungen bleibt. Die 403 kommt **vor** dem
  Laden des Ordners, damit ein Fremder nicht über 404 oder 403 herausfinden
  kann, ob ein Ordner existiert. Dafür die Prüfung an den Anfang von
  `validate` ziehen, direkt nach `requireComplete`.
- **`accessPath` entfällt im Upload:** `uploadDocument(User caller,
  DocumentUpload upload)`. `DocumentResource.uploadDocument` liest das
  Request-Attribut `AccessPath` nicht mehr. Ein mitgeschickter
  `Access-Path`-Header wird für diesen Endpunkt ignoriert. `RolesFilter`
  parst ihn weiterhin global, ein fehlerhafter Header bleibt also eine 400.
- Javadoc von `uploadDocument` anpassen („the caller's own folder“), den
  Absatz über Mitglieder entfernen.
- **`@RolesAllowed("owner")` bleibt.** Die Route ist `{caller}/documents`, und
  `owner` heißt `caller == {userId}`. Neu ist nur, dass auch der **Ordner**
  dem Aufrufer gehören muss.

### 3.2 Frontend

Die Funktion ändert sich nicht. Bereinigt wird ein vorbereiteter Pfad, der nie
in der Oberfläche genutzt wurde:

- `documentService.storeDocument` und `documentRepository.uploadDocument`:
  - Parameter `folderOwner` entfernen. Der Ordner gehört immer `userId`.
  - Den Parameter `accessPath` beim Upload entfernen. Für das erneute Laden
    nach einem 412 (`loadDocumentWithKey` des eigenen Ordners) wird er nicht
    gebraucht.
- `UploadButton` und andere Aufrufer anpassen.
- Gibt es nach dem Umbau Code, der nur noch für Uploads in fremde Ordner
  existierte, wird er gelöscht (z. B. Zweige in `FolderContext`, die nur dafür
  einen Access-Path bauen). Bei der Umsetzung `git grep -n "folderOwner"`
  durchgehen. `buildAccessPath` und `useAccessPath` bleiben, sie werden fürs
  **Lesen** gebraucht.
- Die Pact-Bodies für `POST …/documents` enthalten `folderOwner` weiterhin,
  denn das Feld bleibt im Protokoll (§3.3). Es ist immer der Nutzer selbst.

### 3.3 Protokoll

- `metadata.folderOwner` **bleibt** im Multipart-JSON. Das ist die kleinste
  Änderung, und F10c bzw. das Teilen von Ordnern können das Feld wieder
  nutzen. Der Server lehnt `folderOwner != caller` mit 403 ab.
- Alternative: das Feld entfernen und serverseitig `folderOwner = caller`
  setzen. Verworfen, weil es Protokoll- und Pact-Änderungen ohne Nutzen
  bringt.

### 3.4 Tests

**Server (`DocumentUploadTest`, `DocumentServiceTest`):**

| Test | Erwartet |
|---|---|
| `memberUploadsIntoSharedFolder` → umbenennen in `memberCannotUploadIntoForeignFolder` | **403**, Ordner-Inhalt **unverändert**, kein Dokument in `member`s Baum |
| neu: Mitglied einer **Gruppe** lädt mit `folderId = groupId` hoch | 403, Gruppen-Inhalt unverändert |
| neu: Eingeladener lädt mit `folderId = chatId` hoch | 403, Chat-Inhalt unverändert |
| neu: Fremder lädt in einen **nicht existierenden** fremden Ordner | 403 (nicht 404, kein Existenz-Orakel) |
| `nonMemberCannotUpload` | weiterhin 403 |
| alle übrigen (eigener Ordner, ETag, 412, 409, fehlende Teile) | unverändert grün |
| neu: Upload mit `Access-Path`-Header in den eigenen Ordner | 201, der Header wird ignoriert |

Die Fälle mit Gruppe und Chat bauen den direkten Grant wie
`memberUploadsIntoSharedFolder` über `documentRepository.create` mit dem
passenden `EncryptedSharedKey`.

**Frontend (`imagey-web`):**

- `errors.test.ts` ~1598: „storeDocument's concurrent-change retry carries the
  Access-Path header through to the reload“. Der Test wird **gelöscht**, weil
  der Pfad entfällt. Der Retry-Test für den eigenen Ordner (~1508) bleibt.
- `folder.test.ts`, `upload.test.ts`, `groups.test.ts` usw.: Sie müssen
  unverändert grün sein. Sie laden alle in eigene Ordner.
- Contract-Gate (AGENTS.md): Durch das Löschen von Code und Test darf die
  Branch-Coverage nicht unter die Schwelle fallen. Das kombinierte Gate läuft
  im PR.

**E2E:** keine neuen Tests. Der Angriff ist über die Oberfläche nicht möglich.
Die bestehenden Szenarien müssen grün bleiben, besonders E5 (Bild teilen), E6
(Gruppe), F9 und F10, falls dann schon vorhanden.

## 4. Abnahme

- `mvn clean verify` in `imagey-web` und `imagey-server` ist grün, inklusive
  `ContractTest` und der Coverage-Gates.
- Root-Build mit E2E ist grün.
- Die drei Angriffsfälle aus §1 sind durch Server-Tests als 403 belegt, und
  der Inhalt bleibt jeweils unverändert.

## 5. Doku

- **ADR 0004, Amendment:** Entscheidung 3 wird eingeschränkt. Nur der
  Besitzer fügt Dokumente zu einem Ordner hinzu. Begründung ist §1 (der
  Server kann Ordner nicht von Chats oder Gruppen unterscheiden). Hinweis,
  dass das Teilen von Ordnern das neu entscheiden muss.
- **ADR 0013 Entscheidung 8:** Hinweis, dass die „scoped exception“ für Gäste
  in F10 als **Anhängen ohne Ordner** umgesetzt wird (F10a), nicht über den
  Upload in einen fremden Ordner.
- `docs/plans/f10-guest-contributions.md`: §1.3 und §2.1 verweisen auf dieses
  Ticket, F10-0 wird dort als erledigt geführt.
- `ENCRYPTION.md` bzw. `docs/glossary.md`, falls dort „member may add
  documents to a folder“ steht (`git grep -n "member" ENCRYPTION.md
  docs/glossary.md`).

## 6. Reihenfolge

Ein Commit, `fix: Only the owner adds documents to a folder`. Workflow laut
AGENTS.md: FE (Bereinigung, Tests) → Lint/`tsc` → FE-Build → Server → Server-Build
→ E2E.
