# Implementierungsplan: Fallback auf die alten Key-Derivation-Labels (Client)

Stand: 2026-10-17 · Basis: `main` (`68a09b5`) · Anlass: `9816427 refactor: Remove product
name from client key derivation labels` (mit F7 `373b7c2` am 2026-10-13 deployt).
Auf `imagey.cloud` gibt es **echte Konten**.

## 1. Problem

`9816427` hat vier HKDF-Labels im Client umbenannt
(`src/authentication/CryptoService.ts`):

| Alt | Neu | Funktion | Schützt gespeicherte Daten? |
|---|---|---|---|
| `imagey-chat-key` | `chat-key` | `deriveChatKey` (ADR 0015) | nur während des Handshakes |
| `imagey-invitation-key` | `invitation-key` | `deriveInvitationKey` (ADR 0016) | `contactInfo` offener Einladungen |
| `imagey-device-info` | `device-info` | `deriveDeviceInfoKey` (ADR 0017) | **ja:** Info jedes Geräts auf dem Server |
| `imagey-notification-keyring` | `notification-keyring` | `deriveNotificationKeyringKey` (ADR 0020) | **ja:** Keyring in IndexedDB jedes Geräts mit Push |

Folgen für bestehende Konten:

1. **Notification-Keyring, schwerwiegend, blockiert sich selbst:**
   - `syncNow` entschlüsselt den gespeicherten Keyring, bevor es ihn
     ergänzt. Das wirft, und deshalb wird nie ein neuer geschrieben.
   - `load` und `fillMissing` scheitern genauso.
   - Der Service Worker (`handlePush.ts`, ~151–158) kann den Keyring nicht
     lesen und zeigt nur generische Benachrichtigungen.
   - Das bleibt **dauerhaft** so, bis jemand den IndexedDB-Eintrag löscht.
2. **Geräte-Info:**
   - `DeviceService.loadDevices` fängt den Fehler ab. Die Geräteliste zeigt
     dann IDs statt Namen.
   - Ein Gerät schreibt seine Info nur einmal bei der Registrierung. Es
     heilt also nicht von selbst, nur durch manuelles Umbenennen.
3. **Einladungs-Info:** Einladungen, die vor dem 13.10. verschickt und
   danach geöffnet wurden, zeigen keinen Namen des Einladenden.
   `readInvitationInfo` liefert dann `{}`. Annehmen funktioniert.
4. **Chat-Key bei hängendem Handshake:**
   - Hat der Eingeladene **vor** dem 13.10. angenommen (Ableitung mit dem
     alten Label) und holt der Einladende die Annahme **danach** ab (neues
     Label), stimmen die Keys nicht überein.
   - Der Einladende legt das Chat-Dokument mit dem neuen Key an. Beim
     Eingeladenen liegen der alte Key in `pending` und der alte Key als
     Server-Eintrag.
   - Der Chat ist für beide dauerhaft unlesbar.
   - **Fertige Chats sind nicht betroffen**: Der Chat-Key liegt verpackt im
     Speicher und wird nicht neu abgeleitet.

Die Server-Labels von `KeyFileCrypto` sind seit `d21b347` wieder die alten
und gehören nicht zu diesem Ticket.

## 2. Entscheidungen

1. **Lesen mit beiden Labels, schreiben nur mit dem neuen.** Die neuen Labels
   bleiben, die alten kommen als `LEGACY_*` dazu. Bei den beiden
   Speicher-Fällen werden gelesene Altdaten neu verschlüsselt, sodass sie
   nach und nach verschwinden.
2. **Keine Server-Änderung, keine Migration.**
3. **Der Keyring heilt sich auch ohne Altlast-Fall selbst:** Ist er mit
   **keinem** Label lesbar (z. B. beschädigt), wird mit einem leeren Keyring
   neu begonnen. `fillMissing` baut ihn aus den Chats wieder auf. Das
   Selbstblockieren aus §1.1 darf nie wieder dauerhaft sein.
4. **Der Chat-Key in Leg 3 wird über die `contactInfo` des Eingeladenen
   gewählt**, die mit dem Chat-Key verschlüsselt ist (ADR 0016). Mit welchem
   Label sie sich entschlüsseln lässt, mit dem hat der Eingeladene
   abgeleitet. Ohne `contactInfo` (alter Client) bleibt es beim neuen Label.
5. **Ende der Altlast:** Die `LEGACY_*`-Konstanten bekommen einen Kommentar
   mit Datum und Bedingung zum Entfernen. Vorschlag: nach 3 Monaten, also
   frühestens 2027-01-17, wenn die Logs keine Treffer mehr zeigen (§3.6).

## 3. Umsetzung (nur `imagey-web`)

### 3.1 `CryptoService`

```ts
// Labels before 9816427 (2026-10-13). Read-only fallback for data written before that
// date; remove when no more hits are logged (not before 2027-01-17).
const LEGACY_LABELS = {
  chatKey: "imagey-chat-key",
  invitationKey: "imagey-invitation-key",
  deviceInfo: "imagey-device-info",
  notificationKeyring: "imagey-notification-keyring",
} as const;
```

