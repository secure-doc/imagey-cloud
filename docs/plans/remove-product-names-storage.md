# Implementierungsplan: Produktnamen aus Speicher- und Ableitungsnamen entfernen

Stand: 2026-10-08 · eigenes Ticket, unabhängig von F7 · Grundlage: ADR 0013 A9
(„keine Produktnamen in Protokoll-Namen“), ADR 0008 (keine Produktionsdaten-Migration),
ADR 0009 (Keyfiles), ADR 0020 (NotificationStore)

Die Client-HKDF-Labels (`imagey-chat-key`, `imagey-invitation-key`,
`imagey-device-info`, `imagey-notification-keyring`) benennt **F7** um
(`docs/plans/f7-federated-invitation.md` §7.4). Dieses Ticket übernimmt den Rest:

| Teil | Alt | Neu | Migration |
|---|---|---|---|
| **A** Server, `KeyFileCrypto` | `imagey/keyfile-name/v1`, `imagey/keyfile-witness/v1` | `keyfile-name/v1`, `keyfile-witness/v1` | einmalig für die Testdaten (`src/test/resources/data`) |
| **B** Browser, IndexedDB | `imagey-notifications` | `notifications` | zur Laufzeit im Browser (Seite **und** Service Worker) |
| ~~**C** Browser, `localStorage`~~ (**zurückgestellt**, §4) | `imagey.user`, `imagey.email`, `imagey.keepLoggedIn`, `imagey.deviceIds[…]`, `imagey.devices[…].key`, `imagey.devices[…].recovery-key`, `imagey.notificationBannerDismissed` | ohne Präfix `imagey.` | zur Laufzeit im Browser |

Bleibt unverändert: Maven- und Pact-Namen (`imagey-web`, `imagey-server`),
Java-Pakete (`cloud.imagey`) und `DomainName.getAppName()`. Das sind Modul- und
Produktnamen, keine Protokoll- oder Speicher-Namen.

Reihenfolge der Commits: A1 (Migration + Fixtures) → A2 (Aufräumen) → B.
A und B sind unabhängig und können auch in getrennten PRs kommen. C ist
zurückgestellt (§4) und bleibt hier nur als Vorlage für ein späteres Ticket.

---

## A. `KeyFileCrypto` umbenennen (Server)

### A.1 Ist-Zustand

- `infrastructure/common/KeyFileCrypto`:
  - `NAME_INFO = infoBlock("imagey/keyfile-name/v1")` und `WITNESS_INFO =
    infoBlock("imagey/keyfile-witness/v1")`. Daraus entstehen per HMAC über
    `document.mapping.secret` die Schlüssel `nameKey` und `witnessKey`.
  - `fileName(docId, kid)` = `base64url(HMAC(nameKey, docId ‖ 0x00 ‖ kid)) +
    ".json"`.
  - `witness(salt, issuer, kid)` = `base64(HMAC(witnessKey, salt ‖ 0x00 ‖
    issuer ‖ 0x00 ‖ kid))`.
  - `deterministicSalt` gibt es nur für die alte Fixture-Migration.
- Testdaten: **63 Keyfiles** unter `src/test/resources/data/**/keys/*.json`
  mit Inhalt `{salt, witness, sharedKey}`. Der **Dateiname ist gehasht, `kid`
  und `issuer` stehen nirgends im Klartext** (ADR 0009). Test-Secret:
  `document.mapping.secret=test-keyfile-pepper`.
- `domain/document/KeyFixtureMigration` (Test, `@EnabledIfSystemProperty
  runKeyFixtureMigration`) war die einmalige Umstellung aus dem
  Klartext-Format von ADR 0009. Er ist erledigt und bewirkt heute nichts mehr.
- `KeyFileCryptoTest` prüft Eigenschaften (stabil, eindeutig, abhängig vom
  Secret), keine festen Werte. Er braucht also keine Anpassung an neue
  Erwartungswerte.
