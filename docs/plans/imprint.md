# Ticket D8a: Impressum (Anbieterkennzeichnung nach § 5 DDG)

Stand: 2026-12-19 · Branch: noch offen · Teil von D8 in
[account-deletion-and-privacy.md](account-deletion-and-privacy.md) (§6.4),
Voraussetzung für das Play-Release ([android-twa.md](android-twa.md), A6)

## 1. Ziel

Jede Marke (Imagey unter `imagey.cloud`, Secure Doc unter `secure-doc.store`)
hat ein Impressum, das

- **leicht erkennbar** ist: ein Link mit dem Text „Impressum“ / „Imprint“,
  nicht versteckt hinter „Info“ oder „Rechtliches“,
- **unmittelbar erreichbar** ist: von jeder Seite aus mit höchstens zwei
  Klicks, angemeldet wie abgemeldet, im Browser wie in der Android-App (TWA),
- **ständig verfügbar** ist: ohne Login, ohne JavaScript-Fehlerpfad, der es
  verdeckt (z. B. „Loading settings…“), und auch dann, wenn das Backend
  nicht erreichbar ist.

Hintergrund: Seit dem 14.05.2024 regelt § 5 Digitale-Dienste-Gesetz (DDG) die
Impressumspflicht (vorher § 5 TMG). Ob ein unentgeltliches Angebot einer
Privatperson darunter fällt („geschäftsmäßig, in der Regel gegen Entgelt“),
ist nicht eindeutig. Weil ein fehlendes Impressum abmahnfähig ist, Google Play
ohnehin Kontaktdaten des Entwicklers verlangt und die Datenschutzerklärung
(A10) denselben Verantwortlichen nennen muss, bauen wir es in jedem Fall.

## 2. Pflichtangaben (§ 5 Abs. 1 DDG)

| Angabe | Wert | Status |
|---|---|---|
| Vor- und Nachname des Anbieters | Privatperson, für beide Marken | ⚠ liefern |
| Ladungsfähige Anschrift (kein Postfach) | Straße, PLZ, Ort, Land | ⚠ liefern, siehe §6 |
| E-Mail-Adresse | eigene Kontakt-Adresse, z. B. `kontakt@imagey.cloud` | ⚠ festlegen, Postfach einrichten |
| Zweiter schneller Kontaktweg | Telefon **oder** ein Kontaktformular mit Antwort in angemessener Frist | ⚠ entscheiden |
| Handelsregister, USt-IdNr., Aufsichtsbehörde | entfällt (Privatperson, kein Gewerbe) | – |

Optional, aber empfohlen:

- **Verantwortlich für den Inhalt nach § 18 Abs. 2 MStV**: nur nötig bei
  journalistisch-redaktionellen Inhalten. Imagey hat keine, also weglassen.
- **Hinweis zur Streitbeilegung**: Die EU-OS-Plattform ist seit dem
  20.07.2025 abgeschaltet; der früher übliche Link entfällt. Eine Erklärung
  nach § 36 VSBG ist nur für Unternehmer mit mehr als zehn Beschäftigten
  Pflicht. Weglassen.
- Link auf die Datenschutzerklärung (`/privacy`, A10).

## 3. Umsetzung

### 3.1 Frontend (`imagey-web`)

- Neue Seite `src/pages/Imprint.tsx`, Route `/imprint`.
- **Wichtig:** Der `BrowserRouter` in `App.tsx` wird heute erst nach Login
  und geladenen Settings gerendert. `/imprint` (und später `/privacy`,
  `/delete-account`) muss **vor** diesem Gate geroutet werden, damit die
  Seite ohne Konto, ohne Schlüssel und ohne Backend-Aufruf erscheint. Am
  einfachsten: in `main.tsx` bzw. am Anfang von `App` auf
  `location.pathname` prüfen und eine schlanke `PublicLayout`-Komponente
  rendern, die auch D8 für `/privacy` und `/delete-account` nutzt.
- Inhalt pro Marke über `getAppName()`. Die Anbieterdaten sind für beide
  Marken gleich und kommen aus **einer** Konstante
  (`src/legal/provider.ts`), nicht verstreut über die Übersetzungen.
  Die Überschriften und Labels kommen aus `translation/locales/{de,en}.json`.
- Links „Impressum“ und „Datenschutz“:
  - im Login- bzw. Registrierungsdialog (`AuthenticationDialog.tsx`, abgemeldet),
  - in `Settings.tsx` (angemeldet), ohne weitere Unterseite,
  - auf den öffentlichen Seiten selbst (gegenseitig verlinkt).
- Die E-Mail-Adresse als `mailto:`-Link; keine Darstellung als Bild
  (sonst nicht barrierefrei und nicht kopierbar).
- Der Service Worker cacht die Seite mit dem App-Shell, damit sie auch
  offline erreichbar ist.

### 3.2 Backend (`imagey-server`)

- `FrontendFilter` leitet `/imprint` schon heute auf `index.html` um (kein
  Präfix aus `PREFIXES`, kein Suffix aus `SUFFIXES`). Ein Test in
  `FrontendFilterTest` sichert das ab, zusammen mit `/privacy` und
  `/delete-account`.
- Kein neuer Endpunkt.

### 3.3 Android / Play

- Die TWA zeigt dieselben Web-Seiten; nichts Eigenes zu bauen.
- In der Play-Console die Kontaktdaten des Entwicklers für beide Apps
  passend zum Impressum hinterlegen (A6).

## 4. Tests

- **Playwright (imagey-web)**, ohne Pact-Interaktion, weil kein Backend-Aufruf:
  - `/imprint` direkt aufrufen, ohne Login: Name, Anschrift, E-Mail sichtbar,
    kein „Loading settings…“.
  - Link „Impressum“ im Login-Dialog führt auf `/imprint`.
  - Link „Impressum“ in den Einstellungen führt auf `/imprint`.
  - Marke Secure Doc: Seitentitel zeigt den Markennamen.
- **FrontendFilterTest (imagey-server)**: `/imprint` → Forward auf
  `/index.html` mit `no-cache`-Headern.
- Coverage-Gate (`mvn verify` in `imagey-web`) muss grün bleiben.

## 5. Abnahmekriterien

- [ ] `https://imagey.cloud/imprint` und `https://secure-doc.store/imprint`
      liefern das Impressum ohne Login.
- [ ] Erreichbar mit höchstens zwei Klicks von Login-Dialog und Einstellungen.
- [ ] Alle Pflichtangaben aus §2 sind vorhanden und stimmen mit der
      Datenschutzerklärung (A10) und der Play-Console überein.
- [ ] Deutsch und Englisch.
- [ ] Tests aus §4 grün, `npm run lint`, `npx tsc --noEmit`,
      `mvn clean verify` in `imagey-web` und `imagey-server` grün.

## 6. Offen

1. **Anbieterdaten liefern**: Name, ladungsfähige Anschrift, Kontakt-E-Mail,
   zweiter Kontaktweg (Telefon oder Kontaktformular). Dieselben Angaben
   braucht die Datenschutzerklärung (§11.1 im Plan D).
2. **Privatanschrift veröffentlichen?** Die Anschrift muss ladungsfähig sein,
   ein Postfach reicht nicht. Wer seine Wohnadresse nicht veröffentlichen
   will, kann eine Geschäftsadresse oder einen Impressum-Service mit
   Zustellvollmacht nutzen. Entscheidung vor Umsetzung.
3. **Rechtliche Prüfung**: Ich (Claude) bin kein Jurist. Der fertige Text
   sollte geprüft werden, auch die Frage, ob § 5 DDG für dieses Angebot
   überhaupt greift (siehe §1).
