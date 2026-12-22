# Plan: Android-App als Trusted Web Activity (TWA)

Stand: 2026-12-19 · Branch: noch offen (Vorschlag `android-twa`)

## 1. Ziel

- Imagey und Secure Doc werden als zwei Android-Apps im Google Play Store
  veröffentlicht.
- Die App ist eine dünne Hülle um die bestehende PWA. Sie läuft in einer
  **Trusted Web Activity**, also im Chrome-Browser (bzw. im Standard-Browser,
  wenn er TWAs kann) ohne Adressleiste.
- Am Krypto-, Session- und Gerätemodell ändert sich **nichts**. Die App nutzt
  denselben Origin wie der Browser. Cookies, IndexedDB, WebCrypto-Schlüssel,
  Service Worker und Web-Push werden also mit der Browser-Installation geteilt.
- Ein Update der Web-App kommt wie bisher über das Server-Deployment, ohne
  Store-Review. Ein neues App-Release ist nur nötig, wenn sich die Hülle selbst
  ändert (Icon, Name, Ziel-API-Level, Berechtigungen).

**Außerhalb des Umfangs** (eigene Folgeschritte, siehe §9): Web Share Target
(„Teilen nach Imagey“ aus der Galerie), native Funktionen wie Keystore oder
Biometrie (die bräuchten Capacitor), iOS.

## 2. Entscheidungen

### 2.1 Bubblewrap statt PWABuilder

Das Android-Projekt wird mit **Bubblewrap** (`@bubblewrap/cli`) aus einer
`twa-manifest.json` erzeugt.

- Bubblewrap läuft als CLI und damit auch in der CI. PWABuilder ist ein
  Webdienst, der eine ZIP-Datei liefert.
- Die `twa-manifest.json` ist die eine Quelle der Wahrheit. Das generierte
  Gradle-Projekt wird trotzdem eingecheckt, damit Builds reproduzierbar sind
  und Änderungen im Review sichtbar werden. Ein `bubblewrap update` erzeugt es
  bei Bedarf neu.

### 2.2 Beide Marken im ersten Wurf, als zwei Apps

Der Server liefert zwei Marken aus (`DomainName.getAppName()`: „Imagey“ und
„Secure Doc“). Eine TWA ist an **einen** Origin gebunden, deshalb entstehen
zwei Apps:

| App | Origin | Package-ID |
|---|---|---|
| Imagey | `https://imagey.cloud` | `cloud.imagey.app` |
| Secure Doc | `https://secure-doc.store` | `store.securedoc.app` |

- Beide Apps liegen in diesem Repository unter `imagey-android/`, jede mit
  eigener `twa-manifest.json` (§5).
- `assetlinks.json` hängt von der Domain ab (§3). Jeder Origin bestätigt nur
  seine eigene App.
- Bindestriche sind in Package-IDs nicht erlaubt, deshalb `securedoc` statt
  `secure-doc`.
- Beide Package-IDs lassen sich nach dem ersten Upload in Play **nicht mehr
  ändern**.

### 2.3 Signing
- **Play App Signing**: Google verwaltet den App-Signing-Key, wir haben nur
  einen Upload-Key. Er liegt als Keystore in GitHub Secrets und als Backup
  offline. Geht der Upload-Key verloren, kann er über Play zurückgesetzt
  werden. Ein verlorener App-Signing-Key wäre dagegen nicht ersetzbar.
- Beide Apps verwenden **denselben Upload-Key**. Play erlaubt das, und es
  bleibt bei einem Keystore in den Secrets. Die App-Signing-Keys erzeugt Google
  dagegen pro App, sie sind also verschieden.
- In `assetlinks.json` einer Domain stehen deshalb zwei SHA-256-Fingerprints:
  der des App-Signing-Keys dieser App (für Installationen aus Play) und der
  gemeinsame des Upload-Keys (für lokal und in der CI gebaute APKs).

## 3. Server: `/.well-known/assetlinks.json`

