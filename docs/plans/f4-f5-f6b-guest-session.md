# Implementierungsplan: F5 + F4 + F6 Schritt 2b – Gast-Session über die Servergrenze

Stand: 2026-10-07 · Basis: `main` (F-0, F0, F1, F2, F3, F6 1+2a, F11) · Grundlage:
ADR 0013 Entscheidungen 2–5, Amendment A3–A6, A9, A10
(`docs/adr/0013-cross-server-federation.md`), Gesamtplan `docs/plans/federation.md`

## 0. Überblick

| Teil | Was | Wo |
|---|---|---|
| **F5** | Der Heimatserver stellt seinem eingeloggten Nutzer eine signierte Assertion aus: `POST /users/{me}/federation-assertions` | Server + FE-Repository |
| **F4** | Der Zielserver tauscht eine Assertion gegen eine Gast-Session: `POST /users/federation/sessions`. Dazu kommen `ForeignUserMapping`, Replay-Schutz, Rate-Limit, einheitliche Fehler, Umhängen der Einladung (A5) und `POST /users/{me}/foreign-principals` (A6). | Server |
| **F6 2b** | Echter `GuestTokenProvider` im Frontend: Assertion beim eigenen Server anfordern und beim fremden Server einlösen | FE |

Ergebnis ist der **erste echte Ablauf über die Servergrenze**: Bob ist auf B
eingeloggt und hat eine Einladung von Alice auf A. Er holt sich eine Assertion
von B, löst sie mit dem Einladungs-Token bei A ein und liest als Gast seine
Kontaktanfragen auf A. Eine Oberfläche dafür gibt es noch nicht, die kommt in
F7.

Workflow laut AGENTS.md, Schritte 1–6:

1. FE: `FederationRepository` + Provider + Pact (Assertion anfordern) +
   `page.route` (Einlösen, Fehler)
2. Lint, `tsc`
3. FE-Build
4. Server F5 + F4
5. Server-Build
6. E2E

Reihenfolge der Commits: F5 → F4 → F6 2b → E2E.

---

## 1. Ist-Zustand (relevant)

**Server (`imagey-server`):**

- `FederationSigningKey` (`domain/federation`): `privateKey()`, `keyId()`
  und `publicKeySet()`, ES256, `kid` = Thumbprint.
- `FederationKeyResolver.resolve(domain, kid)` → `Optional<ECKey>`.
  Eigene Domain ohne HTTP, Caches und Limits eingebaut, wirft nie bei
  Fehlern auf der fremden Seite.
- `FederationDomain.normalize(String)` (`infrastructure/federation`) prüft
  und normalisiert `host[:port]`.
- `FederationSettings`: `enabled()`, `ownDomains()` (Hosts aus
  `secure-doc.urls`), Cache-Parameter.
- `TokenService.generateGuestToken(User, DomainName homeDomain[, validity])`.
  Der Claim `guest` ist Host[:Port], die Laufzeit 15 min.
  `generateInvitationToken(Email, …)` (Typ `INVITATION`, `sub` = Adresse),
  `decode(Token)`.
- `RolesFilter` / `GuestPolicy`:
  - Bearer nur mit `guest`-Claim.
  - Als `owner` dürfen Gäste nur `GET …/contact-requests` sowie
    `PUT|DELETE …/contact-requests/{c}`.
  - `isPublicRoute` kennt heute nur `GET|HEAD federation/key`.
- `CorsFilter`: Der öffentliche Zweig setzt `ACAO: *`, `Allow-Methods: GET,
  HEAD, OPTIONS` und `Allow-Headers: content-type`. `CorsPreflightFilter`
  greift auch für öffentliche Routen.
- `UserMappingService`: `findUserId(Email)` und `registerUser(Email)` über
  `index/email-hash/<HMAC>` und `putIfAbsent`.
- `ContactService.invite`:
  - Ist der Empfänger nicht registriert, wird über `registerUser`
    eine **Platzhalter-`UserId`** angelegt, der Exchange `INVITED`
    gespeichert und eine Mail mit
    `…/invitations/{token}?invited-by={inviter}` verschickt.
  - Für registrierte Empfänger gibt es keine Mail, nur Push.
