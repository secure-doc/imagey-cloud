# Implementierungsplan: F7 – Einladung mit einem Konto auf einem anderen Server annehmen

Stand: 2026-10-08 · Basis: `main` (F-0 bis F6, F11) · Grundlage: ADR 0013 Amendment
A1, A2, A5, A6, A8, ADR 0015 §6, ADR 0016 · Gesamtplan `docs/plans/federation.md`

F7a und F7b werden **zusammen** umgesetzt, als ein Branch und ein PR. Der Plan
trennt sie trotzdem, weil F7a den bestehenden lokalen Ablauf ändert und für sich
grün sein muss, bevor F7b darauf aufbaut. Am besten zwei Commits.

## 0. Ergebnis

Alice (auf A) lädt `bob@…` ein. Bob hat ein Konto auf B.

1. Bob öffnet den Einladungslink und landet auf einer **Auswahlseite** auf A.
   Er wählt „Ich habe ein Konto auf einem anderen Server“ und gibt `B` ein.
2. A prüft B im Browser und leitet zu B weiter.
3. Auf B, eingeloggt, bestätigt Bob die Einladung. Sein Client löst sie bei A
   als Gast ein, nimmt sie an, legt Alice auf B als fremden Nutzer an, gibt
   ihr sein Profil frei und speichert den Kontakt.
4. Alice' Client holt die Annahme ab, wie bisher (Leg 3). **Beide sehen den
   anderen mit Namen in der Kontaktliste.**

Nicht in F7 (sondern F8): Chat-Ansicht und Nachrichten über die Servergrenze,
Avatar und aktuelles Profil des fremden Kontakts, durchgestrichene Klingel.
F7 sorgt nur dafür, dass fremde Einträge die bestehenden Seiten **nicht
kaputt machen** (§4.7).

---

## 1. Ist-Zustand (relevant)

**Einladung, Server:**

- `ContactService.invite` legt für einen unbekannten Empfänger eine
  Platzhalter-`UserId` an und mailt
  `{domain}/invitations/{token}?invited-by={inviter}`. Das Token ist ein
  `INVITATION`-JWT mit `sub` = Adresse, gültig eine Woche.
- `InvitationFilter` (`@WebFilter("/invitations/*")`, **jede Methode**):
  Token prüfen → `userMappingService.registerUser(email)` →
  `userService.create(user)` → Session-Cookie → Redirect
  `/?email=…&userId=…&inviter=…`. Das Konto entsteht also schon beim
  **Öffnen** des Links. Link-Scanner in Mail-Programmen können das auslösen.
- `FrontendFilter` lässt `/invitations` durch. Jeder unbekannte Pfad geht an
  die SPA.

**Einladung, Frontend:**

- `App.tsx` wertet `?email&userId&inviter` aus und führt durch Registrierung
  (Passwort, Gerät) und Annehmen. `authentication.test.ts` „new user
  registers via invite link and accepts the invitation“ und E2E `E2` decken
  das ab.
- Annehmen: `contactService.acceptContactRequest(userId, invitation, ownEmail,
  ownPublicProfile, settings, mainKeyPair)`:
  1. `deriveChatKey(myPriv, inviterPub, chatId, inviterId, **userId**)`
  2. `ContactEntry` mit `pending: { chatKey, publicProfiles }` im eigenen
     „chats“-Dokument
  3. `documentService.shareDocument(userId, ownPublicProfile, **contactId**,
     chatKey)` legt einen Key-Eintrag mit `kid = contactId` an
  4. `contactRepository.acceptContactRequest(userId, contactId, myPub,
     wrappedChatKey, ppId, encryptContactInfo({name, email}, chatKey))`
- Abholen (Leg 3, Inviter): `receiveContactRequest` leitet mit
  `request.invitee` ab, legt das Chat-Dokument an, gibt das eigene Profil an
  `invitee` frei und bestätigt.
- `readInvitationInfo(request, ownEmail)` entschlüsselt die `contactInfo`
  des Inviters mit `deriveInvitationKey(ownEmail, chatId)`.
- `ContactEntry`: `userId, chatId, owner, name, email?, avatarId?,
  profileRevision, pending?`.

**Federation (auf `main`):**

- `repositoriesFor(origin)` und `RemoteApiClient` mit Erneuerung.
- `federationGuestTokenProvider`: `renew(origin)`,
  `redeemInvitation(origin, token, email)` → `GuestSession { origin, token,
  userId, expiresAt }`, `rememberAddress(origin, email)` (nur im Speicher).
- `POST /users/{me}/foreign-principals {domain, address}` → `{userId}`.
- `GET /users/federation/key` (404, wenn das Flag aus ist).

