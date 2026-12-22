# Implementierungsplan: F10 – Beiträge als Gast auf einem fremden Server

Stand: 2026-12-20 (überarbeitet, erste Fassung 2026-10-15) · **umgesetzt: F10a und F10b auf Branch `f10-guest-contributions`** (Abweichungen: fehlendes Ziel = 403 wie fehlende Mitgliedschaft; §4.1 „Eigene Kopie anzeigen“ braucht doch den Access-Path, weil der Gast im eigenen Gast-Baum kein Besitzer ist, `buildGroupAccessPath(..., proveOwn)`) · Basis: `main` mit F9
(`c1bfb29`) und share-folders (`68a09b5`) · Grundlage: ADR 0013
Entscheidung 8 („scoped exception to decision 3“) und Amendment A4/A5/A13, ADR 0019
(Gruppen) inkl. Amendment „Federated members“, F9-Plan §2.1 und §8

## 0. Ziel und Zuschnitt

F9 hat eine Grenze: Ein Mitglied **M**, dessen Heimatserver nicht der Server der
Gruppe **G** ist, kann **keine Bilder in die Gruppe teilen**, und sein **Avatar**
ist für die anderen nicht sichtbar. Der Grund ist, dass ein Access-Path nur auf
einem Server geprüft werden kann (ADR 0013 A13). F10 hebt diese Grenze auf. M legt
seinen Beitrag **auf G** ab, in seinem minimalen Gast-Baum dort. Damit
funktioniert dieselbe Access-Path-Prüfung wie bei lokalen Mitgliedern.

| Teil | Inhalt | In diesem Plan |
|---|---|---|
| **F10-0** | Vorab-Befund: Upload „in einen Ordner“ prüft nicht, dass das Ziel ein Ordner ist (§1.3) | **erledigt** durch Phase 0 von `docs/plans/share-folders.md` (auf `main`, `68a09b5`): Schreiben in fremde Bäume nur mit Freigabe „Beiträge erlaubt“ des Besitzers |
| **F10a** | Bilder als Gast in eine Gruppe teilen | ja |
| **F10b** | Profil-Kopie des Gastes auf G (Name und Avatar statt `memberNames`), **eine Kopie pro Gruppe** (§2.5) | ja |
| **F10c** | Beiträge als Gast in fremde **geteilte Ordner** (ursprüngliches F10) | **nein**, eigenes Ticket. `share-folders` ist inzwischen auf `main`, F10c ist damit nicht mehr blockiert |

**Überarbeitung 2026-12-20**, zwei Befunde beim Abgleich mit dem Code:

1. **F10-0 ist erledigt.** `DocumentService.requireFolderAccess` lässt einen Upload in
   den Baum eines anderen nur zu, wenn der Besitzer dem Aufrufer auf einem geteilten
   Ordner der Access-Path-Kette Beiträge erlaubt hat (`allowsContributions`). Mitgliedschaft
   allein reicht nicht mehr. Gruppen- und Chat-Dokumente bekommen diese Freigabe nie, ihr
   Inhalt kann über den Upload also nicht mehr ersetzt werden. §1.3, §2.1 und §3.1 sind
   nur noch Historie.
2. **F10b darf Gästen keine weiteren Routen öffnen.** Die erste Fassung wollte Gästen
   `PUT {self}/documents/{id}`, `PUT {self}/documents/{id}/files/{cid}` und
   `POST {self}/documents/{id}/keys` erlauben. `DocumentResource.updateDocument` **legt
   ein fehlendes Dokument aber an** (`persist`, wenn `current` leer ist), und `PUT …/files`
   und `POST …/keys` prüfen nur die Rolle `owner`. Ein Gast könnte damit ohne Nachweis der
   Mitgliedschaft und an Kontingent (§2.3) und Größengrenze vorbei beliebig viele Dokumente
   anlegen. **Neu:** Die einzige zusätzliche Gast-Route ist das Anhängen
   (`POST {self}/documents` ohne Ordner, §2.2). Die Profil-Kopie entsteht **pro Gruppe**.
   Ändert sich das Profil, legt M **eine neue Kopie** an, statt die alte zu überschreiben
   (§2.5).

---

## 1. Ist-Zustand

