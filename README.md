# imagey-server

## Local Testing and Registration

To test the application locally and complete the registration process, follow these steps:

1. Start the backend and database using `docker compose up -d` (the backend runs on port `8080`, and Greenmail runs on `8081`).
2. Start the frontend from the `imagey-web` folder using `npm run dev` (runs on port `5173` by default).
3. Open the frontend in your browser (`http://localhost:5173`) and enter an email address for registration. A message will appear confirming that an email with a link has been sent.
4. Open Greenmail's OpenAPI UI at `http://localhost:8081/` and locate the endpoint to retrieve messages (e.g., `GET /api/user/{email}/messages/INBOX`).
5. Extract the registration link from the retrieved email body.
6. Replace the domain part of the extracted link (`https://imagey.cloud`) with your local frontend address (`http://localhost:5173` or the respective port).
7. Open the modified link in your browser to complete the registration by setting a password. You will then be logged in and can access features such as the user profile.

## E2E Tests

The `imagey-e2e` module tests flows with several users or devices against the real backend
(server bundle in Docker plus Greenmail). Docker is required.

- `mvn verify -pl imagey-e2e -am -DskipTests -DskipE2E=false` builds frontend and server without
  their tests and runs only the E2E tests. A plain `mvn install` runs them as well; `-DskipE2E`
  (or `-DskipTests`) skips them.
- `npm run e2e` in `imagey-e2e` runs the tests against an already built `imagey-server`
  (`mvn package -pl imagey-server -am -DskipTests`). Arguments are passed to Playwright, e.g.
  `npm run e2e -- --grep E0 --ui`.
- The stack is removed after every run. `E2E_KEEP=1` keeps it for debugging
  (`docker compose -p imagey-e2e down -v` removes it). On failures the server log is written to
  `imagey-e2e/target/e2e-server.log` (all services; `docker compose -p imagey-e2e logs server-a
  server-b` shows both servers while the stack is kept).
- Two independent servers run side by side, with their own data and secrets: A at
  `http://imagey.localhost:<port>` (the default of all tests) and B at
  `http://securedoc.localhost:<port>`. Ports are chosen per run; the tests read them from
  `E2E_BASE_URL` and `E2E_BASE_URL_B`.

## Federation Signing Key

With `federation.enabled=true` the server signs its federation assertions with its own ES256 key
pair (ADR 0013). The public key is published at `GET /users/federation/key` as a JWK Set with one key
(`kid` = RFC 7638 thumbprint); while federation is off the endpoint answers 404 and no key is created.

- The private key is created on first use and stored encrypted (AES-256-GCM, key derived from
  `authentication.secret` with HKDF) as `federation/signing-key.enc`. Changing `authentication.secret`
  makes it unreadable; the server then logs a warning and creates a new one.
- To rotate by hand, delete `federation/signing-key.enc` and restart all instances.
- Keys of other servers are fetched over HTTPS from `https://<domain>/users/federation/key` and cached.
  Domains in `federation.insecure-domains` (comma separated `host[:port]`, for local development and
  E2E only) are fetched over HTTP and may resolve to private addresses.
- Tuning (defaults): `federation.key.max-age` (3600 s), `federation.key-cache.ceiling` (3600 s),
  `federation.key-cache.min` (60 s), `federation.key-cache.negative` (30 s),
  `federation.key-cache.refetch-cooldown` (60 s), `federation.key-fetch.new-domains-per-minute` (30),
  `federation.key-fetch.new-domains-per-minute-and-client` (5), `federation.sessions.per-minute` (30, per client).