---

## 2. Entscheidungen

Alles, was vom ADR-Wortlaut abweicht, kommt als Amendment **A11** in ADR 0013
(§6).

1. **Auswahlseite liegt unter `/join`** und nicht unter `/invitation`. Der
   Name `/invitation` verwechselt sich zu leicht mit dem Server-Präfix
   `/invitations` im `FrontendFilter`.
2. **Das Token geht im Fragment** an die Auswahlseite:
   `/join#token=…&invited-by=…`. So steht es nicht im Referer und nicht in
   Server-Logs der SPA-Route. Im Mail-Link selbst steht es weiter im Pfad, wie
   heute.
3. **„Hier registrieren“ ist ein Formular-POST** (`<form method="post"
   action="/invitations/{token}/registration">`) und kein `fetch`.
   - Das Konto entsteht erst nach einem bewussten Klick, nicht mehr beim
     Öffnen des Links. Link-Scanner registrieren also niemanden mehr.
   - Der Server antwortet wie heute mit Cookie und Redirect (`303`), der
     restliche Ablauf in `App.tsx` bleibt unverändert.
   - Es ist kein Pact nötig (Navigation, wie bei `/registrations/{token}`).
     Abgedeckt wird es durch Server-Tests und E2E.
4. **Die Auswahlseite zeigt keinen Namen des Einladenden.** Ohne Login gibt
   es nur die `UserId` aus `invited-by`, und die `contactInfo` ist
   verschlüsselt. Die Seite zeigt die eingeladene Adresse. Sie steht im
   Token-Payload, den der Client ohne Prüfung dekodieren kann; das ist nur
   eine Anzeige. Wer einlädt, steht in der Mail.
5. **Die zweite Option gibt es nur, wenn der eigene Server föderiert.** Die
   Seite prüft dafür, ob `GET /users/federation/key` mit 200 antwortet.
   Bei 404 wird die Option ausgeblendet.
6. **Server-Eingabe:** wie A2. Normalisieren: Schema und Pfad weg,
   Kleinschreibung. `https` wird angenommen, `http` nur bei `*.localhost`
   (E2E, wie `parseOrigin`). Prüfen per `fetch(origin +
   "/users/federation/key", { credentials: "omit" })` mit 5 s Timeout:
   Erwartet wird 200 mit einem JWK Set mit mindestens einem EC-Schlüssel.
   Der eigene Server wird abgelehnt.
7. **Weiterleitung zu B:**
   `https://B/federation/accept#token=…&invited-by=…&from=<Origin von A>`.
8. **Auf B überlebt die Einladung einen Login:**
   - Die Seite legt `{token, invitedBy, from, savedAt}` in `localStorage`
     (`imagey.pendingFederatedInvitation`) und entfernt das Fragment sofort
     aus der URL (`history.replaceState`).
   - Grund: Der Login per Mail-Link endet über `AuthenticationFilter` auf
     `/?email=…&userId=…`, also auf einer anderen URL. Die Einladung muss
     deshalb gespeichert werden, **bevor** die Anmeldung beginnt (§7.1).
   - Der Eintrag wird nach Annahme, Ablehnung oder nach **1 h** gelöscht.
     Das Token ist ein Bearer-Geheimnis, also so kurz wie möglich halten.
9. **Der Profil-Verweis reist verschlüsselt in `contactInfo`** (ADR 0016).
   - Bob schickt beim Annehmen `{ name, email, home: { origin: B, userId:
     bobB } }`, verschlüsselt mit dem Chat-Key.
   - A bekommt Bobs B-Identität dadurch **nicht** im Klartext.
   - Es gibt **keine Schema-Änderung am Server**: `publicProfileId` im
     Exchange bleibt die Profil-ID, die zusammen mit `home` eindeutig ist.
10. **Adressen:**
    - **Bob** löst mit der Adresse ein, an die die Einladung ging. Standard
      ist `identity.email`. Bob kann sie auf der Seite ändern, falls er
      mehrere hat. Die Adresse kommt in seinen `ContactEntry`
      (`selfAddress`) und wird beim App-Start über `rememberAddress`
      wieder geladen.
    - **Alice** ist auf B unter der Adresse aus ihrer `contactInfo`
      angelegt. Das ist ihre `ownEmail` beim Einladen. Bob liest sie dort.
      Fehlt sie, legt Bob **kein** Mapping an und gibt sein Profil nicht
      frei. Alice sieht dann nur den Namen aus der `contactInfo`, das ist
      die dokumentierte Einschränkung.

---

## 3. F7a – Auswahlseite (zuerst, eigener Commit)