### 1.1 Upload (`DocumentService.uploadDocument`, `POST /users/{caller}/documents`)

- Multipart mit `metadata` (`folderOwner`, `folderId`, `folderETag?`,
  `documentId`, `key`), `folder` (neuer **Ordner-Inhalt**), `document` und
  `files`.
- Prüfungen in `validate`:
  - Das Ziel existiert.
  - `caller` ist Besitzer des Ziels, oder der Besitzer hat ihm auf einem geteilten Ordner
    der Access-Path-Kette Beiträge erlaubt (`requireFolderAccess`, share-folders
    Phase 0). Bis Oktober genügte hier die Mitgliedschaft (`verifyAccess`).
  - `key.issuer == folderOwner` und `key.kid == folderId`.
  - ETag.
- Danach werden zwei Bäume geschrieben: das Dokument samt Key in `caller`s
  Baum und der Ordner-Inhalt in `folderOwner`s Baum (`persistIfCurrent`).
- Gäste dürfen das heute nicht. `POST {self}/documents` steht nicht auf der
  Allowlist (F3).

### 1.2 Teilen in eine Gruppe (ADR 0019 §4, F9)

- Der Teilende legt **einen** Key-Eintrag `{issuer: groupOwner, kid: groupId,
  sharedKey: wrap(docKey, groupKey)}` an seinem **eigenen** Dokument an, im
  eigenen Baum.
- Leser schicken einen Access-Path mit zwei Hops: `[{doc, owner: sharer,
  wrappedBy: groupId}, {doc: groupId, owner: groupOwner, wrappedBy:
  groupId}]`.
- Mitglieder von anderen Servern: `shareDocumentIntoGroup` wirft
  `FederatedGroupShareUnsupported`, der Button ist deaktiviert. Profil:
  `memberNames` vom Ersteller.
- F9 §11: In Gruppen auf einem fremden Server ist der erste Hop
  `owner = group.selfId`. Sonst würde der Client das Dokument für ein
  eigenes halten.

### 1.3 Vorab-Befund (sicherheitsrelevant, unabhängig von Federation)

> **Erledigt (Stand 2026-12-20)** durch share-folders Phase 0, siehe §0. Der Abschnitt
> bleibt als Begründung stehen.

`validate` prüft nur, dass `caller` **Mitglied** des Ziels ist, nicht, dass das
Ziel ein **Ordner** ist. Das kann der Server auch nicht sehen, denn der Inhalt
ist verschlüsselt. Folge: **Jedes Mitglied eines beliebigen Dokuments** kann
dessen Inhalt über einen „Upload in diesen Ordner“ ersetzen.

- Ein Gruppenmitglied hat den Gruppen-Key und kann deshalb **gültige**
  Gruppen-Metadaten schreiben. Damit lassen sich `members`,
  `publicProfiles` und `memberNames` fälschen, also Namen anderer Mitglieder
  manipulieren. Ebenso kann es den Inhalt durch Datenmüll ersetzen.
- Ein Chat-Mitglied (der Eingeladene) kann das Chat-Dokument ersetzen.
- Mit Gast-Uploads (F10) bekämen das auch Gäste.

**F10-0 schließt das, bevor Gäste uploaden dürfen** (§2.1).

---

## 2. Entscheidungen

### 2.1 F10-0: Ein Upload schreibt fremde Inhalte nur in echte Ordner

> **Ersetzt (2026-10-15):** F10-0 ist ein eigenes Ticket
> (`docs/plans/f10-0-upload-own-tree-only.md`) und löst das einfacher: Uploads
> gehen nur noch in den **eigenen** Baum. Das Teilen von Ordnern ist nicht
> implementiert, Abwärtskompatibilität ist deshalb nicht nötig. Die
> Container-Markierung unten bleibt als Vorschlag für das Teilen von Ordnern
> bzw. F10c. §3.1 entfällt für F10.
>
> **Stand 2026-12-20:** Umgesetzt wurde stattdessen die Freigabe „Beiträge erlaubt“
> aus share-folders Phase 0 (`PUT/DELETE …/contributions/{grantee}`), siehe §0. Weder
> die Container-Markierung noch `f10-0-upload-own-tree-only.md` werden gebraucht.

