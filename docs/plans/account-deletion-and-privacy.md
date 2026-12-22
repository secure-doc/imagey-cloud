# Plan: Kontolöschung und Datenschutzerklärung

Stand: 2026-12-19 · Branch: noch offen · Voraussetzung für das Play-Release
(Tickets A10/A11 in [android-twa.md](android-twa.md))

## 1. Ziel

- **Kontolöschung (A11)**: Ein Nutzer kann sein Konto in der App und im Web
  löschen. Nach einer Karenzzeit von 30 Tagen sind alle seine Daten vom Server
  entfernt. Gegenüber in Chats, Gruppen und geteilten Ordnern verlieren in
  dieser Zeit nichts, was sie retten können.
- **Datenschutzerklärung (A10)**: eine öffentliche Seite pro Marke, ohne Login
  erreichbar, mit den Fakten aus §8.
- Google Play verlangt zusätzlich eine Web-URL zur Kontolöschung (§6.4).

## 2. Entscheidungen (gegrillt am 2026-12-19)

| Thema | Entscheidung |
|---|---|
| Chats, die der Gelöschte besitzt (er hat eingeladen) | **Besitz geht an das Gegenüber über** (`adopt`, §5.3) |
| Seine Nachrichten in einem übernommenen Chat | **bleiben erhalten**, wie bei Messengern |
| Gruppen, die er erstellt hat | **das erste Mitglied, das übernimmt**, wird Besitzer |
| Dokumente und Ordner, die er geteilt hat | **Vorwarnung, dann weg**. Empfänger können während der Karenzzeit kopieren |
| Beiträge anderer in seinen geteilten Ordnern | Der Client des Beitragenden **hängt sie in dessen eigenen Root ein** |
| Chats mit einem Gast von einem anderen Server | **nach Vorwarnung löschen**. Keine neue Föderations-API |
| Zeitpunkt | **Karenzzeit 30 Tage**. Das Konto ist sofort gesperrt, danach wird gelöscht |
| Zeitsteuerung | **Sweep im Server**: `ScheduledExecutorService`, Index im BlobStore |
| Abbrechen | **explizit nach Login**. Ein Login allein bricht nicht ab |
| Bestätigung | **gerätegebundene Session + frische Challenge** nach Passwort-Entsperrung, danach eine **Info-Mail** (§5.1). Das Passwort prüft nur der Client |
| Verantwortlicher | Privatperson, für beide Marken |
| Hosting | IONOS in Deutschland, für Server und Speicher (S3, contract-owned Bucket in Frankfurt). Backups über Bucket-Versionierung (§7, ADR 0023) |
| nginx-Zugriffslogs | **7 Tage** |

Die Entscheidungen werden in **ADR 0024 „Kontolöschung mit Karenzzeit und
Übernahme“** festgehalten.

## 3. Lebenszyklus eines Kontos

```
ACTIVE ──(Löschauftrag: frische Challenge + gebundene Session)──▶ DELETION_SCHEDULED
   ▲                                                        │  deleteAfter = jetzt + 30 Tage
   └────────(Abbrechen nach Login)──────────────────────────┤
                                                            ▼  Sweep: deleteAfter ≤ jetzt
                                                         PURGING ──▶ (weg)
```

Was in `DELETION_SCHEDULED` gilt:

- **Eigentümer:** Er kann sich anmelden. Danach sieht er nur den Status mit
  „Löschung abbrechen“ und „Abmelden“. Alle anderen Endpunkte antworten
  ihm mit `423 Locked`.
- **Sessions und Push:** Bestehende Sessions werden beim Auftrag ungültig, und
  Push-Subscriptions werden sofort gelöscht.
- **Andere Nutzer:**
  - Sie können seine Chats, Gruppen und geteilten Ordner weiter **lesen**.
    Das ist nötig, damit sie übernehmen und kopieren können.
  - **Neue Nachrichten** in seine Chats und neue Beiträge in seine Ordner
    werden abgelehnt (`423`). Sonst würde in einem Chat, der gleich
    umzieht, weiter geschrieben.
  - Ein `adopt` ist erlaubt (§5.3).
