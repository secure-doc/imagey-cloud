# Logging

Rules for the log of `imagey-server`. The log should tell us *why* something failed without telling
anyone *who* did it or *with whom*. Older code does not follow all rules yet; adapt it when you change it.

## What to log

- **One line per step, with its result.** A refusal names its reason:
  `Challenge answer of device {} refused: challenge expired`. No "starting…" or "loading…" lines.
- **Log a refusal once.** If an exception mapper already logs the exception (e.g.
  `ResourceForbiddenExceptionMapper`), put the reason into its message and do not log it again.

| Level | Use it for | Example |
|---|---|---|
| `ERROR` | Failures of the server itself | A challenge cannot be generated |
| `WARN` | Something that should not happen with an honest, working client | A challenge answer does not match the device key |
| `INFO` | Expected refusals | Unknown device, expired challenge |
| `DEBUG` | Successes | Stored info of a device |

`INFO` is the default level, so successes do not appear in production.

## What never to log

- **Secrets:** keys (also encrypted ones), nonces, signatures, tokens, cookies, recovery keys.
- **Personal data:** email addresses, names, contents.
- **Unchecked input.** Log an id only once it is known to exist, e.g. after the device turned out to be
  registered. Until then, write "unknown device" without the id. This also applies to exception
  messages, as they end up in the log: an exception of a parser may quote the input.
- **Relations between ids:** never a user id together with a device id, another user id or a document
  id. Such lines would reveal the access graph that [ADR 0009](adr/0009-hiding-the-access-graph-at-rest.md)
  hides in the storage. Prefer the device id, and leave the user out.

## Following a request

`RequestIdFilter` gives every request a random id that appears in each of its log lines. Use it to find
lines that belong together instead of logging the user. The server never takes the id from the request:
a client could use it to forge log lines or to link its requests.

## Retention

Log files are archived daily, or when they reach 50 MB, and archives are deleted after 14 days. The
deletion runs when a file is archived, so a server that logs nothing deletes nothing. Both are
configured in [log4j2.xml](../imagey-server/src/main/meecrowave/conf/log4j2.xml).

## Testing

`RequestLoggingTest` shows how to check log lines. Test that a sensitive value does *not* appear wherever
a line is close to one.