Der Server kennt den Dokumenttyp nicht. Er kennt aber, **wer** in den Inhalt
schreiben darf. Lösung: Eine **Markierung „Ordner“ im Klartext beim Anlegen**.

- `DocumentRepository` speichert für ein Dokument ein unverschlüsseltes Flag
  `container: true`, wenn es als Ordner angelegt wird. Das sind der Root-Ordner
  bei der Registrierung, neue Ordner (`storeFolder`) und die Chatliste. Chats
  und Gruppen bekommen es **nicht**.
- `validate` verlangt `container == true`, wenn `caller != folderOwner`. Der
  Besitzer selbst darf weiterhin alles (eigener Baum).
- **Altbestand:** keine Produktionsdaten (ADR 0008), aber bestehende Konten in
  Entwicklungsumgebungen (siehe `d21b347`). Fehlt das Flag, gilt für **fremde**
  Uploads „kein Ordner“. Das betrifft nur Beiträge in die Ordner anderer, und
  die gibt es ohne `share-folders` noch nicht. Für den Besitzer ändert sich
  nichts. Testdaten werden ergänzt.
- Der Ort des Flags ist bei der Umsetzung festzulegen. Infrage kommen eine
  Datei `documents/{id}/container` oder ein Feld in den Metadaten-Objekten des
  Repositories. Der Inhalt (`metadata.enc`) bleibt unverändert.
- Leakt das Flag etwas? Es verrät „ist ein Ordner“. Das ist weniger, als die
  Verzeichnisstruktur heute ohnehin zeigt (ADR 0009 versteckt Kanten, nicht
  Knoten). Das wird im ADR vermerkt.

**Alternative (verworfen):** den Upload in fremde Bäume ganz verbieten, bis
`share-folders` kommt. Das wäre einfacher, verlagert das Problem aber nur, und
F10c bräuchte die Markierung sowieso.

### 2.2 F10a: „Anhängen“ ohne Ordner

Ein Gast hat auf G **keinen Ordner** (A5: nur `contact-requests`). Sein Beitrag
braucht aber keinen. In einer Gruppe hängt das Dokument nicht in einem Ordner,
sondern an der Gruppe, über den Key-Eintrag `{issuer: groupOwner, kid: groupId}`.

Neue Variante desselben Endpunkts: **`POST /users/{caller}/documents` ohne
`folder`-Teil** = „anhängen“:

- Pflicht: `metadata` (`documentId`, `key`) und `document`. `files` ist
  optional. **Kein** `folderOwner`, `folderId`, `folderETag` und kein
  `folder`-Teil.
- Prüfung (`DocumentService.attachDocument`):
  1. `documentId` existiert in `caller`s Baum noch nicht (409, wie heute).
  2. Das Zieldokument `(key.issuer, key.kid)` existiert (sonst 404).
  3. `caller` ist **Besitzer oder Mitglied** des Ziels: `caller ==
     key.issuer` oder `verifyAccess(key.issuer, key.kid, caller, null)`.
     Ein direkter Grant genügt, ein Access-Path ist hier nicht vorgesehen.
     Das ist der Nachweis „gehört zur Gruppe“. Ein Ziel mit `kid == issuer` (das
     Einstellungsdokument des Besitzers, dessen Key-Slot der Besitzer für jeden
     belegen kann, vgl. `Hop.isSettingsDocument`) zählt nur für den Besitzer selbst.
  4. Speichern: Dokument, Dateien und Key in `caller`s Baum. **Es wird nichts
     in einen fremden Baum geschrieben.**
- Der Endpunkt steht **allen** offen, die die Prüfung bestehen. Lokale
  Mitglieder brauchen ihn nicht (sie teilen aus ihrem Root-Ordner), aber er
  schadet nicht, und der Server bleibt ohne Sonderfall.
- **Gäste:** `GuestPolicy.allowsOwner` erlaubt `POST {self}/documents`, und
  die Resource lehnt für Gäste **jede Variante mit Ordner** ab (403), bis F10c
  kommt. Die Erkennung läuft über `SessionGuest` bzw. den `guest`-Claim in der
  Resource.
