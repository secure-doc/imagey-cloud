# I0: Java 21, Health-Endpoint, Produktions-Image

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert

## Ziel

CI veröffentlicht nach jedem grünen `main`-Build ein signiertes Multi-Arch-Image
`ghcr.io/secure-doc/imagey-server`, das ohne weitere Dateien läuft und über
`/health` meldet, ob es seinen Speicher erreicht. Laufzeit und Build auf Java 21.

Der bestehende `deploy`-Job bleibt unverändert, bis I2/I3 die Server
umgestellt haben.

## 1. Java 21

- `imagey-server/pom.xml` (und ggf. Root-/`imagey-web`-POM): `maven.compiler.source`/
  `target` 17 → `maven.compiler.release` 21.
- `.github/workflows/build.yaml`: alle `setup-java` auf `java-version: '21'`.
  Cache-Keys enthalten die Java-Version nicht → einmal kalter Cache, ok.
- Basis-Images: Root-`Dockerfile` (`maven:3.9-eclipse-temurin-21`,
  `eclipse-temurin:21-jre`) und `imagey-e2e/Dockerfile` (`eclipse-temurin:21-jre`).
- Prüfen: Meecrowave 2.0.0 (Tomcat/OWB/CXF), JaCoCo 0.8.13, Checkstyle, Johnzon
  laufen unter 21. Nachweis = kompletter Root-Build inkl. E2E grün.
- Kein Einsatz neuer Sprachfeatures in diesem Ticket.

## 2. Health-Endpoint

| | |
|---|---|
| Pfad | `GET /health` und `HEAD /health` (außerhalb von `/users`, also nicht JAX-RS) |
| Umsetzung | `HealthFilter` als `@WebFilter(urlPatterns = "/health")` analog `ManifestFilter`; `"/health"` in `FrontendFilter.PREFIXES` aufnehmen, sonst wird auf `index.html` weitergeleitet |
| Auth | keine |
| Prüfung | neue Methode `BlobStore.isAvailable()` (siehe unten) |
| Antwort gesund | `200`, `text/plain`, Body `OK` |
| Antwort ungesund | `503`, Body `UNAVAILABLE`, keine Details (kein Stacktrace, kein Pfad); Ursache nur ins Log (WARN, gedrosselt auf eine Meldung pro Minute) |
| Header | `Cache-Control: no-store` |

**`BlobStore.isAvailable()`** prüft nur, ob der Speicher benutzbar ist, nicht
seinen Inhalt. Eine frische Installation ohne Nutzer ist also gesund.

- `FilesystemBlobStore`: `root.path` ist ein Verzeichnis und lesbar sowie
  beschreibbar (`Files.isDirectory`, `isReadable`, `isWritable`).
- `S3BlobStore`: `exists("health")` (HEAD auf einen nicht vorhandenen
  Schlüssel) läuft ohne Exception durch; `false` ist das erwartete Ergebnis.
  Ein 403, ein Netzwerk- oder Endpoint-Fehler ergeben `false` bzw. eine
  Exception → ungesund. Achtung: Ohne `s3:ListBucket`-Recht antwortet S3 auf
  fehlende Objekte mit 403 statt 404. Der Server-Nutzer braucht das Recht
  ohnehin (die App listet), mit der Bucket-Policy aus `ops/s3/` abgleichen.

**Kein Marker im Speicher:** Den Fall „SSD bzw. Volume nicht eingehängt, App
schreibt auf das Boot-Medium“ fängt der Host ab, nicht die App: Das
Docker-Datenverzeichnis liegt auf dem Datenträger (ohne ihn gibt es weder
Image noch Container), und `imagey.service` hat
`RequiresMountsFor=/srv/imagey` (I1).

**Tests:** `isAvailable()` in den bestehenden `BlobStoreContractTest`
aufnehmen (Filesystem: vorhandenes, fehlendes und schreibgeschütztes
Verzeichnis; S3 gegen MinIO: gültige und ungültige Zugangsdaten). Unit-Test für
`HealthFilter` (verfügbar/nicht verfügbar/wirft) und ein
Meecrowave-Integrationstest (`meecrowave-junit`) für `GET /health` → 200. Kein
Pact: das Frontend ruft `/health` nicht auf. Checkstyle und Coverage wie üblich.

