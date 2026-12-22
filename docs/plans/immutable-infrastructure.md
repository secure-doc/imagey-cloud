# Plan: Immutable Infrastructure für Imagey (IONOS) und SecureDoc (Raspberry Pi)

Stand: 2026-12-20 · spezifiziert (Tickets I0–I5 in eigenen Dateien, §4), nicht begonnen

## 1. Ziel

Beide Server werden **Wegwerf-Server**: Das System lässt sich jederzeit aus Git
neu aufsetzen, ohne Handarbeit auf dem Host. Zustand gibt es nur an **einem**
klar abgegrenzten Ort (Datenträger bzw. später S3).

SecureDoc bleibt bewusst auf dem Raspberry Pi zu Hause, als **Nachweis, dass
man den Server selbst betreiben kann**. Deshalb ist das Setup des Pi die
Referenz-Installation für Selbst-Hoster, und Imagey bei IONOS ist nur eine
weitere Installation desselben Kits.

### Heute

| | Imagey | SecureDoc |
|---|---|---|
| Host | IONOS Cube (Debian, amd64), User `imagey` | Raspberry Pi (arm64), Daten auf SSD |
| Artefakt | `imagey-server-meecrowave-distribution.zip` | dasselbe Zip |
| Deploy | GitHub Actions: `scp` + `ssh` + `unzip` + `meecrowave.sh start` | GitHub Actions `PUT /deployments` → `webhook`-Daemon → `redeploy.sh` |
| Proxy/TLS | nginx + certbot (Webroot) | nginx(?) + eigenes Zertifikat |
| Prozess | ohne Supervisor, startet nach Reboot nicht | ohne Supervisor |
| Secrets | GitHub Secrets → `export` im SSH-Skript | auf dem Host |

Probleme: zwei Deploy-Wege, `meecrowave.sh start` meldet Erfolg auch bei
Startfehlern (502 im September), Zertifikats-Erneuerung ist schon einmal
unbemerkt kaputtgegangen, Konfiguration von Hand auf den Hosts.

## 2. Entscheidungen

| Frage | Entscheidung |
|---|---|
| Ziel | Wegwerf-Server (nicht nur ein unveränderliches Artefakt) |
| SecureDoc | bleibt auf dem Pi, als Referenz-Installation für Selbst-Hoster |
| Artefakt | **ein** Multi-Arch-Container-Image (`linux/amd64`, `linux/arm64`) in GHCR, mit cosign signiert (keyless, GitHub OIDC). Beide Marken unterscheiden sich nur durch die Env-Datei |
| Laufzeit | Docker Compose (für Selbst-Hoster vertrauter als Podman Quadlet) |
| Reverse Proxy / TLS | **Caddy** statt nginx + certbot: automatisches HTTPS, keine Access-Logs per Default |
| Deploy-Richtung | **Pull für beide Server**: Ein systemd-Timer auf dem Host zieht neue Images. CI hat keine Zugangsdaten zu Servern mehr (SSH-Key, `DEPLOYMENT_SECRET`, Webhook fallen weg) |
| Zustand | genau ein Datenträger pro Host: Pi = SSD, IONOS = eigenes Block-Volume. Darauf: Nutzerdaten (`root.path`), Caddy-`/data` (Zertifikate, ACME-Account), Env-Datei. Später Nutzerdaten in S3 (ADR 0023) |
| Secrets | Env-Datei auf dem Datenträger, einmalig angelegt; Kopie im Passwortmanager. Nicht in Terraform-State, nicht in cloud-init |
| Pi-OS | Raspberry Pi OS Lite (für Nachahmer am zugänglichsten), Root-Dateisystem schreibgeschützt über das Overlay-Dateisystem von `raspi-config` |
| IONOS-Host | Debian minimal, per Terraform (`ionos-cloud/ionoscloud`) + cloud-init. Feste IP über einen reservierten IP-Block, damit DNS beim Austausch gleich bleibt |
| Ablage | Kit (`deploy/`) in diesem Repo, versioniert mit dem Image. Terraform für IONOS in `imagey-infrastructure` |
| Downtime | Sekunden beim Neustart sind akzeptabel; kein Blue/Green |
| Java | Laufzeit und Build auf **Java 21**, im Zuge von I0 |
| Health-Check | `GET /health`: App läuft **und** Speicher benutzbar (`BlobStore.isAvailable()`: Verzeichnis beschreibbar bzw. Bucket mit gültigen Zugangsdaten erreichbar), SMTP nicht. Kein Marker im Speicher: eine nicht eingehängte SSD fängt der Host ab (Docker-`data-root` auf dem Datenträger, `RequiresMountsFor`) |
| Alarmierung | Mail über das App-SMTP an `ALERT_EMAIL` (Update-Rollback, verweigerte Signatur, Dienst-Ausfall) |
| Backup | Pi vorerst keins; Imagey bis I5 keins, danach Bucket-Versionierung. Kit enthält kein Backup |
| Kit-Updates | Kit-Stand wird beim Aufsetzen fest installiert; Kit-Änderung = Host ersetzen (IONOS `terraform apply -replace`, Pi neu flashen) |
| Update-Takt | Timer alle 5 Min., jederzeit, beide Server |
| Admin-Zugang | IONOS: SSH nur per Key; Pi: SSH nur aus dem LAN |
| Terraform-State | lokal, gitignored |
| Domains | Pi: `secure-doc.store`, `secure-doc.cloud`, `secure.doc.store`; IONOS: `imagey.cloud`, `imagey.app`; `www.` leitet jeweils um; `imagey.org` wird nicht bedient |
| GHCR-Sichtbarkeit | **öffentlich**: Selbst-Hoster ziehen ohne Login, die Server brauchen keine Registry-Credentials. Das Image enthält keine Secrets und keine Daten (alles kommt aus der Env-Datei bzw. vom Datenträger) |
| Update-Kanal | **beide Server folgen `main`**. Release-Tags (`vX.Y.Z`, `stable`) für fremde Selbst-Hoster erst, wenn es sie gibt |