- **Das ist die einzige neue Gast-Route von F10.** Jeder Weg, auf dem ein Gast
  Speicher belegt, läuft damit durch den Nachweis der Mitgliedschaft und die
  Grenzen aus §2.3. `PUT {self}/documents/{id}`, `PUT …/files/{cid}` und
  `POST …/keys` bleiben für Gäste verboten (Befund 2 in §0): `PUT` auf ein
  Dokument legt ein fehlendes an, und keine der drei Routen prüft Mitgliedschaft
  oder Grenzen.

### 2.3 Speicher-Grenzen für Gäste

Ein Gast belegt Speicher auf einem Server, auf dem er kein Konto hat. Deshalb:

| Grenze | Config (Default im `@ConfigProperty`) | Verhalten |
|---|---|---|
| Größe pro Upload (Dokument + Dateien), für alle Dateiarten inkl. Video und Audio | `federation.guest.max-upload-bytes` = 25 MiB | 413 |
| Anzahl Dokumente im Gast-Baum | `federation.guest.max-documents` = 500 | 409 mit Grund im Log, ohne Details in der Antwort |

- Gezählt wird über `blobStore.list("{gast}/documents/", "/")`
  (`commonPrefixes`). Eine Größenbilanz über den ganzen Baum braucht der
  `BlobStore` nicht, das bleibt einfach.
- Für lokale Nutzer gibt es keine neuen Grenzen.
- Bekannte Lücke, im ADR vermerkt: Ein Gast, der dauerhaft Mitglied bleibt,
  kann sein Kontingent ausschöpfen. Löschen und Entfernen gibt es in den
  Gruppen ohnehin noch nicht (ADR 0019).

### 2.4 Bild als **Kopie mit neuem Dokument-Key**

Das Bild liegt bei M auf B. Für G wird eine **Kopie** angelegt:

- M entschlüsselt sein Bild (Metadaten und Dateien) wie beim Anzeigen,
  erzeugt eine neue `documentId` und einen **neuen Dokument-Key**,
  verschlüsselt neu und hängt die Kopie auf G an (§2.2).
- Der Key-Eintrag lautet `{issuer: groupOwner, kid: groupId, sharedKey:
  wrap(newKey, groupKey)}`.
- Warum ein neuer Key: Die Kopie auf G ist unabhängig vom Original auf B. Wer
  den Key einer Kopie kennt, kann damit nichts auf B öffnen. Eine einfache
  Ciphertext-Kopie scheidet ohnehin aus, weil `documentId` in den
  verschlüsselten Metadaten steht.
- Nachricht: `{"type":"shared-document", documentId: <Kopie>, owner:
  <selfId auf G>}` **ohne** `origin`. Das Dokument liegt auf dem Server der
  Gruppe, und `origin` wird relativ zum Chat gelesen (F8/F9).

### 2.5 F10b: Profil-Kopie auf G, eine pro Gruppe

> **Geändert 2026-12-20** (Befund 2 in §0): Die erste Fassung hat eine Kopie pro
> Server geteilt und sie per `PUT` aktualisiert. Dafür hätten Gäste drei weitere
> Routen gebraucht, die weder Mitgliedschaft noch Grenzen prüfen. Jetzt wird nur
> angehängt (§2.2).

- **Anlegen** beim ersten Öffnen einer Gruppe auf einem fremden Server. Das gilt
  auch für Gruppen, denen M vor F10 beigetreten ist.
  - Die Kopie enthält das eigene öffentliche Profil (Name, Avatar). Sie ist ein
    **angehängtes** Dokument (§2.2) mit neuer ID und neuem Key (§2.4) und dem
    Key-Eintrag `{issuer: groupOwner, kid: groupId}`.
  - **Pro Gruppe eine eigene Kopie**, auch wenn zwei Gruppen auf demselben Server
    liegen. Einen zweiten Key-Eintrag an eine vorhandene Kopie zu hängen
    (`POST …/keys`) ist für Gäste nicht erlaubt. Die Kopie ist klein (Name plus
    Avatar mit fester Größe, `ImageService.renderAvatar`), der doppelte Speicher
    fällt nicht ins Gewicht.
  - Hat M weder Namen noch Avatar, wird keine Kopie angelegt.
