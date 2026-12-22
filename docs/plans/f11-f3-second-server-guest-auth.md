# Implementierungsplan: F11 (zweiter Server im E2E-Setup) + F3 (Gast-Autorisierung)

Stand: 2026-10-06 · **umgesetzt** (siehe §6) · Branch: `federation` · Grundlage: ADR 0013 inkl. Amendment
A4 und A7 (`docs/adr/0013-cross-server-federation.md`), Gesamtplan
`docs/plans/federation.md`

## 0. Überblick

| Teil | Was | Module |
|---|---|---|
| **F11** | Die E2E-Umgebung startet zwei unabhängige Server (A = `imagey.localhost`, B = `securedoc.localhost`) mit eigenen Daten und Secrets. | `imagey-e2e` |
| **F3** | Gast-Sessions: Bearer-Token mit Claim `guest`, gesperrte `owner`-Rolle bis auf eine Allowlist, CORS mit Wildcard für Gast-Routen, Schalter `federation.enabled`. | `imagey-server` (+ ein E2E-Test) |

F3 ist **nur Server**. Es gibt noch keinen Endpunkt, der Gast-Tokens ausstellt
(das kommt in F4). Die Server-Tests erzeugen Gast-Tokens deshalb direkt über
`TokenService`. Der E2E-Test zu F3 prüft nur CORS im echten Browser über die
Origin-Grenze A ↔ B (§3.8).

Reihenfolge: **F11 zuerst** (klein, unabhängig), dann F3. Beide gehen in einen PR
oder in zwei aufeinanderfolgende Commits auf `federation`.

Workflow laut AGENTS.md: keine Frontend-Änderungen, also nur die Schritte 4–5
(Backend + `mvn clean verify` in `imagey-server`). Zusätzlich
`mvn verify -pl imagey-e2e -am -DskipTests -DskipE2E=false` für F11 und den
CORS-Test.

---

## 1. Ist-Zustand (relevant)

**E2E** (`imagey-e2e/`):

- `docker-compose.yml`: Dienste `greenmail` und `server`.
  - `server` setzt `secure-doc.urls=http://localhost:${E2E_SERVER_PORT}` und
    legt `root.path` auf `tmpfs`. Die Secrets sind Wegwerfwerte.
- `scripts/run-e2e.mjs`:
  - wählt **vorab** einen freien Port (`freePort()`), weil die Origin vor
    dem Start in `secure-doc.urls` stehen muss, und versucht es bei
    Portkonflikten bis zu 3×
  - setzt `E2E_BASE_URL` / `E2E_MAIL_URL`
- `tests/support/users.ts`: `baseURL()` liest `E2E_BASE_URL`. `newDevice()`
  erzeugt einen `BrowserContext` mit dieser `baseURL`.

**Server-Autorisierung:**

- `RolesFilter`: liest **nur** das Cookie `token`, Typ `AUTHENTICATION`.
  `owner` heißt `sub == {userId}` im Pfad, `member` läuft über
  `verifyAccess` bzw. die vorläufige Chat-Mitgliedschaft.
  `SessionDevice.set(...)`.
- `RolesAllowedFeature` → `UserInRoleFilter`: fehlende Rolle → **401**.
- `AuthenticationTokenRefreshFilter`: verlängert vertrauenswürdige
  Cookie-Sessions, liest nur das Cookie.
- `CorsFilter` (Response-Filter): Steht die Origin aus `DomainNameProvider`
  in `secure-doc.urls`, setzt er `ACAO: <origin>` und
  `Allow-Credentials: true`. Erlaubte Header sind `origin, content-type,
  accept, authorization, if-match`, **ohne `access-path`**. Ohne
  Listeneintrag setzt er keine Header.
- `TokenService.generateAuthenticationToken(user, validity, trusted, device)`
  mit den Claims `trusted` und `device`.

**Audit: Endpunkte ohne `@RolesAllowed`**:

- `POST /users` (Registrierung, geprüft über `RegistrationFilter`)
- `POST /users/verifications`
- `ChallengeResource` (`…/devices/{id}/challenges|authentications`, geprüft
  per Signatur)
- `GET /users/push/vapid-public-key`