### 3.1 Server: `InvitationFilter`

| Anfrage | Verhalten |
|---|---|
| `GET /invitations/{token}?invited-by=X` | Token prüfen (Typ `INVITATION`, gültig), sonst **403** wie heute. **Kein** Konto, **kein** Cookie. `302` → `/join#token={token}&invited-by={X}` (Werte URL-kodiert). |
| `POST /invitations/{token}/registration` (Formularfeld `invited-by`) | Was heute der GET macht: `registerUser` → `create` → Cookie → `303` → `/?email=…&userId=…&inviter=…`. Ungültiges Token → 403. |
| andere Methoden oder Pfade unter `/invitations/` | 405 bzw. 404 |

- `invited-by` wird wie bisher nur durchgereicht und nicht vertraut.
- `InvitationTest` (Server) anpassen: GET erzeugt **kein** Konto und kein
  Cookie (neuer Test), POST erzeugt beides (bisherige Fälle).
- `FrontendFilter` bleibt unverändert, denn `/invitations` ist schon ein
  Präfix und `/join` geht an die SPA.

### 3.2 Frontend: Seite `src/pages/Join.tsx`, Route `/join`

- Die Route liegt außerhalb der Login-Pflicht, so wie heute der Einstieg
  ohne Session funktioniert.
- Aus dem Fragment lesen: `token`, `invited-by`. Fehlt etwas, Hinweis
  „Ungültiger Einladungslink“.
- Anzeige: „Du wurdest zu {App-Name} eingeladen ({adresse})“. Die Adresse
  stammt aus dem dekodierten Token-Payload (`sub`), nur zur Anzeige.
- **Option 1 „Hier ein Konto anlegen“:** verstecktes Formular, Submit-Button.
- **Option 2 „Ich habe schon ein Konto auf einem anderen Server“** (nur wenn
  `federationAvailable`):
  - Textfeld (Platzhalter `secure-doc.store`) und Button „Weiter“.
  - `normalizeServer(input)` → Origin oder Fehler „Ungültige
    Server-Adresse“.
  - `verifyServer(origin)` → ok oder Fehler „Unter dieser Adresse wurde kein
    kompatibler Server gefunden“. Der eigene Server ergibt „Das ist dieser
    Server – bitte Option 1 wählen“.
  - Bei Erfolg: `location.assign(origin + "/federation/accept#token=…&invited-by=…&from=" + location.origin)`.
- Die Hilfsfunktionen kommen nach `src/federation/server.ts`:
  - `normalizeServer(input: string): string`, wirft bei ungültiger Eingabe
  - `verifyServer(origin: string, fetchImpl = fetch): Promise<"ok" |
    "unreachable" | "invalid">`
  - `federationAvailable(): Promise<boolean>`
- i18n: Texte in die bestehenden Übersetzungsdateien, `npm run i18n:check`.

### 3.3 Tests F7a

**Contract-Suite (`imagey-web`):**

| Test | Fälle |
|---|---|
| `join.test.ts` | Seite zeigt die Adresse aus dem Token; Option 1 sendet ein Formular an `/invitations/{token}/registration` mit `invited-by` (über `page.route` abgefangen, Redirect auf `/?email=…` → bestehender Registrierungsablauf startet); ohne Fragment → Hinweis |
| | Option 2 ausgeblendet, wenn `GET /users/federation/key` → 404 (Route) |
| | Server-Eingabe: `HTTPS://Secure-Doc.Store/foo` wird zu `https://secure-doc.store`; `a b`, `ftp://x`, leere Eingabe → Fehler; Prüfung 200 mit Key → Weiterleitung mit korrektem Fragment (`page.route` auf das Ziel); 404, Timeout, Nicht-JSON, JWK-Set ohne Schlüssel → Fehlermeldung; eigene Origin → Hinweis |
| `authentication.test.ts` | „new user registers via invite link…“: Einstieg über `/join#…` und Klick auf Option 1 statt direkt über `/?email=…` |

`GET /users/federation/key` beim eigenen Server ist ein **Pact**-Fall
(Erfolg). Den 404-Fall deckt `page.route` ab.

**Server:** `InvitationTest` wie in §3.1.

**E2E:**

- `e2-invitation.e2e.ts`: Der Helper `inviteNewUser`/`acceptInvitation` in
  `tests/support/users.ts` klickt zusätzlich „Hier ein Konto anlegen“. Der
  Test bleibt grün.
- Neu: Der Einladungslink erzeugt beim Öffnen **kein** Konto. Nach `goto(link)`
  hat Greenmail keine neue Mail bekommen, und ein erneutes Einladen derselben
  Adresse durch einen zweiten Nutzer verschickt wieder eine Einladungsmail.
  Damit ist belegt, dass der Empfänger nicht registriert ist.

