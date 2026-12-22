# Plan: Federation (ADR 0013)

Stand: 2026-10-06 · Grundlage: ADR 0013 inkl. Amendments aus ADR 0015 §6 und
ADR 0019 §7

## 1. Ziel

Ein Nutzer auf Server A (z. B. `imagey.cloud`) kann einen Nutzer auf einem
unabhängigen Server B (z. B. `secure-doc.store`, eigene Peppers, eigener
`UserId`-Raum) als Kontakt einladen, mit ihm chatten, Bilder im Chat teilen
und ihn in Gruppen aufnehmen. Dafür gibt es **keinen** Datenverkehr von Server
zu Server. Der Client des Nutzers trägt signierte, kurzlebige
Identitäts-Assertions von seinem Heimatserver zum anderen Server
(ADR 0013, Option 2).

Außerhalb des Umfangs:

- Web Push über Servergrenzen (ADR 0020). Gäste pollen.
- Beiträge zu fremden geteilten Ordnern (ADR 0013 §8). Das kommt erst als
  Folge-Ticket (F10), wenn `share-folders` gemergt ist.
- Garbage Collection verwaister Platzhalter (ADR 0013, offene Frage 5).

## 2. Lücken zwischen ADR 0013 und dem heutigen Code

Beim Abgleich mit dem Code sind sechs Punkte aufgefallen, die das ADR nicht
oder anders beschreibt. Sie werden in Ticket F0 als Amendment festgehalten,
bevor implementiert wird.

### 2.1 Der Einladungslink registriert sofort

`InvitationFilter` (`GET /invitations/{token}`) legt beim bloßen Öffnen des
Links das Konto an (`userService.create`) und setzt das Session-Cookie. ADR 0013
§2 setzt dagegen eine Einladungsseite mit der Wahl zwischen „hier registrieren“
und „ich habe schon ein Konto woanders“ voraus. Der Link muss deshalb zuerst
auf eine SPA-Seite führen. Die Registrierung passiert erst nach der Wahl, z. B.
per `POST /invitations/{token}`.

### 2.2 Die Annahme muss auf B's Origin enden, nicht auf A's

ADR 0013 §2 Schritt 4 lässt die Einladungsseite **auf A** die Assertion
einlösen. Für das Annehmen braucht Bob aber seinen privaten Main Key (ECDH für
den Chat-Key, ADR 0015) und seinen „chats“-Ordner. Beides liegt nur im Client
auf **B's** Origin (IndexedDB ist pro Origin).

Vorschlag: A's Einladungsseite leitet zu
`https://B/federation/accept#invitation=<token>&from=<A>` weiter. Das Token
steht im Fragment, erreicht also keinen Server. B's Client, der same-origin
eingeloggt ist und die Schlüssel hat,

1. lässt sich von B eine Assertion mit `aud=A` ausstellen (same-origin),
2. löst sie zusammen mit dem Invitation-Token cross-origin bei A ein
   (→ Gast-Token),
3. nimmt die Kontaktanfrage cross-origin bei A an und
4. legt den `ContactEntry` lokal auf B ab.

Damit entfällt der Rücksprung zu A samt Fragment-Weiterleitung. Die
Sicherheitsprüfung (`assertion.sub == invitationToken.sub`) bleibt unverändert.

### 2.3 Gäste wären heute `owner` ihres eigenen Pfads

`RolesFilter.hasRole("owner")` vergleicht nur `sub == {userId im Pfad}`. Ein
Gast-Token für die fremde `UserId` X wäre damit `owner` von `/users/X/...` und
könnte Devices, Dokumente, Registrierung usw. unter X anlegen. Das widerspricht
ADR 0013 §3/§4.

Lösung: Gast-Tokens bekommen den Claim `guest: <home-domain>`. Für Gäste lehnt
`RolesFilter` die Rolle `owner` grundsätzlich ab. Ausnahme ist eine explizite
Allowlist:

- `GET /users/{self}/contact-requests`, `PUT` und `DELETE
  /users/{self}/contact-requests/{contact}`: Lesen, Annehmen, Ablehnen.
  `POST` ist nicht erlaubt, ein Gast kann auf A niemanden einladen.
- später (F10) `POST /users/{self}/documents` für Ordnerbeiträge

### 2.4 Rebind betrifft auch den Speicherort der Kontaktanfrage

