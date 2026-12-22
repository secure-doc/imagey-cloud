# I3: IONOS umstellen (Imagey)

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert · setzt I0 + I1 voraus, I2 vorher empfohlen

## Ziel

Imagey läuft auf einer per Terraform erzeugten VM aus dem Kit. Die VM ist
wegwerfbar: `terraform apply -replace` erzeugt eine neue, das Daten-Volume und
die IP bleiben. Der Cube wird abgeschaltet.

## Bekannt

- Heute: IONOS Cube, Debian, User `imagey`, nginx + certbot, Meecrowave ohne
  systemd, Deploy per `scp`/`ssh` aus GitHub Actions.
- Domains: `imagey.cloud`, `imagey.app`, jeweils `www.` → ohne `www.`.
  `imagey.org` wird nicht bedient.
- Admin-Zugang: SSH nur per Key, von überall.
- Terraform-State lokal, gitignored.
- Backup: bis I5 keins (bewusst, I5 zügig).

## 1. Bestandsaufnahme (auf dem Cube, Ergebnis hier nachtragen)

| Frage | Befehl / Ort |
|---|---|
| Größe (vCPU, RAM, Disk) und Rechenzentrum des Cube | IONOS DCD |
| `ROOT_PATH` und Datenmenge | `du -sh <ROOT_PATH>` |
| **Aktuelle Secrets** | `cat /proc/$(pgrep -f meecrowave)/environ \| tr '\0' '\n'` als `imagey`; sofort in den Passwortmanager |
| DNS-Anbieter und aktuelle TTL der vier Namen | `dig +noall +answer imagey.cloud …` |

**Die GitHub-Secrets lassen sich nicht auslesen.** Die laufende Prozess-Umgebung
ist die einzige Quelle für die heutigen Werte. Ohne `USER_MAPPING_SECRET` und
`DOCUMENT_MAPPING_SECRET` sind die Daten nach dem Umzug nicht mehr zuordenbar.

## 2. Terraform (`imagey-infrastructure/terraform/`)

```
terraform/
├─ versions.tf        terraform >= 1.6, provider ionos-cloud/ionoscloud (gepinnt)
├─ variables.tf
├─ main.tf
├─ cloud-init.yaml.tftpl
├─ outputs.tf         ip, server_id
└─ README.md
```

`.gitignore`: `*.tfstate*`, `.terraform/`, `*.tfvars`. Authentifizierung über
`IONOS_TOKEN` aus der Umgebung. Den lokalen State nach jedem `apply` zusätzlich
sichern (z. B. Passwortmanager-Anhang); Verlust ist reparierbar
(`terraform import`), aber lästig.

| Ressource | Spezifikation |
|---|---|
| `ionoscloud_datacenter` | `imagey-prod`, Location `de/fra` (wie der Bucket aus ADR 0023, prüfen ob `eu-central-4` dazu passt) |
| `ionoscloud_lan` | öffentlich |
| `ionoscloud_ipblock` | Größe 1, `lifecycle { prevent_destroy = true }` |
| `ionoscloud_server` | VCPU-Server, Größe wie heutiger Cube (Variable), Boot-Volume aus dem öffentlichen Debian-Image (aktuelles Stable), `ssh_keys` aus Variable, `user_data` = cloud-init |
| NIC + Firewall | IP aus dem IP-Block; eingehend 22/tcp, 80/tcp, 443/tcp, 443/udp |
| Daten-Volume | eigene Ressource, SSD, Größe Variable (Datenmenge × 3, min. 20 GB), `lifecycle { prevent_destroy = true }`, an den Server gehängt |

**Zu verifizieren, bevor Daten darauf liegen (Spike, Teil dieses Tickets):**
Mit einer Wegwerf-Konfiguration prüfen, dass `terraform apply -replace=ionoscloud_server.app`

1. das Daten-Volume **nicht** neu erzeugt, sondern an den neuen Server hängt,
2. die IP aus dem IP-Block an die neue NIC geht.

Falls der Provider das Volume an den Server koppelt (Ersetzen erzwingt
Neuanlage): Volume außerhalb von Terraform anlegen und per ID anhängen,
oder Snapshot→Volume-Ablauf dokumentieren. Ergebnis hier nachtragen.

