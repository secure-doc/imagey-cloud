# Implementierungsplan: F1 (Signierschlüssel + Schlüssel-Endpunkt) + F2 (Key-Resolver)

Stand: 2026-10-06 · Basis: `main` (inkl. F-0, F0, F11, F3) · Grundlage:
ADR 0013 Entscheidungen 1 und 5 sowie Amendment A2, A7 und A9
(`docs/adr/0013-cross-server-federation.md`), Gesamtplan
`docs/plans/federation.md`

## 0. Überblick

| Teil | Was | Wer nutzt es |
|---|---|---|
| **F1** | Jeder Server hat ein eigenes Signier-Schlüsselpaar und veröffentlicht den öffentlichen Teil unter `GET /users/federation/key` (ADR 0013 A9). | F5 (Assertion signieren), F7 (Client prüft die Server-Eingabe), F2 (fremde Server lesen ihn) |
| **F2** | `FederationKeyResolver`: holt den öffentlichen Schlüssel einer fremden Domain, gegen SSRF gehärtet, mit Positiv- und Negativ-Cache, Refetch bei unbekanntem Schlüssel und einem Limit für neue Domains. | F4 (Assertion prüfen) |

Beides ist **nur Server**. Workflow laut AGENTS.md: Schritte 4–5
(`mvn clean verify` in `imagey-server`), dazu ein kleiner E2E-Test (§3.6).
Keine Pact-Änderung, denn das Frontend ruft den Endpunkt erst in F7 auf.

Reihenfolge: F1 → F2, als ein PR oder als zwei Commits.

---

## 1. Ist-Zustand (relevant)

- **JAX-RS hängt an `/users`** (`@ApplicationPath("/users")` in
  `ImageyApplication`). Der Endpunkt wird deshalb eine normale JAX-RS-Resource
  unter `/users/federation/...`. Vorbild ist `PushResource` (`@Path("push")` →
  `/users/push/vapid-public-key`). Literale Pfade haben Vorrang vor `{userId}`,
  und `UserId`s sind UUIDs.
- **Keine Sonderregeln für nginx oder `FrontendFilter`:** `/users/*` wird in
  Prod schon an die App weitergeleitet und ist im `FrontendFilter` bereits ein
  Präfix. Der Grund, `/.well-known` nicht zu nehmen: nginx liefert es (ACME)
  aus einem statischen Webroot aus (ADR 0013 A9).
- **`CorsFilter`** (JAX-RS-Response-Filter) hat zwei Zweige:
  - Credentials für Origins aus `secure-doc.urls`. Achtung: Er fällt über
    `DomainNameProvider` auf Referer und Host zurück, greift also auch bei
    Same-Origin.
  - `*` für Gast-Routen (F3, `GuestPolicy.isGuestRoute`).

  Der Schlüssel-Endpunkt braucht `ACAO: *` für jede Origin, und es darf
  **nie zwei** `ACAO`-Header geben (§2.3).
- **`FederationSettings`** (`domain/federation`): bisher nur `enabled()`.
  Defaults stehen **im `@ConfigProperty(defaultValue=…)`**, nicht in der
  Haupt-`microprofile-config.properties`, weil diese sonst mit der
  Test-Konfiguration konkurriert (Erkenntnis aus F3).
- **`BlobStore`**: `get`, `putIfAbsent`, `put`, `delete`. `putIfAbsent` ist
  auf beiden Backends (Dateisystem und S3) atomar, siehe `UserMappingService`.
- **`nimbus-jose-jwt` 10.0.2** ist vorhanden: `ECKeyGenerator`, `JWK`,
  `JWKSet`, `ECDSASigner`/`Verifier`, Thumbprint nach RFC 7638. ES256 braucht
  nichts weiter. Ed25519 würde beim Signieren Tink benötigen, deshalb ES256.
- **`ClockProducer`** (`infrastructure/common`) liefert eine injizierbare
  `java.time.Clock`. Die nutzt der Resolver für TTLs, damit Tests die Zeit
  steuern können.
- **ArchitectureTest**: keine Zyklen zwischen Paketen, kein `jakarta.ws.rs`
  und kein AWS SDK in `domain`.
- **Jacoco-Gate**: 100 % der Methoden, also jede neue Methode testen.
- **Der Server bedient mehrere Domains** (`secure-doc.urls`:
  `imagey.cloud`, `secure-doc.store`, … in einem Deployment).

