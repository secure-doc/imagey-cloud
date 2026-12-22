# Plan: Echtes E2E-Test-Setup (Ticket F-0)

Stand: 2026-10-06 · **umgesetzt** (siehe §10) · Voraussetzung für Federation (`docs/plans/federation.md`)

## 1. Ziel

Die Frontend-Tests werden in zwei Suiten aufgeteilt:

| Suite | Umfang | Backend | Läuft in |
|---|---|---|---|
| **Contract** (heute `tests/integration`) | ein User, ein Gerät | Pact-Mock-Server, `page.route` | `imagey-web`, Phase `test`, liefert Pact-Datei und Coverage-Gate |
| **E2E** (neu) | mehrere User oder mehrere Geräte | echtes Backend im Docker-Container + Greenmail | neues Modul `imagey-e2e`, Phase `integration-test` |

Warum: Heute simuliert jeder Test die Gegenseite (anderer User, anderes Gerät)
über vorgefertigte Krypto-Fixtures, z. B. `KNOWN_CHAT_KEY`, vorab verschlüsselte
Chats und Key-Envelopes in `setup.ts` (3500 Zeilen). Ob zwei echte Clients
einander verstehen (ECDH-Chat-Key, Key-Wrapping, Access-Path über zwei Hops,
Geräteaktivierung), prüft kein Test. Pact sichert die Form der Requests, nicht
das Zusammenspiel. Für Federation (zwei Server, zwei Origins) ist das
unverzichtbar.

## 2. Abgrenzungsregel

> Ein Test gehört in die **E2E-Suite**, wenn seine Aussage lautet: „Was
> Client X mit seinen Schlüsseln erzeugt, kann Client Y lesen bzw.
> verarbeiten“, wobei X ≠ Y ein anderer User oder ein anderes Gerät ist.
> Alles andere bleibt in der **Contract-Suite**. Einzige Ausnahme ist der
> Smoke-Test E0 (§4, §9).

Folgerungen:

- **Fehlerpfade** (`errors.test.ts`, 4xx, 412-Retries, `page.route`) bleiben
  immer Contract. Einen Server-Fehler kann man im echten Backend nicht gezielt
  auslösen.
- **Web Push** (`notifications.test.ts`) bleibt Contract. Ohne echten
  Push-Dienst ist keine Zustellung möglich.
- **Ein einzelner Schritt** eines Handshakes aus Sicht einer Seite bleibt als
  Contract-Test erhalten, z. B. „Einlader bestätigt ein ACCEPTED-Exchange“. Er
  liefert die Pact-Interaktionen für `ContractTest` und Branch-Coverage. Neu
  in E2E kommt die **Geschichte** über beide Seiten.
- Die E2E-Suite ist **Blackbox**: nur UI und Greenmail, kein `window.*Service`,
  kein Zugriff auf den Server-Speicher.

## 3. Zuordnung der bestehenden Tests

Heute nutzt kein Test mehrere Browser-Kontexte, alle sind technisch Ein-Client-Tests.
Die folgenden Tests simulieren aber eine Gegenseite und bekommen ein E2E-Szenario
(§4).

| Datei / Test | Simulierte Gegenseite | E2E-Szenario | Contract-Test danach |
|---|---|---|---|
| `authentication`: „new user registers via invite link and accepts the invitation“ | Einlader | E2 | bleibt (Schritt Eingeladener) |
| `unlock`: „mary unlocks new device…“, „…activates newly registered device after unlocking“, „mary logs into new device“ | zweites Gerät | E1 | bleibt |
| `invitations`/`chats`: „accept/decline open invitations“, „pick up an accepted invitation (inviter side)“ | Gegenüber | E2, E3 | bleibt, wird auf eine Seite reduziert |
| `contacts`: „send contact request“ | Empfänger | E3 | bleibt |
| `chat`: „view chat owned by another user (synced chat key)“, „send a message in a chat owned by another user“, „write and read messages right after accepting, before the inviter created the chat“, „opening a chat that the inviter has created removes the pending chat key“ | Chat-Partner | E4 | prüfen: Fixtures mit `KNOWN_CHAT_KEY` durch zur Laufzeit erzeugte ersetzen oder Test streichen |
| `chat`: „view shared document from another user“; `image`/`media`/`document`: „…shared by a contact…“, „…in a 1:1 chat…“ | Teilender | E5 | bleibt (Darstellung, Download, Mobile-Share) |
| `groups`: „join a group from an invitation in a 1:1 chat“, „send/receive messages, view a shared image and the sender's name in a group“ | Gruppenmitglieder | E6 | bleibt |
| alle übrigen (Upload, Ordner, Profil, Navigation, Devices umbenennen, Settings, Manifest, Fehlerpfade, Push) | – | – | unverändert |