- Andere Daten mit diesen Labels gibt es nicht:
  - Die E2E-Server starten leer.
  - `docker compose` (manuelles Testen) kopiert dieselben Testdaten.
  - Produktion: keine Daten (ADR 0008).

### A.2 Migration der Testdaten (`KeyFileLabelMigration`)

Neue Testklasse `imagey-server/src/test/java/cloud/imagey/infrastructure/common/KeyFileLabelMigration.java`,
nach demselben Muster wie `KeyFixtureMigration`
(`@EnabledIfSystemProperty(named = "runKeyFileLabelMigration", matches = "true")`):

```
mvn -pl imagey-server test -Dtest=KeyFileLabelMigration -DrunKeyFileLabelMigration=true -DfailIfNoTests=false
```

Da `kid` und `issuer` nicht im Klartext vorliegen, werden sie **zurückgewonnen**:

1. **Kandidaten** sind alle IDs aus dem Testdaten-Baum: jeder Verzeichnisname
   unter `src/test/resources/data` (User-IDs, Dokument-IDs, Gruppen-IDs), die
   wie eine UUID aussieht. Dazu kommen die IDs aus `index/` (Inhalt der
   Mapping-Objekte, also User-IDs). Das sind einige hundert Kandidaten.
2. **Alte und neue Ableitung:** Die Migration rechnet die alte Ableitung
   selbst nach (HMAC mit den alten Labels, eine Kopie der drei kleinen
   Hilfsfunktionen). Für die neue Ableitung nutzt sie `KeyFileCrypto`. So
   braucht der Produktionscode **keinen** Schalter für alte Labels.
3. Für jedes Keyfile `data/…/{docId}/keys/{name}.json`:
   1. **Schon migriert?** Ein Kandidat `kid` mit `neu.fileName(docId, kid) ==
      name` und `neu.witnessMatches(...)` für einen Kandidaten `issuer` →
      überspringen. Damit ist die Migration idempotent.
   2. `kid` = der Kandidat mit `alt.fileName(docId, kid) == name`. Genau einer
      muss passen, sonst **Abbruch** mit Dateipfad.
   3. `issuer` = der Kandidat mit `alt.witnessMatches(witness, salt, issuer,
      kid)`. Genau einer muss passen, sonst **Abbruch**.
   4. Neu schreiben: gleicher `salt`, `witness = neu.witness(salt, issuer,
      kid)`, gleicher `sharedKey`. Das Ziel ist `neu.fileName(docId, kid)`,
      danach wird die alte Datei gelöscht.
4. Am Ende: Anzahl migrierter und übersprungener Dateien loggen. **Jedes**
   Keyfile muss aufgelöst sein, sonst schlägt der Test fehl.

Brute-Force ist hier vertretbar: 63 Dateien mal einige hundert Kandidaten,
zweimal. Das dauert weniger als eine Sekunde.

**Falls die Kandidatenliste nicht reicht** (Abbruch in 3.2 oder 3.3): Die
fehlenden IDs finden sich in den Frontend-Fixtures
(`imagey-web/tests/integration/testdata.ts`, z. B. Gruppen- oder Chat-IDs, die
nur als `kid` vorkommen). Sie werden der Migration als zusätzliche Kandidaten
übergeben, als fest eingetragene Liste in der Migrationsklasse.

### A.3 Umstellung

1. **Commit A1:**
   - Labels in `KeyFileCrypto` auf `keyfile-name/v1` und
     `keyfile-witness/v1` ändern.
   - `KeyFileLabelMigration` hinzufügen und **einmal laufen lassen**, das
     Ergebnis (umbenannte und neu geschriebene Fixtures) committen.
   - `mvn clean verify` in `imagey-server` muss grün sein, insbesondere
     `RolesFilterTest`, `DocumentResourceTest` und `ContractTest`, die über
     die Fixtures Zugriff prüfen.