- **E-Mail-Index:** Der Eintrag (ADR 0007) bleibt bis zum Purge bestehen. Er
  wird zum Anmelden und Abbrechen gebraucht und verhindert eine erneute
  Registrierung mit derselben Adresse in dieser Zeit.

## 4. Datenbestand eines Kontos (was der Purge entfernt)

Aus dem Blob-Layout (`imagey-server/src/test/resources/data`):

| Pfad | Inhalt | Behandlung |
|---|---|---|
| `{id}/account.json` | Kontodaten, künftig mit `deletion` (§5.1) | zuletzt löschen |
| `{id}/public-keys/` | öffentliche Hauptschlüssel | löschen |
| `{id}/devices/{deviceId}/` | Geräteinfo (verschlüsselt), Geräteschlüssel, Push-Subscription | löschen (Push schon beim Auftrag) |
| `{id}/contact-requests/` | ContactExchanges in **seinem** Baum | löschen |
| `{id}/documents/` | Root, Ordner, Dateien, Chats, Gruppen, Nachrichten, Schlüsseldateien | löschen, was nicht übernommen wurde |
| `index/email-hash/{hmac}` | Login-Lookup | **als letzter Schritt** löschen |
| Recovery-Key | je nach Ablage im Baum | löschen |

**Nicht** gelöscht wird, was im Baum **anderer** liegt: ihre Kopien der
ContactExchanges, Nachrichten, die er in ihren Chats geschrieben hat, und
Beiträge, die er in ihre Ordner gelegt hat. Das sind Daten der anderen. Ihre
Clients zeigen danach „Konto gelöscht“ an. Das gilt auch für Nachrichten, die
er als Gast auf anderen Servern geschrieben hat.

## 5. Server

### 5.1 Löschauftrag und Abbruch

- `POST /users/{userId}/deletion`
  - verlangt eine an ein **aktiviertes** Gerät gebundene Session (Claim `device`, ADR 0018),
    deren Challenge **höchstens 5 Minuten** alt ist. Dazu setzt
    `ChallengeResource.verifyChallenge` einen neuen Claim `authTime`, und
    `AuthenticationTokenRefreshFilter` übernimmt ihn unverändert. Ist er zu
    alt, antwortet der Server mit `401` und `WWW-Authenticate: reauthenticate`.
  - **Was das beweist und was nicht:** Der Server sieht nie etwas, das aus dem
    Passwort abgeleitet ist. Das Passwort entschlüsselt nur den lokal
    gespeicherten Geräteschlüssel (PBKDF2, `ENCRYPTION.md` §1.A). Die
    Challenge beweist nur, dass das Gerät den Geräteschlüssel besitzt, und das
    ist auf einem Gerät mit „angemeldet bleiben“ auch ohne Passwort möglich
    (Recovery-Key, `autoLogin`). Die Passwortabfrage ist deshalb eine Sperre
    **im Client** (§6.1).
    - Geschützt ist das Konto damit gegen einen gestohlenen Session-Cookie
      und gegen jemanden an einem entsperrten Gerät.
    - **Nicht** geschützt ist es gegen XSS oder ein kompromittiertes Gerät.
      Für diesen Fall gibt es die Info-Mail und die 30 Tage, in denen der
      echte Nutzer abbrechen kann.
  - Body: die E-Mail-Adresse. Der Server bildet daraus den HMAC und prüft, dass
    der Index-Eintrag auf `userId` zeigt. So kennt er den Index-Schlüssel für
    den Purge, ohne ihn aus anderen Daten erraten zu müssen.
  - schreibt `account.json.deletion = { requestedAt, deleteAfter, emailIndexKey }`
    (bedingter Schreibzugriff, ADR 0011)
  - legt den Index-Eintrag `index/pending-deletion/{deleteAfter}-{userId}` an.
    Der Zeitstempel steht vorn und kompakt (`yyyyMMddTHHmmssZ`), damit ein
    `list` die Einträge sortiert liefert.
  - schickt eine **Info-Mail** an die Adresse aus dem Body (nur flüchtig
    verwendet, nicht gespeichert): „Dein Konto wird am … gelöscht. Warst du
    das nicht, melde dich an und brich die Löschung ab.“ Weil der Server
    danach nur noch den HMAC kennt, ist das die einzige Mail des Vorgangs.
  - löscht Push-Subscriptions, macht alle Sessions ungültig und schickt einen
    Push `account-deletion` an alle Kontakte, die in seinen ContactExchanges
    stehen.
  - Antwort: `202` mit `deleteAfter`.
