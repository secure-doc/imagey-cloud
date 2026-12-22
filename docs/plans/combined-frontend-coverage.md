# Plan: Test-Setup umbauen – Pact für eine Partei, E2E für mehrere, kombiniertes Coverage-Gate (Ticket F-0b)

Stand: 2026-10-14 · Branch `improve-test-setup` · Baut auf F-0 auf
(`docs/plans/e2e-test-setup.md`). Ersetzt die Fassung vom 2026-10-06.

## 1. Ziel

- **Build-Step (Pact-Suite in `imagey-web`)** testet nur noch Interaktionen
  mit **einem Benutzer auf einem Gerät**. Mehrparteien-Interaktionen
  wandern in die E2E-Suite oder sind dort schon abgedeckt.
- **Contract-Gate:** Dateien, die die Pact-Suite danach nicht mehr testet,
  stehen auf einer **festen Exclude-Liste**. Das Gate prüft mit den heutigen
  Schwellen und ist dadurch grün.
- **E2E-Suite** misst parallel ebenfalls die Frontend-Coverage.
- **Kombiniertes Gate:** Ein gemeinsamer Schritt vereinigt beide Messungen und
  prüft die heutigen Schwellen **ohne** die Exclude-Liste.

Entschieden (Rückfragen vom 2026-10-14):

| Frage | Entscheidung |
|---|---|
| Umfang | Nur Frontend. Backend-Coverage (JaCoCo) bleibt, wie sie ist. |
| Excludes | Feste, von Hand gepflegte Liste |
| Contract-Gate | Bleibt im Build, gleiche Schwellen, grün dank Excludes |
| Kombiniertes Gate in CI | Nur bei Pull Requests |
| Messmethode | V8-Coverage für beide Suiten (Rückfall Istanbul, §8) |
| Welche Pact-Tests fallen weg | Nur die Mehrparteien-Interaktionen. Fehlerpfade und einseitige Handshake-Schritte bleiben. |
| Lokal | `mvn install` im Root prüft das kombinierte Gate |

Nicht-Ziel: die Schwellen ändern (Branches 90, Lines/Statements/Functions 95,
heute in `scripts/coverage-report.mjs`). Liefert V8 systematisch andere Werte
(§4.2), entscheiden wir das gesondert.

## 2. Ausgangslage

- Die Pact-Suite läuft gegen den Vite-Dev-Server. Das Plugin
  `coverageInstrument()` in `vite.config.ts` instrumentiert mit Istanbul.
  `tests/integration/fixtures.ts` liest am Testende `window.__coverage__`
  nach `.coverage-raw/`. `scripts/coverage-report.mjs` mappt die Daten
  zurück, schreibt lcov/HTML und prüft das Gate (Maven `test`, `npm run
  test:coverage`).
- Die E2E-Suite (`imagey-e2e`) testet den echten Bundle in Docker
  (Server A und B unter zwei Origins) und misst nichts.
- CI (`.github/workflows/build.yaml`): `build` (`mvn install -DskipE2E`) und
  `e2e` laufen parallel, `e2e` nur bei PRs und auf `main`. `deploy` hat
  `needs: [build, e2e]`.
- Der Produktions-Build schreibt Source Maps (`build.sourcemap: true`, denn
  `stage=production` setzt niemand).
- Aufräumen nebenbei: Das untracked `imagey-web/.nyc_output/` stammt aus der
  Zeit vor monocart. Löschen und in `.gitignore` aufnehmen.

## 3. Welche Pact-Tests wegfallen

**Kriterium** (spiegelt AGENTS.md): Ein Pact-Test fällt weg, wenn seine
Aussage lautet: „Was ein anderer Benutzer oder ein anderes Gerät erzeugt hat,
wird hier gelesen oder verarbeitet.“ In der Pact-Suite wird diese andere
Partei heute über vorbereitete Fixtures simuliert. Es **bleiben**:

- Fehlerpfade, auch wenn sie in einem Mehrparteien-Kontext liegen
  (z. B. „… fails“, „… is refused“, „… is not loaded“)
- einseitige Handshake-Schritte (Einladung annehmen oder ablehnen,
  Kontaktanfrage senden, angenommene Einladung abholen)