Keiner davon wertet den Session-Principal aus. Ein Gast-Token verschafft
dort also nichts. `MessageResource` nimmt den Absender aus dem Principal
(Zeile ~167), ein Gast postet also unter seiner fremden `UserId`. Das ist
gewollt.

---

## 2. F11 – Zweiter Server im E2E-Setup

### 2.1 Hostnamen und Ports

- **A:** `http://imagey.localhost:<PORT_A>`, **B:**
  `http://securedoc.localhost:<PORT_B>`.
  - Chromium löst `*.localhost` ohne DNS auf Loopback auf. Beide Hosts
    gelten als Secure Context, also funktionieren WebCrypto, IndexedDB und
    Service Worker.
  - Weil die Hostnamen verschieden sind, haben A und B getrennte
    Cookie-Jars und eine getrennte IndexedDB, wie in Produktion.
- Die bestehenden Szenarien E0–E6 laufen künftig gegen **A** unter
  `imagey.localhost`, nicht mehr unter `localhost`. Sie müssen sich dabei
  nicht ändern, weil alles über `baseURL()` geht.

### 2.2 `docker-compose.yml`

- Dienst `server` → umbenennen in `server-a`. Neuer Dienst `server-b`, gleiches
  Build-Context-Image (`target/image`, wird nur einmal gebaut: beide Dienste
  bekommen dasselbe `image: imagey-e2e-server` + `build` nur bei `server-a`,
  oder beide mit `build`, Compose cached den zweiten).
- Pro Server: eigene `tmpfs`-Daten, **eigene** `authentication.secret`,
  `user.mapping.secret`, `document.mapping.secret` (andere Wegwerfwerte als A),
  `secure-doc.urls` = nur die **eigene** Origin
  (`http://imagey.localhost:${E2E_PORT_A}` bzw.
  `http://securedoc.localhost:${E2E_PORT_B}`).
  - **Wichtig:** B's Origin nicht in A's Liste und umgekehrt. Sonst greift
    der Credentials-Zweig des `CorsFilter`, und der Gast-Zweig aus F3 wäre
    nicht getestet.
- `federation.enabled=true` auf beiden (Property kommt mit F3; bis dahin
  wirkungslos).
- `federation.insecure-domains=imagey.localhost:${E2E_PORT_A},securedoc.localhost:${E2E_PORT_B}`
  auf beiden (wird erst von F2 ausgewertet, jetzt schon setzen).
- **Erreichbarkeit untereinander unter der öffentlichen Origin.** Das braucht
  erst F2/F4, aber F11 legt es jetzt an. Im Container zeigt
  `securedoc.localhost` auf den eigenen Loopback. Deshalb:
  ```yaml
  extra_hosts:
    - "imagey.localhost:host-gateway"
    - "securedoc.localhost:host-gateway"
  ```
  So erreicht A den Server B über `http://securedoc.localhost:<PORT_B>`,
  also über das Host-Port-Mapping, mit genau der URL, die auch im `iss`
  steht.
  - Funktioniert mit Docker Desktop (Mac) und Docker Engine ≥ 20.10 (Linux,
    `ubuntu-latest`).
  - Der Healthcheck bleibt `curl -f http://localhost:8080/manifest.json`.
- Greenmail bleibt **ein** gemeinsamer Dienst für beide Server. Die Adressen
  sind zufällig, also gibt es keine Kollisionen.

### 2.3 `scripts/run-e2e.mjs`

- `freePort()` für zwei Ports. Exportiert werden `E2E_PORT_A` und
  `E2E_PORT_B`, `E2E_SERVER_PORT` fällt weg.
- Die Retry-Schleife für Portkonflikte gilt für beide Ports.
- Env für Playwright:
  - `E2E_BASE_URL = http://imagey.localhost:<A>`, unverändert als Default für
    alle Tests
  - `E2E_BASE_URL_B = http://securedoc.localhost:<B>`
  - `E2E_MAIL_URL` bleibt
- `saveServerLog()` sammelt die Logs aller Dienste (das tut `compose logs`
  ohnehin) und schreibt sie weiter nach `target/e2e-server.log`.