- `DELETE /users/{userId}/deletion`: Abbruch. Dafür reicht eine normale Session
  nach dem Login (Login ist in `DELETION_SCHEDULED` erlaubt). Der Aufruf
  entfernt `deletion` und den Index-Eintrag.
- `GET /users/{userId}/status` → `{ state, deleteAfter? }`
  - öffentlich für alle angemeldeten Nutzer. Die Clients der Gegenüber prüfen
    damit die Besitzer von Chats, Gruppen und geteilten Ordnern.
  - Der Server kennt den Zustand ohnehin, ein neues Metadatum entsteht nicht.
  - Er kann Gruppenmitglieder nicht aufzählen (Aussteller in Schlüsseldateien
    sind gehasht, ADR 0009). Mitglieder fragen deshalb selbst nach, wenn sie
    die Gruppe öffnen.
- `RolesFilter`: Für `DELETION_SCHEDULED` gelten die Sperren aus §3.

### 5.2 Sweep (Zeitsteuerung)

- `AccountPurgeScheduler` (`@ApplicationScoped`) startet in
  `@Observes @Initialized(ApplicationScoped.class)` (Muster:
  `FederationSettings.onStartup`) einen `ScheduledExecutorService` mit einem
  Thread. Erster Lauf direkt beim Start, danach stündlich
  (`account.deletion.sweep-interval`, Standard `PT1H`). Beim `@Destroyed`
  wird er heruntergefahren.
- Ein Lauf listet `index/pending-deletion/` und bearbeitet die Einträge in
  Reihenfolge, bis einer mit `deleteAfter > now` kommt.
- **Purge pro Konto, idempotent und fortsetzbar:**
  1. Zustand auf `PURGING` setzen (bedingter Schreibzugriff). Das ist
     gleichzeitig ein Lease, falls später mehrere Instanzen laufen.
  2. Alle Blobs unter `{id}/` löschen, außer `account.json`. Übernommene
     Dokumente liegen dort nicht mehr (§5.3).
  3. `index/email-hash/{emailIndexKey}` löschen.
  4. `account.json` löschen.
  5. Den `pending-deletion`-Eintrag löschen.

  Bricht ein Lauf ab, findet der nächste Sweep den Eintrag noch vor und
  macht weiter. Jeder Schritt ist wiederholbar.
- Die Uhr kommt als injizierbare `java.time.Clock`, die Karenzzeit aus
  `account.deletion.grace-period` (Standard `P30D`). Tests und E2E setzen
  sie kurz (z. B. `PT5S`).
- Ein Fehler bei einem Konto wird geloggt und blockiert die anderen nicht.

### 5.3 Übernahme (`adopt`)

`POST /users/{callerId}/documents/{documentId}/adoption` mit `{ "from": "<ownerId>" }`

- Erlaubt, wenn
  - `from` in `DELETION_SCHEDULED` ist,
  - das Dokument ein 1:1-Chat oder eine Gruppe von `from` ist und
  - der Aufrufer dort `member` ist (reguläre Schlüsseldatei oder Kontakt,
    ADR 0015).
- **Der Server verschiebt die Chiffretexte**: `metadata.enc`, `keys/`
  und `messages/` von `{from}/documents/{documentId}/` nach
  `{callerId}/documents/{documentId}/`. Neu verschlüsselt wird nichts.
  Absender und Zeitstempel der Nachrichten bleiben so, wie der Server sie
  gestempelt hat.
- In `{from}/documents/{documentId}/` bleibt bis zum Purge ein Verweis
  `moved-to.json` mit `{ owner: callerId }`. Ein zweites `adopt` derselben
  Gruppe bekommt `409` mit dem neuen Besitzer. Ein Lesezugriff bekommt
  `410 Gone` mit `Location`. Andere Mitglieder biegen dann ihren Eintrag um.
- Nach der Übernahme schreibt der Client des neuen Besitzers den
  verschlüsselten Inhalt neu (`owner` in der Gruppen-Metadata, eigener Eintrag
  im „chats“-Dokument). Den alten Besitzer aus `members` entfernt er
  bei Gruppen.