Contract-Tests werden in diesem Ticket **nicht gelöscht**. Das Coverage-Gate
(Branch ≈ 89 %) hängt allein an der Contract-Suite, weil der gebaute Bundle im
Container nicht instrumentiert ist. Streichen oder Verschlanken einzelner Tests
ist ein Folge-Ticket (§8), Test für Test, mit Blick auf Coverage und
Pact-Interaktionen.

## 4. E2E-Szenarien (erster Satz)

E2E-Tests sind langsam. Deshalb wenige, lange Geschichten statt vieler kleiner
Tests. Jeder Test registriert **frische** User mit zufälligen Adressen
(`alice-<uuid>@e2e.test`). Damit sind die Tests unabhängig voneinander und
parallel lauffähig, ohne Seed-Daten.

| # | Szenario | Akteure |
|---|---|---|
| E0 | **Smoke-Test (Ausnahme von §2):** Neuer User registriert sich über den Greenmail-Link und wählt „keep me logged in“. Er lädt ein Bild hoch und lädt die Seite neu. Ohne „keep me logged in“ endet die Sitzung mit der Seite, er meldet sich per Login-Mail an und wählt dabei „keep me logged in“. Beim nächsten Reload ist er automatisch angemeldet und sieht das Bild. Deckt `FrontendFilter`, Service Worker, Manifest und Cookie-Attribute gegen den echten Server ab. | 1 User, 1 Gerät |
| E1 | **Zweites Gerät:** Alice registriert sich auf Gerät 1 und lädt ein Bild hoch. Auf Gerät 2 meldet sie sich per Mail-Link an. Gerät 1 aktiviert Gerät 2. Gerät 2 entsperrt sich und sieht das Bild. Danach Umbenennen von Gerät 2 auf Gerät 1 (gebundene Session, ADR 0018). | 1 User, 2 Kontexte |
| E2 | **Einladung neuer User:** Alice lädt `bob@…` ein. Bob öffnet den Einladungslink aus Greenmail, registriert sich und nimmt an. Alice bestätigt. Beide sehen einander mit Anzeigenamen (ADR 0016). | 2 User |
| E3 | **Kontaktanfrage zwischen registrierten Usern:** Bob lehnt die erste Anfrage ab, Alice kann nicht erneut senden. Bob lädt Alice ein, Alice nimmt an. | 2 User |
| E4 | **Chat:** Bob schreibt direkt nach dem Annehmen, bevor Alice den Chat angelegt hat (ADR 0015 §4). Alice antwortet. Beide sehen beide Nachrichten mit Zeitstempel, auch nach Reload. | 2 User |
| E5 | **Bild im Chat teilen:** Alice teilt ein Bild im Chat (der Teilen-Dialog listet nur Dokumente der obersten Ebene). Bob öffnet die Detailansicht und lädt das Original herunter. Byte-Vergleich mit der hochgeladenen Datei. | 2 User |
| E6 | **Gruppe:** Alice erstellt eine Gruppe und lädt Bob und Carol über die 1:1-Chats ein. Beide treten bei. Carol teilt ein Bild, Bob sieht es mit Carols Namen. | 3 User |

Polling statt Push: Die Gegenseite sieht neue Daten erst beim nächsten Poll
oder Reload. Asserts warten mit `expect.poll`/`toBeVisible({ timeout })`, nie
mit festen Sleeps.

