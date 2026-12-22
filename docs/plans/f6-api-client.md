# Implementierungsplan: F6 – API-Client mit Origin (Frontend)

Stand: 2026-10-07 · Branch: `federation-frontend` · Grundlage: ADR 0013
Entscheidungen 4 und 6 sowie Amendment A4 (`docs/adr/0013-cross-server-federation.md`),
Gesamtplan `docs/plans/federation.md`

## 0. Überblick

| Schritt | Was | Abhängig von |
|---|---|---|
| **1** | Refactor ohne Verhaltensänderung: Die drei Repositories, die Gäste brauchen, bekommen einen austauschbaren `ApiClient`. Der lokale Client verhält sich byte-genau wie heute. | – |
| **2a** | `RemoteApiClient` für einen fremden Server: Bearer-Gast-Token, `credentials: "omit"`, bei 401 einmal erneuern und wiederholen, bei 403 nicht. Woher der Token kommt, abstrahiert ein `GuestTokenProvider`. | F3 (Server-Verhalten, auf `main`) |
| **2b** | Echter `GuestTokenProvider`: Assertion beim Heimatserver anfordern (F5) und beim Zielserver einlösen (F4). | F4, F5 – **nicht Teil dieses Plans** |

Dieser Plan umfasst **Schritt 1 und 2a**. Beides ist reines Frontend (`imagey-web`),
also AGENTS.md-Schritte 1–3. Das Backend bleibt unverändert, `ContractTest`
muss trotzdem grün bleiben. Es gibt keine E2E-Änderung, weil keine sichtbare
Funktion dazukommt.

Abgrenzung zum Gesamtplan: Das Umstellen von `messageHooks`-Polling und
Chat-Ansicht auf fremde Server gehört zu **F8**. Erst dort weiß der Client
über `ContactEntry.ownerDomain`, welcher Chat woanders liegt. F6 liefert nur
das Werkzeug.

---

## 1. Ist-Zustand

37 `fetch`-Aufrufe in 8 Dateien, alle mit relativem Pfad. Nur drei Repositories
brauchen Gäste (ADR 0013 A4: `member`-Routen + Allowlist):

| Datei | Methoden | Für Gäste relevant |
|---|---|---|
| `src/document/DocumentRepository.ts` | `uploadDocument`, `loadDocument`, `updateDocumentMetadata`, `storeContent`, `loadKey`, `loadContent`, `storeSharedKey` | ja (`loadDocument`, `loadKey`, `loadContent`); die schreibenden Methoden bleiben technisch über denselben Client, der Server lehnt sie für Gäste mit 403 ab |
| `src/chat/MessageRepository.ts` | `sendMessage`, `fetchLastActivity` (HEAD), `receiveMessages` (mit `Prefer: wait=…`) | ja, alle |
| `src/contact/ContactRepository.ts` | `sendContactRequest`, `getContactRequests`, `acceptContactRequest`, `confirmContactRequestReceived`, `declineContactRequest` | ja (`get`, `accept` = PUT, `decline` = DELETE) |
| `AuthenticationRepository`, `PushSubscriptionRepository`, `utils/appName.ts`, `sw.ts`, `notification/handlePush.ts` | – | **nein**, immer der eigene Server. Bleiben in F6 unverändert. |

Gemeinsame Muster:

- Jede Methode setzt `credentials: "same-origin"` selbst.
- Fehler: `DocumentRepository` nutzt `resolve()` → `HttpError(status)` bzw.
  `PreconditionFailedError` (412). `MessageRepository` und
  `ContactRepository` werfen ein generisches `Error`.
- Repositories sind exportierte Objekt-Literale (`export const
  documentRepository = { … }`). Services importieren sie direkt.
- Tests: `tests/integration/*.test.ts` gegen den Vite-Dev-Server. Services
  sind in `main.tsx` nur bei `import.meta.env.DEV` an `window` gehängt.
  Fehlerpfade laufen über `page.route`, nicht über Pact (Memory
  „imagey-web error-path tests“, AGENTS.md).