- Gruppen: Die vorhandenen Schlüsseldateien (`{issuer: M, sharedKey:
  wrap(groupKey, chatKey(A,M))}`) ziehen unverändert mit. Jedes Mitglied `M`
  kann sie weiter öffnen, solange es den Chat-Schlüssel zu A noch hat. Den hat
  es, weil es den 1:1-Chat mit A ebenfalls übernimmt oder dessen Eintrag in
  seinem eigenen „chats“-Dokument schon besitzt. **Neue** Mitglieder kann der
  neue Besitzer nur über seine eigenen 1:1-Chats einladen.
- **Schlüsseldateien bleiben gültig** (geprüft in `KeyFileCrypto`):
  - Der Dateiname ist `HMAC(K_name, documentId ‖ kid)`, der Witness
    `HMAC(K_witness, salt ‖ issuer ‖ kid)`. Beide Schlüssel kommen aus dem
    einen `document.mapping.secret` des Servers.
  - Weder Besitzer noch Pfad fließen ein. Ein Verschieben innerhalb des
    Servers lässt alle direkten Grants (`witness(M, M)`) gültig, und `adopt`
    ist ein reiner Server-Vorgang ohne Neuverschlüsselung.
  - Der neue Besitzer braucht keine eigene Schlüsseldatei. Besitzer ist das
    Konto im Pfad, und den Chat- bzw. Gruppenschlüssel hat sein Client schon
    in seinem „chats“-Dokument.
  - Die alten Selbst-Einträge von A (`issuer = A`, gewrappt mit dem Schlüssel
    seines „chats“-Dokuments) ziehen als unbrauchbarer Chiffretext mit. Ohne
    das Secret verraten sie nichts. Ohne `kid` findet der Server sie nicht
    gezielt, deshalb bleiben sie liegen.
  - Rollen-Caches (`RolesFilter`, `BoundedLruCache`) sind nach Pfad
    geschlüsselt. Der neue Pfad bekommt neue Einträge, der alte antwortet
    `410`.
- Föderation: Chats mit einem **Gast** von einem anderen Server können nicht
  übernommen werden, weil der Gast hier keinen Baum hat. Sie werden mit dem
  Konto gelöscht. Der Gast sieht die Ankündigung (§6.2).

## 6. Frontend (zuerst, wie in AGENTS.md vorgeschrieben)

### 6.1 Konto löschen (Einstellungen)

- Ein Dialog erklärt in Klartext, was passiert:
  - 30 Tage Karenzzeit, in denen ein Abbruch möglich ist,
  - Chats gehen an die Gegenüber über, deine Nachrichten bleiben dort,
  - Geteiltes verschwindet nach 30 Tagen.
- Eingaben: Passwort und eine Checkbox „Ich habe verstanden“.
- Mit dem Passwort entsperrt der Client den Geräteschlüssel **neu aus dem
  passwortverschlüsselten Blob** (`deviceService.unlockLocalDeviceKey`), nie
  über den Recovery-Key. Ein falsches Passwort scheitert hier, lokal.
- Mit diesem Schlüssel beantwortet er eine frische Challenge
  (`answerChallenge` mit `rebind=true`, damit eine vertraute Session vertraut
  bleibt). Der Recovery-Key wird dabei **nicht** rotiert.
- Danach ruft er `POST …/deletion` auf.
- Danach geht es zum Statusbildschirm (§6.3).

### 6.2 Gegenüber: Ankündigung, Übernahme, Kopie

Auslöser: der Push `account-deletion` (für Kontakte) oder `GET …/status` beim
Laden der Chatliste bzw. beim Öffnen einer Gruppe oder eines geteilten Ordners.
Der Status wird pro Sitzung zwischengespeichert.

- **1:1-Chat oder Gruppe von A:** Ein Banner zeigt „A löscht das Konto am …“.
  Der Client führt `adopt` **automatisch** aus, sobald er den Status sieht.
  Der Nutzer muss nichts entscheiden. Bei `409` oder `410` biegt der Client
  den Eintrag auf den neuen Besitzer um.
- **Chat mit A, in dem B Besitzer ist:** Nur ein Banner ist nötig. Nach dem
  Purge zeigt der Chat „Konto gelöscht“, und Senden ist deaktiviert.
