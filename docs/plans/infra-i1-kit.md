# I1: Self-Hosting-Kit (`deploy/`)

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert · setzt I0 voraus

## Ziel

Ein Verzeichnis `deploy/` in diesem Repo, mit dem ein frischer Debian- oder
Raspberry-Pi-OS-Host plus ein vorbereiteter Datenträger zu einem laufenden,
sich selbst aktualisierenden Server wird. Beide eigenen Server und fremde
Selbst-Hoster nutzen es identisch.

**Kit-Änderungen werden nicht auf laufende Hosts verteilt.** Der Kit-Stand wird
beim Aufsetzen fest installiert; eine Kit-Änderung heißt: IONOS per
`terraform apply -replace`, Pi neu flashen. Nur das App-Image (und Caddy, §4)
aktualisiert sich selbst.

## 1. Layout

**Im Repo**

```
deploy/
├─ Dockerfile                 (I0)
├─ compose.yaml
├─ Caddyfile
├─ imagey.env.example
├─ bin/
│  ├─ bootstrap.sh            Host einrichten (idempotent)
│  ├─ init-volume.sh          neuen Datenträger anlegen
│  ├─ imagey-update           Pull, Verify, Deploy, Rollback
│  └─ imagey-alert            Mail über App-SMTP
├─ systemd/
│  ├─ imagey.service
│  ├─ imagey-update.service
│  └─ imagey-update.timer
└─ README.md
```

**Auf dem Host**

| Pfad | Inhalt | Zustand? |
|---|---|---|
| `/opt/imagey/` | Kopie von `deploy/` in der Version beim Aufsetzen | nein |
| `/srv/imagey/` | Mountpoint des Datenträgers (SSD bzw. IONOS-Volume) | **ja** |
| `/srv/imagey/.imagey-volume` | Marker „richtiger Datenträger eingehängt“ | ja |
| `/srv/imagey/imagey.env` | Konfiguration und Secrets, `0600 root` | ja |
| `/srv/imagey/data/` | `root.path`, Eigentümer UID 10001 | ja |
| `/srv/imagey/caddy/` | Caddy `/data` (Zertifikate, ACME-Account) | ja |
| `/srv/imagey/docker/` | Docker `data-root` (Images, Container) | Cache, darf verloren gehen |
| `/srv/imagey/state/` | `current-digest`, `previous-digest`, Lock | ja (klein) |

## 2. `compose.yaml`

- Projektname `imagey`, eigenes Netz `imagey` mit festem Subnetz
  `172.30.0.0/24`.
- **app**
  - `image: ghcr.io/secure-doc/imagey-server@${IMAGE_DIGEST}`; `IMAGE_DIGEST`
    kommt aus `/srv/imagey/state/current.env` (geschrieben von
    `imagey-update`), nie ein Tag.
  - `env_file: /srv/imagey/imagey.env`; `environment: ROOT_PATH=/data`,
    `FEDERATION_TRUSTED_PROXIES=172.30.0.0/24`.
  - `volumes: /srv/imagey/data:/data`.
  - keine veröffentlichten Ports; `restart: unless-stopped`;
    `stop_grace_period: 30s`; `read_only: true` mit `tmpfs: /tmp`
    (prüfen, ob Tomcat weitere beschreibbare Pfade braucht, z. B. `work/`).
  - `logging: driver: journald`.
  - Speicher: `mem_limit: ${APP_MEM_LIMIT:-1g}`; Heap folgt über
    `MaxRAMPercentage` aus I0.
- **caddy**
  - `image: caddy:2` (offizielles Image, folgt 2.x).
  - Ports `80:80`, `443:443`, `443:443/udp`.
  - `volumes: ./Caddyfile:/etc/caddy/Caddyfile:ro`, `/srv/imagey/caddy:/data`.
  - `env_file: /srv/imagey/imagey.env` (nur die Caddy-Variablen werden
    genutzt); `depends_on: app` ohne Health-Bedingung (Caddy soll Zertifikate
    auch holen, während die App startet).
  - `restart: unless-stopped`; `logging: driver: journald`.

## 3. `Caddyfile`

```
{
    email {$ACME_EMAIL}
    acme_ca {$ACME_CA:https://acme-v02.api.letsencrypt.org/directory}
}

{$DOMAINS} {
    encode zstd gzip
    header Strict-Transport-Security "max-age=31536000"
    reverse_proxy app:8080
}

{$WWW_DOMAINS} {
    @www header_regexp www Host ^www\.(.+)$
    redir @www https://{re.www.1}{uri} permanent
}
```