- Coverage-Gate (`.nycrc`): Branches 90, Lines, Statements und Functions 95.

---

## 2. Schritt 1 – `ApiClient` und Repository-Factories

### 2.1 Neues Modul `src/api/ApiClient.ts`

```ts
// Sends a request for a path below /users to one server. The local client talks to
// the own server with the session cookie, a remote one (RemoteApiClient) to another
// server with a guest token (ADR 0013 decisions 4 and 6).
export interface ApiClient {
  // `path` always starts with "/users/". Credentials are the client's business,
  // callers never set `credentials`.
  fetch(path: string, init?: RequestInit): Promise<Response>;
}

export const localApiClient: ApiClient = {
  fetch: (path, init) => fetch(path, { ...init, credentials: "same-origin" }),
};
```

- Der lokale Client ändert **nichts** am Request. Der Pfad bleibt relativ,
  also gleich für den Vite-Proxy, den Pact-Mock-Server und Produktion.
  `credentials: "same-origin"` wie heute. Alle anderen `init`-Felder
  (`method`, `headers`, `body`, `cache`) werden durchgereicht.

### 2.2 Repositories als Factory, Default-Export bleibt

Für jedes der drei Repositories gilt dasselbe Muster:

```ts
export function createDocumentRepository(api: ApiClient) {
  return {
    loadDocument: async (…) => {
      const response = await api.fetch(`/users/${userId}/documents/${documentId}`, {
        method: "GET",
        headers: { … },        // unchanged
      });                      // `credentials` is gone - the client sets it
      …
    },
    …
  };
}
export type DocumentRepository = ReturnType<typeof createDocumentRepository>;

// The own server - every existing caller keeps using this.
export const documentRepository = createDocumentRepository(localApiClient);
```

- **Keine Aufrufstelle ändert sich.** `documentRepository`,
  `messageRepository` und `contactRepository` bleiben mit identischer
  Signatur exportiert.
- In jeder Methode `fetch(` → `api.fetch(` und die Zeile
  `credentials: "same-origin"` entfernen. Sonst ändert sich nichts, auch
  nicht Header, Fehlerbehandlung oder Kommentare.
- `resolve()`, `accessPathHeaders()`, `HttpError` und
  `PreconditionFailedError` bleiben in `DocumentRepository.ts`.
- Die Typen `DocumentRepository`, `MessageRepository` und
  `ContactRepository` werden exportiert, damit F8 Services gegen einen
  Repository-Typ statt gegen das Singleton schreiben kann.

### 2.3 Fehlertypen vereinheitlichen? Nein, nicht in F6

`MessageRepository` und `ContactRepository` werfen heute generische `Error`s.
Der Remote-Client braucht das nicht zu ändern, denn Erneuern und Wiederholen
passieren **im** Client, bevor ein Repository den Status sieht. Eine
Vereinheitlichung auf `HttpError` wäre eine Verhaltensänderung mit Folgen
für bestehende Tests. Sie passiert erst, wenn F8 den Status braucht.

### 2.4 Abnahme Schritt 1

- `npm run lint`, `npx tsc --noEmit` und `mvn clean verify` in `imagey-web`
  sind grün, mit unveränderten Coverage-Schwellen.
- **Die Pact-Datei `target/test-classes/imagey-web-imagey-server.json` ist
  inhaltlich unverändert** (Diff gegen `main`, Reihenfolge der Interaktionen
  ignorieren). Das ist der Nachweis „keine Verhaltensänderung“.
- `ContractTest` in `imagey-server` ist grün (mit den neu gebauten
  FE-Pacts, siehe AGENTS.md).
- `git grep -n "credentials" src/document/DocumentRepository.ts
  src/chat/MessageRepository.ts src/contact/ContactRepository.ts` findet
  nichts mehr.

Schritt 1 als **eigenen Commit** vor 2a, damit der Refactor einzeln
reviewbar ist.

---

## 3. Schritt 2a – `RemoteApiClient`

### 3.1 `src/api/GuestSessionStore.ts`