---

## 4. F7b – Annehmen auf B

### 4.1 `ContactEntry` erweitern (`src/document/DocumentMetadata.ts`)

```ts
export interface ContactEntry {
  userId: string;          // the contact's UserId ON THE CHAT'S SERVER
  chatId: string;
  owner: string;           // chat owner's UserId on the chat's server
  …                        // unchanged
  // ADR 0013 (F7): where the chat lives, if not on this server (origin, e.g.
  // "https://imagey.cloud"). Absent = own server (all existing entries).
  chatOrigin?: string;
  // Own UserId on `chatOrigin` (ForeignUserMapping there) and the address it is
  // bound to - needed to renew the guest session (rememberAddress).
  self?: { userId: string; address: string };
  // Where the contact's public profile lives, if not on the chat's server:
  // the contact's home server and UserId there (from the encrypted contactInfo).
  profileHome?: { origin: string; userId: string };
}
```

- **Bob** auf B für Alice: `userId = aliceA`, `owner = aliceA`, `chatOrigin
  = A`, `self = { bobA, bobAddress }`. Kein `profileHome`, denn Alice'
  Profil liegt auf A, wo auch der Chat ist.
- **Alice** auf A für Bob: `userId = bobA`, `owner = aliceA`, kein
  `chatOrigin`, `profileHome = { B, bobB }`.

Kein Feld heißt `ownerDomain`. Der Plan in `federation.md` wird angepasst.

### 4.2 `contactInfo` erweitern (ADR 0016)

`ContactInfo` bekommt das optionale Feld `home?: { origin: string; userId:
string }`. Beim Verschlüsseln und Entschlüsseln wird es durchgereicht, ein
unbekanntes Feld wird ignoriert. Ein älterer Client sieht also nur `name`
und `email`. Bob setzt es beim Annehmen über einen fremden Server.

### 4.3 Annehmen parametrisieren (`src/contact/ContactService.ts`)

`acceptContactRequest` bekommt einen optionalen Kontext statt einer
Kopie des Codes:

```ts
interface AcceptContext {
  contacts: ContactRepository;   // where the exchange lives (local or repositoriesFor(A).contacts)
  selfId: UserId;                // own UserId THERE (local: userId; federated: bobA)
  profileGrantee: UserId;        // whom to share the own profile with HERE (local: inviter; federated: aliceB)
  chatOrigin?: string;           // federated: A
  selfAddress?: string;          // federated: address used for the redemption
  home?: { origin: string; userId: string }; // federated: { location.origin, userId }
}
```

Änderungen im Ablauf (§1):

- `deriveChatKey(…, inviterId, **ctx.selfId**)`. **Kritisch:** Alice leitet
  in Leg 3 mit `request.invitee` ab, also mit `bobA`. Bob muss mit derselben
  ID ableiten, sonst passen die Chat-Keys nicht zusammen. E2E und ein
  Unit-Test sichern das ab (§4.8).
- `makePublicProfiles(ctx.selfId, ownPpId, inviterId, inviterPpId)`.
- `ContactEntry` mit `chatOrigin` und `self` (§4.1).
- `shareDocument(userId, ownPublicProfile, **ctx.profileGrantee**, chatKey)`:
  Der Key-Eintrag liegt auf B, mit `kid = aliceB`.
- `ctx.contacts.acceptContactRequest(**ctx.selfId**, inviterId, myPub,
  wrapped, ppId, encryptContactInfo({ name, email: selfAddress ?? ownEmail,
  home }, chatKey))`.

Die lokale Variante ruft mit `{ contacts: contactRepository, selfId: userId,
profileGrantee: invitation.inviter }` auf. Ihr Verhalten ist byte-gleich zu
heute, denn der bestehende Pact-Test bleibt unverändert.

### 4.4 Abholen beim Inviter (Leg 3, Alice auf A)

`receiveContactRequest`: Nach dem Entschlüsseln der `contactInfo` (Chat-Key)
wird ein vorhandenes `home` als `profileHome` in den neuen `ContactEntry`
übernommen. Sonst ändert sich nichts. Chat-Dokument, Profilfreigabe an `bobA`
und `confirmReceipt` laufen wie gehabt auf A.

### 4.5 Seite `src/pages/FederationAccept.tsx`, Route `/federation/accept` (auf B)

Ablauf:

1. **Fragment übernehmen** (Entscheidung 8): in `localStorage` speichern,
   Fragment aus der URL entfernen. Ohne Fragment und ohne gespeicherten
   Eintrag: Hinweis „Keine Einladung gefunden“.