## 5. Aufbau

### 5.1 Neues Maven-Modul `imagey-e2e`

```
pom.xml                  <module>imagey-web</module>
                         <module>imagey-server</module>
                         <module>imagey-e2e</module>     ← neu, zuletzt
imagey-e2e/
  pom.xml
  package.json           @playwright/test, typescript, eslint, prettier (kein Pact)
  playwright.config.ts
  docker-compose.yml     server + greenmail, eigener Projektname
  Dockerfile             nur Runtime-Stage, kopiert das gebaute Bundle
  scripts/run-e2e.mjs    up → test → logs bei Fehler → down
  tests/
    support/             mailbox.ts, users.ts (registerUser, loginOnNewDevice,
                         activateDevice, invite, acceptInvitation), images
    e2-invitation.e2e.ts …
```

Warum ein eigenes Modul und nicht `imagey-web/tests/e2e`:

- Die E2E-Suite braucht das fertige Backend. In der Reactor-Reihenfolge kommt
  `imagey-server` aber nach `imagey-web`.
- Getrennte Playwright-Konfiguration (kein Vite-Dev-Server, kein Pact, keine
  Coverage-Fixture).
- Sie lässt sich gezielt bauen und überspringen: `mvn verify -pl imagey-e2e`,
  `-DskipE2E`.

### 5.2 Backend-Image

- `imagey-server`: `meecrowave:bundle` wird an die Phase `package` gebunden.
  Heute läuft es nur in CI auf `main`. Damit liegt das Zip bei jedem Build in
  `imagey-server/target/`. Den CI-Schritt „Bundle“ kann man dann vereinfachen.
- `imagey-e2e/Dockerfile` entspricht Stage 3 des bestehenden `Dockerfile`, aber
  - kopiert das Zip aus dem Build-Kontext statt es neu zu bauen (kein zweiter
    Maven-Build im Container, schnell),
  - kopiert **keine** Testdaten (`src/test/resources/data`), startet also mit
    leerem `root.path`,
  - installiert `curl` für den Healthcheck.
- Das Root-`Dockerfile` für `docker compose up` (manuelles Testen) bleibt
  unverändert.

### 5.3 `docker-compose.yml` (E2E)

- Projektname `imagey-e2e`, damit es nicht mit der Dev-Compose kollidiert.
- `server`: Secrets sind Wegwerfwerte. Ohne VAPID-Keys ist Push aus. `root.path`
  liegt auf `tmpfs`, jeder Lauf startet also leer.
- `greenmail`: wie in der Dev-Compose.
- **Ports:** `run-e2e.mjs` wählt einen freien Host-Port für den Server vorab
  (`E2E_SERVER_PORT`, bei Bindefehlern bis zu 3 Versuche) und setzt ihn auch als
  `secure-doc.urls`, weil der Server nur gelistete Origins akzeptiert (sonst
  400). Greenmail bekommt einen dynamischen Port (`docker compose port`). So
  laufen ein lokaler Dev-Stack auf 8080 und E2E nebeneinander.
  - Die Mail-Links zeigen auf die Origin der Anfrage und funktionieren daher
    direkt.
  - `localhost` ist ein Secure Context, WebCrypto und Service Worker laufen
    also.
- Healthcheck `curl -f http://localhost:8080/manifest.json`, `up --wait`.

### 5.4 `scripts/run-e2e.mjs`

Ein einziger Einstiegspunkt für lokal und CI. Eine Maven-Execution reicht,
das Aufräumen ist über `try/finally` garantiert:

1. Prüfen, ob `docker` verfügbar ist. Wenn nicht: klare Fehlermeldung mit
   Hinweis auf `-DskipE2E`. Kein stilles Überspringen.