- `DOMAINS`/`WWW_DOMAINS` sind komma-getrennte Listen; `www.secure.doc.store`
  → `secure.doc.store` funktioniert über den Regex auch bei drei Labels.
- Keine Access-Logs (Caddy-Default). HSTS ohne `includeSubDomains`/`preload`.
- `reverse_proxy` setzt `X-Forwarded-For/-Proto/-Host`; `DomainNameProvider`
  nutzt Host und Proto, `TrustedProxies` vertraut dem Compose-Subnetz.
- Für Tests: `ACME_CA=https://acme-staging-v02.api.letsencrypt.org/directory`.

## 4. `imagey-update`

Bash, `set -euo pipefail`, läuft als root über `imagey-update.service`
(`Type=oneshot`), Timer `OnBootSec=2min`, `OnUnitActiveSec=5min`,
`RandomizedDelaySec=30s`. `flock /srv/imagey/state/update.lock`.

1. `docker pull ghcr.io/secure-doc/imagey-server:main`, Digest aus
   `RepoDigests` lesen.
2. Gleich `current-digest` → Ende (kein Log außer Debug).
3. `cosign verify` auf `@<digest>` mit Identität
   `^https://github.com/secure-doc/imagey-cloud/\.github/workflows/build\.yaml@refs/heads/main$`
   und OIDC-Issuer von GitHub. Fehlschlag → Alarm, Ende, nichts ändern.
4. `current-digest` → `previous-digest`, neuen Digest nach `current-digest`
   und `current.env`; `docker compose up -d app`.
5. Bis 300 s auf `docker inspect` Health `healthy` warten.
6. Gesund → `docker image prune` (alles außer current/previous), Ende.
7. Ungesund → `previous-digest` zurück nach `current-digest`/`current.env`,
   `docker compose up -d app`, erneut auf `healthy` warten, Alarm mit beiden
   Digests und den letzten 50 Log-Zeilen des fehlgeschlagenen Containers.
   Der fehlgeschlagene Digest wird in `state/bad-digest` gemerkt und nicht
   erneut versucht, bis `main` einen anderen Digest hat.
8. Einmal täglich (Datei-Zeitstempel in `state/`): `docker compose pull caddy`
   und `up -d caddy`; schlägt Caddy danach fehl → Alarm (kein automatischer
   Rollback für Caddy).

Erster Lauf ohne `current-digest`: Schritt 7 entfällt, Alarm bei Fehlschlag.

## 5. `imagey-alert`

- Mail per `curl --url smtp(s)://$SMTP_HOST:$SMTP_PORT --ssl-reqd --mail-from
  $SMTP_USER --mail-rcpt $ALERT_EMAIL --user ...` aus `imagey.env`; keine
  zusätzliche Software.
- Betreff `[imagey-update] <hostname>: <Ereignis>`.
- Ruft auch `OnFailure=` von `imagey.service` und `imagey-update.service` auf
  (Template-Unit `imagey-alert@.service`).
- Kann der Mailversand selbst nicht zugestellt werden, bleibt nur das Journal.

## 6. `imagey.env.example`