---

## 2. F1 – Signierschlüssel und Schlüssel-Endpunkt

### 2.1 Entscheidungen (in diesem Ticket festzuhalten)

1. **Algorithmus ES256 (P-256).** Er kommt ohne Zusatzbibliothek aus und
   wird auch von WebCrypto unterstützt, falls ein Client später selbst
   prüfen soll.
2. **Format: JWK Set mit genau einem Schlüssel**, `kid` = RFC-7638-Thumbprint.
   ```json
   { "keys": [ { "kty": "EC", "crv": "P-256", "x": "…", "y": "…",
                 "use": "sig", "alg": "ES256", "kid": "<thumbprint>" } ] }
   ```
   Abweichung vom ADR-Wortlaut („no JWKS-style key-ID/overlap scheme“): Es
   gibt **keine Überlappung** mehrerer Schlüssel. Die `kid` dient nur dazu,
   dass der Resolver (F2) einen unbekannten Schlüssel *erkennt* und gezielt
   neu lädt, statt das nur aus einem Signaturfehler zu schließen. Die
   Assertion (F5) trägt die `kid` im JWS-Header. Entschieden, siehe §5 und ADR 0013 A10.
3. **Eine Identität pro Deployment, aber pro Domain veröffentlicht.** Alle
   Domains aus `secure-doc.urls` liefern denselben Schlüssel. Als eigene
   Domains gelten die Hosts (mit Port) aus `secure-doc.urls`. Ein eigenes
   `federation.domain` ist **nicht** nötig. F4 prüft `aud ∈ eigene Domains`,
   F5 setzt `iss` = Host der anfragenden Domain (`DomainNameProvider`).
4. **Privater Schlüssel verschlüsselt im BlobStore**, nicht im Klartext.
   - Wer nur den Speicher stiehlt, darf keine bereits verknüpften fremden
     Kontakte imitieren können (ADR 0013 Entscheidung 1: „blast radius“).
     Das passt zum Bedrohungsmodell von ADR 0009, nach dem Speicher
     gestohlen werden kann, der laufende Server aber nicht kompromittiert
     ist.
   - Verfahren: AES-256-GCM mit einem Schlüssel aus
     `HKDF-SHA256(authentication.secret, info = "federation-signing-key")`.
     Es kommt also **kein neues Secret** dazu.
   - Ändert sich `authentication.secret`, schlägt das Entschlüsseln fehl.
     Dann wird mit Warnung ein neues Paar erzeugt und überschrieben (`put`).
     Das ist laut ADR unkritisch: Rotation ist billig, Assertions leben 60 s.
5. **Keine Produktnamen in Protokoll-Namen** (ADR 0013 A9): Pfade, Claims,
   HKDF-Labels und Storage-Keys enthalten kein `imagey`.

### 2.2 `FederationSigningKey` (`domain/federation`, `@ApplicationScoped`)

```java
public class FederationSigningKey {
    ECKey privateKey();            // for F5 (signing)
    JWKSet publicKeySet();         // for GET /users/federation/key
    String keyId();                // thumbprint
}
```

- Lazy laden beim ersten Zugriff (thread-safe, `volatile` + `synchronized` oder
  Holder):
  1. `blobStore.get("federation/signing-key.enc")` → entschlüsseln → fertig.
  2. Fehlt der Schlüssel: neues Paar erzeugen, verschlüsseln,
     `putIfAbsent`. Bei `false` hat eine andere Instanz gewonnen, also deren
     Schlüssel lesen und nutzen (gleiches Muster wie
     `UserMappingService.registerUser`).
  3. Lässt er sich nicht entschlüsseln (Secret geändert): `LOG.warn`, neues
     Paar, `put`.
- Rotation von Hand: Objekt `federation/signing-key.enc` löschen und alle
  Instanzen neu starten. Kommt in die README.
- Die Verschlüsselung liegt in einer kleinen Hilfsklasse
  `SigningKeyCipher` (HKDF + AES-GCM, IV vorangestellt), getrennt testbar.
  Prüfen, ob es im Server schon eine HKDF/AES-GCM-Hilfe gibt (`KeyFileCrypto`
  aus ADR 0009) und sie wiederverwenden, statt neu zu bauen.