Chrome öffnet die App nur dann ohne Adressleiste, wenn der Origin die App über
Digital Asset Links bestätigt. Sonst fällt die TWA auf einen Custom Tab mit
URL-Leiste zurück. Das ist der einzige Teil, der Server-Code braucht.

### 3.1 Ist-Zustand

- `FrontendFilter` reicht Pfade mit der Endung `.json` an die Filterkette
  durch. Eine statische Datei gibt es nicht, also antwortet der Server
  heute mit 404.
- Das Manifest wird bereits dynamisch pro Domain erzeugt (`ManifestFilter`).
  Daran orientiert sich die Lösung.

### 3.2 Umsetzung

- Neuer `AssetLinksFilter` (`@WebFilter(urlPatterns = "/.well-known/assetlinks.json")`)
  in `cloud.imagey.application`, aufgebaut wie `ManifestFilter`:
  - Er liest die aktuelle `DomainName` und sucht dazu Package-ID und
    Fingerprints aus der Konfiguration.
  - Er antwortet mit `Content-Type: application/json` und Status 200, ohne
    Redirect. Chrome folgt bei `assetlinks.json` keinen Redirects.
  - Ist für die Domain nichts konfiguriert, liefert er `[]`. Das ist gültig
    und bedeutet „keine App verknüpft“.
- Konfiguration über MicroProfile Config, analog zu `push.allowed-hosts`:

  ```properties
  # imagey.cloud
  android.imagey.package=cloud.imagey.app
  android.imagey.fingerprints=AA:BB:…,CC:DD:…
  # secure-doc.store
  android.secure-doc.package=store.securedoc.app
  android.secure-doc.fingerprints=EE:FF:…,CC:DD:…
  ```

  Die Zuordnung Domain → Schlüssel folgt derselben Regel wie
  `DomainName.getAppName()` (enthält `secure-doc` → Secure Doc, sonst Imagey).
  Am besten bekommt `DomainName` dafür eine Methode `getBrandKey()`, die beide
  Stellen nutzen.
- Zu prüfen ist, welcher Server `secure-doc.store` ausliefert. Laut `deploy`
  ist es eine eigene Instanz (`/deployments`). Die Konfiguration muss dann
  auch dort gesetzt werden.

  Fingerprints sind keine Geheimnisse, gehören aber zum Deployment. Sie werden
  in `deploy` (`build.yaml`) wie die anderen Werte als `vars.*` exportiert.
- Antwortformat:

  ```json
  [{
    "relation": ["delegate_permission/common.handle_all_urls"],
    "target": {
      "namespace": "android_app",
      "package_name": "cloud.imagey.app",
      "sha256_cert_fingerprints": ["AA:BB:…", "CC:DD:…"]
    }
  }]
  ```

### 3.3 nginx prüfen

nginx bedient `/.well-known/acme-challenge/` aus dem Webroot
`/var/www/letsencrypt`. Zu prüfen ist, dass die `location` nur
`acme-challenge` abfängt und nicht das ganze `/.well-known/`. Sonst kommt
`assetlinks.json` nie beim Server an. Das gilt für beide Domains.

### 3.4 Tests

- Unit-Test `AssetLinksFilterTest`: `imagey.cloud` → Imagey-Package,
  `secure-doc.store` → Secure-Doc-Package, jeweils mit allen Fingerprints;
  nicht konfigurierte Marke → `[]`; Content-Type stimmt. Damit sind Coverage und Checkstyle im `mvn clean verify` von
  `imagey-server` erfüllt.
- Ein Pact-Vertrag ist nicht nötig. Das Frontend ruft die Datei nicht ab, nur
  Chrome und Google Play tun das.
- Nach dem Deployment wird mit der Digital-Asset-Links-API von Google geprüft,
  für beide Origins:
  `https://digitalassetlinks.googleapis.com/v1/statements:list?source.web.site=https://imagey.cloud&relation=delegate_permission/common.handle_all_urls`
  (und dasselbe mit `https://secure-doc.store`).

## 4. Frontend und Manifest

Laut AGENTS.md kommt das Frontend zuerst. Hier ist allerdings kaum etwas zu tun:

- `ManifestFilter`: Bubblewrap liest Name, Farben, Icons und Shortcuts aus dem
  Manifest. Das vorhandene reicht. Optional für den Store-Auftritt:
  - `"screenshots"` (Play nutzt eigene Screenshots, Chrome zeigt sie im
    Installationsdialog an),
  - eine `theme_color`, die zur Statusleiste passt (heute `#ffffff`).
- `PushSubscriptionService.isStandalone()`: In der TWA greift
  `display-mode: standalone`. Die App verhält sich also wie die installierte
  PWA, eine Anpassung ist nicht nötig.
- Login- und Einladungslinks aus E-Mails: Bubblewrap trägt den Host als
  verifizierten App-Link (`autoVerify`) ein. Links auf `https://imagey.cloud/…`
  öffnen damit direkt die App. Weil der Speicher geteilt wird, funktioniert
  der Login dort genauso wie im Browser. Das wird im manuellen Test (§7)
  geprüft.

## 5. Android-Projekt `imagey-android/`

Neues Verzeichnis im Repository-Root. Es gehört **nicht** zum Maven-Reactor:
Gradle bleibt getrennt, und der Root-`mvn install` braucht kein Android SDK.

Bubblewrap erzeugt pro `twa-manifest.json` ein eigenes Gradle-Projekt. Deshalb
bekommt jede App ein Unterverzeichnis:

```
imagey-android/
  README.md             # Build, Signing, Update-Ablauf für beide Apps
  imagey/
    twa-manifest.json   # Quelle der Wahrheit
    app/ …              # von Bubblewrap erzeugt, eingecheckt
    build.gradle, gradlew …
  secure-doc/
    twa-manifest.json
    app/ …
    build.gradle, gradlew …
```

Wichtige Felder der `twa-manifest.json` (Imagey / Secure Doc):

| Feld | Wert |
|---|---|
| `packageId` | `cloud.imagey.app` / `store.securedoc.app` |
| `host` | `imagey.cloud` / `secure-doc.store` |
| `startUrl` | `/` |
| `webManifestUrl` | `https://<host>/manifest.json` |
| `name` / `launcherName` | `Imagey` / `Secure Doc` |
| `display` | `standalone` |
| `enableNotifications` | `true` (Notification Delegation; fragt ab Android 13 `POST_NOTIFICATIONS` nativ ab) |
| `fallbackType` | `customtabs` |
| `shortcuts` | aus dem Manifest (Images, Chats) |
| `appVersionCode` / `appVersion` | werden pro Release hochgezählt |
| `signingKey` | Pfad und Alias des Upload-Keystores (nicht eingecheckt) |

`targetSdkVersion` muss die aktuelle Play-Vorgabe erfüllen. Vor jedem Release
wird sie geprüft, weil Google sie jährlich anhebt. Bubblewrap setzt beim
`update` den passenden Wert.

## 6. CI: eigener Job `android`

Neuer Job in `.github/workflows/build.yaml` (oder als eigener Workflow
`android.yaml`), auf `ubuntu-24.04`, unabhängig von `build` und `e2e`:

1. JDK 17 und das Android SDK einrichten (`android-actions/setup-android`).
2. Den Upload-Keystore aus `secrets.ANDROID_UPLOAD_KEYSTORE` (Base64)
   dekodieren. Die Passwörter kommen aus `secrets.ANDROID_KEYSTORE_PASSWORD`
   bzw. `secrets.ANDROID_KEY_PASSWORD`.
3. `./gradlew bundleRelease assembleRelease` in `imagey-android/imagey` und
   `imagey-android/secure-doc`, als Matrix über beide Apps.
4. AAB und APK beider Apps als Build-Artefakte hochladen.
5. **Später** (nach §8): automatischer Upload in den internen Test-Track von
   Play mit `r0adkll/upload-google-play` und einem Service-Account aus
   `secrets.PLAY_SERVICE_ACCOUNT_JSON`. Nur auf `main` und nur, wenn sich
   `imagey-android/` geändert hat.

Bei PRs läuft der Job nur, wenn `imagey-android/**` geändert wurde (`paths`),
und baut dann unsigniert. Andere PRs werden nicht langsamer.