- `ContactRepository.persist(exchange)` schreibt **zwei** Kopien:
  `{inviter}/contact-requests/{invitee}.json` und
  `{invitee}/contact-requests/{inviter}.json`. `findContactRequests(user)`
  liefert nur Einträge, die für `user` gerade etwas zu tun haben
  (`INVITED` → Eingeladener). Löschen gibt es bisher nicht.
- Der Inviter-Client wertet die `Location` der Einladung nicht aus
  (`contactRepository.sendContactRequest` gibt `void` zurück). Er merkt sich
  die Platzhalter-ID also nirgends, und das Umhängen ist für ihn unsichtbar.
- Es gibt keine Rate-Limit-Infrastruktur. Challenges werden im Speicher
  gehalten (ADR 0014), dieses Muster wird hier wiederverwendet.

**Frontend (`imagey-web`):**

- `src/api/`:
  - `GuestTokenProvider { renew(origin): Promise<GuestSession> }`,
    `unavailableGuestTokenProvider`
  - `GuestSession { origin, token, userId, expiresAt }`
  - `guestSessionStore` (nur im Speicher)
  - `createRemoteApiClient`, `repositoriesFor(origin)`,
    `setGuestTokenProvider(p)`
- `AuthenticationContext`: `user` (UUID). `email` ist **nur best effort**
  (aus `?email=` oder localStorage) und kann fehlen. Die maßgebliche Liste
  der Adressen steht im verschlüsselten Profil-Dokument.

---

## 2. F5 – Assertion ausstellen (Heimatserver)

### 2.1 Endpunkt

`POST /users/{me}/federation-assertions`, in einer neuen Methode der
`FederationResource` oder einer eigenen `FederationAssertionResource`. Die
liegt unter `{userId}/…` und **nicht** unter dem Literal `federation`, damit
`owner` greift.

```
@POST @Path("{userId}/federation-assertions") @RolesAllowed("owner")
@Consumes(APPLICATION_JSON) @Produces(APPLICATION_JSON)
Request:  { "aud": "imagey.cloud", "email": "bob@gmail.com" }
Response: 200 { "assertion": "<compact JWS>" }
```

Prüfungen in dieser Reihenfolge. Jeder Fehler ergibt **403** ohne Details.
Das betrifft nur den eingeloggten Nutzer selbst, Orakel-Schutz ist hier also
nicht nötig.

1. `federation.enabled`, sonst 404 (wie beim Key).
2. Kein Gast. Das ist durch `GuestPolicy` bereits gegeben, weil die Route
   nicht auf der Allowlist steht. Ein Test bestätigt es.
3. `aud` = `FederationDomain.normalize(aud)`, gültig und **nicht** in
   `ownDomains()`.
4. `email` ist eine gültige Adresse und `userMappingService.findUserId(email)
   == {me}` (A3).
5. `iss` ist der Host[:Port] der anfragenden Domain aus
   `DomainNameProvider`, und er muss in `ownDomains()` liegen. Kommt die
   Anfrage über einen nicht konfigurierten Host, wird abgelehnt.

### 2.2 Assertion (`FederationAssertionService.mint`, `domain/federation`)

- JWS-Header: `alg=ES256`, `kid=signingKey.keyId()`,
  **`typ=fed-assertion+jwt`**. Der eigene `typ` verhindert, dass ein anderes
  JWT als Assertion durchgeht.
- Claims: `iss`, `sub` (Adresse in Kleinbuchstaben), `aud` (genau ein Wert),
  `iat`, `exp = iat + 60 s`, `jti` = UUID.
- Signiert mit `signingKey.privateKey()` (nimbus `ECDSASigner`).

### 2.3 Tests F5 (Server)

| Test | Fälle |
|---|---|
| `FederationAssertionServiceTest` (Unit) | Header (`alg`, `kid`, `typ`), Claims, `exp - iat = 60 s`, Signatur prüfbar mit `publicKeySet()`, `jti` eindeutig |
| `FederationAssertionResourceTest` (Meecrowave) | 200 für mary mit ihrer Adresse; fremde Adresse → 403; `aud` = eigene Domain → 403; ungültiges `aud` (`a/b`, IP) → 403; Gast-Token → 403; ohne Session → 401; Flag aus → 404 (Unit) |
| Pact (aus FE, §4.4) | `ContractTest` mit Provider-State „mary is logged in“; Antwort `assertion` als String-Matcher (`^[\w-]+\.[\w-]+\.[\w-]+$`) |