- Jede der vier `derive…`-Funktionen bekommt einen optionalen Parameter
  `{ legacy?: boolean }`, der statt des neuen das alte Label verwendet. Die
  Signaturen bleiben sonst gleich, und alle bestehenden Aufrufe nutzen
  weiter das neue Label.
- Neue Hilfsfunktion `decryptWithFallback<T>(encrypted, derive: (legacy:
  boolean) => Promise<JsonWebKey>, parse)` → `{ value: T; legacy: boolean }`.
  Sie versucht erst `legacy: false`, dann `legacy: true` und wirft nur, wenn
  beides scheitert.

### 3.2 Notification-Keyring (`NotificationKeyringService.ts`, `handlePush.ts`)

- `decryptKeyring` → `decryptKeyringOrEmpty(...)`: liefert `{ keyring,
  legacy, unreadable }`.
  - mit dem neuen Label lesbar: `{ keyring, legacy: false }`
  - nur mit dem alten lesbar: `{ keyring, legacy: true }`
  - mit keinem lesbar: `{ keyring: emptyKeyring(), unreadable: true }`, mit
    `console.warn`
- `syncNow` nutzt das und schreibt **immer** mit dem neuen Label. Damit ist
  ein alter oder unlesbarer Keyring nach dem ersten `sync` ersetzt.
- `load`: gleiche Logik. Ist der Keyring `legacy` oder `unreadable`, wird
  **sofort** ein `sync(identity)` angestoßen, das ihn mit dem neuen Label
  neu schreibt, ohne den Aufrufer warten zu lassen.
- `fillMissing`: Weil `load` bei `unreadable` einen leeren Keyring liefert,
  füllt es alle Chats neu. Das ist die Heilung.
- **Service Worker** (`handlePush.ts`): Er liest mit Fallback (neu, dann
  alt). Geschrieben wird dort nicht. Den Rest übernimmt die Seite beim
  nächsten Start. Ist der Keyring unlesbar, bleibt es bei der generischen
  Benachrichtigung wie heute.

### 3.3 Geräte-Info (`DeviceService.ts`, Seite „Geräte“)

- `decryptDeviceInfo` liest mit Fallback und gibt `{ info, legacy }` zurück.
  Den Aufrufern wird das über eine schmale Hülle weitergereicht, damit
  `loadDevices` beides kennt.
- `loadDevices` liefert pro Gerät zusätzlich `legacyInfo: boolean`.
- **Neu verschlüsseln:** Hat die Geräte-Seite Geräte mit `legacyInfo`
  geladen, schreibt sie deren Info **im Hintergrund** mit dem neuen Label neu.
  Dafür wird der Pfad von `renameDevice` genutzt (`PUT …/devices/{id}/info`,
  bei 403 Session binden und einmal wiederholen, ADR 0018), mit
  unverändertem Inhalt.
  - Fehler werden nur protokolliert, die Liste zeigt die Namen trotzdem
    korrekt.
  - Die Hilfsfunktion dafür heißt `deviceService.reencryptDeviceInfo(…)`.
    Sie teilt den Code mit `renameDevice`, nur ohne neuen Namen.
- Ein Gerät mit Info, die mit keinem Label lesbar ist, wird wie heute mit
  seiner ID angezeigt.

### 3.4 Einladungs-Info (`ContactService.readInvitationInfo`)

- Zuerst mit `deriveInvitationKey(email, chatId)` entschlüsseln. Kommt dabei
  `{}` heraus, obwohl `contactInfo` vorhanden ist, folgt ein zweiter Versuch
  mit `{ legacy: true }`.
- Dafür bekommt `decryptContactInfo` eine Variante `tryDecryptContactInfo`,
  die bei Fehlschlag `undefined` liefert statt `{}`, damit zwischen
  „unlesbar“ und „leer“ unterschieden werden kann. Das bestehende
  Verhalten nach außen (nie werfen, `{}` bei Fehlschlag) bleibt.
- Neu geschrieben wird nichts. Die `contactInfo` gehört dem Einladenden und
  ändert sich beim Annehmen ohnehin.

### 3.5 Chat-Key in Leg 3 (`ContactService.receiveContactRequest`)

- Abgeleitet wird zuerst mit dem neuen Label wie heute. Danach wird die
  `contactInfo` der Annahme mit `tryDecryptContactInfo(request.contactInfo,
  chatKey)` geprüft:
  - lesbar → Key verwenden
  - nicht lesbar → mit `{ legacy: true }` ableiten und erneut prüfen. Ist sie
    lesbar, wird **dieser** Key verwendet: Chat-Dokument, Wrapping im
    „chats“-Dokument, Profilfreigabe. Kurzer `console.info` mit dem Hinweis
    auf den Altlast-Fall.
  - mit keinem lesbar oder ohne `contactInfo` → neues Label (Verhalten wie
    heute)