2. **Commit A2, Aufräumen:**
   - `KeyFixtureMigration` und `KeyFileLabelMigration` löschen. Beide sind
     erledigt, in der Git-Historie bleiben sie erhalten.
   - Danach hat `KeyFileCrypto.deterministicSalt` keinen Aufrufer mehr und
     wird ebenfalls entfernt, zusammen mit seinem Test in `KeyFileCryptoTest`
     und dem Javadoc-Hinweis.
   - Das Jacoco-Gate (100 % Methoden) wird dadurch nicht schlechter.
3. **Doku:** In `ENCRYPTION.md` (§3–5), `docs/glossary.md` und ADR 0009 die
   Label-Namen anpassen, sofern sie dort stehen. Bei der Umsetzung danach
   suchen (`git grep -n "keyfile-name\|keyfile-witness"`).
4. **Lokale Daten:** Wer mit `docker compose up` getestet hat, muss
   `docker compose down -v` ausführen bzw. das `data`-Volume löschen. Die
   Keyfiles dort haben noch die alten Namen. Das kommt als Hinweis in die
   README (Abschnitt Local Testing) und den PR-Text.

### A.4 Abnahme A

- `git grep -n "imagey/keyfile"` findet nichts.
- `mvn clean verify` in `imagey-server` ist grün (inkl. `ContractTest`), und
  ein Root-Build mit E2E ist grün.
- Die Zahl der Dateien unter `**/keys/*.json` ist vor und nach der Migration
  gleich (63).

---

## B. IndexedDB `imagey-notifications` → `notifications`

### B.1 Ist-Zustand

- `src/notification/NotificationStore.ts`:
  - `DB_NAME = "imagey-notifications"`, `DB_VERSION = 1`
  - Store `devices` (`keyPath: deviceId`) mit Index `byUser`
  - `openDb()` wird bei **jedem** Zugriff neu aufgerufen und danach
    geschlossen
- Genutzt von der Seite (Push-Einstellungen, Keyring,
  `PushSubscriptionService`) **und** vom Service Worker (`sw.ts` →
  `handlePush` → `notificationStore.loadForUser`).
- Inhalt pro Gerät: `recoveryBlob`, `publicDeviceKey`, `keyring`,
  `language`, `endpoint`. Geht er verloren, zeigt Push nur noch generische
  Texte, bis die App den Eintrag beim nächsten Start neu schreibt
  (`reconcile`, Keyring-Sync). Kritisch ist das nicht, aber die Migration
  vermeidet die Lücke.
- Tests: `chat.test.ts` und `groups.test.ts` löschen vorab **alle**
  Datenbanken (`indexedDB.databases()`). `notifications.test.ts` arbeitet
  über `window.notificationStore`.

### B.2 Umsetzung

```ts
const DB_NAME = "notifications";
const LEGACY_DB_NAME = "imagey-notifications";  // removed by migrateLegacyDb, delete this constant later
```

**`migrateLegacyDb(): Promise<void>`**: wird modulweit gemerkt
(`let migration: Promise<void> | undefined`) und von `openDb()` **einmal pro
Kontext** (Seite bzw. Service Worker) abgewartet, bevor die neue DB geöffnet
wird:

1. **Gibt es die alte DB?** `indexedDB.open(LEGACY_DB_NAME)` ohne Version.
   - Kommt `onupgradeneeded` mit `oldVersion === 0`, existiert sie nicht.
     Dann **`request.transaction.abort()`**, damit sie nicht leer angelegt
     wird, und fertig.
   - `indexedDB.databases()` wird bewusst nicht verwendet. Es ist in
     Service Workern und älteren Browsern nicht überall verfügbar, und das
     Abbrechen eines Upgrades funktioniert überall.
2. **Alle Datensätze lesen** (`getAll()` auf `devices`), alte Verbindung
   schließen.