---

## 3. F4 – Assertion gegen Gast-Session tauschen (Zielserver)

### 3.1 `ForeignUserMappingService` (`domain/federation`)

Gebaut wie `UserMappingService` (ADR 0007/0010):

- Key `index/foreign/<HMAC-SHA256(user.mapping.secret, domain + "\n" + address)>`,
  Inhalt die rohe `UserId`. Das `\n` trennt Domain und Adresse eindeutig.
- `Optional<UserId> find(String domain, Email address)`.
- `UserId register(String domain, Email address)`: get-or-create über
  `putIfAbsent`.
- Die Domain ist immer `FederationDomain.normalize`-t, die Adresse
  kleingeschrieben.

### 3.2 Endpunkt `POST /users/federation/sessions`

In `FederationResource` (Literal `federation`, öffentlich, `@PermitAll`):

```
Request:  { "assertion": "<JWS>", "invitationToken": "<JWT>" | absent }
Response: 200 { "token": "<guest JWT>", "userId": "<UserId on this server>", "expiresIn": 900 }
Fehler:   401 { } – immer gleich (§3.5)
```

`GuestPolicy.isPublicRoute` um `POST federation/sessions` erweitern. Im
öffentlichen CORS-Zweig dann `Allow-Methods: GET, HEAD, POST, OPTIONS`.
`Allow-Headers: content-type` bleibt und genügt für JSON. Den Preflight
deckt der `CorsPreflightFilter` schon ab.

### 3.3 Assertion prüfen (`FederationAssertionVerifier`, `domain/federation`)

In dieser Reihenfolge. Jeder Fehler ist ein `InvalidAssertion` mit einem
Grund, der nur ins Log geht:

1. `federation.enabled`.
2. Parsen als `SignedJWT`. Header `alg == ES256` (keine anderen
   Algorithmen, also auch kein `none` und kein HS256),
   `typ == fed-assertion+jwt`, `kid` vorhanden und höchstens 128 Zeichen.
3. `iss` = `FederationDomain.normalize(iss)`, gültig und **nicht** eigene
   Domain.
4. `aud` enthält genau einen Wert, und der liegt in `ownDomains()`.
5. Zeit mit 30 s Toleranz: `iat ≤ now + 30 s`, `exp > now - 30 s`,
   `exp - iat ≤ 120 s`. Eine längere Laufzeit wird abgelehnt, auch wenn
   sie korrekt signiert ist.
6. `jti` vorhanden, höchstens 128 Zeichen.
7. `sub` ist eine gültige Adresse.
8. Schlüssel: `resolver.resolve(iss, kid)`. Fehlt er, abbrechen.
9. Signatur mit `ECDSAVerifier`.
10. **Replay erst nach der Signatur:** `jti` gegen den `ReplayCache` prüfen
    (§3.6). Ist er schon bekannt, abbrechen. Sonst merken bis `exp + 30 s`.
    Wer vor der Signaturprüfung merkt, macht den Cache mit ungültigen
    Assertions voll.

Ergebnis: `VerifiedAssertion(iss, Email sub)`.

### 3.4 Gast-Session ausstellen (`GuestSessionService`, `domain/federation`)

```
GuestSession establish(VerifiedAssertion a, Optional<Token> invitationToken)
```

**Mit Einladungs-Token (erstes Einlösen, ADR 0013 Entscheidung 2 + A5):**

1. `tokenService.decode(invitationToken)`: gültig, Typ `INVITATION`.
2. `invitation.sub` gleich `a.sub`, als `Email` und ohne Beachtung der
   Groß- und Kleinschreibung. Das ist die **Sicherheitsprüfung**, denn nur
   wer das Postfach hat **und** von seinem Heimatserver bestätigt wird,
   kommt weiter.