- **Kontrolle nach `up --wait`:** Vor dem Teststart ein Check, ob A den Server
  B unter dessen öffentlicher Origin erreicht:
  `docker compose exec server-a curl -fsS http://securedoc.localhost:<B>/manifest.json`.
  Schlägt das fehl, gibt es eine klare Fehlermeldung
  („extra_hosts/host-gateway funktioniert nicht“). So zeigt sich das Problem
  sofort und nicht erst als rätselhafter Fehler in F4.

### 2.4 `tests/support`

- `users.ts`:
  - `type Server = "a" | "b"`
  - `serverURL(server)`: A aus `E2E_BASE_URL`, B aus `E2E_BASE_URL_B`
  - `baseURL()` bleibt als `serverURL("a")`
  - `newDevice(browser, server = "a")` und `registerUser(browser, name,
    server = "a")` reichen den Server durch. `waitForMailLink(..., origin)`
    bekommt dafür die Origin des richtigen Servers.
- Die übrigen Bausteine (`login`, `inviteContact`, …) arbeiten auf
  `page`-Ebene und übernehmen die Origin implizit von der Seite. Keine
  Änderung.
- `mailbox.ts`: Den Pfad im Mail-Link unverändert übernehmen. Prüfen, ob
  die Origin-Ersetzung (`waitForMailLink(…, baseURL())`) mit
  `*.localhost`-Origins funktioniert. Der Server schreibt die Origin aus dem
  `Origin`-Header in den Link, sie sollte also schon stimmen.

### 2.5 Neuer Test `tests/f11-two-servers.e2e.ts`

Ziel ist der Nachweis, dass A und B wirklich unabhängig sind (kein Federation-Feature nötig):

1. Mit derselben E-Mail-Adresse einen User auf A und einen auf B
   registrieren. Beide Registrierungen gelingen, weil die Mappings
   getrennt sind.
2. Auf A ein Bild hochladen. Auf B ist der Home-Ordner leer.
3. Die Cookies von A gelten nicht für B: Navigiert **derselbe** Kontext,
   der auf A angemeldet ist, per `page.goto(serverURL("b"))` zu B, landet er
   beim E-Mail-Dialog.

### 2.6 Doku

- `README.md`, Abschnitt E2E: Es laufen zwei Server, mit Hostnamen, `E2E_KEEP`
  und dem Befehl zum Ansehen beider Logs.
- `docs/plans/e2e-test-setup.md` §8: F11 als erledigt markieren.

### 2.7 Abnahme F11

- `mvn verify -pl imagey-e2e -am -DskipTests -DskipE2E=false` ist grün,
  E0–E6 unverändert grün gegen A.
- `f11-two-servers.e2e.ts` ist grün.
- Der Check A → B über die öffentliche Origin (§2.3) ist grün, lokal (Mac) und
  in CI (Linux).
- Kein Container und kein Volume bleibt übrig, auch bei Fehlschlag.

---

## 3. F3 – Gast-Autorisierung (Server)

### 3.1 Konfiguration: `federation.enabled`

- `microprofile-config.properties`: `federation.enabled=false`.
- Neue Bean `cloud.imagey.domain.federation.FederationSettings`
  (`@ApplicationScoped`, `@ConfigProperty federation.enabled`) mit
  `boolean enabled()`. Spätere Federation-Konfiguration (`domain`,
  `insecure-domains`) kommt in F1 und F2 hierher.
- Ist sie `false`, werden Bearer-Header **komplett ignoriert** und es gibt keine
  Wildcard-CORS-Header. Das Verhalten entspricht dann exakt dem heutigen.
- Test-Konfiguration (`src/test/resources/META-INF/microprofile-config.properties`):
  `federation.enabled=true`. Den abgeschalteten Fall deckt ein Unit-Test der
  Policy ab (§3.3), nicht ein zweiter Meecrowave-Start.

### 3.2 `TokenService` / `DecodedToken`

- Konstanten: `GUEST_CLAIM = "guest"`, `GUEST_SESSION = 15 * 60 * 1000`
  (15 min, ADR 0013 Entscheidung 4).
- `Token generateGuestToken(User user, DomainName homeDomain)`:
  - Typ `AUTHENTICATION`, `trusted = false`, **kein** `device`
  - Claim `guest` = Host der Heimat-Domain, z. B. `secure-doc.store`, ohne
    Schema
  - Laufzeit `GUEST_SESSION`