Bewusst verworfen: Kubernetes/Nomad (Overhead für eine Instanz pro Server),
Packer-VM-Images pro Release (das Container-Image ist das Release), Cloudflare
Tunnel o. ä. für den Pi (der Proxy terminiert TLS und könnte das ausgelieferte
JavaScript verändern, damit wäre die Ende-zu-Ende-Verschlüsselung
ausgehebelt), Watchtower (nicht mehr gepflegt; eigenes Skript mit Health-Check
und Rollback ist kaum größer).

### Erreichbarkeit des Pi

Portweiterleitung am Router mit DynDNS. Damit funktionieren die HTTP-01- und
TLS-ALPN-Challenges von Caddy ohne DNS-Plugin.

- Router leitet **80/TCP, 443/TCP und 443/UDP** (HTTP/3) an den Pi weiter.
  Ohne 443/UDP fallen Browser auf HTTP/2 zurück, das ist unkritisch. SSH wird
  **nicht** weitergeleitet.
- Der Pi bekommt eine feste LAN-Adresse per DHCP-Reservierung im Router.
- Das DynDNS-Update bleibt **außerhalb des Pi** (Router), damit es kein
  Zustand auf dem Wegwerf-System ist. Läuft es heute auf dem Pi, kommt es als
  optionaler `ddclient`-Dienst ins Kit, Zugangsdaten in der Env-Datei.
- Die SecureDoc-Domains zeigen per CNAME (bzw. bei der Apex-Domain per
  vom DynDNS-Dienst gepflegtem A/AAAA-Record) auf den DynDNS-Namen.
- Ein IP-Wechsel des Anschlusses bedeutet kurze Nichterreichbarkeit bis zum
  DNS-Update; Caddy selbst ist davon nicht betroffen.
- Die Kit-README beschreibt Portweiterleitung und DynDNS als Standardweg für
  Selbst-Hoster zu Hause, mit Hinweis auf DS-Lite-Anschlüsse (kein eigenes
  IPv4, Portweiterleitung nur über IPv6 möglich).

## 3. Zielbild

```
GitHub Actions ── build, test, sign ──► ghcr.io/<org>/imagey-server:{main,sha-…}
                                              ▲                 ▲
                                    pull (Timer)        pull (Timer)
                                              │                 │
                     IONOS-VM (wegwerfbar)          Raspberry Pi (SD neu flashbar)
                     ├─ caddy  :80/:443              ├─ caddy  :80/:443
                     ├─ app    :8080 (intern)        ├─ app    :8080 (intern)
                     └─ /srv/imagey  ◄── Volume      └─ /srv/imagey  ◄── SSD
                          ├─ data/      (root.path)       ├─ data/
                          ├─ caddy/     (/data)           ├─ caddy/
                          ├─ docker/    (data-root)       ├─ docker/
                          └─ imagey.env                   └─ imagey.env
```