## 7. Manueller Test

Auf einem echten Gerät oder Emulator mit Chrome, für beide Apps (Imagey gegen
`imagey.cloud`, Secure Doc gegen `secure-doc.store`). Beide Apps lassen sich
nebeneinander installieren, und jede zeigt ihre eigenen Namen und Icons.

1. Die Release-APK aus der CI per `adb install` installieren.
2. Die App startet **ohne Adressleiste**. Erscheint eine URL-Leiste, ist die
   Asset-Links-Verifizierung fehlgeschlagen: Fingerprint und nginx (§3.3)
   prüfen.
3. Registrierung und Login, „angemeldet bleiben“, App schließen und neu öffnen
   → keine erneute Passwortabfrage.
4. Ist die PWA bereits in Chrome angemeldet, bleibt die TWA angemeldet. So
   lässt sich zeigen, dass der Speicher geteilt wird.
5. Benachrichtigungen erlauben, Nachricht von einem zweiten Konto senden →
   Push kommt an, ein Tipp öffnet den richtigen Chat (`notificationclick`).
6. Einen Login- bzw. Einladungslink aus einer E-Mail antippen → öffnet die App.
7. Dokument öffnen → Web Share (`openDocument.ts`) funktioniert in der TWA.
8. Die Shortcuts Images und Chats per Long-Press auf das Icon prüfen.
9. Gegenprobe ohne Chrome als Standardbrowser (z. B. Firefox): Die App fällt
   auf einen Custom Tab zurück und bleibt nutzbar.

## 8. Google Play

- **Entwicklerkonto**: Beide Apps laufen über ein *privates* Konto (einmalig
  25 $, Identitätsprüfung). Der Name des Kontoinhabers erscheint im Store als
  Entwickler.
- **Pflicht-Testphase**: Bei einem neuen privaten Konto verlangt Google vor dem
  Produktiv-Release für **jede App** einen geschlossenen Test mit mindestens
  12 Testern, die 14 Tage am Stück dabei bleiben. Danach wird der
  Produktionszugang beantragt. Daraus folgt:
  - Die geschlossenen Tests beider Apps sollten **parallel** laufen. Dieselben
    Tester dürfen an beiden teilnehmen.
  - Die Testerliste (Google-Konten bzw. eine Google Group) muss vor A6 stehen.
  - Bis zur Produktion vergehen also mindestens zwei Wochen nach dem ersten
    Upload in den geschlossenen Track.
- **Store-Eintrag** pro App: App-Icon 512×512 (vorhanden: `image512.png`;
  für Secure Doc ist ein eigenes Icon zu prüfen), Feature-Grafik 1024×500,
  mindestens zwei Screenshots, Kurz- und Langbeschreibung (DE/EN).
- **Datenschutzerklärung**: Eine öffentliche URL ist Pflicht, für jede App.
  Heute gibt es keine. Sie entsteht als eigenes Ticket (A10) und wird pro
  Marke unter der jeweiligen Domain ausgeliefert, z. B. `/privacy`.
- **Kontolöschung**: Play verlangt bei Apps mit Konto, dass sich das Konto
  **in der App** löschen lässt, und zusätzlich eine **Web-URL**, unter der
  man die Löschung auch ohne installierte App anstoßen kann. Heute gibt es
  das nicht (`@DELETE` existiert nur für Dokumente, Geräte und Kontakte).
  Das wird ein eigenes Ticket (A11) mit eigenem Plan bzw. ADR, siehe §9.
- **Datensicherheit (Data Safety)**: E-Mail-Adresse (Konto), vom Nutzer
  hochgeladene Inhalte (Ende-zu-Ende-verschlüsselt, „verschlüsselt bei der
  Übertragung“), keine Weitergabe an Dritte, Konto- und Datenlöschung über
  A11 angeben.
- **Content Rating** (IARC-Fragebogen), Zielgruppe ab 18 bzw. keine Kinder.
- **Ablauf der Tracks**: intern → geschlossen (12 Tester, 14 Tage) →
  Produktionszugang beantragen → Produktion.