- `DecodedToken`: `Optional<String> guestDomain()` und `boolean isGuest()`.
- Für Gast-Tokens gibt es **keine** Cookie-Methode, und es soll auch keine
  dazukommen.

### 3.3 Neue Klasse `GuestPolicy` (pure Logik, `application/authentication`)

Sie ist bewusst vom Filter getrennt, damit sie ohne Server unit-testbar ist.

```java
// Was eine Gast-Session (ADR 0013 A4) als "owner" ihres eigenen Pfads darf.
final class GuestPolicy {
    // method + path segments relative to /users, e.g. ["X", "contact-requests", "Y"]
    static boolean allowsOwner(String method, List<String> segments);
    // Routes on which a cross-origin guest may call at all (CORS wildcard, preflight)
    static boolean isGuestRoute(String method, List<String> segments);
}
```

**Allowlist für `owner`**: `segments[0]` ist immer die eigene ID, das prüft
der Filter bereits über `owner`.

| Methode | Pfad (relativ zu `/users`) |
|---|---|
| `GET` | `{self}/contact-requests` |
| `PUT` | `{self}/contact-requests/{contact}` |
| `DELETE` | `{self}/contact-requests/{contact}` |

Alles andere ist für Gäste nie `owner`. Ausdrücklich ausgeschlossen sind
`POST {self}/contact-requests`, `…/documents/**`, `…/devices/**` und
`…/public-keys/**`.

**Gast-Routen für CORS** (`isGuestRoute`): die Allowlist oben plus alle
`member`-fähigen Routen:

| Methode | Pfad |
|---|---|
| `GET` | `{owner}/documents/{id}`, `{owner}/documents/{id}/files/{cid}`, `{owner}/documents/{id}/keys/{kid}` |
| `GET`, `HEAD` | `{owner}/documents/{chatId}/messages`, `…/messages/{messageId}` |
| `POST` | `{owner}/documents/{chatId}/messages` |
| `OPTIONS` | jede der obigen (Preflight, die angefragte Methode steht in `Access-Control-Request-Method`) |

Die Tabelle beim Umsetzen mit den `@RolesAllowed({"owner","member"})`-Methoden
in `DocumentResource` und `MessageResource` abgleichen. Ein Test (§3.9)
stellt sicher, dass jede `member`-Methode in `isGuestRoute` enthalten ist,
damit die Liste nicht veraltet.

### 3.4 `RolesFilter`

Den Token so ermitteln, dass die beiden Wege einander ausschließen:

```
if federation.enabled && Authorization-Header vorhanden:
    nur "Bearer <jwt>" auswerten, das Cookie wird ignoriert
    gültig nur, wenn Typ AUTHENTICATION **und** isGuest()
    sonst anonym (UserInRoleFilter → 401)
else:
    Cookie "token" wie heute
    ein Cookie-Token **mit** guest-Claim → anonym (Gast-Tokens nie per Cookie)
```

- `SessionDevice.set(request, Optional.empty())` für Gäste. Das ergibt
  sich automatisch, weil ein Gast-Token keinen `device`-Claim hat.
- Neues Request-Attribut `SessionGuest` (analog zu `SessionDevice`):
  `Optional<String> guestDomain`. Heute braucht es nur der Filter selbst,
  F4 und F8 können es später lesen.
- `hasRole("owner")`:
  `currentPrincipal.equals(contextUser) && (!guest || GuestPolicy.allowsOwner(method, segments))`.
  Die Methode kommt aus `requestContext.getMethod()`.
- `hasRole("member")` bleibt unverändert, ebenso der Membership-Cache. Er ist
  nach `(owner, document, caller)` gekeyt, das gilt für Gäste genauso.

**Statuscode bei verweigerter Rolle:**
- Heute liefert `UserInRoleFilter` immer 401.
- Für Gäste soll ein gültiges Token mit fehlender Rolle **403** liefern.
- Grund: Der Client (F6) erneuert bei 401 still den Token. Bei einem
  dauerhaft verbotenen Pfad wäre das nur eine sinnlose Erneuerung und ein
  zweiter 401.