3. **In die neue DB schreiben**, mit **`add()`**, nicht `put()`. Ein
   `ConstraintError` (Gerät existiert schon) wird ignoriert.
   - Grund: Seite und Service Worker können die Migration gleichzeitig
     laufen lassen. Hat ein Kontext die neue DB schon beschrieben, darf ein
     später kopierter, veralteter Datensatz ihn nicht überschreiben.
4. **Alte DB löschen** (`indexedDB.deleteDatabase(LEGACY_DB_NAME)`).
   `onblocked` (ein anderer Kontext hat sie gerade offen) wird nur
   protokolliert. Beim nächsten Start läuft die Migration erneut, `add()`
   ist idempotent, und das Löschen klappt dann.
5. Jeder Fehler in der Migration wird **protokolliert und geschluckt**
   (`console.warn`). Die neue DB funktioniert auch ohne alte Daten, und die
   App schreibt die Einträge ohnehin neu.

`openDb()` selbst bleibt unverändert, bis auf den neuen Namen und das
vorgeschaltete `await migrateLegacyDb()`.

Entfernen der Migration: nicht vor dem ersten Produktivbetrieb plus einer
Übergangszeit. Bis dahin bleibt die Konstante samt Kommentar. Eine Notiz
dazu kommt in `docs/tests/browser-notifications-manual-test.md`.

### B.3 Tests (`imagey-web`, `notifications.test.ts`)

Vor dem ersten Aufruf von `window.notificationStore` wird die alte
Datenbank im Browser direkt angelegt. Dafür sorgt ein `page.evaluate` nach
`goto("/")`, bevor der Test irgendetwas über den Store aufruft. Weil
`openDb` die Migration lazy startet, ist das zuverlässig.

| # | Fall | Erwartet |
|---|---|---|
| 1 | Alte DB mit 2 Datensätzen, neue fehlt | `notificationStore.load(d1)` liefert den Datensatz; `loadForUser(u2)` liefert den zweiten; die alte DB existiert danach nicht mehr (`indexedDB.databases()` im Test) |
| 2 | Alte **und** neue DB mit unterschiedlichem Datensatz für dasselbe Gerät | der Datensatz der **neuen** DB bleibt erhalten (`add`, nicht `put`); die alte DB ist danach gelöscht |
| 3 | Keine alte DB | die alte DB wird **nicht** angelegt (der Abbruch greift); die neue funktioniert |
| 4 | Alte DB ohne Store `devices` (beschädigt) | Warnung, keine Ausnahme; die neue DB funktioniert |

Die Testdateien, die alle Datenbanken löschen, bleiben unverändert. Im
Service Worker gibt es keinen Test, er nutzt denselben Code. Die
Prod-Variante prüft E2E E0 (Smoke-Test) indirekt, weil dort der Service
Worker läuft.

### B.4 Doku

- `docs/tests/browser-notifications-manual-test.md`: DB-Name aktualisieren.
- ADR 0020: Erwähnt sie den DB-Namen, dort ebenfalls (`git grep`).

---

## C. `localStorage`-Schlüssel ohne `imagey.` (zurückgestellt, nicht Teil dieses Tickets)

### C.1 Warum es hierher gehört

Es ist dieselbe Kategorie wie B: Speicher-Namen im Browser. Wer B umbenennt,
aber C nicht, hat danach beide Schreibweisen nebeneinander. In F7 kommt
außerdem `imagey.pendingFederatedInvitation` dazu. Wird C umgesetzt, heißt
der Schlüssel dort gleich ohne Präfix.

### C.2 Risiko

`imagey.devices[{id}].key` und `.recovery-key` sind der **verschlüsselte
private Geräteschlüssel** und der Recovery-Key. Werden sie nicht korrekt
übernommen, ist das Gerät für diesen Nutzer **verloren**, und er muss es neu
registrieren und aktivieren. Deshalb gilt hier, strenger als bei B: erst
kopieren, prüfen, dann löschen.