- reine Contract-Tests (`… (contract)`, Federation-Key, Assertion holen)

Ein Test, der nur teilweise mehrparteiig ist, wird auf den einseitigen Teil
gekürzt, nicht gelöscht.

**Kandidaten.** Die endgültige Entscheidung fällt pro Test in Schritt 5 und
wird in der Tabelle nachgetragen.

| Pact-Test | Mehrparteien-Aussage | E2E-Gegenstück |
|---|---|---|
| `chat`: view shared document from another user | Dokument eines anderen lesen | E5 |
| `chat`: view chat owned by another user (synced chat key) | Chat eines anderen lesen | E4 |
| `chat`: send a message in a chat owned by another user | in fremden Chat schreiben | E4 |
| `chat`: write and read messages right after accepting, before the inviter created the chat | Pending-Key, beide Seiten | E4 (prüfen) |
| `chat`: opening a chat that the inviter has created removes the pending chat key | Übergang Pending → Chat des Einladenden | E4 (prüfen) |
| `groups`: join a group from an invitation in a 1:1 chat | Gruppeneinladung eines anderen | E6 |
| `groups`: send/receive messages, view a shared image and the sender's name in a group | Nachrichten/Bilder anderer Mitglieder | E6 |
| `groups`: mary shares one of her own images into a group she belongs to | fremde Gruppe (prüfen) | E6 |
| `federated-chat`: the messages of a chat on another server are read and written as a guest | Chat auf Server A | F8 |
| `federated-chat`: an image alice shared from A is shown, opened and reachable after a reload | Bild von A | F8 |
| `federated-groups`: mary joins alice's group at A as a guest and reads and writes there | Gruppe auf A | F9 |
| `federated-groups`: mary adds alice from A to her own group | Mitglied von A | F9 |
| `federation-accept`: mary accepts an invitation of another server, logging in first | Einladung von A | F7 |
| `devices`: mary renames her second device | Info eines anderen Geräts (prüfen) | E1 |

Die übrigen Tests in `invitations`, `chats`, `contacts`, `join`,
`federation*` und `remote-api` sind einseitig oder Fehlerpfade und bleiben.

**Risiko Backend:** Gelöschte Pact-Interaktionen fehlen auch im Contract, den
`ContractTest` in `imagey-server` verifiziert. Damit kann die JaCoCo-Coverage
des Servers sinken. Das Backend gehört nicht zu diesem Ticket, also gilt:
`mvn clean verify` in `imagey-server` muss grün bleiben. Andernfalls wird der
fehlende Pfad mit einem Backend-Unit-Test abgedeckt, nicht mit einem Exclude.
Ist das unverhältnismäßig, bleibt der Pact-Test stehen. Gesammelt wird in der
Tabelle oben.

## 4. Messmethode: V8 für beide Suiten

Istanbul- und V8-Daten haben unterschiedliche Statement- und Branch-Maps und
lassen sich nicht pro Datei vereinigen. Beide Suiten messen deshalb mit V8
(`page.coverage.startJSCoverage({ resetOnNavigation: false })`).
Zusammengeführt wird mit `monocart-coverage-reports` (MCR). Das ist eine neue
devDependency, denn der Commit „Replace nyc with monocart“ nutzt bisher nur
`istanbul-lib-*`.

### 4.1 Vorteile

- Die E2E-Suite misst den echten Bundle. Ein instrumentiertes Image entfällt.
- Zähler bleiben über Navigationen und Reloads erhalten (Mail-Links,
  Reload-Tests).
- `coverageInstrument()` und die `istanbul-lib-*`-Abhängigkeiten fallen weg.

### 4.2 Was der Spike klären muss

1. **Minifizierter Bundle.** Reicht V8 auf dem minifizierten Bundle plus Source
   Maps für eine saubere Abbildung auf `src/**`? Wenn ja, gibt es keinen
   Sonder-Build. Wenn nein, bekommt der Frontend-Build einen Schalter
   (Maven-Property → Env-Variable → `build.minify: false`). Ihn setzen der
   E2E-Job und der lokale Root-Build mit E2E. Der Deploy-Bundle aus dem Job
   `build` bleibt minifiziert. Nachteil: Ein lokales `mvn install` mit E2E
   installiert dann einen unminifizierten Bundle.