`ContactRepository.persist` legt den Exchange auch im Baum des Eingeladenen ab
(dort liest ihn `GET /users/{invitee}/contact-requests`). Beim Rebind auf die
`ForeignUserMapping`-ID müssen deshalb **beide** Kopien
(`{inviter}/contact-requests/{invitee}.json` und umgekehrt) unter der neuen ID
neu geschrieben und die Platzhalter-Kopien gelöscht werden. Der Gast hat danach einen minimalen Baum auf A, der nur
seine Kontaktanfragen enthält. Wurzelordner, Settings und Devices bekommt er
nie. ADR 0013 §3 („no home tree“) wird entsprechend präzisiert.

### 2.5 Der Gegenweg: Wie wird O zum ersten Mal Gast auf B?

Der Einlader O braucht eine Gast-Session auf B, um Bobs Public Profile und von
Bob geteilte Bilder zu lesen (ADR 0015 §6). O hat aber **kein**
Invitation-Token für B. ADR 0013 §4 („later requests: pure lookup“) setzt
voraus, dass das Mapping schon existiert.

Vorschlag: Ein lokaler Nutzer darf für sich selbst ein Mapping anlegen lassen,
`POST /users/{bob}/foreign-principals {domain, address}` → `UserId`, `owner`.
Bobs Client tut das beim Annehmen, bevor er O Schlüssel auf B gewährt
(Profil). Später findet O's Assertion-Einlösung bei B das Mapping per Lookup.
Neue Mappings entstehen also nur auf zwei Wegen: durch das Einlösen einer
Einladung oder auf ausdrücklichen Wunsch eines lokalen Nutzers. Ein beliebiger
Fremder kann sich keine Identität auf B erzeugen.

### 2.6 Lokales Testen

Der Key-Fetch ist laut ADR nur über `https://` erlaubt und verweigert private
IPs. Docker Compose mit zwei Servern braucht deshalb eine Test-Allowlist
(`federation.insecure-domains`), die in Produktion leer ist.

## 3. Datenmodell und Schnittstellen (Überblick)

| Neu | Wo | Zweck |
|---|---|---|
| `GET /users/federation/key` | jeder Server | öffentlicher Signierschlüssel (JWK, ES256 oder Ed25519), `Cache-Control: max-age=3600` |
| `POST /users/{me}/federation-assertions` `{aud, email}` | Heimatserver | signiertes JWT `{iss, sub=email, aud, exp=+60s, jti}`, `owner`, jede Session; Server prüft `HMAC(email) → {me}` |
| `POST /users/federation/sessions` `{assertion, invitationToken?}` | Zielserver | → `{token, userId, expiresIn}`, unauthentifiziert, rate-limited |
| `POST /users/{me}/foreign-principals` `{domain, address}` | Heimatserver | → `UserId` des Fremden (2.5), `owner` |
| `ForeignUserMapping` | Blobstore `index/foreign/<hmac(domain\|address)>` | wie `UserMappingService`, HMAC mit `user.mapping.secret` (ADR 0007), `putIfAbsent` |
| Token-Claim `guest` | `TokenService` | markiert Gast-Sessions, TTL 15 min |
| `ContactEntry.chatOrigin?`, `self?`, `profileHome?` | FE, „chats“-Dokument | Origin des Chats; die eigene fremde `UserId` dort und die Adresse; Heimat des fremden Profils (F7) |
| Public-Profile-IDs in Chat-Metadaten | FE | um eine Domain erweitert (ADR 0015 §6) |

## 4. Tickets

### F-0 – Echtes E2E-Test-Setup (Infra + Tests, L) — erstes Ticket — ERLEDIGT (main 098b27b)

Eigener Plan: `docs/plans/e2e-test-setup.md`. Die Tests werden aufgeteilt:
„ein User, ein Gerät“ bleibt bei Pact, „mehrere User oder Geräte“ läuft gegen
ein echtes Backend im Docker-Container (neues Modul `imagey-e2e`). Ohne dieses
Setup lässt sich keines der Federation-Tickets ab F7 sinnvoll abnehmen.

Jedes Ticket folgt dem Workflow aus AGENTS.md (FE + Pact → Lint → FE-Build →
BE → BE-Build). Reine Server-Tickets lassen die FE-Schritte weg.

### F0 – ADR 0013 annehmen und ergänzen (Doku, S) — ERLEDIGT 2026-10-06

- Status „Accepted“. Das Amendment A1–A8 am Ende von ADR 0013 enthält die
  Punkte 2.1–2.6 und die Entscheidungen aus §6.
- **Abnahme:** ADR gemergt, keine offene Designfrage blockiert F1–F7.