### 2.3 `FederationResource` (`application`, `@Path("federation")`)

```java
@Path("federation")
public class FederationResource {
    @GET @Path("key") @Produces("application/jwk-set+json")
    public Response key();
    // F4 later adds: @POST @Path("sessions")
}
```

- Öffentlich, **kein** `@RolesAllowed`. Ein Gast- oder Session-Token
  verschafft hier nichts.
- `federation.enabled == false` → `404`.
- Antwort `200`, Body `publicKeySet().toString()`. nimbus gibt bei
  `toPublicJWKSet()` keine privaten Parameter aus, ein Test prüft trotzdem,
  dass `d` fehlt.
- Header:
  - `Cache-Control: public, max-age=<federation.key.max-age>`, Default
    `3600`, im Notfall per Config verkürzbar (ADR Entscheidung 1)
  - `X-Content-Type-Options: nosniff`
- `HEAD` liefert JAX-RS automatisch. Andere Methoden ergeben `405`, ebenfalls
  automatisch.
- **CORS:** Ein dritter Zweig im `CorsFilter`, **vor** den beiden bestehenden:
  - `GuestPolicy` (oder eine neue kleine `PublicRoutes`) bekommt
    `isPublicRoute(method, segments)`, zunächst nur `GET|HEAD
    federation/key`. F4 ergänzt später `POST federation/sessions`.
  - Bei öffentlicher Route: `ACAO: *`, **kein** `Allow-Credentials`,
    `Vary: Origin`. Danach kein weiterer Zweig, damit nie zwei
    `ACAO`-Header entstehen. Das gilt auch bei Same-Origin-Aufrufen von
    einer Domain aus `secure-doc.urls`.
  - Preflight: Ein einfacher `GET` ohne eigene Header braucht keinen. Der
    `CorsPreflightFilter` aus F3 wird trotzdem auf
    `isGuestRoute || isPublicRoute` erweitert, damit F4 (`POST` mit
    `Content-Type: application/json`) ihn direkt nutzen kann.

### 2.4 `FederationSettings` erweitern

| Methode | Config | Default |
|---|---|---|
| `enabled()` | `federation.enabled` | `false` (vorhanden) |
| `keyMaxAge()` | `federation.key.max-age` (Sekunden) | `3600` |
| `ownDomains()` | abgeleitet aus `secure-doc.urls` (Host + Port, kleingeschrieben) | – |

`insecureDomains()` usw. kommen in F2 (§3.4).

### 2.5 Betrieb

- Keine nginx-Änderung nötig (A9).
- `federation.enabled` bleibt in Prod vorerst `false`.

### 2.6 Tests F1

| Test | Fälle |
|---|---|
| `SigningKeyCipherTest` (Unit) | Round-Trip; anderes Secret → Fehler; manipulierter Ciphertext → Fehler |
| `FederationSigningKeyTest` (Unit, BlobStore der Dateisystem-Variante in Temp-Verzeichnis) | erzeugt und speichert beim ersten Zugriff; zweite Instanz auf demselben Store liefert **denselben** `kid`; verlorenes `putIfAbsent`-Rennen übernimmt den Schlüssel des Gewinners; geändertes Secret → neuer Schlüssel + Überschreiben; gespeicherter Blob enthält keinen Klartext-JWK (`"d"` kommt nicht vor) |
| `FederationResourceTest` (Meecrowave) | `GET /users/federation/key` → 200, JWK Set mit einem EC-P-256-Schlüssel, ohne `d`, mit `kid`; `Cache-Control`; zweimal abgerufen = gleiche `kid`; `POST` → 405 |
| `FederationResource` bei abgeschaltetem Flag | Unit-Test mit `new FederationSettings(false)` → 404 (gleiche Technik wie F3) |
| `CorsFilterTest` (erweitern) | fremde Origin → genau ein `ACAO: *`, kein `Allow-Credentials`; Origin aus `secure-doc.urls` → **genau ein** `ACAO: *` (nicht zusätzlich die Origin); ohne `Origin`, aber mit Host aus `secure-doc.urls` → genau ein `ACAO: *`; Preflight `OPTIONS` von fremder Origin → 204 mit Headern |
| `FederationSettingsTest` | `ownDomains()` aus mehreren URLs, mit und ohne Port, Kleinschreibung |