2. **Login:** Die Route liegt hinter der bestehenden Authentifizierung.
   Der Rücksprung nach dem Login ist in §7.1 beschrieben.
3. **Adresse wählen** (§7.2): Auswahlliste aus `profile.emails` (das Profil
   wird für das öffentliche Profil ohnehin geladen,
   `publicProfileService.loadProfileAndEnsurePublicProfile`). Vorausgewählt
   ist `identity.email`, wenn sie in der Liste steht, sonst der erste
   Eintrag. Dazu kommt die Option „andere Adresse“ mit Textfeld und dem
   Hinweis „Adresse, an die die Einladung ging“.
4. **„Einladung anzeigen“:**
   - `provider.redeemInvitation(from, token, adresse)` →
     `GuestSession{userId: bobA}`.
   - Das hängt die Einladung auf A schon auf Bob um. Das ist unkritisch:
     Sie bleibt `INVITED`, und ablehnen geht weiterhin.
   - Danach `repositoriesFor(from).contacts.getContactRequests(bobA)` →
     `INVITED`-Eintrag mit `inviter == invitedBy` (sonst der einzige; mehrere
     ohne passenden → Auswahl).
   - `readInvitationInfo(request, adresse)` → Alice' Name und Adresse.
   - 401 beim Einlösen ergibt „Die Einladung konnte nicht bestätigt werden.
     Stimmt die Adresse?“ Der Server sagt bewusst nicht, warum.
5. **Bestätigung:** „{Name} ({adresse}) auf {Host von A} lädt dich ein.“
   [Annehmen] [Ablehnen]. Fehlt das eigene öffentliche Profil oder der
   Anzeigename, kommt der bestehende `DisplayNamePrompt` wie beim lokalen
   Annehmen.
6. **Annehmen** (`contactService.acceptForeignInvitation`, neue dünne
   Funktion über §4.3):
   1. **Alice auf B anlegen:** Ist Alice' Adresse aus der `contactInfo`
      bekannt, `POST /users/{bobB}/foreign-principals { domain: host(from),
      address }` → `aliceB`. Sonst gibt es keine Profilfreigabe (Entscheidung
      10), und `profileGrantee` entfällt (Profil-Teilen auslassen).
   2. `acceptContactRequest` mit `{ contacts: repositoriesFor(from).contacts,
      selfId: bobA, profileGrantee: aliceB, chatOrigin: from, selfAddress,
      home: { origin: location.origin, userId: bobB } }`.
   3. `provider.rememberAddress(from, selfAddress)`.
   4. Gespeicherten Eintrag löschen und zur Chatliste navigieren.
7. **Ablehnen:** `repositoriesFor(from).contacts.declineContactRequest(bobA,
   aliceA)` (Gast-`DELETE`, auf der Allowlist), Eintrag löschen, zur
   Startseite.

Neues Repository für `foreign-principals`:
`federationRepository.registerForeignPrincipal(userId, domain, address)`
(lokal, Pact).

### 4.6 Adressen beim App-Start wieder laden

Beim Laden des „chats“-Dokuments, an der Stelle, an der heute die Liste
geladen wird, wird für jeden `ContactEntry` mit `chatOrigin` und `self`
`provider.rememberAddress(chatOrigin, self.address)` aufgerufen. So
funktioniert das Erneuern nach einem Reload. Es läuft auch nach
`guestSessionStore.clear()` erneut, also nach einem Benutzerwechsel.

### 4.7 Schutz bestehender Seiten vor fremden Einträgen (bis F8)

Ein `ContactEntry` mit `chatOrigin` oder `profileHome` darf heute laufende
Logik nicht in Fehler laufen lassen. Bis F8 gilt:

| Stelle | Verhalten in F7 |
|---|---|
| Chatliste (`Chats.tsx`): Last-Activity-HEAD, Profil-Snapshot-Abgleich | für Einträge mit `chatOrigin` überspringen. Angezeigt werden Name und Snapshot aus dem Eintrag. |
| `useContactProfile` / `loadContactProfile` | bei `profileHome` oder `chatOrigin` nicht laden, Snapshot verwenden |
| `notificationKeyringService.fillMissing` | Einträge mit `chatOrigin` überspringen (kein Push über Servergrenzen, A8) |
| Chat öffnen (`/chats/:contactUserId`) | bei `chatOrigin`: Hinweis „Chats mit Kontakten auf anderen Servern folgen in Kürze“ statt Ladefehler |
| Gruppen: „Mitglied hinzufügen“ | fremde Kontakte nicht anbieten (F9) |