### F1 – Federation-Signierschlüssel und Schlüssel-Endpunkt (Server, S) — ERLEDIGT (main 98190a8)

Implementierungsplan: `docs/plans/f1-f2-federation-keys.md`.

- Schlüsselpaar beim ersten Start erzeugen und im Blobstore ablegen
  (`federation/signing-key`, `putIfAbsent`, damit mehrere Instanzen
  denselben Schlüssel nutzen). Rotation = Objekt löschen und neu starten.
- `FederationResource`: `GET /users/federation/key` (ADR 0013 A9),
  öffentlich, mit `Cache-Control` und `Access-Control-Allow-Origin: *`.
  Den CORS-Header braucht die Server-Validierung im Browser (F7). Unter
  `/users` braucht es weder nginx- noch `FrontendFilter`-Ausnahmen.
- Config: `federation.enabled` (Default `false`). Ein eigenes
  `federation.domain` gibt es nicht, die eigenen Domains kommen aus
  `secure-doc.urls`.
- **Abnahme:** Unit- und Integrationstest; der Endpunkt liefert einen stabilen
  JWK.

### F2 – Key-Resolver für fremde Domains (Server, M) — ERLEDIGT (main 98190a8)

Implementierungsplan: `docs/plans/f1-f2-federation-keys.md`.

- `FederationKeyResolver.resolve(domain)` mit:
  - nur `https`, DNS auflösen, private, Loopback- und Link-local-IPs
    ablehnen (außer `federation.insecure-domains`)
  - Connect- und Read-Timeout, Größenlimit, eigener begrenzter Executor
  - Positiv-Cache: `max-age` des Publishers, gedeckelt durch eine
    Obergrenze des Verifiers
  - Negativ-Cache im Sekundenbereich
  - höchstens ein Refetch bei Signaturfehler pro (Domain, Schlüssel) und
    Minute
- **Abnahme:** Tests gegen einen lokalen HTTP-Stub für Rotation,
  Negativ-Cache, SSRF-Ablehnung und Timeout.

### F3 – Gast-Autorisierung: Bearer, `guest`-Claim, CORS (Server, M) — ERLEDIGT (main d3d529d)

Implementierungsplan: `docs/plans/f11-f3-second-server-guest-auth.md`.

Kann vor F4 landen. Die Tests erzeugen Gast-Tokens direkt über
`TokenService`.

- `TokenService.generateGuestToken(user, homeDomain)` mit 15 min und Claim
  `guest`.
- `RolesFilter`:
  - `Authorization: Bearer` als Fallback zum Cookie
  - Bearer-Tokens nur mit `guest`-Claim akzeptieren
  - `owner` für Gäste nur über die Allowlist aus 2.3
- `AuthenticationTokenRefreshFilter` ignoriert Gast-Tokens, denn die
  Erneuerung läuft über eine neue Assertion.
- `CorsFilter` nur für `member`-Routen (documents, keys, messages) und die
  Gast-Allowlist: `ACAO: *`, kein `Allow-Credentials`, `Max-Age: 7200`,
  `Allow-Headers: Authorization, Access-Path, If-Match, Content-Type`,
  Expose `ETag`, eigener unauthentifizierter `OPTIONS`-Responder.
- **Abnahme:** Tests belegen:
  - Gast kann Devices, Dokumente und Settings unter der eigenen ID nicht
    anlegen.
  - Gast kann als `member` lesen und Nachrichten posten.
  - Cookie-Sessions bekommen keine CORS-Header.

### F4 – `ForeignUserMapping` und Session-Exchange (Server, L) — ERLEDIGT

Implementierungsplan (zusammen mit F6 2b): `docs/plans/f4-f5-f6b-guest-session.md`.

- `ForeignUserMappingService` (`find`, `register`), analog zu
  `UserMappingService`.
- `POST /users/federation/sessions`:
  - Assertion prüfen: Signatur via F2, `aud ==` eigene Domain, `exp`, `jti`
    über einen Replay-Cache mit 60 s
  - **mit** `invitationToken`: `sub ==` Token-Subject, Mapping anlegen,
    Rebind des `ContactExchange` inkl. Umzug des Eintrags (2.4)
  - **ohne**: nur Lookup, kein Mapping → Fehler
  - Antwort: Gast-Token (F3) und `userId`
  - **Invariante (Review F3):** Das Subject des Gast-Tokens ist **immer** die
    lokale `ForeignUserMapping`-ID, nie eine vom fremden Server behauptete ID.
    Der Server identifiziert eine Session allein über das Subject (`owner`,
    `member`, Membership-Cache, Absender); eine behauptete ID, die einer
    lokalen gleicht, wäre sonst dieser Nutzer. Die Mapping-IDs müssen aus
    demselben Raum stammen wie lokale IDs und dürfen nie kollidieren. Test in
    `GuestAccessTest`: ein Token-Austausch mit der ID eines lokalen Nutzers
    liefert die Mapping-ID, nie diese.
