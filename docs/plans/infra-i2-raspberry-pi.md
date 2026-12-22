# I2: Raspberry Pi umstellen (SecureDoc)

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert · setzt I0 + I1 voraus

## Ziel

SecureDoc läuft auf dem Pi aus dem Kit: OS auf einer SD-Karte, die jederzeit
neu geflasht werden kann, Root-Dateisystem schreibgeschützt, aller Zustand auf
der SSD. Der Webhook-Deploy ist abgeschaltet.

## Bekannt

- Älteres Modell, `aarch64`, bootet von SD-Karte, Daten auf SSD.
- Erreichbar über Portweiterleitung am Router und DynDNS.
- Domains: `secure-doc.store`, `secure-doc.cloud`, `secure.doc.store`, jeweils
  `www.` → ohne `www.`.

## 1. Bestandsaufnahme (vor jeder Änderung, Ergebnis hier nachtragen)

| Frage | Befehl / Ort |
|---|---|
| Modell, RAM | `cat /proc/device-tree/model; free -h` |
| OS | `cat /etc/os-release` |
| SSD: Gerät, Dateisystem, UUID, Mountpoint, Belegung | `lsblk -f; findmnt; df -h` |
| Wo liegt `root.path` heute, wem gehört es | Startskript/Env von Meecrowave unter `/opt/secure-doc/` |
| **Aktuelle Secrets** (`AUTHENTICATION_SECRET`, `USER_MAPPING_SECRET`, `DOCUMENT_MAPPING_SECRET`, SMTP, VAPID) | Env des laufenden Prozesses: `sudo cat /proc/$(pgrep -f meecrowave)/environ \| tr '\0' '\n'`; sofort in den Passwortmanager |
| Proxy/TLS heute | nginx-Konfiguration, Zertifikatspfade |
| DynDNS-Update | im Router oder auf dem Pi (`ddclient`, Cron)? |
| Router-Weiterleitungen | welche Ports (80, 443, 9090 für den Webhook, 22?) |
| weitere Dienste auf dem Pi | `systemctl list-units --type=service --state=running` |

**Ohne die drei Secrets sind die Daten nach der Umstellung unlesbar.** Der
Schritt ist Voraussetzung für alles Weitere.

## 2. Entscheidungen für den Pi

| | |
|---|---|
| OS | Raspberry Pi OS Lite 64 bit, aktuelles Release |
| Erstkonfiguration | Raspberry Pi Imager: Hostname `securedoc`, Nutzer, SSH-Key, kein Passwort-Login. Prüfen, ob die Imager-Version cloud-init schreibt; sonst die übliche `firstrun`-Konfiguration |
| SSH | nur aus dem LAN (`bootstrap.sh --ssh-from <LAN-CIDR>`), keine Weiterleitung im Router |
| SSD | in `/etc/fstab` per UUID nach `/srv/imagey`, `defaults,noatime,nofail`; `nofail`, damit der Pi ohne SSD bootet und per SSH erreichbar bleibt (`imagey.service` startet dann wegen `RequiresMountsFor` nicht und alarmiert) |
| Speicher | `APP_MEM_LIMIT` und `JAVA_OPTS` nach RAM: 1 GB → `640m` / `-Xmx384m`; 2 GB → `1g`; ≥ 4 GB → Default. Bei 1 GB zusätzlich Swap-Datei auf der SSD (`/srv/imagey/swapfile`, 1 GB), nicht auf der SD |
| Overlay-FS | `raspi-config nonint do_overlayfs 0` nach erfolgreichem Bootstrap; Boot-Partition ebenfalls schreibgeschützt |
| Journal | flüchtig (`Storage=volatile`), da Root ohnehin verworfen wird |
| Alarm | Mail über App-SMTP an `ALERT_EMAIL` |
| Backup | vorerst keins (bewusst) |

## 3. Datenträger vorbereiten (SSD, Pi noch im alten Betrieb)

1. Alten Dienst stoppen (Wartungsfenster, Minuten).
2. Auf der SSD Struktur aus I1 §1 herstellen, **ohne** `init-volume.sh`:
   - bestehendes `root.path` nach `data/` verschieben (gleiche Partition, also
     `mv`, kein Kopieren);
   - `.imagey-volume` anlegen;
   - `chown -R 10001:10001 data`;
   - `imagey.env` aus `imagey.env.example` mit den Werten aus der
     Bestandsaufnahme füllen, `chmod 600`; `DOMAINS`, `WWW_DOMAINS`,
     `ACME_EMAIL`, `ALERT_EMAIL` ergänzen.
3. Alte SD-Karte beiseite legen und **nicht** löschen (Rückfallebene für
   14 Tage). Zurück auf alt hieße: alte SD rein, `data/` wieder an den alten
   Pfad verschieben.

## 4. Neue SD-Karte

1. Flashen (§2), booten, SSD per fstab einhängen.
2. Kit-Version wählen: Commit auf `main`, auf dem I1 liegt; `deploy/` auf den
   Pi kopieren (`git clone` + `git checkout <commit>` oder `scp`).
3. Router: 80/TCP, 443/TCP, 443/UDP auf die (per DHCP reservierte) Pi-Adresse;
   9090 und alle anderen alten Weiterleitungen entfernen.
4. `bootstrap.sh --ssh-from <LAN-CIDR>` → holt das Image, startet App und
   Caddy, Caddy holt Zertifikate für alle sechs Namen.
5. Prüfen: `https://secure-doc.store/health` = 200, Login und ein bestehendes
   Dokument öffnen, `www.`-Weiterleitungen, Zertifikat gültig.
6. Overlay-FS aktivieren, Reboot, erneut prüfen.

## 5. Aufräumen

- In `.github/workflows/build.yaml` den Schritt „Upload bundle“
  (`curl … https://secure-doc.store/deployments`) entfernen.
- Secret `DEPLOYMENT_SECRET` löschen (I4 sammelt den Rest).
- nginx, certbot, `webhook` gibt es auf der neuen SD-Karte nicht mehr; nichts
  zu deinstallieren.

## 6. Fertig, wenn

1. Reboot → SecureDoc kommt ohne Eingriff wieder.
2. Merge eines trivialen Commits auf `main` → nach spätestens ~10 Min. läuft
   der neue Digest auf dem Pi (`/srv/imagey/state/current-digest`).
3. SSD abgezogen + Reboot → Pi per SSH erreichbar, Alarm-Mail kommt an, nach
   Wiederanstecken + Reboot läuft alles.
4. **Probe aufs Exempel:** eine zweite SD-Karte frisch nach §4 aufgesetzt
   (ohne Blick auf die erste), Tausch → läuft. Dauer notieren, in die README.
5. Die alte SD-Karte wird nach 14 Tagen ohne Probleme gelöscht.

## Risiken

- Älterer Pi: JVM-Start dauert lange; `start-period` 180 s und
  Update-Timeout 300 s ggf. anpassen.
- Pi 3 und älter haben nur USB 2: SSD-Durchsatz begrenzt, für die Last ok.
- Stromausfall während Schreibvorgang: SSD-Dateisystem ggf. prüfen
  (`fsck` beim Boot ist Default).