2. **Branch-Semantik.** V8 zählt Blöcke, Istanbul zählt Verzweigungen. Die
   Pact-Suite einmal mit Istanbul und einmal mit V8 messen und Datei für Datei
   vergleichen. Bis etwa ±1 Prozentpunkt gesamt ist das akzeptabel.
3. **Nie geladene Dateien.** MCR mit `all: { dir: "src" }` ergänzen, damit sie
   als 0 % zählen.
4. **Zwei Origins in E2E.** Server A und B liefern denselben Bundle unter
   verschiedenen Ports aus. Das URL-Mapping von MCR muss beide auf
   `imagey-web/dist` abbilden.

## 5. Gemeinsame Coverage-Konfiguration

Neue Datei `imagey-web/coverage.config.mjs`, die einzige Quelle für:

- `thresholds` (heute in `coverage-report.mjs`)
- `alwaysExcluded`: `*.d.ts`, `src/sw.ts`, `src/serviceWorkerRegistration.ts`
  (wie heute)
- `contractExcluded`: die feste Exclude-Liste. Ein Eintrag pro Datei mit
  Kommentar, welcher E2E-Test sie abdeckt.

Ein Report-Skript `imagey-web/scripts/coverage-report.mjs` mit zwei Modi:

- `--suite contract`: liest die Pact-Rohdaten und schließt
  `alwaysExcluded + contractExcluded` aus. Prüft das Gate.
- `--suite combined`: liest die MCR-Rohdaten beider Suiten und schließt nur
  `alwaysExcluded` aus. Prüft das Gate.

Jede Suite legt ihre Daten zusätzlich als MCR-`raw`-Report ab, mit
aufgelösten Source Maps: `imagey-web/target/coverage-raw/contract` und
`imagey-e2e/target/coverage-raw/e2e`. Der kombinierte Schritt braucht dann
weder `dist` noch Source Maps und kann in einem eigenen CI-Job laufen.

Exclude-Liste pflegen: Gehört eine Datei auf die Liste, prüft das kombinierte
Gate, ob E2E sie trägt. Der kombinierte Report gibt die Coverage der
ausgeschlossenen Dateien zusätzlich einzeln aus, damit ein Eintrag ohne
E2E-Abdeckung auffällt.

## 6. Umsetzung

### Schritt 1 – Spike V8 (time-boxed, ca. 1 Tag)

Die Pact-Suite mit V8 + MCR messen, parallel zum Istanbul-Report. Die Punkte
aus §4.2 klären, das Ergebnis hier nachtragen. Entscheidung: V8 (weiter mit
Schritt 2) oder Rückfall (§8).

### Schritt 2 – Pact-Suite auf V8

- `tests/integration/fixtures.ts`: `startJSCoverage` vor `use(page)`, danach
  `stopJSCoverage()`. Rohdaten pro Test und Retry eindeutig ablegen, denn es
  laufen 4 bzw. 2 Worker.
- `vite.config.ts`: `coverageInstrument()` entfernen, ebenso die
  `istanbul-lib-*`-Abhängigkeiten in `package.json`.
- `coverage.config.mjs` und `coverage-report.mjs --suite contract` wie in §5.
  `contractExcluded` ist zunächst leer.
- **Abnahme:** Die Pact-Suite ist grün, das Gate entspricht (mit der Toleranz
  aus §4.2) dem bisherigen.

### Schritt 3 – E2E-Suite misst mit

- E2E-Fixture (`imagey-e2e/tests/support/fixtures.ts`, `users.ts`): Coverage
  für **jede** Seite jedes Kontexts (Geräte, zweiter Server) über
  `context.on("page")`. Beim Schließen von Seite oder Kontext
  (`closeAllDevices`) die Daten sichern, pro Test und Seite eindeutig.
- `scripts/run-e2e.mjs` erzeugt nach dem Lauf den MCR-`raw`-Report aus
  `imagey-e2e/target/coverage-raw/e2e`, auch wenn Tests fehlschlagen. Das Gate
  wird dann aber nicht geprüft.
- Bei Bedarf der Minify-Schalter aus §4.2.

### Schritt 4 – Kombiniertes Gate