- Missbrauchsschutz:
  - Rate-Limit pro IP
  - globales Limit für neue `iss` pro Zeitfenster
  - einheitlicher Fehlerstatus (401) mit vergleichbarem Timing
- `POST /users/{me}/foreign-principals` (2.5).
- Pact-Interaktionen für beide Endpunkte (Consumer kommt in F6 und F7).
- **Abnahme:** ContractTest grün. Tests für Replay, falsches `aud`,
  Subject-Mismatch, abgelaufenes Token, Rebind.

### F5 – Assertion ausstellen (Server + FE, S) — ERLEDIGT

Implementierungsplan (zusammen mit F6 2b): `docs/plans/f4-f5-f6b-guest-session.md`.

- `POST /users/{me}/federation-assertions` `{aud, email}`: Rolle `owner`, nur
  Cookie-Session (keine Gäste). Jede Session ist zugelassen, auch eine nicht
  an ein Gerät gebundene (§6.2).
- Der Client schickt seine Adresse mit (§6.1). Der Server prüft
  `userMappingService.findUserId(email) == {me}` und signiert erst dann mit
  `sub = email`. Stimmt das nicht, kommt dieselbe Antwort wie bei einem
  unbekannten User (403). Die Adresse wird nicht gespeichert.
- FE: `FederationRepository.mintAssertion(aud, email)` plus Pact. Die Adresse
  kommt aus dem lokalen Login-Zustand.
- **Abnahme:** Pact und ContractTest grün. Ein Test belegt: Eine fremde
  Adresse wird abgelehnt.

### F6 – Origin-aware API-Client im Frontend (FE, M) — ERLEDIGT (Schritt 1 + 2a: main aef533a, 2b: mit F4/F5)

Implementierungsplan (Schritt 1 + 2a): `docs/plans/f6-api-client.md`.

Kann sofort parallel starten.

- Schritt 1 ist ein reiner Refactor ohne Verhaltensänderung: alle
  Repositories (`DocumentRepository`, `MessageRepository`,
  `ContactRepository`, …) laufen über einen `ApiClient(origin)` statt über
  relative `fetch`-Aufrufe.
- Schritt 2: `RemoteApiClient` mit `credentials: 'omit'` und
  Bearer-Gast-Token aus einem `GuestSessionStore`. Den Token nur im Speicher
  halten, nicht in localStorage (XSS-Risiko).
  - Erneuerung proaktiv vor Ablauf und reaktiv bei 401, jeweils einmal
    retry: F5 mint → F4 redeem.
  - `messageHooks`-Polling über diesen Client.
- **Abnahme:** Contract- und E2E-Suite unverändert grün. Neue Tests für die
  Erneuerung bei 401 (mit `page.route`, siehe Memory zu Error-Pfaden).

### F7 – Einladung mit Konto auf einem anderen Server annehmen (FE + Server, L) — ERLEDIGT (main 373b7c2)

Implementierungsplan (F7a + F7b zusammen): `docs/plans/f7-federated-invitation.md`. Statt `ownerDomain` gibt es dort `ContactEntry.chatOrigin`, `self` und `profileHome`.

Abhängig von F3–F6.

- Server: `InvitationFilter` leitet nur noch auf die SPA-Seite
  `/invitation?token=…` um. Die Registrierung übernimmt ein neuer Schritt
  (2.1). Das bestehende Registrieren per Einladung muss unverändert
  funktionieren.
- FE auf A, Einladungsseite:
  - „Hier registrieren“ (bisheriger Flow)
  - „Ich habe ein Konto auf …“ + Server als Freitext (§6.4):
    - normalisieren: Schema und Pfad entfernen, Kleinschreibung, `https`
      annehmen
    - validieren: Der Client ruft `https://<server>/users/federation/key`
      ab (Timeout ca. 5 s). Ist der Server nicht erreichbar, liefert er
      keinen gültigen Schlüssel oder ist es die eigene Domain, erscheint eine
      Fehlermeldung am Eingabefeld und es gibt keinen Redirect.
    - erst danach Redirect zu `https://B/federation/accept#…`
    - Die Prüfung dient nur der Bedienung. Die eigentliche Sicherheitsprüfung
      macht A beim Einlösen (F4).