3. `placeholder = userMappingService.findUserId(sub)`, muss vorhanden sein.
4. `userRepository.isRegistered(placeholder)` muss **false** sein. Hat die
   Adresse inzwischen ein lokales Konto auf A, scheitert die föderierte
   Einlösung. Der Nutzer soll sich dann lokal anmelden.
5. `foreignId = foreignUserMappingService.register(iss, sub)`.
6. **Umhängen:** Jeder Exchange mit `status == INVITED` und `invitee ==
   placeholder` (aus `contactRepository.findContactRequests(placeholder)`)
   wird mit `invitee = foreignId` neu gespeichert (`persist`, beide Kopien).
   **Danach** werden die beiden alten Kopien gelöscht
   (`{inviter}/contact-requests/{placeholder}.json`,
   `{placeholder}/contact-requests/{inviter}.json`).
   - Zuerst schreiben, dann löschen: Bricht der Vorgang ab, gibt es
     schlimmstenfalls ein Duplikat, aber keinen Verlust.
   - Neu in `ContactRepository`: `delete(User owner, User contact)`.
   - **Alle** offenen Einladungen dieser Adresse werden umgehängt, nicht
     nur die aus `invited-by`. Der Parameter ist nicht signiert, und
     Postfach plus Heimatserver weisen die Adresse als Ganzes nach.
7. Ein Einladungs-Token, dessen Einladungen schon umgehängt sind (zweites
   Einlösen), funktioniert weiter. Das Mapping existiert, und es gibt nur
   nichts mehr umzuhängen. Das macht den Vorgang idempotent, und ein
   abgebrochener Client kann es erneut versuchen.

**Ohne Einladungs-Token (Erneuern, A6):**

1. `foreignId = foreignUserMappingService.find(iss, sub)`. Fehlt sie,
   scheitert der Vorgang. Ein Fremder bekommt so **keine** neue Identität.

**Danach in beiden Fällen:** `tokenService.generateGuestToken(new
User(foreignId), iss)` mit `GUEST_SESSION`. Die Antwort ist `{token, userId:
foreignId, expiresIn: 900}`.

Was sich ändert: Der Gast hat jetzt unter `foreignId` einen Baum, der **nur**
`contact-requests` enthält (A5). Das ist gewollt.

### 3.5 Einheitliche Fehler (ADR 0013 Entscheidung 5)

- Jeder Fehler in §3.3 und §3.4 ergibt **401 mit leerem JSON-Body `{}`**:
  ungültige Signatur, unbekannte Domain, abgelaufen, Replay, falsches
  Einladungs-Token, andere Adresse, nicht existierender Platzhalter, lokal
  registriert, kein Mapping beim Erneuern.
- **Timing:** Alles, was mit dem Einladungs-Token zu tun hat, passiert **erst
  nach** einer gültigen Signatur (§3.3 Schritte 8–9). Wer die Existenz von
  Einladungen abfragen will, braucht also eine gültige Assertion von einem
  echten Server, für genau diese Adresse. Die Laufzeit unterscheidet sich
  danach nur noch um BlobStore-Lesezugriffe. Das genügt hier, weil die
  Signatur der eigentliche Schutz ist.
- Log (INFO): Grund und `iss`, **nie** Token, Assertion oder Adresse im
  Klartext. Die Adresse höchstens als HMAC.

### 3.6 Replay-Cache und Rate-Limit (`application/federation` oder `infrastructure/federation`)

- **`ReplayCache`:** `ConcurrentHashMap<String jti, Instant expires>`. Abgelaufene
  Einträge werden bei jedem Zugriff aufgeräumt, oder spätestens wenn
  10 000 erreicht sind.
  - Ist der Cache voll und lässt sich nichts aufräumen, wird **abgelehnt**
    (fail closed).
  - Gilt pro Instanz. Mehrere Instanzen bräuchten einen geteilten Cache,
    das passt zu ADR 0014 (Challenges im Speicher, eine Instanz). Wird im
    Code kommentiert.