- **Lokal:** `imagey-e2e` bekommt in Phase `verify` eine Execution
  `coverage-report.mjs --suite combined` mit
  `../imagey-web/target/coverage-raw/contract` und dem eigenen Ergebnis.
  `mvn install` im Root prüft also nacheinander das Contract-Gate (in
  `imagey-web`) und das kombinierte Gate (in `imagey-e2e`). Mit `-DskipE2E`
  entfällt das kombinierte Gate, mit `-DskipTests` beide.
- **CI:**
  - `build`: bei PRs `imagey-web/target/coverage-raw/contract` als Artefakt
    hochladen. Das Contract-Gate bleibt im Job und läuft auf jedem Push.
  - `e2e`: das Maven-Kommando bleibt
    `-pl imagey-e2e -am -DskipTests -DskipE2E=false`. Das kombinierte Gate
    darf hier **nicht** laufen, weil die Contract-Daten fehlen
    (Property `-DskipCombinedCoverage`). Bei PRs
    `imagey-e2e/target/coverage-raw/e2e` hochladen.
  - Neuer Job `coverage`: `needs: [build, e2e]`,
    `if: github.event_name == 'pull_request'`. Er lädt beide Artefakte
    herunter, führt `npm ci` in `imagey-web` aus, dann
    `node scripts/coverage-report.mjs --suite combined`. Der HTML-Report wird
    als Artefakt angehängt, die Zusammenfassung landet in
    `$GITHUB_STEP_SUMMARY`.
  - `deploy` bleibt bei `needs: [build, e2e]`. Es läuft nur auf `main`, wo
    `coverage` nicht läuft.
- **Abnahme:** Mit unveränderten Tests sind beide Gates grün.

### Schritt 5 – Mehrparteien-Pact-Tests entfernen

- Pro Kandidat aus §3 entscheiden und streichen bzw. kürzen. Das Ergebnis in
  der Tabelle nachtragen.
- `contractExcluded` füllen: Ausgeschlossen werden genau die Dateien, die
  danach im Contract-Gate fehlen bzw. dort unter die Schwellen fallen und die
  E2E trägt.
- Lücken im kombinierten Gate mit **neuen E2E-Tests** schließen, nicht mit
  Excludes.
- Pacts neu erzeugen (`mvn clean install` in `imagey-web`) und
  `imagey-server` mit `mvn clean verify` prüfen (Risiko Backend in §3).
- **Abnahme:** Contract-Gate grün mit Excludes, kombiniertes Gate grün ohne,
  `imagey-server` grün.

### Schritt 6 – Doku

- `AGENTS.md`: Das Kriterium für Pact vs. E2E wird verschärft (Pact nur noch
  eine Partei). Außerdem dokumentieren: Exclude-Liste in
  `coverage.config.mjs` und wann ein Eintrag dazugehört, die beiden Gates und
  wo sie prüfen, `-DskipE2E` überspringt das kombinierte Gate.
- Memory „imagey-web coverage instrumentation“ wird durch die
  V8-Variante ersetzt.

## 7. Abnahmekriterien

- `mvn clean install` im Root schlägt fehl, wenn die kombinierte Coverage
  unter die Schwellen fällt, und ist sonst grün.
- `mvn clean verify` in `imagey-web` prüft das Contract-Gate mit der
  Exclude-Liste und ist grün.
- In CI läuft `coverage` nur bei PRs. Er schlägt fehl, wenn die kombinierte
  Coverage unter die Schwellen fällt. Auf Branch-Pushes ohne PR gibt es nur
  das Contract-Gate.
- **Nachweis, dass E2E zählt:** Die Dateien auf der Exclude-Liste liegen im
  kombinierten Report über den Schwellen. Testweise einen E2E-Test
  deaktivieren: Das kombinierte Gate fällt, das Contract-Gate nicht.
- Die Pact-Suite enthält keinen Test mehr, der das Kriterium aus §3 erfüllt.
- `imagey-server` bleibt grün (Backend-Coverage unverändert ≥ Schwellen).

## 8. Rückfall, falls der Spike scheitert

Beide Suiten bleiben bei Istanbul:

- E2E bekommt einen instrumentierten Bundle: `coverageInstrument()` läuft
  auch beim `build`, wenn `COVERAGE=1` gesetzt ist. Der Smoke-Test E0 läuft
  weiter gegen den nicht instrumentierten Bundle (zweiter Compose-Start,
  ca. +1 min).
- Ein Helper sichert `window.__coverage__` vor jeder Navigation und beim
  Schließen jeder Seite.
- Exclude-Liste, Gates und CI-Jobs wie in §5 und §6, nur mit Istanbul-Daten
  statt MCR-`raw`.

## 9. Spike-Ergebnis (2026-10-15)

- V8 + MCR in der Pact-Suite: Gate grün (Branches 91,0, Lines 96,7, Statements 97,6, Functions 95,1).
- E2E mit V8 gegen den Bundle (minifiziert und unminifiziert, `COVERAGE_BUILD`) lässt sich auf `src/**`
  abbilden, **lässt sich aber nicht sauber mit der Pact-Messung vereinigen**: Dev-Server-Code (oxc) und
  Rolldown-Bundle sind verschieden kompiliert, die V8-Blöcke landen auf verschiedenen Quellstellen.
  Kombiniert: Branches 82,5 % (Summe 2578 statt 1990), Statements 96,4 % – *niedriger* als die Pact-Suite
  allein. Die Vereinigung ist damit keine Obermenge.
- Entscheidung nach §4.2 / §8: Rückfall auf Istanbul für beide Suiten (gleiche Instrumentierung auf
  gleichem, vorab gesenktem Quelltext ergibt identische Statement-Maps und damit eine exakte Vereinigung).

Umgesetzt (2026-10-15): Rückfall nach §8 mit Istanbul für beide Suiten.
- `vite.config.ts`: `coverageInstrument()` läuft im Dev-Server und mit `COVERAGE=1` auch beim Build.
- `npm run build:coverage` baut `dist-coverage`; `imagey-web` packt daraus den Jar
  `imagey-web-*-coverage.jar` (Profil `e2e-coverage-bundle`, Property `skipCoverageBundle`).
- `imagey-e2e/Dockerfile` ersetzt `lib/imagey-web-*.jar` des Server-ZIPs durch diesen Jar. Das Deploy-ZIP
  bleibt uninstrumentiert. Einen Smoke-Test E0 gegen den uninstrumentierten Bundle gibt es (noch) nicht.
- Rohdaten (auf `src/**` abgebildet): `imagey-web/target/coverage-raw/contract/coverage.json` und
  `imagey-e2e/target/coverage-raw/e2e/coverage.json`. Ungeladene Dateien werden nicht als 0 % ergänzt.
- Gemessen: Contract 90,2 % Branches; kombiniert 90,5 % (gleiche Statement-Menge, echte Obermenge).

Schritt 5 (2026-10-15): 13 der 14 Kandidaten aus §3 gestrichen (alle außer `devices`: „mary renames her second
device“, E1 deckt das Umbenennen nicht ab). Contract-Gate danach Branches 89,4 / Functions 94,4 (rot), mit
`contractExcluded` (`GroupService`, `GroupChat`, `SharedDocumentMessage`, `messageHooks`) grün: Branches 90,3.
Kombiniert 90,3 / 96,4 / 96,1 / 95,4. `imagey-server`: 854 Tests, JaCoCo-Check grün.

Nachtrag (2026-10-15): 12 Pact-Tests mit „Other side of this story with real clients“ gelöscht (accept/decline/pick up
in `chats` und `invitations`, send contact request in `invitations` und `contacts`, Registrierung per Einladungslink,
drei Gerätesperr-Tests in `unlock`, geteilte Datei und Deep-Link auf geteiltes Bild). Dafür E5 erweitert
(Datei-Download im Chat, Deep-Link auf das geteilte Bild nach erneutem Login) und E1 (Retry per „OK“ nach
Aktivierung). `contractExcluded` um elf Dateien erweitert. Contract: 90,4 / 96,5 / 96,2 / 95,4;
kombiniert: 90,2 / 96,4 / 96,0 / 95,3. `imagey-server`: 804 Tests grün. Auffällig: Im Teilen-Dialog zeigt
eine Textdatei „Error loading shared.txt“ (Vorschau), Teilen und Download funktionieren trotzdem.
