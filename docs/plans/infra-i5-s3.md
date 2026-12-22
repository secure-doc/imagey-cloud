# I5: Imagey-Nutzerdaten nach S3

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert · nach I3, **zügig** (bis dahin kein Backup)

## Ziel

Imagey speichert Nutzerdaten im IONOS-Bucket aus ADR 0023 (`storage.type=s3`).
Auf dem Volume bleiben nur Caddy-Daten, `imagey.env` und Docker-Cache. Die
Versionierung des Buckets ersetzt das fehlende Backup. Der Pi bleibt beim
Dateisystem (Nachweis „ohne Cloud“).

Überschneidet sich mit [account-deletion-and-privacy.md](account-deletion-and-privacy.md)
(Bucket, Lifecycle, Bucket-Policy); dort Beschlossenes gilt.

## 1. Voraussetzungen

- Bucket in Frankfurt (`eu-central-4`) angelegt, Versionierung an,
  Lifecycle aus `ops/s3/lifecycle.json`, Policy aus `ops/s3/bucket-policy.json`,
  technischer Server-Nutzer mit Zugangsschlüssel.
- `BlobStoreContractTest` grün gegen einen IONOS-**Scratch**-Bucket, vor allem
  die Conditional Writes (`putIfAbsent`, `putIfVersionMatches`), auf denen die
  Ordner-Nebenläufigkeit (ADR 0011) beruht. Bei IONOS undokumentiert, also
  Pflicht. Schlägt das fehl: I5 stoppen, Problem in eigenem Ticket lösen.
- Checksum-Einstellung `WHEN_REQUIRED` (`BlobStoreProducer`) ist auf `main`.

## 2. Konfiguration (`imagey.env`)

```
STORAGE_TYPE=s3
STORAGE_S3_BUCKET=<bucket>
STORAGE_S3_REGION=eu-central-4
STORAGE_S3_ENDPOINT=https://s3.eu-central-4.ionoscloud.com
STORAGE_S3_PATH_STYLE_ACCESS=false
AWS_ACCESS_KEY_ID=...
AWS_SECRET_ACCESS_KEY=...
```

Endpoint und Path-Style gegen die IONOS-Doku prüfen. `ROOT_PATH` bleibt
gesetzt (Pflicht-Property), wird bei `s3` aber nicht genutzt.

## 3. Umzug

1. Erste Kopie bei laufendem Dienst: `rclone sync /srv/imagey/data/
   ionos:<bucket>/` (Schlüssel = relativer Pfad, genau wie `FilesystemBlobStore`
   sie bildet; vorher an zwei, drei Beispielpfaden prüfen, dass
   `S3BlobStore` dieselben Schlüssel erwartet).
2. Wartungsfenster: App stoppen (`docker compose stop app`), zweites
   `rclone sync` (Delta).
3. `imagey.env` um §2 ergänzen, `docker compose up -d app`.
4. `/health` = 200 (prüft jetzt Erreichbarkeit und Zugangsdaten des Buckets), Login, Dokument,
   Upload in einen geteilten Ordner (Conditional Write), Chat.
5. `data/` auf dem Volume nach 14 Tagen löschen; Volume ggf. verkleinern
   (bzw. beim nächsten `-replace` kleiner anlegen).

## 4. Rückweg

App stoppen, `rclone sync` vom Bucket zurück nach `data/`, Storage-Variablen
aus `imagey.env` entfernen, starten.

## 5. Fertig, wenn

- Imagey läuft mit `storage.type=s3`, `/health` grün.
- Ein absichtlich gelöschtes Testobjekt lässt sich über die Versionierung
  wiederherstellen (Wiederherstellung einmal geübt und in der README
  beschrieben).
- Volume enthält keine Nutzerdaten mehr.