### C.3 Umsetzung

- Zentrale Hilfsfunktion `src/utils/storageKeys.ts`, die **alle** Schlüssel
  erzeugt: `storageKeys.user`, `.email`, `.keepLoggedIn`,
  `.deviceId(userId)`, `.deviceKey(deviceId)`,
  `.deviceRecoveryKey(deviceId)`, `.notificationBannerDismissed`,
  `.pendingFederatedInvitation`. `DeviceRepository`, `NotificationBanner`
  usw. nutzen nur noch diese Funktion.
- `migrateLegacyLocalStorage()` läuft **synchron** in `main.tsx` als
  allererster Schritt, noch vor `capturePendingFederatedInvitation` (F7)
  und vor dem Render:
  1. Für jeden Schlüssel `k` in `localStorage`, der mit `imagey.` beginnt:
     `neu = k.slice("imagey.".length)`.
  2. Gibt es `neu` noch nicht: `setItem(neu, getItem(k))` und danach
     `getItem(neu) === getItem(k)` prüfen.
  3. **Nur wenn** `neu` jetzt existiert und den gleichen Wert hat (oder
     schon vorher existierte): `removeItem(k)`.
  4. Fehler (z. B. `QuotaExceededError`) werden protokolliert, und der alte
     Schlüssel bleibt stehen. Beim nächsten Start gibt es einen neuen
     Versuch.
- Der Service Worker nutzt `localStorage` nicht (er kommt nicht heran), also
  ist dort nichts zu tun.
- **Kollisionen** mit fremden Schlüsseln ohne Präfix auf derselben Origin
  gibt es nicht. Die App ist der einzige Code auf ihrer Origin, und Vite-
  oder Bibliotheks-Schlüssel haben eigene Präfixe. Bei der Umsetzung trotzdem
  einmal `Object.keys(localStorage)` in einer laufenden Dev-Instanz ansehen.

### C.4 Tests (`imagey-web`)

- `addInitScript` legt alte Schlüssel an (`imagey.user`,
  `imagey.deviceIds[u]`, `imagey.devices[d].key`, `.recovery-key`). Danach
  läuft der **Auto-Login** wie heute. Bestehende Fixture-Tests mit
  Recovery-Key genügen dafür, wenn sie einmal mit Alt-Schlüsseln laufen.
  Anschließend gibt es nur noch die neuen Schlüssel.
- Konflikt: Alt- und Neu-Schlüssel mit verschiedenen Werten → der neue Wert
  bleibt, der alte wird gelöscht.
- Alle bestehenden Tests, die `localStorage` direkt mit `imagey.…`
  befüllen, werden auf `storageKeys` bzw. die neuen Namen umgestellt. Die
  Stellen findet `git grep -n "imagey\." imagey-web/tests`.
- E2E: Es gibt keinen eigenen Test. E1 (zweites Gerät) und E0 (Auto-Login)
  laufen mit frischem Browser und damit gleich mit den neuen Schlüsseln.

---

## 4. Entscheidung (2026-10-08)

**C wird vorerst nicht umgesetzt.** Die `localStorage`-Schlüssel behalten das
Präfix `imagey.`. Abschnitt C bleibt als Vorlage für ein späteres Ticket.
Folge für F7: Der neue Schlüssel heißt wie geplant
`imagey.pendingFederatedInvitation`, passend zu den übrigen.

## 5. Abnahme gesamt

- `git grep -n "imagey/keyfile\|imagey-notifications"` findet nur noch die
  Legacy-Konstante aus B mit ihrem Kommentar.
- `mvn clean install` im Root, inklusive E2E, ist grün.
- Ein vorhandenes Browser-Profil aus der Entwicklung mit der alten DB
  behält nach dem Update seine Push-Einträge (Vorschau-Texte statt
  generischer Meldungen). Das wird einmal manuell geprüft und im PR notiert.