- **Bekanntgeben:** Nur der Ersteller schreibt die Gruppen-Metadaten
  (`publicProfiles`). M postet deshalb eine Nachricht
  `{"type":"member-profile","documentId":<copyId>}` in die Gruppe, **ohne Push**
  (`notify` leer).
  - Leser ordnen sie dem **Absender** zu, der vom Server gesetzt wird und
    nicht fälschbar ist. Die Kopie wird im Baum des Absenders geladen. Ein Mitglied
    kann so nur auf ein eigenes Dokument zeigen.
  - Die neueste Nachricht pro Absender gilt.
  - In der Konversation werden diese Nachrichten nicht angezeigt (auch nicht für
    den Tagestrenner).
  - `parseMessageContent` bekommt den Typ, eine ungültige `documentId`
    wird zu Text. `handlePush.previewText` bekommt einen eigenen Text für den Fall,
    dass ein Absender trotzdem Push anfordert.
- **Aktualisieren durch eine neue Kopie:**
  - Ändert M Name oder Avatar, bleibt die Kopie zunächst alt.
  - Beim nächsten Öffnen der Gruppe vergleicht M die Revision seines
    öffentlichen Profils (ETag) mit `GroupEntry.profileCopy.revision`. Weichen sie
    ab, legt M eine **neue** Kopie an (wieder per Anhängen), postet eine neue
    `member-profile`-Nachricht und merkt sich die neue Kopie.
  - Die alte Kopie bleibt liegen und zählt weiter auf das Kontingent (§2.3),
    entschieden 2026-12-20.
    Löschen gibt es in Gruppen noch nicht (ADR 0019). Weil das nur bei einer
    Profiländerung **und** dem Öffnen der Gruppe passiert, bleibt das in
    vertretbarem Rahmen. Das wird im ADR als bekannte Lücke vermerkt, gelöst wird
    es mit einem späteren Löschen für eigene Dokumente.
  - Ein Hintergrund-Sync über alle Gruppen ist bewusst nicht vorgesehen.
- **Anzeige** (`GroupChat.memberLabel`, `useGroupMemberProfiles`):
  1. `publicProfiles[id]`
  2. sonst die `member-profile`-Nachricht des Mitglieds
  3. sonst `memberNames[id]`
  4. sonst „Unknown member“

  Geladen wird über den Access-Path wie bei lokalen Profilen, der erste Hop
  ist `owner = Mitglied`. Das funktioniert auf dem Server ohne Änderung.
  Alle Nachrichten einer Gruppe werden geladen (`usePolling` blättert nicht),
  eine ältere `member-profile`-Nachricht geht also nicht verloren.
- **Keine weiteren Gast-Routen.** Ein Gast besitzt nur, was er selbst angehängt
  hat (ADR 0013 Entscheidung 8), und ändert es nicht mehr.

### 2.6 Datenmodell im Client

```ts
// GroupEntry (in the own "chats" document), F10b: the copy of the own public profile in
// this group on another server, and the revision of the public profile it was made from.
profileCopy?: { documentId: string; revision: string };
```

Es liegt im „chats“-Dokument und ist damit verschlüsselt. Der Key der Kopie wird
nicht gebraucht, weil die Kopie nie geändert wird. Die erste Fassung hatte
`ChatListMetadata.profileCopies` pro Server, das entfällt.

---

## 3. Umsetzung Server

### 3.1 F10-0 (erledigt durch share-folders Phase 0)

Nichts zu tun. Die Container-Markierung der ersten Fassung wird nicht gebaut.
Die Tests „Mitglied lädt in eine Gruppe bzw. einen Chat hoch → 403“ gibt es mit
share-folders Phase 0 schon (`DocumentUploadTest`). Bei der Umsetzung nur prüfen,
dass sie auch einen **Gast** als Aufrufer abdecken, sonst einen Fall ergänzen.

### 3.2 F10a

- `DocumentResource.uploadDocument`: Der Multipart-Teil `folder` wird
  **optional**. Fehlt er **und** fehlen `folderOwner`/`folderId`, wird
  `documentService.attachDocument` aufgerufen (§2.2). Fehlt nur eines davon,
  gibt es 400.
- Gast: Für Gäste ist nur die Variante ohne Ordner erlaubt (403 sonst), dazu
  die Grenzen aus §2.3.