- Umsetzung in `UserInRoleFilter`: Ist der Principal nicht anonym und die
  Session ein Gast (Attribut `SessionGuest`), dann `abortWith(403)`, sonst
  wie bisher 401.
- Für lokale Sessions ändert sich nichts. Darauf verlassen sich bestehende
  Frontend-Pfade.

### 3.5 `AuthenticationTokenRefreshFilter`

- Zusätzlich `.filter(token -> !token.isGuest())`. Das dient der
  Verteidigung in der Tiefe: Gast-Tokens kommen ohnehin nie per Cookie, und
  ein Gast-Token ist nie `trusted`.

### 3.6 CORS: Erweiterung des bestehenden `CorsFilter`

Der bestehende Zweig bleibt, ein Gast-Zweig kommt dazu. **Nie beide auf
dieselbe Antwort**, ein doppelter `ACAO` macht die Antwort ungültig.

```
origin = Origin-Header (nicht DomainNameProvider – der fällt auf Referer/Host zurück)
if origin in secure-doc.urls:            # bestehender Credentials-Zweig, unverändert
    ACAO: <origin>, Allow-Credentials: true, ...
elif federation.enabled && origin != null && GuestPolicy.isGuestRoute(effectiveMethod, segments):
    ACAO: *                               # KEIN Allow-Credentials
    Access-Control-Allow-Methods: GET, HEAD, POST, PUT, DELETE, OPTIONS
    Access-Control-Allow-Headers: authorization, content-type, access-path, if-match
    Access-Control-Expose-Headers: ETag, Location, Last-Modified
    Access-Control-Max-Age: 7200
Vary: Origin                              # in beiden Zweigen
```

- `effectiveMethod` ist bei `OPTIONS` der Wert von
  `Access-Control-Request-Method`, sonst die Methode der Anfrage.
- Die Gast-CORS-Header gibt es auch bei **401 und 403**. Response-Filter
  laufen in JAX-RS auch nach `abortWith`. Nur so kann der Client den Status
  lesen und erneuern. Das deckt ein Test ab.
- **Ob der bestehende Zweig auf `Origin` statt auf `DomainNameProvider`
  umgestellt wird**, gehört nicht zu diesem Ticket. Der bestehende Zweig
  bleibt Byte für Byte gleich. Der Gast-Zweig liest den echten
  `Origin`-Header.

### 3.7 Preflight: neuer `@PreMatching`-Filter `CorsPreflightFilter`

- Problem: Ein Preflight (`OPTIONS`) trägt nie `Authorization`. Es ist nicht
  garantiert, dass CXF für jede Route ein automatisches `OPTIONS` liefert,
  das `UserInRoleFilter` nicht trifft.
- Lösung: Ein `ContainerRequestFilter` mit `@PreMatching` und
  `@Priority(AUTHENTICATION - 100)`. Er greift bei
  - `federation.enabled`,
  - `OPTIONS` mit `Origin` und `Access-Control-Request-Method` und
  - `GuestPolicy.isGuestRoute(requestMethod, segments)`.

  Dann bricht er mit `204 No Content` ab, und die Header setzt
  `CorsFilter` (§3.6).
- Für Origins aus `secure-doc.urls` greift er nicht. Deren Preflight bleibt
  wie heute.

### 3.8 E2E-Test `tests/f3-guest-cors.e2e.ts` (braucht F11)

Ein echter Browser-CORS-Test über die Origin-Grenze, noch ohne Gast-Token:

1. Seite auf **B** öffnen (`newDevice(browser, "b")`, `goto("/")`).
2. `page.evaluate` → `fetch(A + "/users/<random>/documents/<random>/messages",
   { headers: { Authorization: "Bearer invalid" }, credentials: "omit" })`.
   Erwartet: Die Promise löst auf, `status === 401`. Das beweist, dass
   Preflight und CORS-Header der Antwort durchgehen.
3. Dasselbe gegen eine Owner-Route, z. B. `A + "/users/<random>/devices"`.
   Erwartet: `TypeError` („Failed to fetch“), CORS blockiert. Das ist der
   Nachweis für §3.3: kein Wildcard-CORS außerhalb der Gast-Routen.
