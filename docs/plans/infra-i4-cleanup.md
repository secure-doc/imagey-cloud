# I4: Aufräumen

Teil von [immutable-infrastructure.md](immutable-infrastructure.md) · Stand: 2026-12-20 · spezifiziert · nach I2 + I3

## Ziel

Nichts mehr vom alten Deploy-Weg übrig: keine Server-Zugangsdaten in GitHub,
keine Webhook- und certbot-Reste, Doku beschreibt nur noch das Kit.

## 1. GitHub (`secure-doc/imagey-cloud`)

- `deploy`-Job ist weg (I2 + I3); prüfen, dass `build.yaml` keine Referenz
  mehr auf `appleboy/*`, `secure-doc.store/deployments` oder `secrets.KEY` hat.
- Secrets löschen: `KEY`, `DEPLOYMENT_SECRET`, `SMTP_PASSWORD`, `ROOT_PATH`,
  `AUTHENTICATION_SECRET`, `USER_MAPPING_SECRET`, `DOCUMENT_MAPPING_SECRET`,
  `PUSH_VAPID_PUBLIC_KEY`, `PUSH_VAPID_PRIVATE_KEY`, `PUSH_VAPID_SUBJECT`,
  `ACME_CHALLENGE_PATH` (sofern noch vorhanden).
- Variables löschen: `HOST`, `USERNAME`, `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`.
- **Vorher** prüfen, dass alle Werte im Passwortmanager bzw. in den
  `imagey.env` der Server liegen (Bestandsaufnahmen I2/I3).
- Upload-Artefakt `imagey-server-bundle` bleibt (Eingabe für den Image-Job).

## 2. `imagey-infrastructure`

- Löschen: `redeploy.sh`, `webhook.service`, `hooks.json.tmpl`.
- README: certbot-Anleitung ersetzen durch Verweis auf `terraform/README.md`
  und `imagey-cloud/deploy/README.md`.

## 3. `imagey-cloud`

- `secure-doc.urls`-Default in `microprofile-config.properties` prüfen: Die
  Liste bleibt fachlich (erlaubte Origins), unabhängig vom Deploy.
- Root-`README.md`: Abschnitt „Deployment“ (falls vorhanden) auf
  `deploy/README.md` verweisen.
- Root-`Dockerfile` bleibt die lokale Entwicklungsumgebung; Kommentar oben,
  dass es **nicht** das Produktions-Image ist (das ist `deploy/Dockerfile`).

## 4. Fertig, wenn

- `grep -rn "appleboy\|deployments\|webhook\|certbot"` in beiden Repos findet
  nur noch Doku zum neuen Weg.
- GitHub zeigt keine der oben genannten Secrets/Variables mehr.
- Ein Merge auf `main` erreicht beide Server weiterhin.