- Nach dem ersten Upload den **SHA-256 des App-Signing-Keys** jeder App aus der
  Play Console (*App-Integrität*) in `android.imagey.fingerprints` bzw.
  `android.secure-doc.fingerprints` eintragen und den Server neu deployen.
  Erst danach funktionieren Installationen aus Play ohne URL-Leiste.

## 9. Tickets

| # | Ticket | Hängt ab von |
|---|---|---|
| A1 | `AssetLinksFilter` (beide Marken) + `DomainName.getBrandKey()` + Konfiguration + Unit-Test; Export der `vars` in `deploy`; nginx-Location auf beiden Domains prüfen | – |
| A2 | Gemeinsamen Upload-Keystore erzeugen, sicher ablegen, Fingerprint in beide Konfigurationen eintragen | – |
| A3 | `imagey-android/imagey` und `imagey-android/secure-doc` mit Bubblewrap anlegen, README, lokaler Build | A2 |
| A4 | CI-Job `android` (Matrix über beide Apps, Build + Artefakte) | A3 |
| A5 | Manueller Test (§7) beider Apps gegen ihre Domains | A1, A3 |
| A6 | Privates Play-Konto, zwei Store-Einträge, Data Safety, interner Track; App-Signing-Fingerprints nachtragen; Testerliste (≥ 12) aufstellen und geschlossenen Test beider Apps parallel starten | A5, A10, A11 |
| A7 | Automatischer Upload in den internen Track | A4, A6 |
| A8 | Produktionszugang beantragen und Produktiv-Release beider Apps (frühestens 14 Tage nach Start des geschlossenen Tests) | A6 |
| A9 *(optional)* | Web Share Target (`share_target` im Manifest + POST-Handling im `sw.ts`): Bilder aus der Galerie nach Imagey teilen | – |
| A10 | Datenschutzerklärung: Text pro Marke, öffentliche Seite (z. B. `/privacy`) im Frontend, ohne Login erreichbar, Link im UI | – |
| A11 | Konto löschen: In der App (Einstellungen) und als Web-URL ohne installierte App. Braucht eigenen Plan/ADR, siehe unten | – |

**Zu A10 und A11**: Die Datenschutzerklärung und die Kontolöschung sind in
einem eigenen Plan ausgearbeitet: [account-deletion-and-privacy.md](account-deletion-and-privacy.md)
(Tickets D0–D10). Er sieht 30 Tage Karenzzeit vor, die Übernahme von Chats und
Gruppen durch die Gegenüber, eine Zeitsteuerung per Sweep im Server und
öffentliche Seiten unter `/privacy`, `/imprint` und `/delete-account`.

A1, A2, A10 und A11 lassen sich parallel bearbeiten. A1 ist der einzige Teil
der Android-Hülle mit Backend-Code und kann vorab nach `main`, weil `[]` für
nicht konfigurierte Marken niemanden stört. Der kritische Pfad zum
Produktiv-Release ist A11 → A6 → 14 Tage Test → A8.

## 10. Getroffene Entscheidungen (2026-12-19)

1. Package-IDs: `cloud.imagey.app` für Imagey, `store.securedoc.app` für
   Secure Doc.
2. Play-Konto: privat. Damit gilt die Testphase mit 12 Testern über 14 Tage
   für jede App.
3. Es gibt weder eine Datenschutzerklärung noch eine Kontolöschung. Beide
   werden eigene Tickets (A10, A11) und sind Voraussetzung für A6.
4. Secure Doc kommt gleich im ersten Wurf mit.
5. `imagey-android/` liegt in diesem Repository.

## 11. Noch offen

- Welcher Server liefert `secure-doc.store` aus, und wo wird dort die
  Konfiguration gesetzt (§3.2)?
- Gibt es für Secure Doc eigene Icons, oder nutzt die Marke dieselben Dateien
  `image*.png` / `maskable-*.png` wie Imagey? Der `ManifestFilter` liefert
  heute für beide Marken dieselben Icons aus.
- Wer sind die mindestens 12 Tester?