- `GuestPolicy.allowsOwner`: `POST {self}/documents`, **sonst nichts Neues**.
- Antwort wie heute (`201`, `Location`). Es gibt keinen Ordner-ETag.
- CORS: Der Gast-Zweig deckt `POST` schon ab. Multipart ist `content-type`
  und damit erlaubt.

### 3.3 F10b

Keine Server-Änderung. Die Profil-Kopie ist ein angehängtes Dokument (§3.2), und
das Lesen über den Access-Path mit `owner = Mitglied` funktioniert schon.
`GuestPolicy` bekommt **keine** Routen für `PUT …/documents/{id}`, `PUT …/files`
oder `POST …/keys` (Befund 2 in §0). Ein Test sichert das ab (§3.4).

### 3.4 Server-Tests

| Test | Fälle |
|---|---|
| `DocumentServiceTest` / `DocumentUploadTest` | Anhängen: Ziel fehlt → 404; kein Mitglied → 403; Ziel ist das Einstellungsdokument eines anderen (`kid == issuer`) → 403; Mitglied mit direktem Grant → 201, nichts im fremden Baum geschrieben; `documentId` existiert → 409; Besitzer des Ziels → 201; nur `folderOwner` ohne `folder` → 400 |
| `GuestAccessTest` | Gast hängt ein Dokument an eine Gruppe an, in der er Mitglied ist → 201; ein lokales Mitglied liest es danach per Access-Path mit zwei Hops; der Gast liest seine Kopie selbst über denselben Access-Path; Gast mit Ordner-Variante → 403; Gast nicht Mitglied → 403; zu groß → 413; 501. Dokument → 409; **Gast `PUT {self}/documents/{neu}` → 403 und nichts angelegt; Gast `PUT {self}/documents/{id}/files/{cid}` → 403; Gast `POST {self}/documents/{id}/keys` → 403** |
| `GuestPolicyTest` | `POST {self}/documents` erlaubt; `PUT {self}/documents/{id}`, `PUT …/files/{cid}`, `POST …/keys` nicht |

---

## 4. Umsetzung Frontend

### 4.1 Repository und Service

- `documentRepository.attachDocument(userId, documentId, documentContent,
  key, files)`: Multipart ohne `folder`. Das ist in Repository-Factory und
  `servicesFor` automatisch für fremde Server verfügbar.
- `documentService.attachDocument(userId, metadata, files, keyEntry)`
  verschlüsselt und hängt an. Eine freie Funktion
  `attachCopy(source, target, keyEntry)` kopiert ein Dokument: Sie liest die
  Dateien über den Service des Originals, vergibt für jede Datei
  (`contentId`, `smallImageId`, `mediumImageId`, `avatarId`) eine neue ID und
  setzt `documentId`, `owner` und `key` neu. Dieselbe Funktion dient für Bilder
  (F10a) und Profile (F10b).
- `groupService.shareDocumentIntoGroup` für Gruppen mit `chatOrigin`:
  1. Kopie per `attachCopy` nach `servicesFor(group.chatOrigin)` unter
     `selfId`, Key-Eintrag `{ issuer: group.owner, kid: groupId,
     sharedKey: wrap(newKey, groupKey) }`.
  2. **Rückgabe `{ documentId: copyId, owner: selfId }`.** Heute baut
     `SendMessageForm` die `shared-document`-Nachricht selbst aus
     `document.documentId` und `owner: userId` und setzt `origin` bei
     fremden Chats auf den eigenen Server. Für eine Kopie wäre beides falsch.
     `share` gibt deshalb optional zurück, wo die Kopie liegt, und die
     Nachricht nennt dann die Kopie ohne `origin`.
- **Fehlermeldungen beim Teilen, für alle Chats** (entschieden 2026-12-20):
  `SendMessageForm.handleShareDocument` schreibt Fehler heute nur ins Log. Neu zeigt
  es eine Meldung an, in jedem Chat (1:1 und Gruppe, lokal und fremd):
  - 413 → „Die Datei ist zu groß für diese Gruppe“ (kommt nur beim Anhängen vor)
  - 409 beim Anhängen → „Speicher auf diesem Server ist voll“
  - sonst → „Das Teilen ist fehlgeschlagen“
  Die Unterscheidung nutzt `HttpError.status`. Die Meldung verschwindet beim
  nächsten Teilen oder Senden.