4. Dasselbe mit `credentials: "include"` gegen die Gast-Route aus Schritt 2.
   Erwartet: `TypeError`, weil `*` ohne Credentials gilt. Das zeigt, dass
   der Credentials-Zweig für fremde Origins nicht greift.

### 3.9 Server-Tests (Meecrowave, Stil wie `RolesFilterTest`, Testdaten aus `src/test/resources/data`)

Gast-Tokens kommen aus `tokenService.generateGuestToken(user, new DomainName("https://secure-doc.store"))`.
Als „fremder“ Nutzer dient einer der Testdaten-User. Für F3 ist nur der
Claim wichtig, nicht die Herkunft.

**`GuestPolicyTest`** (Unit):
- Allowlist: Jede Zeile der Tabelle ist erlaubt, alles andere nicht (u. a.
  `POST contact-requests`, `PUT documents/x`, `POST devices/x/private-keys`).
- `isGuestRoute` für alle Methoden der Tabelle und negativ für Owner-Routen.
- Vollständigkeit: Per Reflection über `DocumentResource` und
  `MessageResource` muss jede Methode mit `member` in `@RolesAllowed` als
  Gast-Route erkannt werden.

**`GuestAccessTest`** (Integration):

| Fall | Erwartet |
|---|---|
| Gast liest eine Nachricht eines Chats, in dem er Mitglied ist (Bearer) | 200 |
| Gast postet eine Nachricht in diesen Chat | 201, Absender = Gast-ID |
| Gast `GET /users/{self}/contact-requests` | 200 |
| Gast `PUT …/contact-requests/{inviter}` (Annehmen) | 2xx |
| Gast `DELETE …/contact-requests/{inviter}` (Ablehnen) | 2xx |
| Gast `POST /users/{self}/contact-requests` | 403 |
| Gast `PUT /users/{self}/documents/{id}`, `POST …/devices/{id}/public-keys`, `GET …/devices` | 403 |
| Gast liest ein Dokument ohne Mitgliedschaft | 403 |
| Gast-Token als **Cookie** | 401 (anonym) |
| Lokales Session-Token als **Bearer** | 401 |
| Abgelaufenes Gast-Token | 401 |
| Bearer **und** gültiges Cookie: Bearer ungültig | 401 (Cookie wird ignoriert) |

**`CorsFilterTest`** (Integration):

| Fall | Erwartet |
|---|---|
| Preflight von fremder Origin auf eine Gast-Route | 204, `ACAO: *`, kein `Allow-Credentials`, `Allow-Headers` enthält `authorization` und `access-path`, `Max-Age: 7200` |
| Preflight von fremder Origin auf eine Owner-Route | keine CORS-Header |
| GET mit ungültigem Bearer von fremder Origin auf eine Gast-Route | 401 **mit** `ACAO: *` |
| Anfrage von einer Origin aus `secure-doc.urls` | Header exakt wie bisher, kein `*` |
| Ohne `Origin`-Header | keine Gast-CORS-Header |

**`AuthenticationTokenRefreshFilterTest`**: Ein Gast-Token löst nie
`Set-Cookie` aus.

**Policy bei abgeschaltetem `federation.enabled`**: `RolesFilter` und
`CorsFilter` holen das Flag aus `FederationSettings`. Ein Unit-Test mit
gemocktem bzw. manuell erzeugtem `FederationSettings(false)` prüft:
Bearer wird ignoriert, keine Wildcard-Header. Ist das schwer ohne
Container zu testen, die Entscheidung in eine kleine, pure Methode
herausziehen.

### 3.10 Abnahme F3

- `mvn clean verify` in `imagey-server` ist grün: Checkstyle, Jacoco-Gate,
  `ArchitectureTest`, `ContractTest` unverändert.
- `f3-guest-cors.e2e.ts` ist grün, E0–E6 und `f11-two-servers.e2e.ts`
  unverändert grün.
- Mit `federation.enabled=false` (Default) ist das Verhalten für lokale
  Clients unverändert. Das belegen die bestehenden Tests, die ohne Bearer
  laufen, und der Unit-Test aus §3.9.

---

## 4. Nicht Teil dieses Tickets