- **Von A geteilte Dokumente und Ordner:** Ein Banner mit „In meine Dateien
  kopieren“. Der Client lädt den Inhalt, entschlüsselt ihn und legt ihn mit
  neuen Schlüsseln im eigenen Root ab. Das sind die bestehenden Upload-Pfade,
  ohne neue Server-API.
- **Eigene Beiträge in einem geteilten Ordner von A:** Der Client hängt sie
  **automatisch** in einen Ordner „Aus <Ordnername>“ im eigenen Root ein.
  Das muss in der Karenzzeit passieren, solange der Ordner von A sie noch
  auflistet.
- **Föderierter Gast in einem Chat von A:** Banner „Dieser Chat wird am …
  gelöscht“.
- Nach dem Purge liefern Ladefehler (`404`) für Dokumente von A „nicht
  mehr verfügbar“ statt einer Fehlermeldung.

### 6.3 Gesperrtes Konto

- Ein Login in `DELETION_SCHEDULED` führt auf einen eigenen Bildschirm:
  „Dein Konto wird am … gelöscht“ mit „Löschung abbrechen“ und „Abmelden“.
- Nach dem Abbruch ist das Konto wieder normal nutzbar. Push muss neu
  eingerichtet werden, weil die Subscriptions gelöscht wurden. Das erledigt
  `PushSubscriptionService.reconcile()`.

### 6.4 Öffentliche Seiten (ohne Login)

- `/privacy`: Datenschutzerklärung, Text pro Marke (`getAppName()`).
- `/imprint`: Impressum.
- `/delete-account`: für Google Play. Die Seite erklärt die Löschung und die
  Karenzzeit, mit einem Link „Anmelden und Konto löschen“, der über den
  Login zu §6.1 führt. Wer sein Passwort nicht mehr kennt, kann das Konto
  ohnehin nicht entschlüsseln. Für diesen Fall nennt die Seite die
  Kontakt-Adresse für einen manuellen Löschantrag.
- Links auf diese Seiten im Login und in den Einstellungen. Der `FrontendFilter`
  liefert für diese Routen bereits `index.html` aus.

## 7. Speicher und Backups bei IONOS

Festgelegt in **[ADR 0023](../adr/0023-s3-bucket-configuration.md)**:

- contract-owned Bucket in Frankfurt (`eu-central-4`)
- Versionierung an
- **kein** Object Lock
- **eine** Lifecycle-Regel aus `ops/s3/lifecycle.json`: alte Versionen werden
  nach 30 Tagen gelöscht, abgelaufene Löschmarkierungen entfernt
- ein eigener technischer Benutzer für den Server. `ops/s3/bucket-policy.json`
  verweigert ihm `DeleteObjectVersion` und das Ändern von Lifecycle,
  Versionierung und Policy.
- Der S3-Client schickt Prüfsummen nur noch, wenn eine Operation sie verlangt
  (`BlobStoreProducer.withS3CompatibleChecksums`). Sonst lehnt IONOS Uploads
  mit `InvalidTrailer` ab.

Gelöschte Daten sind damit etwa 31 Tage nach dem `DELETE` weg, ein Konto also
**etwa 61 Tage nach dem Löschauftrag**.

Ticket D9 richtet den Bucket nach ADR 0023 §8 ein. Vorher muss
`BlobStoreContractTest` gegen einen Test-Bucket bei IONOS laufen, weil IONOS
bedingte Schreibzugriffe nicht dokumentiert.

## 8. Inhalt der Datenschutzerklärung (A10)

Aus dem Code abgeleitet. Die mit ⚠ markierten Angaben müssen noch geliefert
werden (§11).

- **Verantwortlicher**: Privatperson, Name und ladungsfähige Anschrift ⚠,
  Kontakt-E-Mail ⚠. Gilt für Imagey und Secure Doc.
- **Ende-zu-Ende-Verschlüsselung**: Dateien, Ordner- und Dateinamen,
  Nachrichteninhalte, Geräteinformationen (ADR 0017), Kontaktinformationen
  (ADR 0016) und Profilnamen sind für den Betreiber nicht lesbar.
