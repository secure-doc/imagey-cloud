# Imagey Cloud - Agent Rules

## Development Workflow

For new features and significant changes, in this order:

1. **Frontend**: write the code and its Pact tests, then run `npm run lint` and `npx tsc --noEmit` in
   `imagey-web`.
2. **Frontend build**: `mvn clean install` in `imagey-web` checks tests and coverage and installs the Pact
   files. The backend build takes them from there: without `install` it fails during `unpack-dependencies`
   or tests against stale contracts.
3. **Backend**: write the code and its tests, then run `mvn clean verify` in `imagey-server` (tests,
   contracts, coverage, Checkstyle).
4. **E2E tests** (need Docker), for features that involve several users or devices: see
   [E2E Tests in the README](README.md#e2e-tests).

A root `mvn install` runs all of this; skip the E2E tests with `-DskipE2E`.

## Which Test Goes Where

- **E2E suite** (`imagey-e2e`): the statement is "what client X creates with its keys can be read or processed
  by client Y", where Y is another user or another device. Blackbox: UI and Greenmail only.
- **Pact suite** (`imagey-web`): everything else (error paths, push, single steps of a handshake from one side).
- **HTTP 500** must not end up in the contracts, because it stands for an unhandled exception of the backend.
  Mock it with `page.route(...)` instead of `provider.addInteraction()`, see `errors.test.ts`.
- **Coverage gaps**: close them with tests, not with excludes. The thresholds, the exclude lists and their rules
  are in [coverage.config.mjs](imagey-web/coverage.config.mjs).

## Logging

Follow [docs/Logging.md](docs/Logging.md) whenever you add or change log output or exception messages
in `imagey-server`.

## Manual Testing

`docker compose up -d` starts a local backend with a mail server, see
[Local Testing in the README](README.md#local-testing-and-registration). Clean up with `docker compose down`.