---

## 3. F2 – Key-Resolver für fremde Domains

### 3.1 Schnittstelle (`domain/federation`)

```java
public class FederationKeyResolver {
    // Public key of `domain` with this kid, or empty. Never throws for remote failures.
    Optional<ECKey> resolve(String domain, String kid);
}
```

- Synchron mit Gesamt-Timeout. F4 ruft das im Request-Thread auf, das
  eigentliche HTTP läuft auf einem begrenzten Pool (§3.3).
- Ist `domain` eine **eigene Domain** (`ownDomains()`), kommt der Schlüssel
  direkt aus `FederationSigningKey`. Kein HTTP-Aufruf an sich selbst.
- Ist `federation.enabled == false`, ist das Ergebnis immer `empty`.

Die Abfrage selbst steckt hinter einem Interface, damit die Cache- und
Limit-Logik ohne Netzwerk testbar ist:

```java
// domain/federation
public interface FederationKeyFetcher {
    FetchResult fetch(String domain);   // keys + max-age, or failure reason
}
// infrastructure/federation
public class HttpFederationKeyFetcher implements FederationKeyFetcher { … }
```

### 3.2 Domain-Validierung (vor jedem Netzwerkzugriff)

- Erlaubt ist `host[:port]`:
  - Host als ASCII/Punycode, Labels `[a-z0-9-]`, 1–63 Zeichen, mindestens ein
    Punkt **oder** Endung `.localhost`, Gesamtlänge ≤ 253
  - Port 1–65535, optional
  - Vorher kleinschreiben
- Abgelehnt werden IP-Literale (v4/v6), `user@host`, Pfade, Query,
  Fragment und Leerzeichen.
- Die URL hat immer die Form `https://<domain>/users/federation/key`.
  `http` ist nur erlaubt, wenn `domain ∈ insecureDomains()`.

### 3.3 `HttpFederationKeyFetcher` (`infrastructure/federation`)

**HTTP-Client: `org.apache.httpcomponents.client5:httpclient5`** (neue, explizite
Abhängigkeit).

- Grund: Er hat einen eigenen `DnsResolver`. Wir lösen auf, **prüfen die
  Adressen** und geben nur geprüfte Adressen an den Verbindungsaufbau
  weiter. Damit gibt es keine Lücke zwischen Prüfung und Verbindung
  (DNS-Rebinding).
- Der `java.net.http.HttpClient` des JDK erlaubt das nicht.
- Auf das Apache-HttpClient 4.x, das das AWS SDK transitiv mitbringt, nicht
  verlassen.

Härtung:

| Maßnahme | Wert |
|---|---|
| `DnsResolver` | Alle Adressen auflösen. Abgelehnt wird, wenn **irgendeine** Adresse loopback, site-local (10/8, 172.16/12, 192.168/16), link-local (169.254/16, fe80::/10), any-local, multicast, CGNAT 100.64/10, ULA fc00::/7 oder IPv4-mapped auf diese ist. Bei `insecureDomains()` ist alles erlaubt. |
| Redirects | **nicht** folgen (`disableRedirectHandling`), 3xx = Fehler |
| Connect-Timeout | 2 s |
| Response-Timeout | 3 s, Gesamt-Deadline 5 s |
| Größenlimit | 16 KiB Body (gestreamt lesen, bei Überschreitung abbrechen) |
| Status / Typ | nur `200`; `Content-Type` beginnt mit `application/jwk-set+json` oder `application/json` |
| Inhalt | JWK Set parsen, nur `kty=EC`, `crv=P-256`, **ohne** private Parameter, höchstens 5 Schlüssel |
| Pool | eigener Executor, 4 Threads, Queue 32. Ist die Queue voll, gilt das sofort als Fehler (`OVERLOADED`, wird nicht negativ gecacht) |
| Verbindungen | eigener Connection-Manager, max. 2 pro Route, 20 gesamt |
| TLS | Standard-Truststore, Hostname-Verifikation an |
| `Cache-Control` | `max-age` auslesen, wenn vorhanden; sonst Default |