- `FederatedGroupShareUnsupported`, `shareDisabled` in `GroupChat` und der
  Hinweistext „In groups on other servers you cannot share images yet“ entfallen.
- **Eigene Kopie anzeigen** (Gast in fremder Gruppe): Das geht ohne Änderung.
  `SharedDocumentMessage` behandelt das Dokument nicht als eigenes, weil es auf
  einem anderen Server liegt (`docOrigin` ist gesetzt), und lädt es über den
  Gruppen-Key mit dem Access-Path der Gruppe. Der Server lässt das zu, weil der
  Gast einen direkten Grant auf die Gruppe hat. Ein Test sichert das ab.

### 4.2 F10b

- `groupService.ensureProfileCopy(userId, groupEntry, groupKey, chatsDocument,
  publicProfile)`:
  - nichts tun, wenn die Gruppe auf dem eigenen Server liegt, wenn das Profil
    weder Namen noch Avatar hat oder wenn `groupEntry.profileCopy.revision` gleich
    der Revision des Profils ist
  - sonst eine neue Kopie per `attachCopy` anlegen, die `member-profile`-Nachricht
    ohne `notify` posten und `profileCopy` im `GroupEntry` per `updateChatList`
    setzen
- Aufruf beim Öffnen von `GroupChat` mit `chatOrigin`. Das deckt neue und vor F10
  beigetretene Gruppen und das Aktualisieren ab. `joinGroup` bleibt unverändert,
  damit es nur einen Weg gibt. Bis zum ersten Öffnen zeigen die anderen den Namen
  aus `memberNames`.
- `parseMessageContent`: Typ `member-profile`. `ConversationView` blendet ihn aus,
  bevor die Tagestrenner berechnet werden. `GroupChat` sammelt
  `member-profile`-Nachrichten pro Absender (neueste gewinnt) und gibt sie
  zusammen mit `publicProfiles` an `useGroupMemberProfiles` (`publicProfiles`
  gewinnt).
- `handlePush.previewText`: Text „Updated the profile“ für `member-profile`.
- Anzeige-Reihenfolge laut §2.5.

### 4.3 Tests (Contract-Suite)

| Datei | Fälle |
|---|---|
| `federated-groups.test.ts` | Teilen als Gast: lokales Bild → Upload ohne `folder` an `a.test` mit Bearer; Key-Eintrag mit Gruppen-Ersteller und Gruppe; neue ID und neuer Key (Entschlüsseln mit Gruppen-Key klappt, mit Original-Key nicht); Nachricht nennt die Kopie, `owner = selfId`, ohne `origin`; eigene Kopie wird über den Gruppen-Key angezeigt |
| | Fehler: 413 → Meldung „Die Datei ist zu groß für diese Gruppe“; 409 Kontingent → Meldung „Speicher auf diesem Server ist voll“; 403 → allgemeine Meldung |
| `chat.test.ts` / `groups.test.ts` (über `page.route`, AGENTS.md) | Teilen schlägt in einem lokalen 1:1-Chat bzw. einer lokalen Gruppe fehl → allgemeine Meldung, keine Nachricht gepostet; nächstes Senden blendet die Meldung aus |
| | Profil-Kopie: erstes Öffnen legt Kopie an und postet `member-profile` ohne `Notify`; erneutes Öffnen mit gleicher Revision → nichts; geänderte Revision → **neue** Kopie und neue Nachricht, kein `PUT`; zweite Gruppe auf demselben Server → eigene Kopie; ohne Namen und Avatar → keine Kopie; Anzeige-Reihenfolge; `member-profile` erscheint nicht in der Konversation |
| `parseMessageContent` | `member-profile` gültig und ungültig |
| `notifications.test.ts` | Push mit `member-profile` zeigt „Updated the profile“ |
| bestehende F9-Tests | „Teilen deaktiviert“ wird zu „Teilen möglich“ |

---

## 5. E2E (`imagey-e2e/tests/f10-guest-contributions.e2e.ts`)

Aufbau wie F9 Szenario 1: Gruppe auf A mit Alice und Carol (A) sowie Bob (B).

1. **Bob teilt ein Bild** in die Gruppe. Carol und Alice sehen es. Bob sieht
   es auch nach einem Reload.