Jede Stelle bekommt einen Contract-Test mit einem `ContactEntry` mit
`chatOrigin`, so wie bei den bestehenden Fixture-Tests. Die Tests werden in
F8 durch echte umgestellt.

### 4.8 Tests F7b

**Contract-Suite (`imagey-web`):**

| Test | Fälle |
|---|---|
| `federation-accept.test.ts` (Fehlerpfade und fremde Origin über `page.route`, eigener Server über Pact) | Fragment → `localStorage` + URL bereinigt; Eintrag älter als 1 h wird verworfen; Einlösen 401 → Meldung; keine passende Einladung → Meldung; Annehmen: Reihenfolge `foreign-principals` (Pact) → `shareDocument` mit `kid = aliceB` → `PUT …/contact-requests/{aliceA}` an fremde Origin mit Bearer und `contactInfo` mit `home` (Chat-Key aus dem Test entschlüsselt) → `ContactEntry` mit `chatOrigin` und `self`; ohne Adresse von Alice → kein `foreign-principals`, kein Profil-Share, Annahme trotzdem erfolgreich; Ablehnen → Gast-`DELETE` |
| `ContactService` (bestehende Tests) | lokales Annehmen unverändert; **Chat-Key-Test:** mit `selfId = bobA` abgeleitet = Ableitung der Inviter-Seite mit `invitee = bobA` (zwei Schlüsselpaare im Test) |
| `chats.test.ts` | Abholen mit `home` in der `contactInfo` → `profileHome` gesetzt |
| Schutz-Tests aus §4.7 | je ein Fall |
| App-Start | `rememberAddress` wird für Einträge mit `self` aufgerufen; nach Login mit gespeicherter Einladung → Navigation nach `/federation/accept` |

Pact-Zuwachs: `POST /users/{me}/foreign-principals` und
`GET /users/federation/key` (aus F7a). Beide sind Endpunkte des eigenen
Servers.

**E2E (`imagey-e2e/tests/f7-federated-invitation.e2e.ts`)**, nur über die
Oberfläche:

1. Alice registriert sich auf **A**, Bob auf **B**.
2. Alice lädt Bobs Adresse ein. Bob öffnet den Link aus Greenmail in
   **seinem** Browser-Kontext (der auch B's Cookie hat).
3. `/join` auf A → Option 2 → `securedoc.localhost:<B>` → Weiter.
4. Auf B, schon eingeloggt: Adresse ist vorbelegt → „Einladung anzeigen“ →
   „Alice … lädt dich ein“ → Annehmen.
5. Bobs Chatliste auf B zeigt **Alice** (Name aus der `contactInfo`).
6. Alice lädt ihre Chatliste neu → Leg 3 → zeigt **Bob** mit Namen.
7. Bob lädt neu → Alice bleibt in der Liste (gespeichert), und es gibt
   keinen Fehler in der Konsole durch fremde Einträge.
8. **Variante „nicht eingeloggt“:** Carol auf B (frischer Kontext, abgemeldet)
   folgt einer zweiten Einladung von Alice → B zeigt den Login → Login über
   Mail-Link → landet wieder auf `/federation/accept` → Annehmen gelingt.
9. **Falsche Adresse:** Dave ändert die Adresse vor „Einladung anzeigen“ →
   Fehlermeldung, Einladung bleibt offen (Alice' Einladungsmail kann noch
   lokal angenommen werden: Option 1 funktioniert weiterhin).

Der Chat selbst (Nachrichten) ist F8 und kommt hier nicht vor.

---

## 5. Server-Änderungen gesamt

- `InvitationFilter` (F7a, §3.1) + `InvitationTest`.
- **Sonst keine.** Die Endpunkte für F7b gibt es seit F3–F5. Prüfen, dass
  `PUT …/contact-requests/{inviter}` mit einem Gast-Token für den
  umgehängten `invitee` tatsächlich durchgeht. `GuestAccessTest` deckt die
  Allowlist ab, aber nicht den Annehmen-Fall mit `sharedKey` und
  `contactInfo`. Wenn nötig dort ergänzen.

## 6. Doku

- **ADR 0013, Amendment A11 „Invitation entry and federated accept“:**
  - `/join` mit Token im Fragment
  - Registrierung per Formular-POST, Link-Scanner registrieren nicht mehr
  - Einladung überlebt den Login auf B über `localStorage` (1 h)
  - Profil-Verweis `home` verschlüsselt in `contactInfo`, ohne
    Server-Schema
  - `ContactEntry.chatOrigin`, `self` und `profileHome`
  - HKDF-Labels ohne Produktnamen (§7.4)
- `ENCRYPTION.md` bzw. ADR 0016: `contactInfo.home` ergänzen.
- `docs/plans/federation.md`: F7 auf diesen Plan verweisen, `ownerDomain` →
  `chatOrigin`/`profileHome` in §3 und F8.
- AGENTS-Workflow einhalten: FE (Contract + E2E) → Lint/`tsc` → FE-Build →
  Server → Server-Build → E2E.

## 7. Geklärte Punkte (2026-10-08)

### 7.1 Login-Rücksprung auf B

So funktioniert es heute (`App.tsx`, `AuthenticationComponent.tsx`):

- Solange `user` und `keyPairs` fehlen, rendert `App` **nur**
  `AuthenticationComponent`. Den `BrowserRouter` gibt es erst danach, und
  die Seiten erst, wenn `settings` geladen sind.
- Bei Auto-Login (Recovery-Key) und beim Entsperren per Passwort
  (`ChallengeAuthenticationDialog`, `DeviceSetupDialog`) **bleibt die URL
  stehen**. Danach rendert der Router `/federation/accept` direkt. Der
  Fragment-Teil ist dann allerdings schon weg (siehe unten).
- Beim Login per Mail-Link (`AuthenticationDialog` → Mail →
  `/authentications/{token}`) leitet der Server auf `/?email=…&userId=…`
  um. Pfad und Fragment sind dann verloren.

Umsetzung:

1. **Früh sichern:** In `main.tsx`, vor dem ersten Render und unabhängig vom
   Login, `capturePendingFederatedInvitation()` aufrufen (neu in
   `src/federation/pendingInvitation.ts`):
   - nur wenn `location.pathname === "/federation/accept"` und das Fragment
     `token`, `invited-by` und `from` enthält
   - `{ token, invitedBy, from, savedAt }` in `localStorage`
     (`imagey.pendingFederatedInvitation`)
   - danach `history.replaceState(null, "", "/federation/accept")`
2. **Zurückführen:** Neue Komponente `<PendingFederatedInvitationRedirect />`
   innerhalb des `BrowserRouter`. Liegt ein gültiger Eintrag vor (jünger als
   1 h) und ist die aktuelle Route nicht `/federation/accept`, führt sie
   **einmal** `navigate("/federation/accept", { replace: true })` aus. Ein
   abgelaufener Eintrag wird verworfen.
3. **Aufräumen:** Annehmen, Ablehnen, „Abbrechen“ auf der Seite und
   `handleWrongUser` (Benutzerwechsel, dort wird schon
   `guestSessionStore.clear()` aufgerufen) löschen den Eintrag.
4. **Neues Konto auf B:** Hat jemand auf B noch kein Konto, läuft der
   normale Registrierungsablauf (`NOT_REGISTERED` → `RegistrationDialog`).
   Danach greift derselbe Rücksprung. Das ist kein Hauptweg (A2 setzt ein
   Konto voraus), funktioniert aber ohne Zusatzaufwand, solange es derselbe
   Browser ist. In E2E nicht abgedeckt.

Tests: Contract-Suite (`page.goto("/federation/accept#…")` vor dem Login →
Eintrag gespeichert, URL bereinigt; nach dem Login über den
`/?email=&userId=`-Redirect → Navigation nach `/federation/accept`;
abgelaufener Eintrag → keine Navigation). E2E Schritt 8 (Carol, Login per
Mail-Link).

### 7.2 Mehrere Adressen

`ProfileMetadata.emails: string[]` ist laut `AuthenticationContext` die
maßgebliche Adressliste und liegt im verschlüsselten Profil. Daraus wird
die Auswahlliste in §4.5 Schritt 3. Freie Eingabe bleibt als Ausweg
möglich, falls die eingeladene Adresse (noch) nicht im Profil steht.

### 7.3 Chat-Key-Ableitung absichern

- `cryptoService.deriveChatKey(ownPriv, otherPub, chatId, inviterId,
  inviteeId)` hasht `["imagey-chat-key", chatId, inviterId, inviteeId]` (HKDF).
- `tests/integration/setup.ts` hat dafür einen Spiegel
  `deriveChatKey(…)`.
- Bisher prüft **kein** Test, dass der Schlüssel des Eingeladenen zu dem des
  Einladenden passt. Die Pact-Tests prüfen `contactInfo` beim Annehmen nur
  per `MatchersV3.string(…)`.

Daher **vor** dem Umbau:

1. Neuer Test in `invitations.test.ts` (lokales Annehmen): Der Body des
   `PUT …/contact-requests/{inviter}` wird mitgeschnitten. Die Inviter-Seite
   leitet mit dem Spiegel aus `setup.ts` ab (privater Schlüssel des
   Inviters, öffentlicher Schlüssel des Eingeladenen aus dem Body,
   `inviterId`, `inviteeId`). Mit diesem Schlüssel wird `contactInfo`
   entschlüsselt, und Name und Adresse werden geprüft. Das hält das heutige
   Verhalten fest.
2. Derselbe Test für den föderierten Fall (`federation-accept.test.ts`):
   `inviteeId = bobA` (die Gast-`userId` aus dem Einlösen), **nicht**
   `bobB`. Mit `bobB` abgeleitet darf die Entschlüsselung nicht gelingen.
   Das ist ein Negativ-Assert gegen den naheliegenden Fehler.

### 7.4 Produktnamen aus den Key-Derivation-Labels entfernen (2026-10-08)

Es gibt noch keinen Produktivbetrieb und keine bestehenden Chats. Deshalb
werden die HKDF-Labels im Client nach A9 ohne Produktnamen benannt. Das
geschieht als **eigener erster Commit** in F7, vor dem Chat-Key-Absicherungstest
aus §7.3, damit dieser schon die neuen Labels festhält:

| Alt | Neu | Wo | Über Servergrenzen? |
|---|---|---|---|
| `imagey-chat-key` | `chat-key` | `CryptoService.deriveChatKey`, Spiegel `setup.ts:281` | **ja** (Einladender und Eingeladener auf verschiedenen Servern) |
| `imagey-invitation-key` | `invitation-key` | `CryptoService` (Invitation-Key, ADR 0016), Spiegel `setup.ts:149` | **ja** |
| `imagey-device-info` | `device-info` | `CryptoService.deriveDeviceInfoKey`, Spiegel `setup.ts:220` | nein |
| `imagey-notification-keyring` | `notification-keyring` | `CryptoService` | nein |

- Die beiden lokalen Labels werden der Einheitlichkeit halber mit umbenannt.
- **Fixtures:** `testdata.ts` enthält vorab verschlüsselte Geräteinfos
  (`mary.devices[*].encryptedInfo`, Z. ~150 und ~168). Unter dem neuen
  Label werden sie neu erzeugt. Am besten so wie die Chat-Fixtures zur
  Laufzeit über `setup.ts` statt als statischer String. Sonst einmalig per
  Skript neu verschlüsseln. Prüfen, ob es vorab verschlüsselte Fixtures für
  den Notification-Keyring gibt.
- **Doku:** `ENCRYPTION.md` (Z. ~85), ADR 0015 (Z. ~61), ADR 0016 (Tabelle,
  Z. ~38), ADR 0017 (Z. ~38): Label-Strings anpassen, mit Verweis auf
  A9/A11.
- **Separates Ticket** (`docs/plans/remove-product-names-storage.md`):
  `KeyFileCrypto`-Labels (mit Migration der Server-Testdaten), IndexedDB
  `imagey-notifications` mit Migration im Browser. Die `localStorage`-Schlüssel
  `imagey.*` bleiben vorerst (zurückgestellt), der neue F7-Schlüssel heißt
  daher `imagey.pendingFederatedInvitation`.

## 8. Umsetzungsnotizen (2026-10-13)

Umgesetzt wie geplant, mit diesen Abweichungen:

- **Pact-Eintrittspunkt bleibt:** `authentication.test.ts` geht weiter über den
  Pact-Fall `GET /invitations/{token}` (jetzt `302 → /join#…`) und klickt dann
  „Hier ein Konto anlegen“. Das `POST …/registration` wird dort per
  `page.route` beantwortet, der Server deckt es in `InvitationTest` und E2E ab.
- **`other` („andere Adresse“)** ist mit `identity.email` vorbelegt, auch wenn
  das Profil sie nicht auflistet.
- **E2E:** B kennt den Nutzer nach der Registrierung noch nicht (die App
  speichert `imagey.user` erst bei einem späteren Besuch). Beim Eintreffen von A
  fragt B deshalb nach der Adresse und schickt einen Login-Link; die
  gespeicherte Einladung führt danach zurück (§7.1). Der Fall „B kennt das
  Gerät“ ist ein eigener Test (Entsperren, URL bleibt).
- **GuestAccessTest** hat jetzt den Annehmen-Fall mit `sharedKey` und
  `contactInfo`. Der Eingeladene sieht die angenommene Anfrage danach nicht mehr
  in seiner Liste, der Einladende holt sie ab.
- **Nicht umgesetzt:** Auswahl bei mehreren offenen Einladungen ohne passenden
  Einladenden (§4.5 Schritt 4). Die Seite meldet „Es wurde keine passende
  Einladung gefunden“.