```ts
export interface GuestSession {
  origin: string;      // e.g. "https://imagey.cloud"
  token: string;       // guest bearer token (ADR 0013 A4, 15 min)
  userId: string;      // own UserId ON THAT SERVER (ForeignUserMapping, F4) - needed by F7/F8
  expiresAt: number;   // epoch ms, computed from expiresIn at receipt
}

export const guestSessionStore = {
  get(origin: string): GuestSession | undefined;
  set(session: GuestSession): void;
  clear(): void;       // all origins
};
```

- **Nur im Speicher** (ein `Map` im Modul). Kein `localStorage`, keine
  IndexedDB: Ein Bearer-Token, den JavaScript lesen kann, ist das
  XSS-Risiko, das ADR 0013 mit der kurzen TTL begrenzt. Ihn zu speichern
  würde dieses Fenster unnötig vergrößern. Nach einem Reload wird einfach
  neu erneuert.
- `clear()` beim Benutzerwechsel bzw. Abmelden aufrufen. Die Stelle steckt
  im Pfad hinter dem Button „Sign in with a different email“
  (`tests/integration/authentication.test.ts`, „switch user using wrong user
  button“) bzw. dort, wo `App.tsx` den User zurücksetzt. Bei der Umsetzung
  die genaue Stelle suchen. Ein Test prüft es (§3.5 Fall 10).

### 3.2 `src/api/GuestTokenProvider.ts`

```ts
// Gets a fresh guest session for `origin` (2b: mint an assertion at the home
// server, redeem it at `origin`). Throws if that is not possible.
export interface GuestTokenProvider {
  renew(origin: string): Promise<GuestSession>;
}

export class FederationUnavailableError extends Error { … }

// Until F4/F5 exist: no guest session can be obtained.
export const unavailableGuestTokenProvider: GuestTokenProvider = {
  renew: () => Promise.reject(new FederationUnavailableError("…")),
};
```

### 3.3 `src/api/RemoteApiClient.ts`

```ts
export function createRemoteApiClient(
  origin: string,
  provider: GuestTokenProvider = unavailableGuestTokenProvider,
  store = guestSessionStore,
  now: () => number = Date.now,
): ApiClient
```

Verhalten:

1. **Origin prüfen** beim Erzeugen: `new URL(origin)`. Das Schema ist
   `https:`, außer bei Hosts unter `.localhost` (E2E), wo `http:` erlaubt
   ist. `pathname === "/"`, kein Query und kein Fragment. Sonst
   `TypeError`. Gespeichert wird `url.origin`.
2. **Pfad prüfen** bei jedem Aufruf: Er muss mit `/users/` beginnen. Sonst
   `TypeError`, damit der Client nie Anfragen an beliebige Pfade auf einem
   fremden Host schickt.
3. **Token beschaffen:** `store.get(origin)`. Fehlt er oder läuft er in
   weniger als 60 s ab (`expiresAt - now() < 60_000`), wird zuerst
   **proaktiv** erneuert.
4. **Request:** `fetch(origin + path, { ...init, mode: "cors", credentials:
   "omit", headers: { ...init.headers, Authorization: "Bearer " + token }
   })`.
   - Header aus `init` können ein `Headers`-Objekt oder ein Record sein.
     Deshalb über `new Headers(init.headers)` zusammenführen.
   - Ein `Authorization` des Aufrufers wird überschrieben.
5. **401:** einmal erneuern, mit neuem Token **genau einmal** wiederholen.
   Kommt wieder 401, geht die Antwort unverändert an das Repository
   zurück. Das macht daraus wie heute `HttpError(401)` bzw. `Error`.
   - Den Body muss man ein zweites Mal senden können. Bei den drei
     Repositories ist er `string`, `ArrayBuffer` oder `FormData`, das
     geht.
   - Ist der Body ein `ReadableStream`, wird **nicht** wiederholt. Heute
     kommt das nicht vor. Abgesichert ist es per Typprüfung, nicht per
     Annahme.
6. **403:** nie erneuern, die Antwort geht direkt zurück. Nach F3 heißt 403
   für Gäste „dauerhaft verboten“.