2. `docker compose -p imagey-e2e up -d --build --wait`
3. Ports ermitteln, `E2E_BASE_URL` und `E2E_MAIL_URL` setzen
4. `npx playwright test`, Argumente werden durchgereicht (`--grep`, `--ui`)
5. Bei Fehlschlag: `docker compose logs server` nach `target/e2e-server.log`
6. `finally`: `docker compose down -v`. Mit `E2E_KEEP=1` bleibt der Stack zum
   Debuggen stehen.

Lokal: `npm run e2e` im Modul, oder `mvn verify -pl imagey-e2e -am`.

### 5.5 Test-Hilfen (`tests/support`)

- `mailbox.ts`: pollt `GET {mail}/api/user/{email}/messages/INBOX`, extrahiert
  den Aktionslink (Login, Registrierung, Einladung) und gibt die URL zurück.
- `users.ts`: Bausteine, die nur über die UI arbeiten.
  - `registerUser(browser, name)` → `{ context, page, email }`. Neuer
    `BrowserContext` = neues Gerät, eigene IndexedDB und eigene Cookies.
  - `newDevice(browser, user)`, `activateDevice(from, to)`,
    `inviteContact(a, b)`, `acceptInvitation(…)`, `openChat(a, b)`.
- `timezoneId`/`locale` wie in der Contract-Suite.
- Traces bei Fehlschlag (`retain-on-failure`), keine Retries. Ein flakiger
  E2E-Test ist ein Bug, kein Rauschen.

### 5.6 Maven-Integration (`imagey-e2e/pom.xml`)

- `frontend-maven-plugin`: `install-node-and-npm`, `npm ci`, `npm run lint`,
  `npx playwright install chromium` (generate-test-resources), dann
  `node scripts/run-e2e.mjs` in Phase `integration-test`.
- Alles hängt an `<skip>${skipE2E}</skip>`. `skipE2E` ist per Default
  `${skipTests}`.
- Abhängigkeit auf `imagey-server` (`<type>pom</type>` oder die
  Reihenfolge im Reactor), damit `-am` das Bundle baut.

### 5.7 CI (`.github/workflows/build.yaml`)

E2E läuft als **eigener Job `e2e` parallel zum Job `build`**, und nur bei
Pull Requests und auf `main`, nicht bei Pushes auf Feature-Branches.

```yaml
  build:
    # unverändert, aber ohne E2E-Phase
    - run: mvn -B clean install -DskipE2E

  e2e:
    runs-on: ubuntu-latest
    if: github.event_name == 'pull_request' || github.ref == 'refs/heads/main'
    steps:
    - uses: actions/checkout@v4
    - uses: actions/setup-java@v4   # wie in build, mit Maven-Cache
    - name: E2E tests
      # baut imagey-web und imagey-server ohne deren Tests, dann nur die E2E-Phase
      run: mvn -B clean verify -pl imagey-e2e -am -DskipTests -DskipE2E=false
    - uses: actions/upload-artifact@v4
      if: failure()
      with:
        name: e2e-report
        path: |
          imagey-e2e/playwright-report
          imagey-e2e/target/e2e-server.log

  deploy:
    needs: [build, e2e]   # main wird nur deployt, wenn auch E2E grün ist
```

- **Kein Artefakt-Austausch zwischen den Jobs.** `e2e` baut Frontend und Bundle
  selbst ohne Tests. So startet er sofort, statt auf `build` zu warten. Das
  kostet etwa 2–3 min doppeltes Kompilieren, aber keine Wartezeit.
- Ein explizites `-DskipE2E=false` überschreibt den Default
  `skipE2E = ${skipTests}`. Damit laufen nur die E2E-Tests, nicht die
  Contract- und Server-Tests.
- **Trigger:** Der Workflow läuft weiterhin bei `push` auf alle Branches und
  bei `pull_request` auf `main`. Bei einem Push auf einen Branch ohne PR wird
  der Job `e2e` übersprungen. Bei einem Branch mit offenem PR läuft er nur im
  PR-Run, nicht doppelt.
- **Deploy:** Er hängt zusätzlich an `e2e` und läuft also nur, wenn beide Jobs
  grün sind.