- **Was der Server im Klartext verarbeitet**:
  - pseudonyme User-ID (ADR 0005)
  - HMAC der E-Mail-Adresse (ADR 0007)
  - öffentliche Schlüssel
  - Kontaktbeziehungen: wer wen eingeladen hat, und der Status
  - Absender-ID und Zeitstempel jeder Nachricht (ADR 0021)
  - Größe und Anzahl der verschlüsselten Objekte
  - Push-Endpunkte pro Gerät (ADR 0020)
  - die E-Mail-Adresse **vorübergehend** beim Versand von Registrierungs-
    und Login-Mails
  - IP-Adressen (nginx-Logs, Föderations-Rate-Limit)
- **Zwecke und Rechtsgrundlagen**:
  - Bereitstellung des Dienstes (Art. 6 Abs. 1 lit. b DSGVO)
  - Sicherheit und Missbrauchsabwehr über Logs (Art. 6 Abs. 1 lit. f)
- **Empfänger und Auftragsverarbeiter**:
  - IONOS SE als Hoster von Server und Speicher (Deutschland)
  - SMTP-Anbieter ⚠
  - Push-Dienste (Google FCM, Mozilla, Apple, Microsoft WNS): erhalten den
    Endpunkt und einen verschlüsselten Payload ohne Inhalt
  - föderierte Server: erhalten bei Kontakten über Servergrenzen die User-ID,
    öffentliche Schlüssel und Gast-Assertions (ADR 0013)
  - Google Play bei Installation der App
- **Cookies**: nur das technisch notwendige Session-Cookie, kein Tracking. Ein
  Cookie-Banner ist also nicht nötig.
- **Speicherdauer**:
  - Kontodaten bis zur Löschung, danach 30 Tage Karenzzeit und weitere rund
    31 Tage als verschlüsselte alte Versionen bei IONOS, also
    insgesamt etwa 61 Tage (§7, ADR 0023). Überschriebene Daten werden
    ebenfalls 30 Tage als alte Versionen aufbewahrt.
  - nginx-Logs 7 Tage
  - Nachrichten, die jemand an andere geschickt hat, bleiben bei diesen auch
    nach der Löschung seines Kontos
- **Rechte**: Auskunft, Berichtigung, Löschung (mit Verweis auf §6.1 und
  `/delete-account`), Einschränkung, Datenübertragbarkeit, Widerspruch,
  Beschwerde bei einer Aufsichtsbehörde.
- Ich (Claude) bin kein Jurist. Der fertige Text sollte vor dem Release
  rechtlich geprüft werden, auch die Frage, ob ein Impressum nach § 5 DDG
  nötig ist.

**Betrieb (Ticket D10)**: `logrotate` für die nginx-Logs auf 7 Tage stellen.

## 9. Tests

- **Pact (imagey-web)**, eine Partei und ein Gerät:
  - Löschauftrag (`202`), ungebundene Session (`403`), Challenge älter als
    5 Minuten (`401`)
  - ein falsches Passwort scheitert im Client: Playwright-Test ohne Pact-Interaktion
  - Abbruch
  - `GET status` in beiden Zuständen
  - die gesperrten Endpunkte (`423`) aus Sicht des Eigentümers
  - `adopt` aus Sicht des Aufrufers inklusive `409`/`410`
- **ContractTest (imagey-server)**: die Provider-States dazu.
- **Unit-Tests (Server)**:
  - Sweep mit fester `Clock`: fällig und nicht fällig, Abbruch mitten im
    Purge und Fortsetzung
  - Index-Sortierung
  - `adopt` verschiebt alle Blobs und hinterlässt `moved-to.json`
- **E2E (imagey-e2e)**, mehrere Nutzer, nach der Regel aus AGENTS.md:
  - A löscht, B öffnet die App → B besitzt den Chat und sieht die Nachrichten
    von A.
  - Gruppe von A mit B und C: B übernimmt, C wird umgeleitet, beide lesen
    weiter.
  - B hat in den geteilten Ordner von A beigetragen → nach der Übernahme liegt
    der Beitrag in „Aus <Ordner>“ bei B.
  - C kopiert ein von A geteiltes Dokument → nach dem Purge ist die Kopie
    noch lesbar.
  - A meldet sich in der Karenzzeit an und bricht ab → alles wie vorher.
  - Purge mit `account.deletion.grace-period=PT5S` → Login von A schlägt fehl,
    und eine Registrierung mit derselben E-Mail ist wieder möglich.