7. **Erneuern ist single-flight pro Origin:** Gleichzeitige Erneuerungen
   teilen sich ein Promise. Wirft der Provider (z. B.
   `FederationUnavailableError`), gibt der Client diesen Fehler an den
   Aufrufer weiter. Der Store bleibt dann unverändert.
8. Der neue `GuestSession` vom Provider wird in den Store geschrieben.

Bewusst **nicht** im Client:

- Kein Cookie und kein Fallback auf den lokalen Client.
- Kein Retry bei Netzwerkfehlern, `TypeError` von `fetch` geht durch.

### 3.4 Repositories für einen fremden Server

Es gibt keine neue API, die Factories aus Schritt 1 genügen:

```ts
const remote = createRemoteApiClient("https://imagey.cloud", provider);
const docs = createDocumentRepository(remote);
const messages = createMessageRepository(remote);
const contacts = createContactRepository(remote);
```

Für F8 eine kleine Hilfsfunktion `src/api/repositoriesFor.ts`:

```ts
// Repositories for the server `origin` (undefined = own server). Remote clients are
// cached per origin, so all callers share one guest session and one renewal.
export function repositoriesFor(origin?: string): {
  documents: DocumentRepository; messages: MessageRepository; contacts: ContactRepository;
};
```

- `repositoriesFor(undefined)` und `repositoriesFor(eigeneOrigin)`
  (`window.location.origin`) liefern die Singletons von heute.
- Der Provider ist ein modulweites `let`. Den echten setzt
  `setGuestTokenProvider(provider)` aus 2b, bis dahin gilt
  `unavailableGuestTokenProvider`.

### 3.5 Tests (`tests/integration/remote-api.test.ts`)

Alles läuft über `page.route` gegen eine fremde Origin `https://remote.test`.
Pact passt hier nicht, denn das sind Erneuern und Fehlerpfade (AGENTS.md).
Ein Remote-Erfolgspfad mit Bearer in Pact käme frühestens mit F8, wenn der
Provider-State in `ContractTest` Gast-Tokens kennt.

Zugriff im Test: `main.tsx` hängt im DEV-Block zusätzlich `window.remoteApi =
{ createRemoteApiClient, createDocumentRepository, createMessageRepository,
createContactRepository, guestSessionStore, repositoriesFor,
setGuestTokenProvider }` an. Den Typ in `declare global` ergänzen.

Den `GuestTokenProvider` stellt der Test im Browser bereit (`page.evaluate`).
Er zählt Aufrufe und liefert `t1`, `t2`, … mit einstellbarem `expiresAt`.

| # | Fall | Erwartet |
|---|---|---|
| 1 | `loadDocument` remote, Token im Store | Request an `https://remote.test/users/u/documents/d` mit `Authorization: Bearer t1`, **kein** `Cookie`-Header, `Access-Path` durchgereicht; Ergebnis wie lokal |
| 2 | Kein Token im Store | erst `renew`, dann Request mit dem neuen Token |
| 3 | Token läuft in 30 s ab | proaktives `renew` vor dem Request |
| 4 | Erste Antwort 401, zweite 200 | genau ein `renew`, zweiter Request mit `t2`, Ergebnis 200 |
| 5 | Zweimal 401 | ein `renew`, zwei Requests, Repository wirft `HttpError(401)` |
| 6 | 403 | **kein** `renew`, `HttpError(403)` |
| 7 | Drei parallele Requests, alle bekommen 401 | `renew` genau **einmal**, alle drei wiederholt |
| 8 | Provider wirft `FederationUnavailableError` | Fehler kommt beim Aufrufer an, Store unverändert |
| 9 | `sendMessage` remote, POST mit Body, erst 401, dann 201 | Body im zweiten Request identisch, `Location` und `timestamp` ausgewertet |
| 10 | `guestSessionStore` nach Benutzerwechsel | leer |
| 11 | `createRemoteApiClient("https://x.test/path")`, `("ftp://x")`, `("http://x.test")` | `TypeError`; `("http://b.localhost:8081")` ist erlaubt |
| 12 | Remote-Client mit Pfad `/manifest.json` | `TypeError`, kein Request |
| 13 | `receiveMessages` remote mit `wait` | `Prefer: wait=…` und `Authorization` beide gesetzt |
| 14 | `repositoriesFor()` und `repositoriesFor(location.origin)` | identisch mit den Singletons; zweimal dieselbe fremde Origin → derselbe Client |