- **Zu prüfen:** `imagey-server` muss mit `-DskipTests` bauen, obwohl der
  Test-JAR von `imagey-web` dann keine Pact-Datei enthält
  (`unpack-dependencies`, siehe AGENTS.md). Falls nicht, das Entpacken an
  `skipTests` koppeln.
- Laufzeit im Blick behalten (Memory „test-speed-concept“: heute 11:38).
  Erwartung für den Job `e2e`: Build etwa 3 min, Image etwa 1 min, E0–E6 bei
  2 Workern 2–3 min. Er sollte also nicht länger dauern als `build`.

### 5.8 Doku

- `AGENTS.md`, Workflow ergänzen: nach Schritt 5 kommt Schritt 6, „E2E (`mvn
  verify -pl imagey-e2e`) für Features, die mehrere User oder Geräte
  betreffen“. Dazu die Abgrenzungsregel aus §2.
- `README.md`: Abschnitt „E2E-Tests“ (Voraussetzung Docker, `npm run e2e`,
  `E2E_KEEP`, `-DskipE2E`).

## 6. Umsetzungsschritte

1. `meecrowave:bundle` an `package` binden; Modul-Gerüst `imagey-e2e` mit
   Dockerfile, Compose und `run-e2e.mjs`. Der Smoke-Test E0 (zunächst nur „Registrierung über
   Greenmail-Link“) beweist die Kette und wird in Schritt 3 vervollständigt.
2. `tests/support` (Mailbox, User-Bausteine).
3. Szenarien E2 → E4 → E5 (Kern-Handshake), dann E1, E3, E6.
4. CI-Artefakte, Doku (AGENTS.md, README).
5. In der Contract-Suite kurze Verweise bei den Tests aus §3 („Gegenseite:
   siehe e2e/E4“). Keine Löschungen.

## 7. Abnahmekriterien

- `mvn clean install` im Root baut lokal alles inkl. E2E grün.
- In CI laufen `build` und `e2e` parallel. `e2e` läuft nur bei PRs und auf
  `main`, und `deploy` wartet auf beide.
- `-DskipE2E` bzw. `-DskipTests` überspringt die Phase. Ohne Docker gibt es
  eine verständliche Fehlermeldung.
- Nach jedem Lauf, auch nach einem fehlgeschlagenen, sind keine Container
  oder Volumes von `imagey-e2e` übrig.
- E0–E6 laufen 5× hintereinander ohne Fehlschlag (`--repeat-each=5`), mit 2
  Workern.
- Ein bewusst eingebauter Krypto-Bruch (z. B. ein falscher HKDF-Info-String nur
  beim Einlader) wird von E4 rot gemeldet. Ergebnis der Durchführung: §10. Die
  Contract-Suite bleibt dabei nicht komplett grün, ein Test mit festem
  Schlüssel schlägt ebenfalls an.

## 8. Folge-Tickets

- **Kombinierte Frontend-Coverage (F-0b):** eigener Plan
  `docs/plans/combined-frontend-coverage.md`. V8-Coverage über Chromium für
  beide Suiten, kombiniertes Gate im CI-Job `coverage`. Voraussetzung für das
  Verschlanken.
- **Contract-Suite verschlanken (nach F-0b):** Tests aus §3 einzeln prüfen. Statische
  Gegenseiten-Fixtures (`KNOWN_CHAT_KEY`, vorverschlüsselte Nachrichten) werden
  durch zur Laufzeit erzeugte ersetzt oder gestrichen, sofern Coverage-Gate und
  Pact-Interaktionen das zulassen.
- **Federation (F11) – erledigt (siehe `f11-f3-second-server-guest-auth.md`):** Die Compose bekommt eine zweite Server-Instanz mit
  eigenen Peppers, erreichbar unter `imagey.localhost` und
  `securedoc.localhost` (beide Secure Context in Chromium). Darauf laufen die
  E2E-Szenarien von F7–F9.
- Optional: Coverage der E2E-Suite über einen instrumentierten Bundle in das
  Gate einbeziehen.

## 9. Entscheidungen (2026-10-06)