Ergebnis ist `FetchResult`: entweder `keys + maxAge` oder ein `Failure` mit
Grund (`INVALID_DOMAIN`, `FORBIDDEN_ADDRESS`, `UNREACHABLE`, `TIMEOUT`,
`BAD_RESPONSE`, `OVERLOADED`). Der Grund geht nur ins Log und in Metriken,
**nie** in eine API-Antwort. Das passt zur einheitlichen Fehlerform aus
Entscheidung 5, die F4 umsetzt.

### 3.4 Caching und Limits (`FederationKeyResolver`)

| Regel | Umsetzung | Config (Default im `@ConfigProperty`) |
|---|---|---|
| Positiv-Cache pro Domain | `expires = now + clamp(max-age, min, ceiling)` | `federation.key-cache.ceiling` = 3600 s, `federation.key-cache.min` = 60 s, Default ohne `max-age` = 3600 s |
| Negativ-Cache | Fehlschlag (außer `OVERLOADED`) wird kurz gecacht, in dieser Zeit kein erneuter Abruf | `federation.key-cache.negative` = 30 s |
| Refetch bei unbekannter `kid` | Liegt die Domain im Cache, aber ohne diese `kid`: einmal neu laden, höchstens einmal pro Domain und Cooldown. Sonst `empty`. | `federation.key-cache.refetch-cooldown` = 60 s |
| Refetch nach Signaturfehler | **Entfällt:** Die `kid` ist der RFC-7638-Thumbprint, ein Refetch kann zur selben `kid` keinen anderen Schlüssel liefern. Der Fetcher lehnt Schlüssel ab, deren `kid` nicht der Thumbprint ist. Ein `invalidate` wäre außerdem von außen auslösbar (öffentliche `kid`, falsche Signatur). | – |
| Limit für neue Domains | Global (nicht pro IP), höchstens N Abrufe für **noch nie gesehene** Domains pro Minute. Darüber gibt es ohne Netzwerkzugriff `empty`, und auch das wird negativ gecacht. | `federation.key-fetch.new-domains-per-minute` = 30 |
| Single-Flight | Gleichzeitige `resolve` für dieselbe Domain teilen sich **einen** Abruf (`ConcurrentHashMap<String, CompletableFuture<…>>`) | – |
| Größe | LRU, höchstens 10 000 Domains, positive und negative Einträge zusammen | – |
| Zeit | über die injizierte `Clock` | – |

`FederationSettings` bekommt die Getter für diese Werte und
`insecureDomains()` (`federation.insecure-domains`, kommagetrennt, Default
leer).

**Bekannte Grenze:** Das Budget für neue Domains ist global. Wer 30 erfundene Domains pro Minute schickt, verbraucht es, und ein echter neuer Partner wird in dieser Minute nicht aufgelöst (bekannte Domains bleiben unberührt). Mit F4, wo die Domain aus nicht authentifizierten Assertions kommt, braucht es zusätzlich ein Budget pro Client (IP oder Guest-Origin) oder einen reservierten Anteil für Domains, die ein lokaler Nutzer eingegeben hat.

Hinweis zur Abgrenzung: Das Rate-Limit **pro IP** auf den
Session-Endpunkt und der Replay-Schutz gehören zu F4. F2 begrenzt nur, was
der Resolver selbst nach außen tut.

### 3.5 Tests F2

**`DomainValidationTest` (Unit):** gültig sind `secure-doc.store`,
`securedoc.localhost:8081`, `xn--bcher-kva.example`. Ungültig sind
`127.0.0.1`, `[::1]`, `a@b.c`, `host/path`, `host?x`, `HOST.` mit Punkt am
Ende, ein Label mit über 63 Zeichen und `localhost` allein.

**`AddressPolicyTest` (Unit, `DnsResolver` mit fester Antwort):** jede
verbotene Adressklasse aus §3.3 einzeln; gemischte Antworten (öffentlich +
privat) werden abgelehnt; bei `insecureDomains()` wird alles erlaubt.

**`FederationKeyResolverTest` (Unit, Fake-`FederationKeyFetcher`, feste `Clock`):**
- Erster Aufruf holt, der zweite kommt aus dem Cache (Fetcher genau 1×
  aufgerufen).
- `max-age` 10 s wird auf `min` angehoben, `max-age` 1 Tag auf `ceiling`
  gedeckelt.