### Kit (`deploy/`)

| Datei | Inhalt |
|---|---|
| `compose.yaml` | `app` (Image per Digest, `env_file: /srv/imagey/imagey.env`, `restart: unless-stopped`, Healthcheck, JVM-Heap-Limit über `JAVA_OPTS`) und `caddy` (offizielles Image, Ports 80/443 TCP + 443 UDP für HTTP/3) |
| `Caddyfile` | `{$DOMAINS} { reverse_proxy app:8080 }` plus Redirect von `www.` |
| `imagey.env.example` | alle Pflichtwerte: `ROOT_PATH`, `AUTHENTICATION_SECRET`, `USER_MAPPING_SECRET`, `DOCUMENT_MAPPING_SECRET`, `SMTP_*`, `PUSH_VAPID_*`, `REGISTRATION_MODE`, `FEDERATION_TRUSTED_PROXIES`, `DOMAINS`, `CHANNEL` |
| `imagey-update` + `.service`/`.timer` | alle 5 Min.: Digest des Kanals auflösen → bei Änderung `cosign verify` → `docker compose up -d` → bis zu 2 Min. auf healthy warten → sonst vorherigen Digest wieder starten und melden. Letzter guter Digest in `/srv/imagey/last-good` |
| `bootstrap.sh` | auf einem frischen Debian bzw. Pi OS: Docker installieren, `data-root` nach `/srv/imagey/docker`, Kit nach `/opt/imagey`, Timer aktivieren, Firewall (nur 22 aus dem LAN bzw. von der Admin-IP, 80, 443) |
| `README.md` | „Selbst hosten in 15 Minuten“ (Pi und beliebige VM) |

Das bestehende `docker-compose.yml` im Repo-Root bleibt die lokale
Entwicklungsumgebung (Greenmail, MinIO) und wird nicht zum Kit.

## 4. Tickets

| Ticket | Spezifikation | Abhängig von |
|---|---|---|
| I0 Java 21, Health-Endpoint, Produktions-Image | [infra-i0-image.md](infra-i0-image.md) | – |
| I1 Self-Hosting-Kit | [infra-i1-kit.md](infra-i1-kit.md) | I0 |
| I2 Raspberry Pi (SecureDoc) | [infra-i2-raspberry-pi.md](infra-i2-raspberry-pi.md) | I0, I1 |
| I3 IONOS (Imagey) | [infra-i3-ionos.md](infra-i3-ionos.md) | I0, I1 (I2 vorher empfohlen) |
| I4 Aufräumen | [infra-i4-cleanup.md](infra-i4-cleanup.md) | I2, I3 |
| I5 Imagey-Daten nach S3 | [infra-i5-s3.md](infra-i5-s3.md) | I3, zügig |

## 5. Risiken und Hinweise

- **Let's-Encrypt-Limits**: Caddy-`/data` muss auf dem Datenträger liegen;
  Tests nur gegen Staging.
- **Rollback und Daten**: Ein Rollback setzt nur das Image zurück. Ändert eine
  neue Version das Datenformat auf dem Datenträger, hilft er nicht. Solche
  Änderungen brauchen Abwärtskompatibilität oder eine Migration.
- **Beide folgen `main`**: Ein fehlerhafter Build erreicht beide Server
  innerhalb von Minuten. Schutz sind die CI-Gates (Build + E2E vor dem
  Image-Push) und der automatische Rollback bei rotem Health-Check; Fehler,
  die der Health-Check nicht sieht, treffen beide.
- **Pull-Verzögerung**: Bis zu 5 Minuten zwischen Push und Deploy, und CI sieht
  nicht, ob der Deploy geklappt hat. Ausgleich: Status über `systemctl` bzw.
  Mail bei `failed`.
- **Pi-Speicher**: JVM-Heap begrenzen (`-Xmx`), sonst kann der OOM-Killer
  zuschlagen.
- **Kein Backup** (bewusst): Ein Verlust der Pi-SSD oder des Imagey-Volumes vor
  I5 bedeutet Datenverlust.
- **cosign-Verifikation** prüft Identität und Workflow
  (`--certificate-identity-regexp` auf das Repo, `--certificate-oidc-issuer
  https://token.actions.githubusercontent.com`).