- **`ClientAddress`:**
  - Ist `remoteAddr` Loopback (nginx auf demselben Host), gilt der
    **letzte** Eintrag aus `X-Forwarded-For`. Sonst `remoteAddr`.
  - Header von außen werden nie vertraut.
  - Bei der Umsetzung in der Prod-nginx-Konfiguration nachsehen, ob
    `X-Forwarded-For` gesetzt wird. Sonst ist jede Anfrage „127.0.0.1“.
- **`RateLimiter`:** Gleitendes Fenster pro Adresse, **30 Anfragen pro
  Minute** auf `POST federation/sessions` (Config
  `federation.sessions.per-minute`, Default im `@ConfigProperty`). LRU mit
  höchstens 10 000 Adressen. Darüber gibt es **429** mit `Retry-After`.
  Das ist die einzige Antwort außer 200 und 401, und sie verrät nichts.
- Das globale Limit für neue Domains gibt es schon im Resolver (F2).

### 3.7 `POST /users/{me}/foreign-principals` (A6)

```
@POST @Path("{userId}/foreign-principals") @RolesAllowed("owner")
Request:  { "domain": "imagey.cloud", "address": "alice@example.com" }
Response: 200 { "userId": "<UserId of that principal on THIS server>" }
```

- `federation.enabled`, sonst 404. Gäste bekommen 403, weil die Route
  nicht auf der Allowlist steht.
- `domain` über `FederationDomain.normalize`, nicht eigene Domain. Die
  Adresse muss gültig sein. Sonst 400.
- Ruft `foreignUserMappingService.register(domain, address)` auf.
- Die Oberfläche nutzt das erst in F7 (Bob gewährt O Zugriff auf sein
  Profil). Gebaut wird es hier, weil es zu demselben Mapping-Service gehört.
- Absichtlich **kein** Limit: Nur eingeloggte lokale Nutzer können es
  aufrufen, und ein Mapping ist ein winziges Objekt. Als bekannter Punkt
  im Code kommentieren.

### 3.8 Tests F4 (Server)

| Test | Fälle |
|---|---|
| `ForeignUserMappingServiceTest` | `register` ist idempotent; parallele `register` ergeben eine ID; `find` ist leer bei Unbekannten; Domain und Adresse werden normalisiert; dieselbe Adresse bei zwei Domains ergibt zwei IDs |
| `FederationAssertionVerifierTest` (Unit, Schlüssel lokal erzeugt, Resolver als Fake, feste `Clock`) | gültig; `alg` HS256 oder `none`; falscher `typ`; ohne `kid`; `iss` = eigene Domain; `aud` fremd oder mehrere Werte; abgelaufen, aus der Zukunft, `exp - iat` > 120 s; ohne `jti`; Resolver leer; falsche Signatur; Replay (zweimal dieselbe `jti`); eine ungültige Signatur füllt den Replay-Cache **nicht** |
| `GuestSessionServiceTest` (Meecrowave oder BlobStore-Unit) | Einlösen mit Token: Mapping entsteht, **beide** Exchange-Kopien unter `foreignId`, alte Kopien weg, Inviter sieht den Kontakt einmal (`findContactRequests`), zwei Einladungen verschiedener Inviter werden beide umgehängt; zweites Einlösen idempotent; andere Adresse im Token → Fehler; Token-Typ `LOGIN` → Fehler; Platzhalter lokal registriert → Fehler; Erneuern ohne Mapping → Fehler; Erneuern mit Mapping → dieselbe `userId` |
| `FederationSessionsResourceTest` (Meecrowave) | 200 mit Token, `userId` und `expiresIn`; der Gast-Token liest danach `GET /users/{foreignId}/contact-requests` (Allowlist aus F3); alle Fehlerfälle → **identische** 401-Antwort (Status, Body, gleiche Header-Namen); 31. Anfrage pro Minute → 429; CORS-Preflight von fremder Origin → 204 mit `POST` erlaubt; Flag aus → 404 |
| `ForeignPrincipalResourceTest` | 200 und idempotent; eigene Domain → 400; Gast → 403 |
| `ReplayCacheTest`, `RateLimiterTest`, `ClientAddressTest` | Ablauf, Kapazität (fail closed), Fenster, `X-Forwarded-For` nur hinter Loopback |
| `FederationResourceTest` (Nachtrag aus F1) | Bei `federation.enabled=false` entsteht **kein** `federation/signing-key.enc` |