- Fehlschlag wird 30 s gecacht, danach wird neu geholt.
- `OVERLOADED` wird nicht gecacht.
- Unbekannte `kid` → ein Refetch. Zweite unbekannte `kid` im Cooldown → kein
  Refetch.
- Ab der 31. neuen Domain pro Minute kein Fetch mehr, nach einer Minute
  wieder.
- 10 parallele `resolve` für dieselbe Domain → 1 Fetch.
- Eigene Domain → kein Fetch, Schlüssel aus `FederationSigningKey`.
- `enabled=false` → `empty`, kein Fetch.

**`HttpFederationKeyFetcherTest` (Integration mit JDK
`com.sun.net.httpserver.HttpServer` auf `127.0.0.1`, Domain
`keys.localhost:<port>` in `insecureDomains`):**
- 200 mit gültigem JWK Set → Schlüssel + `max-age`.
- Ein Redirect wird nicht verfolgt (der Stub zählt, dass das Ziel nie
  aufgerufen wird).
- Body > 16 KiB → `BAD_RESPONSE`. Falscher `Content-Type` → `BAD_RESPONSE`.
- JWK Set mit privatem Schlüssel (`d`) oder RSA-Schlüssel → `BAD_RESPONSE`.
- Stub antwortet nach 4 s → `TIMEOUT` innerhalb der Deadline.
- Dieselbe Domain **ohne** Eintrag in `insecureDomains` → `FORBIDDEN_ADDRESS`,
  und der Stub wird nie kontaktiert.

### 3.6 E2E (`imagey-e2e/tests/f1-federation-key.e2e.ts`)

1. Auf einer Seite von **A** per `fetch` den Schlüssel von **B** abrufen
   (`credentials: "omit"`). Erwartet werden 200, ein JWK Set mit einem
   Schlüssel und `ACAO: *`. Das ist genau die Prüfung im Browser, die F7
   braucht.
2. A und B haben **verschiedene** `kid`s.
3. Der Schlüssel von A ist nach einem Neustart von A derselbe. Optional, nur
   wenn `run-e2e.mjs` einen Neustart einzelner Dienste leicht hergibt. Sonst
   reicht der Test in `FederationSigningKeyTest`.

Den Resolver über Container-Grenzen prüft erst F4 (A löst den Schlüssel von B
über `host-gateway` auf). Der Erreichbarkeits-Check aus F11 deckt das
Netzwerk dafür schon ab.

### 3.7 Abnahme

- `mvn clean verify` in `imagey-server` ist grün: Checkstyle, Jacoco mit
  100 % Methoden, ArchitectureTest (keine Zyklen; `infrastructure/federation`
  hängt von `domain/federation` ab, nicht umgekehrt).
- `mvn verify -pl imagey-e2e -am -DskipTests -DskipE2E=false` ist grün,
  einschließlich `f1-federation-key.e2e.ts`.
- Mit `federation.enabled=false` (Default) gibt `/users/federation/key`
  404 zurück, und es wird kein Schlüssel erzeugt. Es darf also kein
  `federation/signing-key.enc` im Speicher entstehen. Dafür gibt es einen
  Test.
- README: Abschnitt Federation-Schlüssel (Rotation, Abhängigkeit von
  `authentication.secret`, Endpunkt `/users/federation/key`).

---

## 4. Nicht Teil dieses Tickets

- Assertion signieren und `POST …/federation-assertions` (F5).
- Assertion prüfen, Session-Austausch, Replay-Cache, IP-Rate-Limit,
  einheitliche Fehlerantworten (F4).
- Prüfung der Server-Eingabe im Client (F7).

## 5. Entscheidungen (2026-10-06, jeweils die Empfehlung)

1. **JWK Set mit einem Schlüssel und `kid`** (§2.1 Punkt 2). Im ADR als A10
   festgehalten. Es gibt keine Überlappung mehrerer Schlüssel.
2. **Verschlüsselung des privaten Schlüssels über HKDF aus
   `authentication.secret`** (§2.1 Punkt 4). Es kommt kein zusätzliches
   Pflicht-Secret ins Deployment.
3. **Neue Abhängigkeit `httpclient5`** mit eigenem `DnsResolver` gegen
   DNS-Rebinding (§3.3).
4. **Kein `federation.domain`:** Die eigenen Domains werden aus
   `secure-doc.urls` abgeleitet (§2.1 Punkt 3).
