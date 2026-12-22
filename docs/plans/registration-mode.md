# Ticket: Registrierung serverseitig konfigurierbar

Stand: 2026-12-19 · Branch: feature/disable-registration · umgesetzt, Review eingearbeitet (E2E nicht gelaufen)

## 1. Ziel

Der Betreiber eines Servers legt per Konfiguration fest, wer ein Konto anlegen
darf. Heute legen beide Wege immer ein Konto an:

- **Selbstregistrierung**: `POST /users/verifications` mit unbekannter Adresse
  → Registrierungsmail → `GET /registrations/{token}` legt das Konto an
  (`UserService.startAuthenticationProcess`, `RegistrationFilter`).
- **Einladung**: `POST /users/{id}/contact-requests` an eine unbekannte Adresse
  → Einladungsmail → `GET /invitations/{token}` → `POST
  /invitations/{token}/registration` legt das Konto an (`ContactService.invite`,
  `InvitationFilter`).

## 2. Entscheidungen

| Frage | Entscheidung |
|---|---|
| Modi | `open` (wie heute), `invite` (nur Einladungen legen Konten an), `closed` (niemand legt Konten an, bestehende Nutzer melden sich weiter an) |
| Wer darf im Modus `invite` einladen? | jeder registrierte Nutzer, kein Admin-Konzept |
| Scope | global für den Server, kein Override pro Domain (lässt sich später ergänzen) |
| Konfiguration | MicroProfile Config `registration.mode`, Bean `RegistrationSettings` analog zu `FederationSettings` |
| **Default** | **`invite`**: sicherer Default. Tests, Docker-Compose und E2E setzen `open` explizit (§5) |
| Unbekannte Adresse in `invite`/`closed` | `POST /users/verifications` antwortet **403** und verschickt keine Mail. Das Frontend zeigt einen Hinweis |
| Frontend erfährt den Modus | **nur aus der 403**. Kein `GET /config`, kein OPTIONS, kein `GET /users/verifications/{email}` (die Adresse käme in Pfad und Access-Log, und ein spurloses Orakel für „registriert ja/nein“ wäre öffentlich) |
| Einladen in `closed` | Kontaktanfrage an eine **unbekannte** Adresse → **403**, keine Mail. An bekannte Nutzer wie bisher |
| Schon ausgestellte Links nach einem Moduswechsel | der Modus wird **beim Einlösen** geprüft → Weiterleitung auf `/join#error=…` (siehe §3). Der Schalter wirkt sofort, auch auf bis zu 7 Tage alte Einladungen |

Bewusst verworfen: ein Discovery-Endpunkt (`GET /config` bzw.
`/registration-policy`) und die Trennung von Login und Registrierung mit
`OPTIONS /registrations`. Beides lässt sich später nachrüsten, falls das
Frontend den Modus vor dem Absenden kennen soll.

## 3. Verhalten je Endpunkt

| Endpunkt | open | invite | closed |
|---|---|---|---|
| `POST /users/verifications` bekannte Adresse | 202 + Login-Mail | 202 + Login-Mail | 202 + Login-Mail |
| `POST /users/verifications` unbekannte Adresse | 201 + Registrierungsmail | **403**, keine Mail | **403**, keine Mail |
| `GET /registrations/{token}` | Konto anlegen, Redirect `/` | **Redirect `/join#error=registration-closed`** | **Redirect `/join#error=registration-closed`** |
| `POST /users/{id}/contact-requests` an bekannte Adresse | wie heute | wie heute | wie heute |
| `POST /users/{id}/contact-requests` an unbekannte Adresse | Einladungsmail | Einladungsmail | **403**, keine Mail, kein Eintrag |
| `GET /invitations/{token}` | Redirect `/join#…` | Redirect `/join#…` | **Redirect `/join#error=invitations-closed`** |
| `POST /invitations/{token}/registration` | Konto anlegen, 303 | Konto anlegen, 303 | **303 auf `/join#error=invitations-closed`** |
| `POST /users` (Schlüssel ablegen) | unverändert, braucht das Session-Cookie aus einem der Wege oben | unverändert | unverändert |

Die Link-Routen antworten nicht mit 403, sondern leiten auf `/join#error=…` weiter (Review-Befund 1): der Link kommt aus einer Mail und der Browser soll eine Seite der App zeigen, nicht die Fehlerseite des Containers. Ungültige Token bleiben 403. Ein Body mit Fehlercode ist nicht nötig. Auf `POST /users/verifications`
bedeutet 403 nur „Registrierung nicht möglich“. Auf
`POST /users/{id}/contact-requests` kann ein berechtigter Aufrufer (eigene
`userId`) ansonsten keine 403 bekommen.

## 4. Umsetzung

Reihenfolge nach AGENTS.md: Frontend + Pact → Lint → FE-Build → Backend → BE-Build → E2E.

### Frontend (`imagey-web`)

- `AuthenticationRepository.startAuthentication`: 403 als eigenes Ergebnis
  (z. B. `RegistrationClosedError`) statt allgemeinem Fehler.