- Behind a reverse proxy that does not run on the same host, set `federation.trusted-proxies` (comma separated
  IP addresses or CIDR ranges). Otherwise all clients share the limits of the proxy, also the
  [limits for login mails](#limits-for-login-and-registration-mails) without federation. The server does not start
  if an entry is neither.

## Limits for Login and Registration Mails

Anybody can ask for a login or registration mail. So that nobody can flood a mailbox or try out addresses, the
server answers 429 with `Retry-After` after

- `verifications.per-hour-and-address` (default 5) requests for the same address and
- `verifications.per-hour-and-client` (default 20) requests of the same client within an hour.

The counts are kept in memory and start anew when the server restarts. A client is recognised by its network
address, so a reverse proxy **must** send `X-Forwarded-For`; otherwise all users together get 20 mails per hour. A
proxy on another host also has to be listed in `federation.trusted-proxies`, whether or not federation is on.
Raise the limit per client if many users share one address, e.g. in a company network.

## Limit for Contact Requests

A user can send at most `contact-requests.per-day` (default 50) contact requests within 24 hours, so that
nobody can send invitation mails in bulk; after that the server answers 429 with `Retry-After`. The count
is kept in memory and starts anew when the server restarts.

## Limits for Messages

A message can have at most 64 KB of encrypted content (413 otherwise), and a user can send at most
`chat.messages.per-minute` (default 120) messages within a minute (429 with `Retry-After` otherwise). This
also applies to guests of other servers, whose messages take up the space of the chat's owner.

## Push Notifications (Web Push)

Push notifications (ADR 0020) need a VAPID key pair (RFC 8292) configured on the backend
via `push.vapid.public-key`, `push.vapid.private-key` and `push.vapid.subject`
(MicroProfile Config, so also settable as the env vars `PUSH_VAPID_PUBLIC_KEY`,
`PUSH_VAPID_PRIVATE_KEY` and `PUSH_VAPID_SUBJECT`). Without both keys the feature is
simply off - `GET /users/push/vapid-public-key` returns `404`, so enabling the
"Notifications" toggle in Settings fails with an error message - and the app itself
starts fine either way.

- `docker compose up -d` already sets a throwaway test key pair (see the `meecrowave`
  service's `MEECROWAVE_OPTS` in `docker-compose.yml`), enough to exercise the toggle and
  the subscribe/unsubscribe flow locally. Real delivery to a push service (FCM, Mozilla's
  autopush, ...) still requires a subscription created by an actual browser - it is not
  something a docker-only backend can produce on its own.
- For a real deployment, generate your own pair with `npx web-push generate-vapid-keys`
  and set the three properties above the same way you already set
  `user.mapping.secret`/`document.mapping.secret` and `authentication.secret` - as
  deploy-environment secrets, never committed.
- If only one key is set or the two are no pair, push is off as well and the server logs an `ERROR` at startup.
- Keep the pair: subscriptions are tied to it. After a change, a device receives no notifications until the
  app is opened on it again.

## Testing S3-Compatible Storage Locally

By default `docker compose up -d` also starts a `minio` service, but the backend still stores
everything on the filesystem (`storage.type` defaults to `filesystem`) - `minio` sits there unused
until you opt in. To actually exercise the S3-compatible backend (`storage.type=s3`):

1. In `docker-compose.yml`, swap the `meecrowave` service's `MEECROWAVE_OPTS` line for the commented-out
   one right below it (adds `-Dstorage.type=s3` and the `storage.s3.*`/`aws.*` properties pointing at
   the `minio` service).
2. Create the bucket once (MinIO does not create it for you): `docker compose up -d minio`, then either
   open the console at `http://localhost:9001` (`minioadmin`/`minioadmin`) and create a bucket named
   `imagey`, or run `docker compose exec minio mc alias set local http://localhost:9000 minioadmin minioadmin && docker compose exec minio mc mb local/imagey`.
3. `docker compose up -d` as usual - the rest of the registration flow above is unchanged, now backed
   by MinIO instead of the `data` bind mount.

## Running Multiple Environments in Parallel

To run multiple features or branches in parallel on the same machine without port conflicts, you can override the default ports by providing environment variables. Docker Compose is set up to automatically map these if provided.

Run the following command, specifying unique ports for each instance:

```bash
MEECROWAVE_PORT=8082 SMTP_PORT=3026 IMAP_PORT=3144 GREENMAIL_API_PORT=8083 MINIO_PORT=9002 MINIO_CONSOLE_PORT=9003 docker compose -p feature-branch up -d
```

*(Note: The `-p feature-branch` flag ensures Docker assigns unique container names. If you are starting `docker compose` from separate directories, Docker already generates unique project names automatically, so the `-p` parameter is not required.)*