Für Meecrowave-Tests mit einer „fremden“ Assertion: In `src/test/` einen
`FederationKeyFetcher`-Test-Bean (CDI-Alternative wie `MockChallengeService`)
anlegen, der für `foreign.test` einen im Test erzeugten Schlüssel liefert.
Der Test signiert die Assertion selbst.

---

## 4. F6 Schritt 2b – Echter `GuestTokenProvider` (Frontend)

### 4.1 `src/federation/FederationRepository.ts`

Eigene Funktionen statt eines Repositories über einen `ApiClient`, denn
Anfordern und Einlösen laufen bewusst über **verschiedene** Server:

```ts
export const federationRepository = {
  // Own server, cookie session (localApiClient).
  mintAssertion(userId: UserId, aud: string, email: Email): Promise<string>;
  // Foreign server, no credentials, no Authorization: the assertion is the credential.
  redeem(origin: string, assertion: string, invitationToken?: string):
    Promise<{ token: string; userId: string; expiresIn: number }>;
};
```

- `mintAssertion` → `localApiClient.fetch("/users/{userId}/federation-assertions",
  { method: "POST", … })`. Fehler → `HttpError(status)`.
- `redeem` → `fetch(parseOrigin(origin) + "/users/federation/sessions", {
  method: "POST", mode: "cors", credentials: "omit", headers: {
  "Content-Type": "application/json" }, body })`. 401 → `HttpError(401)`,
  429 → `HttpError(429)`.

### 4.2 `src/federation/federationGuestTokenProvider.ts`

```ts
export function createFederationGuestTokenProvider(
  identity: () => { userId: UserId; email?: Email } | undefined,
  repository = federationRepository,
  now = Date.now,
): GuestTokenProvider & {
  // First contact with `origin` via an invitation (F7 calls this). Same result as renew.
  redeemInvitation(origin: string, invitationToken: string, email: Email): Promise<GuestSession>;
  // The address this account uses at `origin` (F7/F8 set it from ContactEntry).
  rememberAddress(origin: string, email: Email): void;
};
```

- `renew(origin)`:
  1. `aud = new URL(origin).host`.
  2. Adresse = `rememberAddress`-Wert für `origin`, sonst `identity().email`.
     Fehlt beides, gibt es `FederationUnavailableError`.
  3. `mintAssertion` → `redeem` (ohne Einladungs-Token) → `GuestSession {
     origin, token, userId, expiresAt: now() + expiresIn * 1000 }`.
- `redeemInvitation`: wie `renew`, aber mit Einladungs-Token und
  ausdrücklicher Adresse. Merkt sich die Adresse für `origin`.
- Das Speichern im `guestSessionStore` erledigt der `RemoteApiClient` beim
  `renew`. `redeemInvitation` schreibt selbst in den Store.
- **Warum es `rememberAddress` gibt:** Das Mapping auf dem Zielserver hängt an
  **der** Adresse, mit der die Einladung eingelöst wurde. Hat ein Nutzer
  mehrere Adressen, muss das Erneuern dieselbe verwenden. Dauerhaft
  gespeichert wird sie ab F7 im `ContactEntry`. In 2b liegt sie nur im
  Speicher.
- `rememberAddress` wird beim Benutzerwechsel zusammen mit
  `guestSessionStore.clear()` geleert.

### 4.3 Verdrahtung

- In `App.tsx` an der Stelle, an der `setUser`/`setEmail` laufen:
  `setGuestTokenProvider(createFederationGuestTokenProvider(() => ({ userId:
  user, email })))`, einmal pro angemeldetem Nutzer. Die Identität wird über
  eine Ref gelesen, damit der Provider keine veralteten Werte sieht.
- `main.tsx` (DEV-Block): `window.federation = { federationRepository,
  createFederationGuestTokenProvider }` für die Tests.

### 4.4 Tests (`imagey-web`)

**Pact** (`tests/integration/federation.test.ts`), nur der Aufruf beim eigenen
Server:

- mary fordert eine Assertion für `aud = "remote.test"` mit ihrer Adresse an →
  200, `assertion` als Regex-Matcher. Provider-State „mary is logged in“.
  Das ist der Vertrag für F5 und landet in `ContractTest`.

**`page.route`** (fremde Origin `https://remote.test`, Fehler und Einlösen):

| # | Fall | Erwartet |
|---|---|---|
| 1 | `renew` | erst `POST /users/{mary}/federation-assertions` (Pact oder Route), dann `POST https://remote.test/users/federation/sessions` **ohne** Cookie und ohne `Authorization`, Body `{assertion}` ohne `invitationToken`; Ergebnis `GuestSession` mit `expiresAt = now + 900 s` |
| 2 | `redeemInvitation` | Body enthält `invitationToken`; Adresse gemerkt; der folgende `renew` verwendet sie, auch wenn `identity().email` eine andere ist |
| 3 | `identity().email` fehlt und keine gemerkte Adresse | `FederationUnavailableError`, kein Request |
| 4 | `redeem` → 401 | `HttpError(401)` beim Aufrufer |
| 5 | `mintAssertion` → 403 | `HttpError(403)`, kein Einlösen |
| 6 | Mit `repositoriesFor("https://remote.test")`: erster Request ohne Session | genau ein Anfordern + Einlösen, dann der eigentliche Request mit dem neuen Bearer (Zusammenspiel mit 2a) |
| 7 | Benutzerwechsel | gemerkte Adressen und Store leer |

### 4.5 Abnahme FE

- `npm run lint`, `tsc` und `mvn clean verify` in `imagey-web` sind grün,
  Coverage-Schwellen erfüllt.
- Die Pact-Datei enthält genau **eine** neue Interaktion (Assertion
  anfordern).

---

## 5. E2E (`imagey-e2e/tests/f4-guest-session.e2e.ts`)

Ohne Oberfläche, wie bei `f3-guest-cors.e2e.ts` über `page.evaluate(fetch …)`.
Der Prod-Bundle hat keine `window`-Hooks, deshalb prüft der Test das
**Server-Protokoll** über zwei echte Server. Den FE-Provider deckt die
Contract-Suite ab, den Ablauf mit Oberfläche bringt F7.

Vorbereitung in `tests/support`:

- `registerUser` gibt zusätzlich `userId` zurück. Sie steht im Redirect
  `/?email=…&userId=…`.
- `waitForMailLink` kann nach Pfad filtern (`/invitations/`). Bobs
  Registrierungsmail von B landet in derselben Greenmail-Mailbox.

Ablauf:

1. Alice registriert sich auf **A**, Bob auf **B** (`bob-…@e2e.test`).
2. Alice lädt Bobs Adresse über die Oberfläche ein (`inviteContact`). A
   kennt die Adresse nicht und schickt die Einladungsmail. Aus dem Link
   kommt `token`.
3. Auf Bobs Seite auf **B**:
   - `fetch("/users/{bobB}/federation-assertions", {aud: hostA, email})`
     → Assertion
   - `fetch(A + "/users/federation/sessions", {assertion, invitationToken:
     token}, credentials: "omit")` → `{token: g1, userId: bobA}`
   - `fetch(A + "/users/{bobA}/contact-requests", Bearer g1)` → enthält
     die Einladung von Alice mit Status `INVITED` und `invitee == bobA`
4. **Erneuern:** neue Assertion, Einlösen **ohne** Token → 200, gleiche
   `bobA`.
5. **Replay:** dieselbe Assertion aus Schritt 4 noch einmal → 401.
6. **Falsche Zielgruppe:** Assertion mit `aud = hostB`… Das lehnt schon B
   beim Anfordern ab (403). Stattdessen eine Assertion für einen
   **dritten** `aud` (`other.localhost:1`) bei A einlösen → 401.
7. **Fremde Adresse:** Carol registriert sich auf B, holt eine Assertion
   für ihre Adresse und löst sie mit **Bobs** Einladungs-Token ein → 401.
8. **Alice' Sicht unverändert:** Alice' Kontaktliste auf A zeigt weiter
   genau eine ausstehende Einladung. Das prüft, dass beim Umhängen keine
   doppelte Kopie entsteht.