- Login-/Startseite: bei 403 Hinweis „Für diese Adresse gibt es noch kein
  Konto. Registrierung ist auf diesem Server nur auf Einladung möglich.“
  (i18n de/en). Den Unterschied zwischen invite und closed kennt das Frontend
  nicht, der Text passt für beide.
- Kontakt einladen (`ContactRepository`): bei 403 Hinweis „Auf diesem Server
  können keine neuen Nutzer eingeladen werden.“
- `/join#error=registration-closed|invitations-closed`: Hinweis statt
  Fehlerseite; die Filter leiten dorthin weiter.
- Pact: Interaktionen mit Provider-State „registration mode is invite“ bzw.
  „closed“ für `POST /users/verifications` (unbekannt → 403) und
  `POST /users/{id}/contact-requests` (unbekannt → 403). Die Filter-Routen
  (`/registrations`, `/invitations`) sind Redirects und laufen nicht über Pact.

### Backend (`imagey-server`)

- `domain/user/RegistrationSettings` (`@ApplicationScoped`):
  `@ConfigProperty(name = "registration.mode", defaultValue = "invite")`,
  Enum `RegistrationMode { OPEN, INVITE, CLOSED }` mit
  `allowsSelfRegistration()` (nur OPEN) und `allowsInvitations()` (OPEN, INVITE).
  Ein unbekannter Wert lässt den Start fehlschlagen (Enum-Konvertierung), er
  fällt nicht still auf einen Default zurück.
- `UserService.startAuthenticationProcess`: im Zweig „nicht registriert“ ohne
  `allowsSelfRegistration()` → `ForbiddenException`, keine Mail.
- `RegistrationFilter`: ohne `allowsSelfRegistration()` → `SC_FORBIDDEN`,
  bevor das Token dekodiert wird.
- `ContactService.invite`: im Zweig „Eingeladener unbekannt“ ohne
  `allowsInvitations()` → `ForbiddenException`, bevor eine Mail oder ein
  Eintrag entsteht.
- `InvitationFilter`: ohne `allowsInvitations()` → `SC_FORBIDDEN` für beide
  Routen.
- ContractTest: Provider-States setzen den Modus. `RegistrationSettings`
  braucht dafür einen Test-Hook, oder der State-Handler setzt den Wert über
  eine Config-Source, siehe die Lösung für `FederationSettings`.
- Unit-Tests je Stelle und Modus. Checkstyle und Coverage-Gate.
- Kommentar in `src/main/resources/META-INF/microprofile-config.properties`
  wie bei `federation.enabled`: Schlüssel, Werte, Default. Den Wert **nicht**
  dort setzen.

### Konfiguration der Umgebungen

- `imagey-server/src/test/resources/META-INF/microprofile-config.properties`:
  `registration.mode=open` (bestehende Tests bleiben grün).
  Modus-spezifische Tests überschreiben ihn.
- `docker-compose.yml` (Root, lokales Testen): `-Dregistration.mode=open`.
- `imagey-e2e/docker-compose.yml` (Server A und B): `-Dregistration.mode=open`.
- Produktion (imagey.cloud / secure-doc.store): Wert bewusst wählen und im
  Deploy-Env setzen. Ohne Eintrag gilt `invite`. **Vor dem Deploy klären**,
  sonst ist die Selbstregistrierung live plötzlich zu.

### E2E (`imagey-e2e`)

Kein Pflichtteil: Das Verhalten betrifft einen Client und ist über
Pact/ContractTest abgedeckt. Optional ein Smoke-Test „Einladung in `invite`
funktioniert Ende zu Ende“, dafür bräuchte es einen dritten Server oder einen
Neustart mit anderem Modus. Erst einmal nicht.

## 5. Akzeptanzkriterien

- [x] Ohne Konfiguration gilt `invite`: unbekannte Adresse → 403, keine Mail;
      Einladung legt ein Konto an.
- [x] `open` verhält sich exakt wie heute.
- [x] `closed`: weder Selbstregistrierung noch Einladung legen ein Konto an,
      Login bestehender Nutzer funktioniert.
- [x] Ein Moduswechsel macht schon ausgestellte Registrierungs- und
      Einladungslinks sofort ungültig (Hinweisseite statt Fehlerseite).
- [x] Ein ungültiger Wert für `registration.mode` verhindert den Start.
- [x] Das Frontend zeigt bei 403 einen verständlichen Hinweis statt eines
      generischen Fehlers.
- [ ] FE-Lint, `tsc`, FE- und BE-Build mit Coverage grün, E2E-Suite grün
      (mit `open`).

## 6. Offen / außerhalb

- Föderierte Einladung (F7): entschieden in ADR 0025. Im Modus `closed`
  kommen auch keine neuen föderierten Gäste hinzu, bekannte Gäste melden sich
  weiter an. `GuestSessionService.redeemInvitation` prüft den Modus beim
  Einlösen.
- Admin-Konzept (nur bestimmte Nutzer dürfen einladen) und Allowlist für
  E-Mail-Domains: bewusst nicht in diesem Ticket.
- Override pro Domain (`registration.mode.<domain>`): erst, wenn Imagey und
  Secure Doc unterschiedlich laufen sollen.