2. **Bobs Avatar und Name** aus der Profil-Kopie: Carol sieht Bobs Avatar
   neben seinen Nachrichten.
3. Bob ändert seinen Anzeigenamen auf B und öffnet die Gruppe erneut. Carol
   sieht danach den neuen Namen (aus der neuen Kopie).
4. **F9 Szenario 2 umgekehrt:** Alice als Gast in Bobs Gruppe auf B teilt ein
   Bild, Bob sieht es.

F10-0 und die verbotenen Gast-Routen lassen sich über die Oberfläche nicht testen,
weil die UI sie nicht anbietet. Das decken die Server-Tests ab.

F9-Szenarien und alle übrigen bleiben grün. Das Coverage-Gate (AGENTS.md)
gilt: Neue Dateien, die nur E2E abdeckt, kommen nicht auf `contractExcluded`,
sondern werden in der Contract-Suite über `page.route` abgedeckt, soweit
möglich.

---

## 6. Doku

- **ADR 0013, Amendment A14 „Guest contributions“:**
  - Anhängen ohne Ordner mit Nachweis der Mitgliedschaft
  - Gast-Allowlist um **genau** `POST {self}/documents` erweitert. Begründen,
    warum `PUT` auf Dokumente und Dateien und `POST …/keys` ausdrücklich nicht
    dazugehören (sie legen an, ohne Mitgliedschaft und Grenzen zu prüfen)
  - Grenzen für Speicher
  - Kopie mit neuem Key, Gast-Dokumente werden nie geändert
  - Hebt die Einschränkung aus A13 für Gruppen auf, nicht für Ordner (F10c)
- **ADR 0019, Amendment:**
  - Profil-Kopie pro Gruppe und `member-profile`-Nachricht ohne Push
  - Aktualisieren durch eine neue Kopie. Bekannte Lücke: alte Kopien bleiben bis
    zu einem späteren Löschen eigener Dokumente liegen
  - Anzeige-Reihenfolge
  - Was `memberNames` dann noch leistet: Fallback, bis die Kopie da ist
- ~~ADR 0004 / ADR 0009, Amendment zu F10-0~~: entfällt, die Freigabe „Beiträge
  erlaubt“ ist mit share-folders schon dokumentiert (ADR 0022, ADR 0004).
- `ENCRYPTION.md`: Kopie mit neuem Key beim Teilen in fremde Gruppen.
- `docs/plans/federation.md`: F10 auf diesen Plan verweisen, F10-0 als erledigt,
  F10c als eigenes Ticket, nicht mehr blockiert.

## 7. Reihenfolge der Commits

1. **F10a FE:** `attachDocument`, `attachCopy`, Teilen als Kopie, Nachricht nennt
   die Kopie, Fehlermeldungen beim Teilen für alle Chats, Contract-Tests
2. **F10a Server:** Anhängen, Gast-Allowlist, Grenzen, Tests inkl. verbotener
   Gast-Routen
3. **F10b FE:** `member-profile`, `ensureProfileCopy`, Anzeige
4. E2E, Doku

Workflow laut AGENTS.md: FE (Contract) → Lint/`tsc` → FE-Build (Contract-Gate) →
Server → Server-Build → E2E (kombiniertes Gate).

## 8. Offene Punkte für die Umsetzung

1. ~~F10-0, Ort des Flags / Altbestand / eigenes Ticket~~: erledigt durch
   share-folders Phase 0.
2. ~~Kopie großer Medien~~: **entschieden 2026-12-20**, die Größengrenze aus §2.3 gilt
   für jedes geteilte Dokument, auch für Video und Audio. Es gibt eine gemeinsame
   Meldung für alle Dateiarten (§4.1).
3. ~~`member-profile` und Push~~: entschieden, `notify` bleibt leer (§2.5).
4. ~~Fehlermeldungen beim Teilen~~: **entschieden 2026-12-20**, die Anzeige gilt für
   alle Chats (1:1 und Gruppen, lokal und fremd), siehe §4.1.
5. ~~Alte Profil-Kopien~~: **entschieden 2026-12-20**, sie bleiben liegen, bis es ein
   allgemeines Löschen eigener Dokumente gibt. F10b bringt kein Löschen für Gäste
   mit (§2.5).
