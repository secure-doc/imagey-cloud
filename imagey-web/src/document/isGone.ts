import { HttpError } from "./DocumentRepository";

// Whether a load failed because what it asked for is not there (any more): the 404 of a purged
// account, or the 410 of a chat that moved (ADR 0024). Looks through wrappers such as
// DocumentLoadError, which keep the cause.
export function isGone(error: unknown): boolean {
  let current: unknown = error;
  for (let depth = 0; depth < 5 && current; depth++) {
    if (
      current instanceof HttpError &&
      (current.status === 404 || current.status === 410)
    ) {
      return true;
    }
    current = (current as { cause?: unknown }).cause;
  }
  return false;
}