| Variable | Pflicht | Bemerkung |
|---|---|---|
| `DOMAINS`, `WWW_DOMAINS`, `ACME_EMAIL` | ja | Caddy |
| `ACME_CA` | nein | Staging für Tests |
| `AUTHENTICATION_SECRET`, `USER_MAPPING_SECRET`, `DOCUMENT_MAPPING_SECRET` | ja | **Verlust = Daten unlesbar**, Kopie im Passwortmanager |
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASSWORD` | ja | App-Mails und Alarm |
| `ALERT_EMAIL` | ja | Empfänger der Alarme |
| `PUSH_VAPID_PUBLIC_KEY`, `PUSH_VAPID_PRIVATE_KEY`, `PUSH_VAPID_SUBJECT` | nein | ohne: Push aus |
| `REGISTRATION_MODE` | nein | Default `invite` |
| `FEDERATION_ENABLED` | nein | Default `false` |
| `APP_MEM_LIMIT`, `JAVA_OPTS` | nein | Pi: kleiner wählen |
| `STORAGE_TYPE`, `STORAGE_S3_*`, `AWS_*` | nein | erst I5 |

`ROOT_PATH` und `FEDERATION_TRUSTED_PROXIES` setzt `compose.yaml`, sie
gehören nicht in die Datei.

## 7. `init-volume.sh <mountpoint>`

Für einen leeren, bereits formatierten und eingehängten Datenträger:
Verzeichnisse aus §1 anlegen, `.imagey-volume` schreiben, `data/` an UID 10001 geben, `imagey.env` aus dem Beispiel erzeugen
und die drei Secrets mit `openssl rand -base64 32` füllen (Hinweis: jetzt im
Passwortmanager sichern). Bricht ab, wenn der Datenträger nicht leer ist.
Für Migrationen (I2/I3) **nicht** verwenden: dort werden bestehende Secrets
übernommen.

## 8. `bootstrap.sh`

Idempotent, als root, Parameter `--ssh-from <cidr>` (Default `0.0.0.0/0`,
Pi: LAN-Netz). Bricht ab, wenn:
`uname -m` nicht `x86_64`/`aarch64` · `/srv/imagey` kein Mountpoint ·
`.imagey-volume` oder `imagey.env` fehlt.

1. Pakete: Docker Engine + Compose-Plugin aus dem Docker-APT-Repo, `curl`,
   `nftables`, `unattended-upgrades` (nur IONOS, §9).
2. `/etc/docker/daemon.json`: `data-root=/srv/imagey/docker`,
   `log-driver=journald`, `live-restore=true`.
3. cosign: feste Version, SHA256 gegen im Skript hinterlegte Prüfsumme.
4. `deploy/` nach `/opt/imagey/` kopieren (inkl. Commit-Hash in
   `/opt/imagey/VERSION`).
5. systemd-Units installieren: `imagey.service` (`Type=oneshot`,
   `RemainAfterExit=yes`, `RequiresMountsFor=/srv/imagey`, `After=docker.service`,
   `ExecStart=docker compose up -d`, `ExecStop=docker compose down`),
   Update-Service und -Timer, Alert-Template; alles `enable`.
6. nftables: eingehend nur `22/tcp` aus `--ssh-from`, `80/tcp`, `443/tcp`,
   `443/udp`, established, loopback; Docker-Regeln nicht überschreiben
   (Docker-Ports werden über `DOCKER-USER` bzw. die Compose-Ports geöffnet,
   prüfen, dass nur 80/443 nach außen offen sind).
7. sshd: `PasswordAuthentication no`, `PermitRootLogin no`,
   `KbdInteractiveAuthentication no`.
8. journald: `SystemMaxUse=200M`, `MaxRetentionSec=7day`.
9. Erstes `imagey-update` direkt ausführen.

## 9. Host-Updates

- IONOS: `unattended-upgrades` nur Security, ohne automatischen Reboot; der
  Host wird ohnehin regelmäßig ersetzt (Kit-Änderungen, spätestens
  vierteljährlich).
- Pi: keine Paket-Updates im Betrieb (Overlay-FS verwirft sie); OS-Updates =
  neu flashen (I2).

## 10. README

„Selbst hosten“: Voraussetzungen (64-bit-Host, ≥ 2 GB RAM empfohlen, Domain,
Ports 80/443, SMTP-Zugang), Datenträger vorbereiten, `init-volume.sh`,
`bootstrap.sh`, Router/DynDNS zu Hause inkl. DS-Lite-Hinweis, Raspberry Pi
mit Overlay-FS, Backup-Hinweis (Kit enthält keins), Wiederaufbau, Secrets
sichern.

## 11. Tests

- CI: `shellcheck deploy/bin/*`, `docker compose -f deploy/compose.yaml config`
  mit Beispiel-Env, `caddy validate` gegen das Caddyfile (im `caddy:2`-Container).
- Manuell in einer Debian-VM (lokal, z. B. UTM) mit einer öffentlich
  erreichbaren Testdomain oder `ACME_CA` Staging:
  1. `init-volume.sh` + `bootstrap.sh` → `/health` über HTTPS 200.
  2. Reboot → kommt ohne Eingriff wieder.
  3. Datenträger aushängen, Reboot → `imagey.service` startet nicht, Alarm-Mail.
  4. Rollback: ein Test-Image `ghcr.io/secure-doc/imagey-server-test:broken`
     (`FROM` dem echten Image, `CMD ["sleep", "infinity"]`, also nie gesund),
     von Hand mit cosign signiert; `imagey-update` mit `IMAGE_REF` und
     `COSIGN_IDENTITY` darauf zeigen lassen → Rollback auf den vorigen Digest +
     Alarm-Mail.
  5. Unsigniertes Image → wird verweigert, Alarm.
- `IMAGE_REF` (Default `ghcr.io/secure-doc/imagey-server:main`) und
  `COSIGN_IDENTITY` sind nur für Tests überschreibbar.

## Nicht Teil dieses Tickets

Backup (Pi vorerst keins, Imagey bis I5 keins), Monitoring von außen,
mehrere App-Instanzen.