- FE auf B, `/federation/accept`:
  - einloggen falls nötig
  - Bestätigung „Einladung von arne@imagey.cloud annehmen?“
  - Mint → Redeem → `PUT contact-requests` cross-origin
  - Foreign-Principal für O anlegen (2.5)
  - Profil-Schlüssel für O auf B gewähren
  - `ContactEntry` mit `chatOrigin` und `self` speichern
- **Abnahme:** E2E mit zwei Origins (F11). Bob auf B sieht O in der
  Chatliste. O sieht Bob nach `confirmReceipt`.

### F8 – Föderierter Chat-Betrieb (FE, M) — ERLEDIGT (main 95a0c79) – umgesetzt

Implementierungsplan: `docs/plans/f8-federated-chat.md`, Amendment A12 in ADR 0013.

- Chatliste und `ConversationView` auf B lesen und posten über den
  `RemoteApiClient` gegen A. Das Last-Modified-HEAD der Chatliste kommt aus
  dem Zeitstempel-Plan und läuft ebenfalls cross-origin.
- O auf A liest Bobs Public Profile (Name, Avatar) auf B als Gast.
- Bilder im Chat teilen in beide Richtungen: Das Dokument bleibt beim
  Teilenden, die Gewährung geht an die fremde `UserId`. Dafür bekommen
  `SharedDocumentMessage` und Thumbnails die Origin des Besitzers.
- UI-Kennzeichnung fremder Kontakte (z. B. `bob@gmail.com · secure-doc.store`).
- **Klingelsymbol pro Chat (§6.3):** in der Chatliste und im Chat-Kopf.
  - Normale Klingel, wenn Push für dieses Gerät aktiv ist und der Chat (bzw.
    die Gruppe) auf dem eigenen Server liegt.
  - **Durchgestrichene Klingel**, wenn der Chat auf einem fremden Server
    liegt (`ContactEntry.chatOrigin` gesetzt). Tooltip bzw.
    Accessible Name: „Keine Benachrichtigungen für Chats auf <server>“.
  - Achtung bei der Asymmetrie: Ein föderierter 1:1-Chat liegt beim
    Einlader. Der Einlader O bekommt also Push von seinem Server, auch wenn
    Bob als Gast schreibt. Durchgestrichen ist die Klingel nur bei Bob.
  - Ist Push auf dem Gerät aus, keine Klingel (wie heute, kein Mehrwert).
- **Abnahme:** E2E: Nachrichten und Bilder in beide Richtungen, Polling
  übersteht das Ablaufen des Gast-Tokens.

### F9 – Gruppen mit föderierten Mitgliedern (FE, S–M) — ERLEDIGT (main c1bfb29)

Implementierungsplan: `docs/plans/f9-federated-groups.md` (umgesetzt, ADR 0019 Amendment, ADR 0013 A13). Grenze: Mitglieder von anderen Servern können nicht in die Gruppe teilen und haben keinen Avatar (Access-Path ist an einen Server gebunden). Aufgehoben durch F10 (A14).

- ADR 0019 §7: Die Gruppe liegt beim Ersteller. Föderierte Mitglieder
  lesen und posten über den `RemoteApiClient`. Die Group-Invitation-Message
  trägt die Domain.
- **Abnahme:** E2E mit einer Gruppe aus zwei Mitgliedern auf A und einem
  auf B.

### F10 – Beiträge als Gast (Server + FE, M, F10a/F10b umgesetzt 2026-12-20)

Stand: F10a und F10b sind umgesetzt (ADR 0013 A14, ADR 0019 Amendment 2026-12-20, E2E `f10-guest-contributions.e2e.ts`). Server: Anhängen ohne Ordner antwortet bei fehlender Mitgliedschaft und fehlendem Ziel gleich mit 403 (statt 404 für ein fehlendes Ziel), damit die Antwort nicht verrät, welche Dokumente es gibt. Client: Der eigene Gast-Beitrag wird wie fremde mit Access-Path gelesen (`buildGroupAccessPath(..., proveOwn)`). F10c bleibt offen.