1. **Smoke-Test:** Ja. Ausdrückliche Ausnahme von der Regel in §2, als
   Szenario E0.
2. **S3/MinIO:** Vorerst nicht. Eventuell später als eigenes Ticket, z. B.
   nightly mit `storage.type=s3`.
3. **Browser:** Nur Chromium.

## 10. Umsetzungsstand (2026-10-06)

Umgesetzt: Schritte 1–5 aus §6, dazu die Nachbesserungen aus dem Review (Abbruch-Cleanup auch während `compose up`, `--rmi local`, Fixture `devices` schließt alle Kontexte, Hilfen `loginOnNewDevice`/`activateDevice`). Die Verweise stehen als Kommentar vor den Tests aus §3 („Other side of this story with real clients: …“).

- Modul `imagey-e2e` mit Dockerfile, Compose, `run-e2e.mjs`, `tests/support`
  (`mailbox.ts`, `users.ts`) und den Szenarien E0–E6. 35 von 35 Läufen grün bei
  `--repeat-each=5 --workers=2`, danach keine Container oder Volumes übrig.
- `meecrowave:bundle` ist an `package` gebunden. Der Server baut mit
  `-DskipTests`, die Frage aus §5.7 hat sich damit erledigt.
- Der Job `e2e` in `build.yaml` läuft parallel, `deploy` wartet auf beide Jobs.
  Den Schritt „Bundle“ im Job `build` gibt es nicht mehr.
- `AGENTS.md` (Schritt 6, Abgrenzungsregel) und `README.md` sind ergänzt.
- Maven: Das frontend-plugin überspringt `npm`-Executions bei `-DskipTests`
  selbst. Die Execution `e2e` setzt deshalb `<skipTests>false</skipTests>`,
  geskippt wird nur über `skipE2E`.

Abweichungen von der Planung:

- E0: Die Registrierung bietet „keep me logged in“ nicht an, nur die
  Geräte-Dialoge. Der Test meldet sich deshalb nach dem ersten Reload per
  Login-Mail an und wählt dort die Option.
- E3: Die zweite Anfrage von Alice endet mit 409, ohne Fehlermeldung in der UI
  (der Dialog schließt sich, die Konsole loggt den Fehler). Der Test prüft nur
  das, was ein Nutzer sieht: Bob bekommt nichts, der Dialog ist zu. Sobald die
  UI eine Meldung zeigt (eigenes Ticket), prüft E3 diese Meldung.
- E5: Der Teilen-Dialog zeigt nur Dokumente der obersten Ebene, deshalb liegt
  das Bild im Wurzelordner statt in einem Unterordner.

Abnahme „Krypto-Bruch“ (§7), durchgeführt am 2026-10-06: Im Einlader-Zweig von
`ContactService` (`deriveChatKey`) wurde die `chatId` um ein Suffix
verfälscht. Ergebnis:

- E2, E3, E4, E5 und E6 sind rot, E0 und E1 grün (die kennen keine
  Gegenseite). Die E2E-Suite meldet den Bruch also zuverlässig.
- Die Contract-Suite ist **nicht** grün geblieben: genau ein Test
  („pick up an accepted invitation (inviter side)“) schlägt fehl, 244 bleiben
  grün. Er arbeitet mit dem festen `KNOWN_CHAT_KEY` und fängt damit jede
  Abweichung der Ableitung auf einer Seite.
- Die Annahme in §7 war deshalb zu stark. Pact und Fixtures sichern eine
  einzelne Seite gegen einen festen Schlüssel. Was nur E2E zeigt, ist eine
  Abweichung, die beide Seiten betrifft oder nur im Zusammenspiel auftritt,
  und der gesamte Weg danach (Nachrichten, Dokumente, Gruppen). Beim
  Verschlanken der Contract-Suite (§8) darf dieser Test deshalb nicht fallen.

Zusätzlich deckt E0 jetzt Service Worker, Manifest und Cookie-Attribute des
Session-Tokens (`httpOnly`, `SameSite=Lax`) ab.