- Ein Coverage-Gate gilt für beide Suites (AGENTS.md). Dateien, die nur mehrere
  Nutzer abdecken können (Übernahme, Kopie), kommen gegebenenfalls auf
  `contractExcluded` und werden durch E2E abgedeckt.

## 10. Tickets

| # | Ticket | Hängt ab von | Stand |
|---|---|---|---|
| D0 | ADR 0024 schreiben | – | erledigt |
| D1 | Server: `deletion`-Zustand, Claim `authTime`, `POST`/`DELETE …/deletion` mit Info-Mail, `GET …/status`, Sperren im `RolesFilter`, Push `account-deletion` | D0 | erledigt (Abweichung: Sessions werden nicht ungültig, sondern per `423` gesperrt; Anmeldung braucht GET auf `public-keys`/`devices`, das bleibt offen) |
| D2 | Server: `AccountPurgeScheduler` + Purge + Index | D1 | erledigt |
| D3 | Server: `adopt` + `moved-to.json` + `410`/`409` | D0 | erledigt (Abweichung: `Account-Deletion`-Header auf Lesezugriffen, `AccountDeletionNoticeFilter`; kein Polling von `status`) |
| D4 | Frontend: Dialog „Konto löschen“ + Bildschirm für das gesperrte Konto | D1 | erledigt (Dialog, Sperrbildschirm, Pact) |
| D5 | Frontend: Banner, automatische Übernahme, Umbiegen bei `409`/`410` | D3 | erledigt (Übernahme per `AccountDeletionWatcher`/`AdoptionService`; E2E-Abdeckung folgt in D7) |
| D6 | Frontend: geteilte Inhalte kopieren, eigene Beiträge einhängen, „nicht mehr verfügbar“ | D1 | erledigt für geteilte Ordner (Kopie in „Mit mir geteilt“, Beiträge automatisch nach „Aus {Ordner}“ im Root); einzeln im Chat geteilte Dokumente (Button unter dem Dokument, `KeepSharedDocument`); Gast-Banner offen; E2E in D7 |
| D7 | E2E-Szenarien aus §9 | D2–D6 | erledigt: `e8-account-deletion.e2e.ts` (1:1-Übernahme, Abbruch in der Karenzzeit, Gruppe mit Übernahme/409, Ordnerkopie, Beitrag einhängen, Kopie eines einzeln geteilten Bildes, erneute Registrierung nach Purge; Server A löscht nach 45 s) |
| D8 | Öffentliche Seiten `/privacy`, `/imprint`, `/delete-account` + Texte pro Marke; Impressum ausgearbeitet als D8a in [imprint.md](imprint.md) | Angaben aus §11 | offen |
| D9 | IONOS-Bucket nach ADR 0023 §8 einrichten: Versionierung, `ops/s3/lifecycle.json`, technischer Benutzer + `ops/s3/bucket-policy.json`; vorher `BlobStoreContractTest` gegen einen Test-Bucket bei IONOS | – | offen |
| D10 | nginx-`logrotate` auf 7 Tage | – | offen |

Laut AGENTS.md kommen in jeder Paarung die Frontend-Teile mit Pact zuerst
(D4 vor D1, D5 vor D3), danach der Server.

D8 bis D10 hängen nicht am Löschcode und können sofort starten.

## 11. Offene Punkte

Geklärt am 2026-12-19:

- **Passwortnachweis**: Der Server kann das Passwort nicht prüfen. Gewählt
  wurde: frische Challenge (höchstens 5 Minuten) plus gebundene Session, dazu
  die Info-Mail (§5.1, §6.1).
- **Verschieben von Schlüsseldateien**: Das ist unkritisch, weil Name und
  Witness weder vom Besitzer noch vom Pfad abhängen (§5.3).

Noch offen:

1. **Für die Datenschutzerklärung**: Name und Anschrift, Kontakt-E-Mail,
   SMTP-Anbieter. Der Hoster ist IONOS.
2. **Rechtliche Prüfung** von Datenschutzerklärung und Impressum.