## 3. Produktions-Image (`deploy/Dockerfile`)

```
FROM eclipse-temurin:21-jre AS unpack   # unzip nur hier
COPY imagey-server-meecrowave-distribution.zip /tmp/
RUN unzip ... -d /opt && chmod +x .../bin/meecrowave.sh

FROM eclipse-temurin:21-jre
RUN apt-get install curl (nur falls nicht im Basis-Image), Cache löschen
COPY --from=unpack /opt/imagey-server-distribution /app
RUN useradd --uid 10001 --no-create-home imagey
USER 10001
ENV ROOT_PATH=/data JAVA_OPTS="-XX:MaxRAMPercentage=60"
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=180s \
  CMD curl -fsS http://localhost:8080/health || exit 1
CMD ["/app/bin/meecrowave.sh", "run"]
```

- Keine Testdaten, keine `.env`, keine Secrets. Konfiguration nur per
  Umgebungsvariablen (MP Config: `FOO_BAR` → `foo.bar`).
- Logging: nur stdout/stderr. Prüfen, ob die log4j2-Konfiguration des Bundles
  in `logs/` schreibt; wenn ja, im Image eine Konsolen-Konfiguration setzen
  (`MEECROWAVE_LOG4J2_PATH` bzw. Datei im Bundle). `logs/` muss nicht
  beschreibbar sein.
- Labels: `org.opencontainers.image.source=https://github.com/secure-doc/imagey-cloud`,
  `.revision`, `.created`, `.licenses`.
- `start-period` 180 s, weil der JVM-Start auf einem älteren Pi lange dauert.

## 4. CI-Job `image`

- Bedingung: `push` auf `main`; `needs: [build, e2e]`.
- `permissions: contents: read, packages: write, id-token: write`.
- Schritte: Bundle-Artefakt laden → `docker/setup-qemu-action` →
  `docker/setup-buildx-action` → Login GHCR mit `GITHUB_TOKEN` →
  `docker/metadata-action` (Tags `main`, `sha-<7 Zeichen>`) →
  `docker/build-push-action` mit `platforms: linux/amd64,linux/arm64`,
  `context: deploy/` (Bundle vorher dorthin kopieren), GHA-Cache →
  **Smoke-Test** (amd64): leeres, beschreibbares Temp-Verzeichnis als `/data`
  (Eigentümer UID 10001), Container mit Dummy-Secrets starten, bis zu 180 s auf `/health` = 200 warten →
  `sigstore/cosign-installer` → `cosign sign --yes ghcr.io/secure-doc/imagey-server@<digest>`.
- Smoke-Test vor dem Push wäre sauberer, braucht aber ein lokales Laden des
  amd64-Teils (`load: true` ist mit Multi-Arch nicht möglich). Reihenfolge:
  erst amd64 bauen, laden, testen, dann Multi-Arch bauen und pushen
  (Layer-Cache macht den zweiten Build billig).
- Einmalig von Hand: Package in GHCR auf **Public** stellen und mit dem Repo
  verknüpfen.

## 5. Fertig, wenn

- Root-Build (`mvn install`, inkl. E2E) unter Java 21 grün.
- `GET /health` liefert 200 bei benutzbarem Speicher (auch leer), 503 bei
  fehlendem oder schreibgeschütztem `root.path` bzw. ungültigen S3-Zugangsdaten.
- Nach Merge auf `main` liegen `main` und `sha-…` als Multi-Arch-Manifest in
  GHCR, ohne Login ladbar.
- `cosign verify ghcr.io/secure-doc/imagey-server:main
  --certificate-identity-regexp '^https://github.com/secure-doc/imagey-cloud/'
  --certificate-oidc-issuer https://token.actions.githubusercontent.com` ist grün.
- `docker history` und Dateiliste des Images enthalten keine Testdaten/Secrets.
- Das arm64-Image startet auf dem Pi (`docker run` mit leerem Temp-Verzeichnis).

## Nicht Teil dieses Tickets

- E2E-Suite auf das Produktions-Image umstellen (sinnvoll, eigenes Ticket).
- Abschalten des alten `deploy`-Jobs (I2/I3/I4).