Implementierungsplan: `docs/plans/f10-guest-contributions.md` (überarbeitet 2026-12-20). F10-0 (Sicherheitsbefund beim Upload) ist durch share-folders Phase 0 erledigt. Der Plan umfasst F10a (Bilder als Gast in Gruppen, als Kopie per Anhängen ohne Ordner) und F10b (Profil-Kopie pro Gruppe, Aktualisieren durch eine neue Kopie). Gäste bekommen nur `POST {self}/documents` (Anhängen) dazu, kein `PUT` auf Dokumente oder Dateien und kein `POST …/keys`. F10c (Beiträge in fremde geteilte Ordner) ist ein eigenes Ticket. Es ist nicht mehr blockiert, seit `share-folders` auf `main` ist. Ordner in Gruppen teilen bleibt dort ein Folge-Ticket.

- Auch die Beiträge von Mitgliedern anderer Server in Gruppen (Bilder und
  Profil, F9 §8) laufen über diesen Mechanismus.

- Erst nachdem `share-folders` gemergt ist.
- Umfang: ADR 0013 §8. Die Allowlist aus F3 wird um
  `POST /users/{self}/documents` erweitert, nur mit Ordner-Ziel.

### F11 – Zweite Server-Instanz im E2E-Setup (Infra, S) — ERLEDIGT (main d3d529d)

Implementierungsplan: `docs/plans/f11-f3-second-server-guest-auth.md`.

Baut auf F-0 auf.

- Die E2E-Compose aus F-0 bekommt eine zweite Server-Instanz mit eigenem
  `root.path` und eigenen Peppers, unter `imagey.localhost` und
  `securedoc.localhost`. Beide sind in Chromium ein Secure Context.
- `federation.insecure-domains` setzen.
- `tests/support` erweitern: User auf Server A oder B registrieren.
- **Abnahme:** Beide Server laufen, die Federation-Schlüssel (`/users/federation/key`) sind
  gegenseitig abrufbar.

### F12 – `secure-doc.store` als eigenständiges Deployment (Ops, optional)

- Eigene Instanz, eigene Secrets, `secure-doc.urls` von `imagey.urls`
  trennen. Erst nach F8 sinnvoll. Bestehende `secure-doc.store`-Konten müssen
  bedacht werden (ADR 0008: keine Migration). Das ist eine eigene
  Entscheidung.

## 5. Reihenfolge

```
M0 Testbasis       F-0 (E2E-Setup) ── F-0b (kombinierte Coverage, nicht blockierend)
                        │
M1 Fundament        F0 ─┬─ F1 ── F2 ─┐
                        ├─ F3 ───────┤
                        ├─ F6 (Schritt 1) ─┐
                        └─ F11 ──────┤     │
M2 Gast-Session                   F4, F5 ──┤
M3 Kontakt über Servergrenzen             F6 (Schritt 2) ── F7
M4 Chat & Gruppen                                           F8 ── F9
später                                                      F10, F12
```

Jeder Meilenstein ist einzeln mergebar. Bis F7 bleibt Federation hinter
`federation.enabled=false` unsichtbar.

## 6. Entscheidungen (für F0)

1. ~~**`UserId → Email` auf dem Heimatserver.**~~ **Entschieden
   (2026-10-06):** Der Client schickt die Adresse mit. Der Server prüft
   `HMAC(email) → UserId == {me}` und signiert erst dann. Es entsteht keine
   neue Klartext-Speicherung (siehe F5).
2. ~~**Assertion nur für gebundene Sessions (ADR 0018)?**~~ **Entschieden
   (2026-10-06):** Nein, jede Session darf eine Assertion anfordern. Das
   E-Mail-Postfach ist ohnehin der Vertrauensanker für Einladungen und den
   lokalen Login. Eine Bindung ans Gerät würde keine echte Grenze ziehen.
   Wird im ADR-Amendment (F0) festgehalten.
3. ~~**Push bei fremden Chats.**~~ **Entschieden (2026-10-06):** kein Push
   für Chats auf fremden Servern. Ein Klingelsymbol pro Chat ist
   durchgestrichen, wenn der Chat auf einem fremden Server liegt (F8).
4. ~~**Domain-Eingabe in F7.**~~ **Entschieden (2026-10-06):** Freitext,
   danach prüft der Client über `/users/federation/key`, ob der Server existiert und
   erreichbar ist (F7).
5. **Entschieden (2026-10-06):** Die Vorschläge 2.2 (Annahme endet auf B's
   Origin), 2.3 (`guest`-Claim + Allowlist) und 2.5
   (`POST …/foreign-principals`) werden übernommen. Sie gehen zusammen mit
   2.1, 2.4 und 2.6 in das Amendment zu ADR 0013 (F0). Damit ist keine
   Designfrage mehr offen.