**Vorab prüfen (Spike, 30 min):** Ob Chromium bei `page.route` auf einer
fremden Origin den CORS-Preflight für `Authorization` selbst abwickelt oder
der Test `OPTIONS` beantworten muss. Fall 1 zuerst schreiben. Kommt ein
CORS-Fehler, im Route-Handler `OPTIONS` mit `204` und
`Access-Control-Allow-Origin: *`, `-Headers: authorization, access-path,
content-type, prefer, notify, if-match` und `-Methods` beantworten, und den
eigentlichen Antworten `Access-Control-Allow-Origin: *` und
`Access-Control-Expose-Headers: Location, ETag, Last-Modified` mitgeben.

**Server-Lücke, die der Spike aufdecken kann:** Der Gast-CORS-Zweig aus F3
erlaubt laut Plan die Header `authorization, content-type, access-path,
if-match` und exponiert `ETag, Location, Last-Modified`.
`MessageRepository` sendet aber auch **`Prefer`** (Long-Poll) und
**`Notify`** (Push-Empfänger). Beide müssen in `Access-Control-Allow-Headers`
des Gast-Zweigs, sonst scheitert der Preflight gegen einen echten Server.
→ **Kleiner Server-Fix in diesem Ticket:** `CorsFilter` (Gast-Zweig)
ergänzen und `CorsFilterTest` erweitern. Das ist die einzige Backend-Änderung
in F6. `Notify` für Gäste ist unkritisch, denn der Server pusht nur an
Empfänger, die seine eigene Zugriffsprüfung bestehen (Kommentar in
`MessageRepository.sendMessage`).

### 3.6 Abnahme Schritt 2a

- `npm run lint`, `npx tsc --noEmit` und `mvn clean verify` in `imagey-web`
  sind grün, Coverage-Schwellen erfüllt. Die neuen Module unter `src/api/`
  müssen durch §3.5 voll abgedeckt sein, Branches inklusive.
- Die Pact-Datei ist weiterhin unverändert, denn §3.5 nutzt keinen Pact.
- `mvn clean verify` in `imagey-server` ist grün, mit der CORS-Ergänzung aus
  §3.5.
- E2E unverändert grün. Es gibt keinen neuen E2E-Test, weil erst 2b einen
  echten Gast-Token liefert.

---

## 4. Nicht Teil dieses Plans

- **2b:** echter `GuestTokenProvider` (`FederationRepository.mintAssertion` +
  `redeem`) und der erste E2E-Test über zwei Server. Kommt mit F4 und F5.
- **F7:** Einladung annehmen über einen fremden Server, Prüfung der
  Server-Eingabe.
- **F8:** `ContactEntry.ownerDomain`, Chat-Ansicht und Polling über
  `repositoriesFor(ownerDomain)`, `MessageRepository`- und
  `ContactRepository`-Fehler auf `HttpError` umstellen, falls dann nötig.
- Die übrigen fünf Dateien mit `fetch` (Authentifizierung, Push, Manifest,
  Service Worker).

## 5. Reihenfolge

1. Commit „refactor: Repositories take an ApiClient“ (Schritt 1 inkl. Pact-Diff-Prüfung).
2. Spike Preflight mit `page.route` (§3.5).
3. `GuestSessionStore`, `GuestTokenProvider`, `RemoteApiClient` und
   `repositoriesFor` mit Tests 1–14.
4. Server: `Prefer` und `Notify` in den Gast-CORS-Headern.
5. Builds: `imagey-web` → `imagey-server` → E2E (AGENTS.md 1–6).