- **Ein Retry nach fehlgeschlagener Bestätigung** (vorhandener Pfad: Der
  Kontakt existiert schon, `existing`) lädt den Key aus dem bestehenden
  Chat-Dokument statt neu abzuleiten, falls das nicht schon so ist. Bei der
  Umsetzung prüfen. Sonst könnte ein Retry mit dem neuen Label einen schon
  mit dem alten angelegten Chat treffen.
- Der Eingeladene muss nichts tun. Sein `pending.chatKey` und der vom Server
  abgelegte Key-Eintrag haben das alte Label, und das passt jetzt zum
  Chat-Dokument.
- `acceptContactRequest` (Eingeladener) bleibt beim neuen Label. Eine
  **heute** angenommene Einladung wird vom Einladenden heute oder später
  abgeholt, auch mit dem neuen Label.

### 3.6 Beobachtbarkeit

Jeder Treffer des Fallbacks protokolliert `console.info("legacy label
<name> used")`. Das gibt es nur im Browser, es gibt kein Server-Logging.
Damit lässt sich in einer Stichprobe (Dev-Tools auf eigenen Konten) sehen, ob
die Altlast noch vorkommt, bevor die Konstanten entfernt werden.

## 4. Tests (Contract-Suite, `imagey-web`)

Die Spiegel in `tests/integration/setup.ts` bekommen einen Parameter für das
alte Label, damit Fixtures mit dem alten Label zur Laufzeit erzeugt werden
können.

| Datei | Fälle |
|---|---|
| `notifications.test.ts` | Keyring mit **altem** Label in IndexedDB → `load` liefert ihn, danach ist er mit dem **neuen** Label gespeichert. Keyring **unlesbar** (Datenmüll) → `load` liefert leer, `fillMissing` füllt alle Chats, gespeichert mit neuem Label. Service Worker (`handlePush`) mit altem Keyring → entschlüsselte Vorschau. Mit unlesbarem → generischer Text wie heute. |
| `devices.test.ts` | Info eines Geräts mit altem Label → Name wird angezeigt **und** `PUT …/info` mit neuem Label (Pact). Bei 403 → binden + Retry (bestehender Pfad). Unlesbare Info → ID wie heute, kein `PUT`. |
| `invitations.test.ts` | `contactInfo` mit altem `invitation-key` → Name des Einladenden wird angezeigt. Mit neuem → wie heute. |
| `chats.test.ts` | Leg 3 mit `contactInfo`, die mit dem **alten** Chat-Key verschlüsselt ist → Chat-Dokument wird mit dem alten Key angelegt (im Test mit dem Spiegel entschlüsseln). Mit neuem Key → wie heute. Ohne `contactInfo` → neues Label. |
| `errors.test.ts` | `decryptWithFallback` scheitert bei beiden → Fehler wie bisher an den jeweiligen Stellen |

Die bestehenden Tests für die neuen Labels bleiben unverändert grün.
Contract-Gate laut AGENTS.md: Die neuen Zweige werden durch die Fälle oben
abgedeckt. Das Gate liegt laut den Notizen zu Share Folders knapp über 90 %,
deshalb müssen **alle** neuen Zweige getestet sein.

**E2E:** keine neuen Szenarien. Altdaten lassen sich in der leeren
E2E-Umgebung nur über manipulierte Speicherstände erzeugen, und das
widerspräche der Blackbox-Regel. Die bestehenden Szenarien müssen grün
bleiben.

## 5. Manuelle Prüfung nach dem Deploy

Auf einem eigenen echten Konto auf `imagey.cloud`:

1. Die Geräteliste zeigt Namen. Danach `GET …/devices` erneut laden und in den
   Dev-Tools den Log-Eintrag prüfen. Beim zweiten Laden kommt kein
   „legacy label device-info“ mehr.
2. Ein Gerät mit aktivem Push empfängt eine Nachricht mit **Vorschau-Text**.
3. Falls bekannt: Ein hängender Handshake aus der Zeit vor dem 13.10. wird
   beim Einladenden abgeholt, und beide sehen den Chat.

## 6. Doku

- `ENCRYPTION.md`, ADR 0015, 0016, 0017, 0020: je ein Satz „Labels bis
  2026-10-13: `imagey-…`; Clients lesen beide (siehe
  `docs/plans/legacy-label-fallback.md`)“.
- **ADR 0013 A9** (keine Produktnamen in Protokoll-Namen): Nachtrag, dass
  eine Umbenennung bestehende Daten bricht. Für die Server-Keyfiles wurde
  sie zurückgenommen (`d21b347`), für die Client-Labels gibt es diesen
  Fallback. Künftige Umbenennungen nur mit Fallback.

## 7. Reihenfolge

Ein Branch, zwei Commits:

1. `fix: Recover an unreadable notification keyring` (§3.2 inkl. Fall
   „unlesbar“). Das ist der dringendste Teil und kann allein gemergt werden.
2. `fix: Read data encrypted with the old key derivation labels` (§3.1,
   §3.3–§3.6).

Workflow laut AGENTS.md: FE (Contract + Pact) → Lint/`tsc` → FE-Build
(Contract-Gate) → Server-Build (`ContractTest` mit den neuen Pact-Fällen aus
§4) → E2E.