Der Test beweist auch, dass A den Schlüssel von B über `host-gateway` holt
(F2 + F11 in echt).

---

## 6. Nicht Teil dieses Plans

- **F7:** Einladungslink ohne sofortige Registrierung (A1), Auswahlseite,
  Server-Eingabe mit Prüfung, `/federation/accept` auf B, Annehmen mit ECDH
  über die Servergrenze, `ContactEntry.ownerDomain` und gemerkte Adresse
  dauerhaft speichern, Profil-Zugriff für O über `foreign-principals`.
- **F8/F9:** Chat und Gruppen über die Servergrenze.
- Geteilter Replay-Cache und geteiltes Rate-Limit für mehrere Instanzen.

## 7. Offene Punkte für die Umsetzung

1. **`X-Forwarded-For` in Prod-nginx:** Ohne den Header greift das Rate-Limit
   pro IP nur global. Vor dem Einschalten von `federation.enabled` in Prod
   prüfen.
2. **Johnzon und Records:** Request- und Response-DTOs als Records mit
   `@JsonbProperty` bzw. Adaptern, so wie bei den bestehenden Resources.
   Das Memory zu ADR 0016 nennt die Falle mit fehlenden Adapter-Feldern.
3. **E2E Schritt 6:** Ob `other.localhost:1` als `aud` vor dem Einlösen
   schon an B scheitert, hängt von `FederationDomain.normalize` ab. Wenn ja,
   die Assertion im Test mit einem selbst erzeugten Schlüssel bauen. Den
   kennt A allerdings nicht, das Ergebnis ist also auch 401, nur aus einem
   anderen Grund. Dann den Schritt weglassen, denn der Unit-Test deckt
   `aud` ab.

## 8. Umsetzung (2026-10-07) – Abweichungen vom Plan

Alles aus §2–§5 ist gebaut und grün (Server 897 Tests, FE 279, E2E 11). Abweichungen:

- **Antworten als `JsonObject`:** Johnzon schreibt einen Record mit **einer**
  Komponente als blanken Wert (`"eyJ…"` statt `{"assertion":…}`).
  `FederationUserResource` baut `{assertion}` und `{userId}` deshalb von Hand.
  `SessionResponse` hat drei Komponenten und ist ein Record.
- **Resource-Aufteilung:** `{userId}/federation-assertions` und
  `{userId}/foreign-principals` stehen in `FederationUserResource`
  (`@Path("/")`), `sessions` in `FederationResource`.
- **Rate-Limit in den Tests:** `federation.sessions.per-minute=1000` in der
  Testkonfiguration (eine Meecrowave-Instanz für alle Klassen). Der 429-Fall
  läuft als Unit-Test mit Reflection und einem `HttpServletRequest`-Proxy.
- **Ungültiges JSON** (z. B. leerer Body) ergibt **400** vom JSON-Provider,
  nicht 401. Es verrät nichts über Assertions oder Einladungen.
- **Pact ohne Provider-State:** Der Standard-Zustand (gültiges Cookie für den
  Nutzer aus dem Pfad, Marys Testdaten) genügt, einen State „mary is logged in“
  gibt es nicht.
- **Provider-Adressen:** `rememberAddress` wird an die Generation des
  `guestSessionStore` gebunden und mit `clear()` geleert. In `App.tsx` wird der
  Provider pro `[user, email]` neu gesetzt, ohne Cleanup.
- **E2E:** `registerUser` liefert `userId` aus dem Redirect `?userId=` (der
  Wert steht nicht in localStorage, solange sich der Nutzer nicht neu angemeldet
  hat). Schritt 8 (Alice' Sicht) entfällt: Die UI zeigt ausstehende Einladungen
  nicht an. Dass nichts doppelt umgehängt wird, prüft der Test über
  `GET …/contact-requests` des Gastes vor und nach dem Erneuern.
- **Offen:** `X-Forwarded-For` in der Prod-nginx-Konfiguration (liegt nicht im
  Repo) vor dem Einschalten von `federation.enabled` prüfen (§7 Nr. 1).