- Gast-Tokens ausstellen (`POST /users/federation/sessions`, F4), Assertions (F5),
  `ForeignUserMapping` (F4).
- Rate-Limiting und Replay-Schutz (F4).
- Federation-Schlüssel (`/users/federation/key`) und Key-Resolver (F1, F2). `insecure-domains`
  wird in F11 nur gesetzt, noch nicht ausgewertet.
- Frontend (F6): erneuern bei 401, `credentials: "omit"`.
- Allowlist-Erweiterung für Ordnerbeiträge (F10).

## 5. Risiken und offene Prüfpunkte für die Umsetzung

1. **`host-gateway` in CI:** Sollte auf `ubuntu-latest` funktionieren. Wenn
   nicht, beide Server in ein gemeinsames Compose-Netz mit
   `aliases: [imagey.localhost]` bzw. `[securedoc.localhost]` legen und intern
   auf **denselben** Port wie extern binden (`-Dmeecrowave.http=<PORT>`),
   damit `iss` und die erreichbare URL übereinstimmen.
2. **CXF und `@PreMatching`-Abbruch:** Prüfen, ob die Response-Filter
   (`CorsFilter`) nach dem Abbruch im Pre-Matching laufen. Wenn nicht,
   setzt `CorsPreflightFilter` die Header selbst über eine gemeinsame
   Hilfsmethode.
3. **Pfadsegmente:** `RolesFilter.extractUser` nimmt das erste Segment
   relativ zur JAX-RS-Application. Für `GuestPolicy` dieselbe Basis
   verwenden, also `UriInfo.getPathSegments()` und nicht die rohe
   Request-URI.
4. **`UserInRoleFilter`-Änderung (401 → 403 nur für Gäste):** Sie muss im
   Gast-Fall greifen und darf lokale Sessions nicht berühren. Dafür gibt es
   die Fälle in `GuestAccessTest` und alle bestehenden Tests.

---

## 6. Umsetzungsstand (2026-10-06)

F11 und F3 sind umgesetzt (uncommitted auf `federation`). `mvn clean verify` in
`imagey-server` ist grün, die E2E-Suite (E0–E6, F11, F3) ebenfalls.

Abweichungen vom Plan:

- **Erreichbarkeits-Check (§2.3):** `curl` löst `*.localhost` selbst auf Loopback
  auf (RFC 6761) und ignoriert `/etc/hosts`. Der Check holt die Adresse deshalb
  mit `getent ahostsv4` und übergibt sie per `--connect-to`. Die JVM der Server
  ist davon nicht betroffen. `host-gateway` funktioniert auf Docker Desktop
  (Mac), in CI (Linux) ist es noch zu bestätigen. Das Netz-Alias-Fallback aus §5
  Punkt 1 war nicht nötig.
- **Images:** Beide Dienste haben `build` auf denselben Kontext
  (`imagey-e2e-server-a/-b`), damit `--rmi local` sie aufräumt.
- **`federation.enabled`:** steht nicht in der Haupt-`microprofile-config.properties`
  (der Default `false` steckt im `@ConfigProperty`), weil ein Wert dort mit dem
  der Test-Konfiguration konkurriert und gewinnen kann.
- **403 für Gäste:** `UserInRoleFilter` erkennt Gäste am Authentication-Scheme des
  `SecurityContext` (`UserInRoleFilter.GUEST_SCHEME`) und nicht am
  Request-Attribut `SessionGuest`, weil `infrastructure` nicht von `application`
  abhängen darf (ArchitectureTest, keine Zyklen).
- **Gast-CORS:** `Vary: Origin` nur im Gast-Zweig, der bestehende Zweig bleibt
  unverändert. `CorsFilter` läuft nach dem Abbruch von `CorsPreflightFilter`
  (Risiko 2 aus §5 hat sich nicht bestätigt), und `UriInfo.getPathSegments()`
  funktioniert auch im Pre-Matching-Filter.
- **Claim `guest`:** Host der Heimat-Domain **mit** Port, falls vorhanden
  (`securedoc.localhost:8081`), nur ohne Schema.
- **Zusätzliche Tests:** `SessionGuestTest`, `FederationSettingsTest` (das
  Jacoco-Gate verlangt 100 % Methoden).