## 3. cloud-init

- Pakete aktualisieren, `git` installieren.
- Daten-Volume per Label `imagey-data` (ext4) in `/etc/fstab` nach
  `/srv/imagey`, `defaults,noatime,nofail`; mounten.
- Kit klonen: `https://github.com/secure-doc/imagey-cloud`, Checkout des
  Commits aus der Terraform-Variable `kit_commit` (kein Branch: der
  Kit-Stand gehört zur VM), `deploy/` → `bootstrap.sh`.
- Ist `/srv/imagey/.imagey-volume` nicht da (frisches Volume): nicht
  bootstrappen, Meldung ins cloud-init-Log; Volume wird einmalig von Hand
  vorbereitet (§4). Damit startet eine neue VM nie auf einem leeren Volume.

Kit-Änderung = `kit_commit` anheben + `terraform apply -replace=ionoscloud_server.app`.

## 4. Umzug

**T-1 Tag:** TTL der vier DNS-Namen auf 300 s senken.

**Vorbereitung (Cube läuft weiter):**

1. `terraform apply` → VM und leeres Volume.
2. Per SSH: Volume mit `mkfs.ext4 -L imagey-data` formatieren, mounten,
   Struktur aus I1 §1 anlegen (Verzeichnisse, `.imagey-volume`), **ohne**
   `init-volume.sh`; `imagey.env` mit den Secrets aus der Bestandsaufnahme,
   `DOMAINS=imagey.cloud,imagey.app`, `WWW_DOMAINS=www.imagey.cloud,www.imagey.app`.
3. Erste Kopie bei laufendem Cube: `rsync -aHAX --numeric-ids` von
   `ROOT_PATH` nach `/srv/imagey/data/` (vorab, damit das Wartungsfenster
   kurz bleibt).
4. `bootstrap.sh` noch nicht ausführen.

**Wartungsfenster (~15 Min., Merge-Freeze auf `main`, damit der alte
`deploy`-Job den Cube nicht neu startet):**

5. Meecrowave auf dem Cube stoppen.
6. Zweiter `rsync … --delete` (nur Delta).
7. `chown -R 10001:10001 data`.
8. DNS der vier Namen auf die neue IP.
9. `bootstrap.sh` → App startet; Caddy holt Zertifikate, sobald DNS zeigt.
10. Prüfen: `/health` 200 über HTTPS, Login, bestehendes Dokument und Chat
    öffnen, Push-Test, Mail (Login-Link).

**Danach:**

11. In `.github/workflows/build.yaml` die Schritte „Copy bundle“ und „Deploy“
    entfernen. Ist der `deploy`-Job danach leer (I2 hat den Upload schon
    entfernt): ganzen Job löschen.
12. Merge-Freeze aufheben; erster Merge → Update per Timer kontrollieren.
13. Cube bleibt 14 Tage gestoppt als Rückfallebene, dann löschen. Rückfall
    hieße: DNS zurück, Meecrowave auf dem Cube starten, Daten seit dem Umzug
    gehen verloren (vorher abwägen, ggf. rückwärts `rsync`).
14. TTL wieder hochsetzen.

## 5. Fertig, wenn

1. Reboot der VM → Imagey läuft ohne Eingriff wieder.
2. **Probe:** `terraform apply -replace=ionoscloud_server.app` → neue VM,
   gleiche IP, gleiche Daten, Imagey läuft ohne Handgriff. Dauer notieren.
3. Merge auf `main` → nach spätestens ~10 Min. neuer Digest live.
4. Kein `deploy`-Job mehr, CI braucht keine Server-Zugangsdaten.
5. Cube gelöscht (nach 14 Tagen).

## Risiken

- Zertifikate: In den ersten Minuten nach dem DNS-Wechsel kann Caddy noch
  alte Antworten sehen und erneut versuchen; Let's-Encrypt-Limits sind bei
  vier Namen unkritisch, aber nicht mehrfach hintereinander neu aufsetzen
  (Caddy-Daten liegen auf dem Volume, Ersetzen der VM holt keine neuen).
- Ein Volume-Verlust bis I5 bedeutet Datenverlust (kein Backup, bewusst).
- IONOS-VCPU-Server und Cube haben unterschiedliche Preise; Größe bewusst
  wählen.
